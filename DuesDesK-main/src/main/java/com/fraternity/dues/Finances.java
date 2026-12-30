package com.fraternity.dues;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The one place each chapter-wide amount is worked out, so a figure is the same on every page and document that shows it.
 * <ul>
 *     <li><b>Cash on hand</b>: opening cash, plus every dues payment, plus the rest of Cash Flow (rent included).</li>
 *     <li><b>Dues collected</b>: every dues payment, plus older amounts marked paid without one.</li>
 *     <li><b>Collection rate</b>: dues collected from the current roster out of that plus what the roster still owes.</li>
 * </ul>
 */
public final class Finances {
    private Finances() {}

    /** Everything this person has paid toward dues, including amounts marked paid without a payment. */
    public static double duesCollected(Member member) {
        return Money.cents(listed(member) + member.getPaidUnlisted());
    }

    public static double duesCollected(Collection<Member> members) {
        return Money.cents(members.stream().mapToDouble(Finances::duesCollected).sum());
    }

    private static double listed(Member member) {
        return member.getPaymentHistory() == null ? 0 : member.getPaymentHistory().stream().mapToDouble(PaymentRecord::getAmount).sum();
    }

    /** Dues that came in this month, from everyone: a member archived this month still paid. */
    public static double duesCollectedThisMonth(Store store) {
        return Money.cents(store.getMembersIncludingArchived().stream().mapToDouble(Member::getPaidThisMonth).sum());
    }

    public static double owed(Collection<Member> members) {
        return Money.cents(members.stream().mapToDouble(Member::getTotalOwed).sum());
    }

    /** Money these members paid ahead. It is not taken off {@link #owed}; GreekBill's total is owed less this. */
    public static double credit(Collection<Member> members) {
        return Money.cents(members.stream().mapToDouble(Member::getCreditBalance).sum());
    }

    /** Percent of everything billed to these members that has been paid; 100 when nothing has been billed. */
    public static double collectionRate(Collection<Member> members) {
        double collected = duesCollected(members);
        double billed = collected + owed(members);
        return billed > 0 ? collected / billed * 100 : 100;
    }

    /** Opening cash plus the net of every row on the Cash Flow page. */
    public static double cashOnHand(Store store) {
        double dues = store.getMembersIncludingArchived().stream().mapToDouble(Finances::listed).sum();
        double other = store.getFlowEntries().stream().filter(Finances::countsAsCash).mapToDouble(FlowEntry::getAmount).sum();
        return Money.cents(store.getSettings().getOpeningCashBalance() + dues + other);
    }

    /** False for a deposit that is already here as a member's payment, or that someone chose to ignore. */
    public static boolean countsAsCash(FlowEntry entry) {
        return !"RECONCILED".equals(entry.getReconciliationStatus()) && !"IGNORED".equals(entry.getReconciliationStatus());
    }

    /** Dues marked paid without a payment, so they are collected but missing from cash. */
    public static double duesMissingFromCash(Store store) {
        return Money.cents(store.getMembersIncludingArchived().stream().mapToDouble(Member::getPaidUnlisted).sum());
    }

    /** How much of the IHQ bill was actually sent to headquarters. */
    public static SpendingAdvisor.IhqProgress ihqSent(Store store) {
        return SpendingAdvisor.ihqSent(store.getSettings().getIhqBillAmount(), paidToHeadquarters(store));
    }

    /** How much of the IHQ bill there is money for: dues collected toward it, or what was already sent if that is more. */
    public static SpendingAdvisor.IhqProgress ihqCovered(Store store) {
        AppSettings settings = store.getSettings();
        return SpendingAdvisor.ihqCovered(store.getMembersIncludingArchived(), settings.getIhqBillAmount(),
                settings.getIhqStartDate(), paidToHeadquarters(store));
    }

    /** An imported purchase has no category, so its description has to say who was paid. */
    private static boolean toHeadquarters(FlowEntry entry) {
        if (entry.getCategory() != null && !entry.getCategory().isBlank()) return TransactionCategories.HEADQUARTERS.equals(entry.getCategory());
        return (entry.getDescription() + " " + entry.getCounterparty()).toLowerCase(java.util.Locale.ROOT).matches(".*(\\bihq\\b|headquarters).*");
    }

    /** Every payment to headquarters on record, from Cash Flow's "National / headquarters fees". Amounts are negative. */
    public static List<FlowEntry> headquartersPayments(Store store) {
        return store.getFlowEntries().stream().filter(entry -> entry.getAmount() < 0 && countsAsCash(entry) && toHeadquarters(entry)).toList();
    }

    /** True for an entry dated on or after {@code start}, or for any entry when there is no start date. */
    static boolean since(FlowEntry entry, LocalDate start) {
        return start == null || day(entry.getDate()) != null && !day(entry.getDate()).isBefore(start);
    }

    /** Money sent to headquarters since the IHQ start date. */
    public static double paidToHeadquarters(Store store) {
        LocalDate start = day(store.getSettings().getIhqStartDate());
        return Money.cents(-headquartersPayments(store).stream().filter(entry -> since(entry, start))
                .mapToDouble(FlowEntry::getAmount).sum());
    }

