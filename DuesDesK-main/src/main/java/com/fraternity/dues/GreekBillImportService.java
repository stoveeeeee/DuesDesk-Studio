package com.fraternity.dues;

import java.text.Normalizer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Compares a GreekBill roster with the one in DuesDesk so the treasurer can decide, account by account, what to take
 * over. Reading a file changes nothing: it is kept in memory until the review is applied, thrown away, or two hours old.
 */
@org.springframework.stereotype.Service
public class GreekBillImportService {

    private static final long KEEP_SECONDS = 2 * 60 * 60;
    private static final int KEEP_FILES = 5;

    private record Upload(String fileName, Instant at, GreekBillCsvParser.Roster roster) {}

    /** A member this row could be, with why. */
    public record Candidate(String id, String name, double balance, String reason) {}

    /**
     * One account in the file. {@code state} is ASK (nobody can tell who this is but the treasurer), CHANGE, NEW or SAME.
     * {@code before} and {@code after} are balances, below 0 for a credit. {@code ticked} is the suggestion.
     */
    public record Item(int row, String state, String name, String greekBillId, String memberId, String memberName, double before, double after,
                       boolean ticked, String note, String phone, String memberPhone, String roster, String memberRoster, List<Candidate> candidates) {
        public double getChange() { return Money.cents(after - before); }
    }

    public record Review(String token, String fileName, int accounts, double fileTotal, boolean totalChecked, List<Item> items, List<Member> missing) {
        public List<Item> in(String state) { return items.stream().filter(item -> item.state().equals(state)).toList(); }
        /** False when every account already matches, so there is nothing to decide. */
        public boolean isAnythingToDo() { return items.stream().anyMatch(item -> !"SAME".equals(item.state())); }
    }

    /**
     * What to do with one account: "update" {@code memberId}, "create" it, or leave it out by not sending it.
     * {@code how} is "payment" when a lower balance is money that came in, "adjust" when it only corrects the number, or
     * "keep" to leave the balance as it is and take over only the phone number or roster.
     * {@code expected} is the balance the treasurer was looking at.
     */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record Decision(int row, String action, String memberId, String how, double expected, boolean phone, boolean roster) {}

    private final Store store;
    private final Map<String, Upload> uploads = new LinkedHashMap<>();

    public GreekBillImportService(Store store) { this.store = store; }

    /** Reads the file and returns the token of its review. Throws IllegalArgumentException, worded for the treasurer. */
    public synchronized String open(String fileName, byte[] bytes) {
        GreekBillCsvParser.Roster roster = GreekBillCsvParser.read(bytes);
        if (roster.rows().stream().anyMatch(row -> !Money.allowed(row.balance()))) {
            throw new IllegalArgumentException("That file has a balance over $10,000,000, so it can't be right. Nothing was changed.");
        }
        if (roster.rows().isEmpty()) throw new IllegalArgumentException("DuesDesk found no members in that file. Nothing was changed.");
        Set<String> ids = new HashSet<>();
        for (GreekBillCsvParser.Row row : roster.rows()) {
            if (!row.greekBillId().isEmpty() && !ids.add(row.greekBillId())) {
                throw new IllegalArgumentException("Member ID " + row.greekBillId() + " is in that file twice, so DuesDesk can't tell which balance is right. Nothing was changed.");
            }
        }
        expire();
        while (uploads.size() >= KEEP_FILES) uploads.remove(uploads.keySet().iterator().next());
        String token = UUID.randomUUID().toString();
        String name = fileName == null || fileName.isBlank() ? "GreekBill file" : fileName.replaceAll("^.*[\\\\/]", "");
        uploads.put(token, new Upload(name, Instant.now(), roster));
        return token;
    }

    private void expire() {
        Instant oldest = Instant.now().minusSeconds(KEEP_SECONDS);
        uploads.values().removeIf(upload -> upload.at().isBefore(oldest));
    }

    public synchronized void discard(String token) { uploads.remove(token); }