    /**
     * Cash that has to stay for the IHQ bill. Dues that "cover" the bill are still in the account until it is paid.
     * Installments of it that are already in {@code bills} are not set aside twice.
     */
    public static double reservedForHeadquarters(Store store, List<Bill> bills) {
        double bill = store.getSettings().getIhqBillAmount();
        double listed = bills.stream().filter(Bill::headquarters).mapToDouble(Bill::amount).sum();
        return bill > 0 ? Money.cents(Math.max(0, bill - paidToHeadquarters(store) - listed)) : 0;
    }

    /** One bill still to be paid. */
    public record Bill(String name, LocalDate due, double amount, boolean recurring, boolean headquarters) {
        public String status(LocalDate today) {
            return due.isBefore(today) ? "Overdue" : !due.isAfter(today.plusDays(14)) ? "Due soon" : "Scheduled";
        }
    }

    /** The bills listed in Settings, and every unpaid date of a recurring bill up to its next one. Earliest first. */
    public static List<Bill> upcomingBills(Store store, LocalDate today) {
        List<Bill> bills = new ArrayList<>();
        for (String row : store.getSettings().getUpcomingBills().lines().map(String::trim).filter(line -> !line.isBlank()).toList()) {
            String[] fields = row.split("\\|", -1);
            if (fields.length != 3 || fields[0].isBlank()) {
                throw new IllegalStateException("An upcoming bill is invalid. Use Description | YYYY-MM-DD | Amount.");
            }
            try {
                double amount = Double.parseDouble(fields[2].trim());
                if (!Double.isFinite(amount) || amount < 0) throw new NumberFormatException();
                bills.add(new Bill(fields[0].trim(), LocalDate.parse(fields[1].trim()), Money.cents(amount), false, false));
            } catch (RuntimeException e) {
                throw new IllegalStateException("An upcoming bill has an invalid date or amount.", e);
            }
        }
        for (RecurringBill bill : store.getRecurringBills()) {
            LocalDate next = bill.nextPending();
            if (next == null) continue;
            List<LocalDate> unpaid = next.isAfter(today) ? List.of(next) : bill.pendingBetween(next, today);
            for (LocalDate due : unpaid) bills.add(new Bill(bill.getName(), due, bill.getAmount(), true,
                    TransactionCategories.HEADQUARTERS.equals(bill.getCategory())));
        }
        bills.sort(Comparator.comparing(Bill::due));
        return bills;
    }

    // ------------------------------------------------------------------ "paid this month"

    /**
     * Sets "paid this month" from the dated payments plus any amount marked paid this month without one. It starts again
     * at 0 each month; before 1.2 it was a running number nobody reset.
     */
    static void settlePaidThisMonth(Member member, YearMonth now) {
        member.setPaidThisMonth(byMonth(member).getOrDefault(now, 0.0)
                + (now.toString().equals(member.getPaidUnlistedMonth()) ? member.getPaidUnlisted() : 0));
    }

    static void settlePaidThisMonth(Resident resident, YearMonth now) {
        resident.setPaidThisMonth(byMonth(resident).getOrDefault(now, 0.0)
                + (now.toString().equals(resident.getPaidUnlistedMonth()) ? resident.getPaidUnlisted() : 0));
    }

    /** Keeps the part of a typed-in or pre-1.2 "paid this month" that no payment explains, as an amount in {@code month}. */
    static void adoptPaidThisMonth(Member member, YearMonth month) {
        if (member.getPaidUnlistedMonth() != null) return;
        double unexplained = unexplained(member.getPaidThisMonth(), byMonth(member));
        if (!Money.positive(unexplained)) return;
        member.setPaidUnlisted(unexplained);
        member.setPaidUnlistedMonth(month.toString());
    }

    static void adoptPaidThisMonth(Resident resident, YearMonth month) {
        if (resident.getPaidUnlistedMonth() != null) return;
        double unexplained = unexplained(resident.getPaidThisMonth(), byMonth(resident));
        if (!Money.positive(unexplained)) return;
        resident.setPaidUnlisted(unexplained);
        resident.setPaidUnlistedMonth(month.toString());
    }

    private static TreeMap<YearMonth, Double> byMonth(Member member) {
        TreeMap<YearMonth, Double> byMonth = new TreeMap<>();
        if (member.getPaymentHistory() != null) for (PaymentRecord payment : member.getPaymentHistory()) add(byMonth, payment.getDate(), payment.getAmount());
        return byMonth;
    }

    private static TreeMap<YearMonth, Double> byMonth(Resident resident) {
        TreeMap<YearMonth, Double> byMonth = new TreeMap<>();
        for (Resident.RentPayment payment : resident.getPayments()) add(byMonth, payment.date(), payment.amount());
        return byMonth;
    }

    /** What is left of an old running number after the latest months of payments that fit in it. */
    private static double unexplained(double paid, TreeMap<YearMonth, Double> byMonth) {
        double explained = 0;
        for (Map.Entry<YearMonth, Double> month : byMonth.descendingMap().entrySet()) {
            if (explained + month.getValue() > paid + Money.HALF_CENT) break;
            explained += month.getValue();
        }
        return Money.cents(paid - explained);
    }

    private static void add(Map<YearMonth, Double> byMonth, String date, double amount) {
        LocalDate day = day(date);
        if (day != null) byMonth.merge(YearMonth.from(day), amount, Double::sum);
    }

    /** The day in "2026-12-22" or "2026-12-22T10:15", or null. */
    static LocalDate day(String value) {
        if (value == null || value.length() < 10) return null;
        try {
            return LocalDate.parse(value.substring(0, 10));
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