    /** Compares the file with the roster as it is now, or returns null when the review is no longer open. */
    public synchronized Review review(String token) {
        expire();
        Upload upload = uploads.get(token);
        if (upload == null) return null;
        List<GreekBillCsvParser.Row> rows = upload.roster().rows();
        List<Member> members = store.getMembers();
        List<Member> archived = store.getArchivedMembers();
        Set<String> idsInFile = rows.stream().map(GreekBillCsvParser.Row::greekBillId).filter(id -> !id.isEmpty()).collect(Collectors.toSet());
        Map<String, Long> namesInFile = rows.stream().collect(Collectors.groupingBy(row -> key(row.name()), Collectors.counting()));

        // First everyone who is certain, so that a doubtful row is never offered a member who is already accounted for.
        Map<Integer, Member> certain = new HashMap<>();
        Set<String> taken = new HashSet<>();
        for (int i = 0; i < rows.size(); i++) {
            GreekBillCsvParser.Row row = rows.get(i);
            Member match = row.greekBillId().isEmpty() ? null : members.stream()
                    .filter(member -> row.greekBillId().equals(member.getGreekBillId())).findFirst().orElse(null);
            if (match == null && namesInFile.get(key(row.name())) == 1) {
                List<Member> named = members.stream().filter(member -> free(member, row, idsInFile) && key(member.getName()).equals(key(row.name()))).toList();
                // Two people called the same: only the treasurer knows which one this is.
                if (named.size() == 1) match = named.getFirst();
            }
            if (match != null && taken.add(match.getId())) certain.put(i, match);
        }

        List<Item> items = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            GreekBillCsvParser.Row row = rows.get(i);
            Member member = certain.get(i);
            if (member != null) {
                items.add(matched(i, row, member));
                continue;
            }
            List<Candidate> candidates = members.stream().filter(item -> !taken.contains(item.getId()) && free(item, row, idsInFile))
                    .map(item -> candidate(item, row.name())).filter(java.util.Objects::nonNull).toList();
            boolean twin = namesInFile.get(key(row.name())) > 1;
            if (!candidates.isEmpty()) {
                items.add(new Item(i, "ASK", row.name(), row.greekBillId(), null, null, 0, row.balance(), false,
                        twin ? "The file has more than one " + row.name() + "." : "Is this someone already on your roster?",
                        text(row.phone()), "", row.roster(), "", candidates));
                continue;
            }
            boolean leftBefore = archived.stream().anyMatch(item -> key(item.getName()).equals(key(row.name())));
            boolean settledFormer = !Money.positive(Math.abs(row.balance())) && row.roster() != null && !Member.MEMBER.equals(row.roster());
            items.add(new Item(i, "NEW", row.name(), row.greekBillId(), null, null, 0, row.balance(), !leftBefore && !settledFormer,
                    leftBefore ? "Someone with this name was archived at a semester rollover."
                            : settledFormer ? "Owes nothing and is no longer a member." : twin ? "The file has more than one " + row.name() + "." : "",
                    text(row.phone()), "", row.roster() == null ? Member.MEMBER : row.roster(), "", List.of()));
        }
        List<Member> missing = members.stream().filter(member -> !taken.contains(member.getId())
                && items.stream().flatMap(item -> item.candidates().stream()).noneMatch(candidate -> candidate.id().equals(member.getId()))).toList();
        double total = Money.cents(rows.stream().mapToDouble(GreekBillCsvParser.Row::balance).sum());
        return new Review(token, upload.fileName(), rows.size(), total, upload.roster().total() != null, items, missing);
    }

    private static Item matched(int index, GreekBillCsvParser.Row row, Member member) {
        double before = balance(member);
        double change = Money.cents(row.balance() - before);
        String phone = text(row.phone());
        boolean newPhone = !digits(phone).isEmpty() && !digits(phone).equals(digits(member.getPhoneNumber()));
        boolean newRoster = row.roster() != null && !row.roster().equals(member.getMembershipStatus());
        boolean balanceDiffers = Math.abs(change) >= Money.HALF_CENT;
        boolean pastDueDiffers = row.pastDue() != null && Math.abs(row.pastDue() - member.getPastDueBalance()) >= Money.HALF_CENT;
        String note = "";
        boolean ticked = balanceDiffers || pastDueDiffers;
        if (change >= Money.HALF_CENT) {
            double unseen = recentPaymentsAddingTo(member, change);
            if (unseen > 0) {
                ticked = false;
                note = String.format(Locale.US, "DuesDesk has $%,.2f in payments GreekBill doesn't show. Updating would put that back on the balance.", unseen);
            }
        }
        if (note.isEmpty() && pastDueDiffers) {
            note = String.format(Locale.US, "Past due changes from $%,.2f to $%,.2f.", member.getPastDueBalance(), Math.min(row.pastDue(), row.totalOwed()));
        }
        boolean differs = ticked || balanceDiffers || newPhone || newRoster;
        return new Item(index, differs ? "CHANGE" : "SAME", row.name(), row.greekBillId(), member.getId(), member.getName(), before, row.balance(), ticked, note,
                newPhone ? phone : "", text(member.getPhoneNumber()), newRoster ? row.roster() : null, member.getMembershipStatus(), List.of());
    }

    /** The newest payments recorded here that add up to exactly {@code amount}, or 0. GreekBill never heard of those. */
    private static double recentPaymentsAddingTo(Member member, double amount) {
        double sum = 0;
        List<PaymentRecord> payments = member.getPaymentHistory() == null ? List.of() : member.getPaymentHistory().stream()
                .sorted(java.util.Comparator.comparing((PaymentRecord payment) -> text(payment.getDate())).reversed()).toList();
        for (PaymentRecord payment : payments) {
            sum += payment.getAmount();
            if (Math.abs(sum - amount) < Money.HALF_CENT) return amount;
            if (sum > amount) return 0;
        }
        return 0;
    }

    static double balance(Member member) { return Money.cents(member.getTotalOwed() - member.getCreditBalance()); }

    /** False for a member who is known to be someone else: they have a different GreekBill ID, or their own row in the file. */
    private static boolean free(Member member, GreekBillCsvParser.Row row, Set<String> idsInFile) {
        return member.getGreekBillId().isEmpty() || row.greekBillId().isEmpty() && !idsInFile.contains(member.getGreekBillId());
    }

    private static Candidate candidate(Member member, String name) {
        String mine = key(member.getName());
        String theirs = key(name);
        String reason = null;
        if (mine.equals(theirs)) reason = "same name";
        else {
            String[] a = mine.split(" ");
            String[] b = theirs.split(" ");
            boolean sameLast = a[a.length - 1].equals(b[b.length - 1]);
            boolean firstAlike = a[0].startsWith(b[0]) || b[0].startsWith(a[0]) || a[0].length() > 2 && b[0].length() > 2 && a[0].substring(0, 3).equals(b[0].substring(0, 3));
            if (a.length > 1 && b.length > 1 && sameLast && firstAlike) reason = "similar name";
            else if (Arrays.stream(a).sorted().toList().equals(Arrays.stream(b).sorted().toList())) reason = "same names in another order";
            else if (mine.length() > 6 && distance(mine, theirs) <= 2) reason = "spelled almost the same";
        }
        return reason == null ? null : new Candidate(member.getId(), member.getName(), balance(member), reason);
    }

    /** A name for comparing: no accents, capitals or punctuation, and "Last, First" turned around. */
    static String key(String name) {
        String value = name == null ? "" : name;
        String[] parts = value.split(",", -1);
        if (parts.length == 2 && !parts[1].isBlank() && !parts[1].trim().matches("(?i)(jr|sr|i{2,3}|iv)\\.?")) value = parts[1] + " " + parts[0];
        return Normalizer.normalize(value, Normalizer.Form.NFKD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT)
                .replaceAll("['’.]", "").replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }

    private static int distance(String a, String b) {
        if (Math.abs(a.length() - b.length()) > 2) return 3;
        int[] previous = java.util.stream.IntStream.rangeClosed(0, b.length()).toArray();
        for (int i = 1; i <= a.length(); i++) {
            int[] current = new int[b.length() + 1];
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                current[j] = Math.min(Math.min(current[j - 1], previous[j]) + 1, previous[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
            }
            previous = current;
        }
        return previous[b.length()];
    }

    private static String text(String value) { return value == null ? "" : value; }

    /** The last ten digits, so "+1 (555) 010-0100" and "5550100100" are the same number. */
    private static String digits(String phone) {
        String digits = text(phone).replaceAll("\\D", "");
        return digits.length() > 10 ? digits.substring(digits.length() - 10) : digits;
    }

    /** Makes the chosen changes, all or none, and closes the review. */
    public synchronized Store.GreekBillResult apply(String token, List<Decision> decisions, java.time.LocalDate date) {
        expire();
        Upload upload = uploads.get(token);
        if (upload == null) throw new IllegalArgumentException("This review is no longer open. Nothing was changed. Upload the file again.");
        if (decisions == null || decisions.isEmpty()) throw new IllegalArgumentException("Nothing was selected, so nothing was changed.");
        Store.GreekBillResult result = store.applyGreekBill(upload.roster().rows(), decisions, date);
        uploads.remove(token);
        return result;
    }
}
