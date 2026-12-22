package com.fraternity.dues;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.YearMonth;
import java.util.stream.Collectors;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Service
public class Store {
    private static final Logger log = LoggerFactory.getLogger(Store.class);
    private static final List<String> CHAIR_ACCENT_COLORS = List.of(
            "#2563EB", "#4F46E5", "#7C3AED", "#C026D3", "#BE123C", "#C2410C",
            "#A16207", "#047857", "#0F766E", "#0E7490", "#DB2777", "#475569");
    @org.springframework.beans.factory.annotation.Value("${store.file.path}") private String DATA_FILE;
    @org.springframework.beans.factory.annotation.Value("${app.version:}") private String appVersion;
    private final ObjectMapper mapper = new ObjectMapper().addHandler(new RetiredSmsKeys());

    /**
     * Skips settings for SMS services DuesDesk no longer uses, left in a data file or backup, so they can't stop it from opening; the next save drops them.
     * Any other unknown key is still refused, which keeps an unrelated file from being imported as a backup.
     */
    private static final class RetiredSmsKeys extends com.fasterxml.jackson.databind.deser.DeserializationProblemHandler {
        @Override
        public boolean handleUnknownProperty(com.fasterxml.jackson.databind.DeserializationContext context, com.fasterxml.jackson.core.JsonParser parser,
                                             com.fasterxml.jackson.databind.JsonDeserializer<?> deserializer, Object target, String name) throws java.io.IOException {
            if (!name.toLowerCase(java.util.Locale.ROOT).matches(".*(twilio|telnyx).*")) return false;
            parser.skipChildren();
            return true;
        }
    }

    private DataContainer data = new DataContainer();
    private Map<String, Member> membersById = Map.of();
    private Set<String> paymentKeys = Set.of();
    private final ActivityRecorder activity = new ActivityRecorder(mapper);
    /** What the current request or task is doing, for the activity log ("Add charge", "Venmo CSV import"). */
    private static final ThreadLocal<String> ACTIVITY_SOURCE = new ThreadLocal<>();
    /** When set, every save on this thread joins one activity batch (a whole reminder-sequence run reads as one action). */
    private static final ThreadLocal<String> ACTIVITY_BATCH = new ThreadLocal<>();
    /** Batch id the next save's activity entries use (set by an undo so it can point at its own entries). */
    private String nextActivityBatchId;
    static final int ACTIVITY_LOG_LIMIT = 20_000;
    static final int UNDO_WINDOW_DAYS = 30;
    /** Activity log source of a GreekBill import. */
    static final String GREEKBILL_IMPORT = "GreekBill import";
    /** What imports were called before 1.2. */
    private static final String OLD_GREEKBILL_IMPORT = "GreekBill CSV import";
    static final String IMPORT_UNDO_EFFECT = "Members it added are removed, and members it updated get their earlier details and "
            + "balances back. Anything you changed since then is kept.";
    @org.springframework.beans.factory.annotation.Value("${sms.daily-cap:100}") private int smsDailyCap = 100;

    public static class DataContainer {
        public List<Member> members = new ArrayList<>();
        public AppSettings settings = new AppSettings();
        public List<SmsLog> smsLogs = new ArrayList<>();
        public List<Resident> residents = new ArrayList<>();
        public List<FlowEntry> flowEntries = new ArrayList<>();
        public List<MetricSnapshot> metricHistory = new ArrayList<>();
        public Map<String, String> counterpartyAliases = new LinkedHashMap<>();
        public List<ChairBudget> chairBudgets = new ArrayList<>();
        public List<PresaleCampaign> presaleCampaigns = new ArrayList<>();
        public List<RecurringBill> recurringBills = new ArrayList<>();
        /** Members moved off the active roster by a semester rollover; their payment history still counts in reports. */
        public List<Member> archivedMembers = new ArrayList<>();
        /** Chair budget terms closed out by a semester rollover. */
        public List<ChairBudgetPeriod> chairBudgetHistory = new ArrayList<>();
        public Map<String, String> receiptFiles = new LinkedHashMap<>();
        /** Every email the Venmo email import has looked at, by Message-ID, so none is ever recorded twice. */
        public Map<String, ProcessedEmail> processedEmails = new LinkedHashMap<>();
        /** When the newest Venmo payment email arrived (ISO instant), and a short summary of it. */
        public String lastVenmoEmailAt = "";
        public String lastVenmoPaymentSummary = "";
        public String smsUsageDate = "";
        public int smsUsageCount;
        /** Every recorded change, oldest first (see ActivityRecorder). */
        public List<ActivityEntry> activityLog = new ArrayList<>();
        /** When the log began (ISO date-time); changes before this were not recorded. */
        public String activityLogStartedAt = "";
        /** True once "paid this month" comes from dated payments (1.2). Older files hold a running number instead. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
        public boolean paidMonthsDated;
        /** Text conversations, oldest first (1.2). Null in a file from before, whose message log is then carried over. */
        public List<TextMessage> textHistory;
    }

    public record MetricSnapshot(String date, Map<String, Double> values) {}

    /**
     * One email the Venmo email import has handled. {@code outcome} is PAYMENT (a Cash Flow entry was added),
     * DUPLICATE (the payment was already imported, e.g. from a Venmo CSV) or IGNORED (not a Venmo "paid you" email).
     */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record ProcessedEmail(String processedAt, String receivedAt, String outcome, String flowEntryId,
                                 boolean verified, String detail) {}

    @PostConstruct
    public void init() {
        // No STORE_FILE_PATH configured: use the per-OS app-data folder (or the legacy ~/.fraternity-dues if it has data).
        if (DATA_FILE == null || DATA_FILE.isBlank()) DATA_FILE = AppPaths.defaultDataFile().toString();
        try {
            Files.createDirectories(Path.of(DATA_FILE).toAbsolutePath().getParent());
        } catch (java.io.IOException e) {
            log.warn("Unable to create the data folder for {}", DATA_FILE, e);
        }
        File file = new File(DATA_FILE);
        copyBeforeUpgrade(file.toPath());
        if (file.exists()) {
            try {
                DataContainer loaded = mapper.readValue(file, DataContainer.class);
                if (loaded != null) {
                    this.data = loaded;
                }
            } catch (Exception e) {
                log.error("Unable to read dues data file {}", file, e);
                restoreBackupOrFail(file.toPath(), e);
            }
        } else {
            Path backup = backupPath(file.toPath());
            if (Files.exists(backup)) {
                restoreBackupOrFail(file.toPath(), null);
            } else {
                // A first launch starts with an empty book: no members, charges or payments until the treasurer adds them.
                ensureNotNull();
                save();
            }
        }

        ensureNotNull();
        datePaidMonths();
        startTextHistory();
        normalizeMembers();
        // At startup a damaged receipt is skipped, not fatal: it must never stop the app from opening.
        restoreReceiptFilesFromData(false);
        boolean codesAssigned = assignMissingDuesCodes() > 0;
        refreshMemberIndex();
        startActivityLog();
        if (autoLinkResidents() > 0 || codesAssigned) {
            try {
                save();
            } catch (RuntimeException e) {
                log.warn("Unable to save automatic resident links and dues codes", e);
            }
        }
        captureMetricSnapshot();
        // Automatic bills that fell due while the app was closed are recorded now.
        try {
            processRecurringBills(LocalDate.now());
        } catch (RuntimeException e) {
            log.warn("Unable to record due automatic bills at startup", e);
        }
    }

    private void ensureNotNull() {
        if (this.data == null) this.data = new DataContainer();
        if (this.data.members == null) this.data.members = new ArrayList<>();
        if (this.data.settings == null) this.data.settings = new AppSettings();
        if (this.data.smsLogs == null) this.data.smsLogs = new ArrayList<>();
        if (this.data.residents == null) this.data.residents = new ArrayList<>();
        if (this.data.flowEntries == null) this.data.flowEntries = new ArrayList<>();
        if (this.data.metricHistory == null) this.data.metricHistory = new ArrayList<>();
        if (this.data.counterpartyAliases == null) this.data.counterpartyAliases = new LinkedHashMap<>();
        if (this.data.chairBudgets == null) this.data.chairBudgets = new ArrayList<>();
        if (this.data.presaleCampaigns == null) this.data.presaleCampaigns = new ArrayList<>();
        if (this.data.recurringBills == null) this.data.recurringBills = new ArrayList<>();
        if (this.data.archivedMembers == null) this.data.archivedMembers = new ArrayList<>();
        if (this.data.chairBudgetHistory == null) this.data.chairBudgetHistory = new ArrayList<>();
        if (this.data.receiptFiles == null) this.data.receiptFiles = new LinkedHashMap<>();
        if (this.data.processedEmails == null) this.data.processedEmails = new LinkedHashMap<>();
        if (this.data.lastVenmoEmailAt == null) this.data.lastVenmoEmailAt = "";
        if (this.data.lastVenmoPaymentSummary == null) this.data.lastVenmoPaymentSummary = "";
        if (this.data.activityLog == null) this.data.activityLog = new ArrayList<>();
        if (this.data.activityLogStartedAt == null) this.data.activityLogStartedAt = "";
        for (ChairBudget budget : this.data.chairBudgets) {
            if (budget.getReimbursements() == null) budget.setReimbursements(new ArrayList<>());
            if (normalizeChairAccent(budget.getAccentColor()) == null) {
                budget.setAccentColor(nextChairAccentColor());
            } else {
                budget.setAccentColor(normalizeChairAccent(budget.getAccentColor()));
            }
        }
        if (this.data.smsUsageDate == null) this.data.smsUsageDate = "";
    }

    /** Data saved before 1.2: works out which part of "paid this month" has a dated payment behind it, once. */
    private void datePaidMonths() {
        if (data.paidMonthsDated) return;
        YearMonth savedIn = YearMonth.now();
        if (!data.metricHistory.isEmpty()) {
            // Every save notes the day, so the last note is the month the number belongs to.
            LocalDate last = Finances.day(data.metricHistory.getLast().date());
            if (last != null && last.isBefore(LocalDate.now())) savedIn = YearMonth.from(last);
        }
        for (Member member : getMembersIncludingArchived()) Finances.adoptPaidThisMonth(member, savedIn);
        for (Resident resident : data.residents) Finances.adoptPaidThisMonth(resident, savedIn);
        data.paidMonthsDated = true;
        settlePaidMonths();
    }

    private static final int TEXTS_PER_PERSON = 200;

    /**
     * Gives data saved before 1.2 its text conversations, from what the message log still holds, and drops the
     * conversations of people who were deleted too long ago to be brought back.
     */
    private void startTextHistory() {
        if (data.textHistory == null) {
            data.textHistory = new ArrayList<>();
            for (SmsLog entry : data.smsLogs.reversed()) {
                LocalDate day = Finances.day(entry.getDate());
                if (day == null || entry.getMessage() == null || List.of("SIMULATED", "FAILED").contains(Objects.toString(entry.getDeliveryMode(), ""))) continue;
                List<String> people = java.util.stream.Stream.concat(
                        getMembersIncludingArchived().stream().filter(item -> sentTo(entry, item.getName(), item.getPhoneNumber())).map(Member::getId),
                        data.residents.stream().filter(item -> sentTo(entry, item.getName(), item.getPhoneNumber())).map(Resident::getId)).toList();
                if (people.size() != 1) continue;
                java.time.LocalTime time = java.time.LocalTime.NOON;
                try {
                    String shown = entry.getTimestamp();
                    time = java.time.LocalTime.parse(shown.substring(shown.lastIndexOf(", ") + 2), java.time.format.DateTimeFormatter.ofPattern("hh:mm a", Locale.US));
                } catch (RuntimeException e) {
                    // An old log line without a readable time keeps its day.
                }
                data.textHistory.add(new TextMessage(UUID.randomUUID().toString(), people.getFirst(), day.atTime(time).toString(), false, entry.getMessage(), entry.getDeliveryMode()));
            }
        }
        Set<String> known = new HashSet<>();
        getMembersIncludingArchived().forEach(item -> known.add(item.getId()));
        data.residents.forEach(item -> known.add(item.getId()));
        String old = LocalDate.now().minusDays(UNDO_WINDOW_DAYS).toString();
        data.textHistory.removeIf(item -> item == null || !known.contains(item.personId()) && Objects.toString(item.at(), "").compareTo(old) < 0);
    }

    private static boolean sentTo(SmsLog entry, String name, String phone) {
        return Objects.equals(entry.getMemberName(), name) && Objects.equals(entry.getPhoneNumber(), phone);
    }

    /** Everything texted to and noted from one person, oldest first. */
    public synchronized List<TextMessage> getTexts(String personId) {
        ensureNotNull();
        if (data.textHistory == null) startTextHistory();
        return data.textHistory.stream().filter(item -> item.personId().equals(personId)).toList();
    }

    /** Adds to a conversation without saving; the caller saves with the rest of its change. */
    void addText(TextMessage message) {
        ensureNotNull();
        List<TextMessage> earlier = getTexts(message.personId());
        if (earlier.size() >= TEXTS_PER_PERSON) data.textHistory.remove(earlier.getFirst());
        data.textHistory.add(message);
    }

    /** Notes that someone texted back; {@code body} may be empty. */
    public synchronized boolean recordReply(String personId, String body) {
        ensureNotNull();
        Object person = person(personId);
        if (person == null) return false;
        String now = java.time.LocalDateTime.now().withNano(0).toString();
        return changeTexts(person, () -> addText(new TextMessage(UUID.randomUUID().toString(), personId, now, true, body, "")));
    }

    /** Takes one line out of a conversation, such as a text that was opened but never sent. */
    public synchronized boolean removeText(String messageId) {
        ensureNotNull();
        TextMessage message = data.textHistory.stream().filter(item -> item.id().equals(messageId)).findFirst().orElse(null);
        if (message == null) return false;
        Object person = person(message.personId());
        return changeTexts(person, () -> {
            data.textHistory.remove(message);
            if (message.reply() || person == null) return;
            // The last text is the one before it, if this was the one "Texted" stands for.
            String last = getTexts(message.personId()).stream().filter(item -> !item.reply()).map(TextMessage::at).reduce((first, second) -> second).orElse(null);
            if (person instanceof Member member && message.at().equals(member.getLastRemindedAt())) {
                member.setLastRemindedAt(last);
                if (last == null) member.setLastTextedDate("Never");
            } else if (person instanceof Resident resident && message.at().equals(resident.getLastRemindedAt())) {
                resident.setLastRemindedAt(last);
                if (last == null) resident.setLastTextedDate("Never");
            }
        });
    }

    private Object person(String id) {
        Member member = membersById.get(id);
        return member != null ? member : findResidentById(id).orElse(null);
    }

    private boolean changeTexts(Object person, Runnable change) {
        List<TextMessage> before = new ArrayList<>(data.textHistory);
        Runnable undo = person == null ? () -> {} : restorer(person);
        try {
            change.run();
            if (person != null) {
                String last = data.textHistory.stream().filter(item -> item.reply() && item.personId().equals(person instanceof Member member ? member.getId() : ((Resident) person).getId()))
                        .map(TextMessage::at).reduce((first, second) -> second).orElse(null);
                if (person instanceof Member member) member.setLastReplyAt(last); else ((Resident) person).setLastReplyAt(last);
            }
            save();
        } catch (IllegalStateException e) {
            data.textHistory = before;
            undo.run();
            throw e;
        }
        return true;
    }

    /** "Paid this month" is worked out from the payments, so it starts at 0 when a month begins. */
    private void settlePaidMonths() {
        YearMonth now = YearMonth.now();
        data.members.forEach(member -> Finances.settlePaidThisMonth(member, now));
        data.archivedMembers.forEach(member -> Finances.settlePaidThisMonth(member, now));
        data.residents.forEach(resident -> Finances.settlePaidThisMonth(resident, now));
    }

    /** Puts these records back exactly as they are now, for when a save fails. */
    private Runnable restorer(java.util.Collection<?> records) {
        Map<Object, Object> copies = new java.util.IdentityHashMap<>();
        records.forEach(item -> copies.put(item, mapper.convertValue(item, item.getClass())));
        return () -> {
            copies.forEach((item, copy) -> {
                for (java.lang.reflect.Field field : item.getClass().getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                    try {
                        field.setAccessible(true);
                        field.set(item, field.get(copy));
                    } catch (IllegalAccessException e) {
                        throw new IllegalStateException(e);
                    }
                }
            });
            refreshMemberIndex();
        };
    }

    private Runnable restorer(Object... records) { return restorer(List.of(records)); }

    /**
     * Makes a change to these records and saves it. When the change or the save fails, they go back to how they were, so
     * the screen never shows something that isn't in the file.
     */
    public synchronized void change(java.util.Collection<?> records, Runnable change) {
        ensureNotNull();
        Runnable undo = restorer(records);
        try {
            change.run();
            refreshMemberIndex();
            save();
        } catch (RuntimeException e) {
            undo.run();
            throw e;
        }
    }

    public void change(Object record, Runnable change) { change(List.of(record), change); }

    private void normalizeMembers() {
        for (Member member : data.members) {
            if (member.getPaymentHistory() == null) member.setPaymentHistory(new ArrayList<>());
            if (member.getCharges() == null) member.setCharges(new ArrayList<>());
            if (member.getInstallments() == null) member.setInstallments(new ArrayList<>());
            if (member.getCredits() == null) member.setCredits(new ArrayList<>());
            // Balances were rounded to cents as they loaded; re-derive the status so a save written before
            // rounding existed (e.g. "Payment Plan" on a $0.00 balance) shows the right state.
            member.setStatus(determineStatus(member.getTotalOwed(), member.getPastDueBalance()));
            for (int i = 0; i < member.getPaymentHistory().size(); i++) {
                PaymentRecord payment = member.getPaymentHistory().get(i);
                if (payment.getIdempotencyKey() == null || payment.getIdempotencyKey().isBlank()) {
                    String identity = member.getId() + "|" + i + "|" + payment.getDate() + "|"
                            + payment.getAmount() + "|" + payment.getDescription();
                    payment.setIdempotencyKey("legacy-" + UUID.nameUUIDFromBytes(
                            identity.getBytes(StandardCharsets.UTF_8)));
                }
            }
        }
    }

    public synchronized void save() {
        ensureNotNull();
        settlePaidMonths();
        List<MetricSnapshot> graphs = new ArrayList<>(data.metricHistory);
        captureMetricSnapshot();
        com.fasterxml.jackson.databind.node.ObjectNode snapshot = null;
        List<ActivityEntry> recorded = List.of();
        String batchId = nextActivityBatchId != null ? nextActivityBatchId : ACTIVITY_BATCH.get();
        nextActivityBatchId = null;
        try {
            snapshot = activity.snapshot(data);
            recorded = activity.diff(activity.baseline(), snapshot, ACTIVITY_SOURCE.get(), java.time.LocalDateTime.now(), batchId);
            if (!recorded.isEmpty()) {
                data.activityLog.addAll(recorded);
                trimActivityLog();
            }
        } catch (RuntimeException e) {
            // The log must never stop a save.
            log.warn("Unable to record activity for this save", e);
            recorded = List.of();
        }
        Path target = Path.of(DATA_FILE).toAbsolutePath();
        Path temporary = null;
        boolean written = false;
        try {
            Path parent = target.getParent();
            if (parent != null) Files.createDirectories(parent);
            temporary = Files.createTempFile(parent, target.getFileName().toString(), ".tmp");
            mapper.writeValue(temporary.toFile(), data);
            if (Files.exists(target)) {
                Files.copy(target, backupPath(target), StandardCopyOption.REPLACE_EXISTING);
            }
            moveAtomically(temporary, target);
            written = true;
        } catch (Exception e) {
            log.error("Unable to save dues data file {}", target, e);
            throw new IllegalStateException("Could not save dues data. Check the data directory and disk space.", e);
        } finally {
            if (written) {
                if (snapshot != null) activity.reset(snapshot);
            } else {
                data.metricHistory = graphs;
                List<ActivityEntry> unsaved = recorded;
                if (!unsaved.isEmpty()) data.activityLog.removeIf(entry -> unsaved.stream().anyMatch(item -> item == entry));
            }
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (Exception e) {
                    log.warn("Unable to remove temporary store file {}", temporary, e);
                }
            }
        }
    }

    // ------------------------------------------------------------------ activity log

    /** Takes the loaded data as the starting point for the log, and notes when logging began. */
    private void startActivityLog() {
        activity.reset(activity.snapshot(data));
        if (data.activityLogStartedAt.isBlank()) {
            data.activityLogStartedAt = java.time.LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString();
        }
    }

    private void trimActivityLog() {
        int excess = data.activityLog.size() - ACTIVITY_LOG_LIMIT;
        if (excess <= 0) return;
        data.activityLog.subList(0, excess).clear();
        // The log now covers only from its oldest remaining entry.
        data.activityLogStartedAt = data.activityLog.getFirst().getAt();
    }

    /** Names what the current thread is doing, for the activity log; null clears it. */
    public static void setActivitySource(String source) {
        if (source == null || source.isBlank()) ACTIVITY_SOURCE.remove();
        else ACTIVITY_SOURCE.set(source);
    }

    public static String activitySource() {
        return ACTIVITY_SOURCE.get();
    }

    /** Runs {@code work} with saves labelled {@code source} in the activity log, then restores the previous label. */
    public static <T> T withActivitySource(String source, java.util.function.Supplier<T> work) {
        String previous = ACTIVITY_SOURCE.get();
        setActivitySource(source);
        try {
            return work.get();
        } finally {
            setActivitySource(previous);
        }
    }

    /** Runs {@code work} with every save it makes recorded as one action in the activity log. */
    public static <T> T asOneActivity(java.util.function.Supplier<T> work) {
        String previous = ACTIVITY_BATCH.get();
        if (previous == null) ACTIVITY_BATCH.set(UUID.randomUUID().toString());
        try {
            return work.get();
        } finally {
            if (previous == null) ACTIVITY_BATCH.remove();
        }
    }

    public synchronized List<ActivityEntry> getActivityLog() {
        ensureNotNull();
        return new ArrayList<>(data.activityLog);
    }

    /** When the log began; changes before this time were not recorded. Null if unknown. */
    public synchronized java.time.LocalDateTime getActivityLogStartedAt() {
        ensureNotNull();
        try {
            return data.activityLogStartedAt.isBlank() ? null : java.time.LocalDateTime.parse(data.activityLogStartedAt);
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    public record UndoResult(boolean undone, String message) {}

    private static boolean isGreekBillImport(List<ActivityEntry> batch) {
        return batch.stream().allMatch(Store::isGreekBillImport);
    }

    private static boolean isGreekBillImport(ActivityEntry entry) {
        return GREEKBILL_IMPORT.equals(entry.getSource()) || OLD_GREEKBILL_IMPORT.equals(entry.getSource());
    }

    /**
     * True when the batch, from the last 30 days, can be reversed: it deleted something that has not been put back, or
     * it is a GreekBill import that has not been undone.
     */
    public static boolean undoable(List<ActivityEntry> batch, java.time.LocalDateTime now) {
        if (batch == null || batch.isEmpty()) return false;
        String source = batch.getFirst().getSource() == null ? "" : batch.getFirst().getSource();
        if (source.equals("Semester rollover") || source.equals("Restore backup")) return false;
        if (batch.stream().anyMatch(entry -> ActivityEntry.ARCHIVED.equals(entry.getAction()))) return false;
        boolean imported = isGreekBillImport(batch);
        return batch.stream().anyMatch(entry -> !entry.isUndone()
                && (imported || entry.isRemoval() && entry.getItemJson() != null)
                && !entry.getTime().isBefore(now.minusDays(UNDO_WINDOW_DAYS)));
    }

    /** The newest GreekBill import that can still be undone, for the Import page. */
    public record LastImport(String batchId, java.time.LocalDateTime at, long added, long updated) {
        public String getSummary() {
            List<String> parts = new ArrayList<>();
            if (added > 0) parts.add(memberCount(added) + " added");
            if (updated > 0) parts.add(memberCount(updated) + " updated");
            return String.join(", ", parts);
        }
        public String getUndoEffect() { return IMPORT_UNDO_EFFECT; }
    }

    public synchronized Optional<LastImport> lastGreekBillImport() {
        ensureNotNull();
        Map<String, List<ActivityEntry>> batches = new LinkedHashMap<>();
        for (ActivityEntry entry : data.activityLog) {
            if (isGreekBillImport(entry) && entry.getBatchId() != null) {
                batches.computeIfAbsent(entry.getBatchId(), key -> new ArrayList<>()).add(entry);
            }
        }
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        return batches.values().stream().filter(batch -> undoable(batch, now)).reduce((first, second) -> second)
                .map(batch -> new LastImport(batch.getFirst().getBatchId(), batch.getFirst().getTime(),
                        membersIn(batch, ActivityEntry.ADDED), membersIn(batch, ActivityEntry.CHANGED)));
    }

    private static long membersIn(List<ActivityEntry> batch, String action) {
        // A balance change is logged as the charge, payment or credit that made it, which counts as changing the member.
        Set<String> added = batch.stream().filter(entry -> ActivityEntry.ADDED.equals(entry.getAction())
                && "members".equals(entry.getSection()) && entry.getParentId() == null).map(ActivityEntry::getItemKey).collect(Collectors.toSet());
        if (ActivityEntry.ADDED.equals(action)) return added.size();
        return batch.stream().filter(entry -> "members".equals(entry.getSection()))
                .map(entry -> entry.getParentId() == null ? entry.getItemKey() : entry.getParentId())
                .filter(id -> !added.contains(id)).distinct().count();
    }

    private static String memberCount(long count) {
        return count + (count == 1 ? " member" : " members");
    }

    /** True when a member has been given anything of their own: payments, charges, credits or a payment plan. */
    private static boolean hasHistory(com.fasterxml.jackson.databind.JsonNode member) {
        return java.util.stream.Stream.of("paymentHistory", "charges", "credits", "installments")
                .anyMatch(field -> !member.path(field).isEmpty());
    }

    /**
     * Reverses one recorded action: everything it deleted goes back where it was, anything it added alongside is taken
     * out, balances move back by exactly what the action moved them, and fields it changed are restored when nothing
     * has changed them since. The undo is itself recorded in the log. Undoing a GreekBill import keeps a member it added
     * once someone has recorded a payment, charge, credit or plan for them.
     */
    public synchronized UndoResult undoActivity(String batchId) {
        ensureNotNull();
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        List<ActivityEntry> batch = data.activityLog.stream()
                .filter(entry -> batchId != null && batchId.equals(entry.getBatchId())).toList();
        if (batch.isEmpty()) return new UndoResult(false, "That change is no longer in the activity log.");
        if (!undoable(batch, now)) {
            return new UndoResult(false, batch.stream().anyMatch(ActivityEntry::isUndone)
                    ? "That change was already undone."
                    : "Only deletions and GreekBill imports from the last " + UNDO_WINDOW_DAYS + " days can be undone.");
        }
        Map<String, com.fasterxml.jackson.databind.JsonNode> trees = new LinkedHashMap<>();
        java.util.function.Function<String, com.fasterxml.jackson.databind.JsonNode> tree =
                section -> trees.computeIfAbsent(section, key -> mapper.valueToTree(sectionValue(key)));
        Set<String> adjusted = new HashSet<>();
        boolean imported = isGreekBillImport(batch);
        int restored = 0;
        int removed = 0;
        Set<String> changedMembers = new HashSet<>();
        List<String> restoredNames = new ArrayList<>();
        Set<String> keptNames = new LinkedHashSet<>();
        try {
            // Whole records first, so the items that belong to them have somewhere to go back to.
            List<ActivityEntry> removals = batch.stream()
                    .filter(entry -> entry.isRemoval() && !entry.isUndone() && entry.getItemJson() != null)
                    .sorted(Comparator.comparingInt(entry -> entry.getParentId() == null ? 0 : 1)).toList();
            for (ActivityEntry entry : removals) {
                com.fasterxml.jackson.databind.node.ArrayNode list = listFor(tree.apply(entry.getSection()), entry);
                if (list == null) {
                    return new UndoResult(false, (entry.getMemberName() == null ? "The record this belonged to" : entry.getMemberName())
                            + " no longer exists, so this can't be put back. Undo that deletion first.");
                }
                adjustOwnerBalance(tree.apply(entry.getSection()), entry, adjusted);
                String key = ActivityRecorder.keyField(entry.getSection(), entry.getCollection());
                if (findByKey(list, key, entry.getItemKey()) != null) continue;
                int at = entry.getItemIndex() < 0 ? list.size() : Math.min(entry.getItemIndex(), list.size());
                list.insert(at, mapper.readTree(entry.getItemJson()));
                restored++;
                if (restoredNames.size() < 3) restoredNames.add(entry.getEntityType().toLowerCase(Locale.ROOT) + " \""
                        + entry.getEntityLabel() + "\"" + (entry.getParentId() != null && entry.getMemberName() != null
                        ? " for " + entry.getMemberName() : ""));
            }
            // Anything the same action added is taken back out.
            for (ActivityEntry entry : batch) {
                if (!ActivityEntry.ADDED.equals(entry.getAction()) || entry.isUndone()) continue;
                com.fasterxml.jackson.databind.node.ArrayNode list = listFor(tree.apply(entry.getSection()), entry);
                if (list == null) continue;
                adjustOwnerBalance(tree.apply(entry.getSection()), entry, adjusted);
                String key = ActivityRecorder.keyField(entry.getSection(), entry.getCollection());
                for (int i = 0; i < list.size(); i++) {
                    if (entry.getItemKey() != null && entry.getItemKey().equals(list.get(i).path(key).asText(null))) {
                        if (imported && hasHistory(list.get(i))) {
                            keptNames.add(list.get(i).path("name").asText());
                            break;
                        }
                        list.remove(i);
                        if (entry.getParentId() == null) removed++;
                        else {
                            changedMembers.add(entry.getParentId());
                            var owner = findByKey((com.fasterxml.jackson.databind.node.ArrayNode) tree.apply(entry.getSection()),
                                    ActivityRecorder.keyField(entry.getSection(), null), entry.getParentId());
                            if (owner != null) takeBackAllocations(owner, entry);
                        }
                        break;
                    }
                }
            }
            // Fields it changed go back when nothing has changed them since.
            for (ActivityEntry entry : batch) {
                if (!ActivityEntry.CHANGED.equals(entry.getAction()) || entry.isUndone()) continue;
                com.fasterxml.jackson.databind.node.ObjectNode target = locate(tree.apply(entry.getSection()), entry);
                if (target == null) continue;
                boolean changedBack = false;
                for (ActivityEntry.FieldChange change : entry.getChanges()) {
                    if ("paidThisMonth".equals(change.getField())) {
                        takeBackUnlisted(target, change);
                        continue;
                    }
                    com.fasterxml.jackson.databind.JsonNode current = target.get(change.getField());
                    String currentRaw = current == null || current.isNull() ? null : current.toString();
                    String after = change.getRawAfter() == null || "null".equals(change.getRawAfter()) ? null : change.getRawAfter();
                    if (!Objects.equals(currentRaw, after)) {
                        keptNames.add(target.path("name").asText());
                        continue;
                    }
                    if (change.getRawBefore() == null) target.remove(change.getField());
                    else target.set(change.getField(), mapper.readTree(change.getRawBefore()));
                    changedBack = true;
                }
                if (changedBack) changedMembers.add(entry.getParentId() == null ? entry.getItemKey() : entry.getParentId());
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            log.warn("Unable to read an activity log entry for undo", e);
            return new UndoResult(false, "That change could not be undone because its saved copy is unreadable.");
        }
        if (restored == 0 && !imported) return new UndoResult(false, "Everything this change deleted is already back.");

        // Apply the rebuilt sections; keep the old ones to fall back on if the save fails.
        DataContainer previous = new DataContainer();
        previous.members = data.members;
        previous.archivedMembers = data.archivedMembers;
        previous.residents = data.residents;
        previous.flowEntries = data.flowEntries;
        previous.recurringBills = data.recurringBills;
        previous.chairBudgets = data.chairBudgets;
        previous.presaleCampaigns = data.presaleCampaigns;
        previous.settings = data.settings;
        previous.counterpartyAliases = data.counterpartyAliases;
        trees.forEach(this::applySection);
        String undoBatch = UUID.randomUUID().toString();
        String nowText = now.truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString();
        batch.forEach(entry -> {
            entry.setUndoneAt(nowText);
            entry.setUndoneBatchId(undoBatch);
        });
        ensureNotNull();
        settlePaidMonths();
        normalizeMembers();
        refreshMemberIndex();
        nextActivityBatchId = undoBatch;
        String source = "Undo: " + (batch.getFirst().getSource() == null ? "change" : batch.getFirst().getSource());
        try {
            withActivitySource(source, () -> {
                save();
                return null;
            });
        } catch (RuntimeException e) {
            data.members = previous.members;
            data.archivedMembers = previous.archivedMembers;
            data.residents = previous.residents;
            data.flowEntries = previous.flowEntries;
            data.recurringBills = previous.recurringBills;
            data.chairBudgets = previous.chairBudgets;
            data.presaleCampaigns = previous.presaleCampaigns;
            data.settings = previous.settings;
            data.counterpartyAliases = previous.counterpartyAliases;
            batch.forEach(entry -> {
                entry.setUndoneAt(null);
                entry.setUndoneBatchId(null);
            });
            refreshMemberIndex();
            throw e;
        }
        if (imported) return new UndoResult(true, importUndoMessage(removed, changedMembers.size(), keptNames));
        String what = String.join(", ", restoredNames) + (restored > restoredNames.size()
                ? " and " + (restored - restoredNames.size()) + " more" : "");
        return new UndoResult(true, "Restored " + what + ".");
    }

    private static String importUndoMessage(int removed, int reverted, Set<String> keptNames) {
        List<String> parts = new ArrayList<>();
        if (removed > 0) parts.add(memberCount(removed) + " it added " + (removed == 1 ? "was" : "were") + " removed");
        if (reverted > 0) parts.add(memberCount(reverted) + " went back to the earlier values");
        String message = "Import undone" + (parts.isEmpty() ? "." : ": " + String.join(", and ", parts) + ".");
        if (keptNames.isEmpty()) return message;
        List<String> shown = keptNames.stream().limit(3).toList();
        return message + " Check " + String.join(", ", shown)
                + (keptNames.size() > shown.size() ? " and " + (keptNames.size() - shown.size()) + " more" : "")
                + ": changes made since the import were kept.";
    }

    private Object sectionValue(String section) {
        return switch (section) {
            case "members" -> data.members;
            case "archivedMembers" -> data.archivedMembers;
            case "residents" -> data.residents;
            case "flowEntries" -> data.flowEntries;
            case "recurringBills" -> data.recurringBills;
            case "chairBudgets" -> data.chairBudgets;
            case "presaleCampaigns" -> data.presaleCampaigns;
            case "settings" -> data.settings;
            case "counterpartyAliases" -> data.counterpartyAliases;
            default -> throw new IllegalArgumentException("Unknown data section " + section);
        };
    }

    private void applySection(String section, com.fasterxml.jackson.databind.JsonNode node) {
        switch (section) {
            case "members" -> data.members = mapper.convertValue(node, new com.fasterxml.jackson.core.type.TypeReference<List<Member>>() {});
            case "archivedMembers" -> data.archivedMembers = mapper.convertValue(node, new com.fasterxml.jackson.core.type.TypeReference<List<Member>>() {});
            case "residents" -> data.residents = mapper.convertValue(node, new com.fasterxml.jackson.core.type.TypeReference<List<Resident>>() {});
            case "flowEntries" -> data.flowEntries = mapper.convertValue(node, new com.fasterxml.jackson.core.type.TypeReference<List<FlowEntry>>() {});
            case "recurringBills" -> data.recurringBills = mapper.convertValue(node, new com.fasterxml.jackson.core.type.TypeReference<List<RecurringBill>>() {});
            case "chairBudgets" -> data.chairBudgets = mapper.convertValue(node, new com.fasterxml.jackson.core.type.TypeReference<List<ChairBudget>>() {});
            case "presaleCampaigns" -> data.presaleCampaigns = mapper.convertValue(node, new com.fasterxml.jackson.core.type.TypeReference<List<PresaleCampaign>>() {});
            case "settings" -> data.settings = mapper.convertValue(node, AppSettings.class);
            case "counterpartyAliases" -> data.counterpartyAliases = mapper.convertValue(node, new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, String>>() {});
            default -> throw new IllegalArgumentException("Unknown data section " + section);
        }
    }

    /** The list an entry's item lives in, or null when the record it belongs to no longer exists. */
    private com.fasterxml.jackson.databind.node.ArrayNode listFor(com.fasterxml.jackson.databind.JsonNode root, ActivityEntry entry) {
        if (root instanceof com.fasterxml.jackson.databind.node.ObjectNode object) {
            return entry.getCollection() == null ? null : arrayIn(object, entry.getCollection());
        }
        if (!(root instanceof com.fasterxml.jackson.databind.node.ArrayNode array)) return null;
        if (entry.getParentId() == null) return array;
        com.fasterxml.jackson.databind.node.ObjectNode parent = findByKey(array,
                ActivityRecorder.keyField(entry.getSection(), null), entry.getParentId());
        return parent == null ? null : arrayIn(parent, entry.getCollection());
    }

    private com.fasterxml.jackson.databind.node.ObjectNode locate(com.fasterxml.jackson.databind.JsonNode root, ActivityEntry entry) {
        if (root instanceof com.fasterxml.jackson.databind.node.ObjectNode object && entry.getCollection() == null) return object;
        if (entry.getCollection() == null && root instanceof com.fasterxml.jackson.databind.node.ArrayNode array) {
            return findByKey(array, ActivityRecorder.keyField(entry.getSection(), null), entry.getItemKey());
        }
        com.fasterxml.jackson.databind.node.ArrayNode list = listFor(root, entry);
        return list == null ? null : findByKey(list, ActivityRecorder.keyField(entry.getSection(), entry.getCollection()), entry.getItemKey());
    }

    /** Moves the owner's balances back by what the action moved them, once per owner. */
    private void adjustOwnerBalance(com.fasterxml.jackson.databind.JsonNode root, ActivityEntry entry, Set<String> adjusted) {
        if (entry.getParentId() == null || entry.getParentChanges().isEmpty()) return;
        if (!(root instanceof com.fasterxml.jackson.databind.node.ArrayNode array)) return;
        if (!adjusted.add(entry.getSection() + "|" + entry.getParentId())) return;
        com.fasterxml.jackson.databind.node.ObjectNode parent = findByKey(array,
                ActivityRecorder.keyField(entry.getSection(), null), entry.getParentId());
        if (parent == null) return;
        boolean member = parent.has("totalOwed");
        String owedField = member ? "totalOwed" : "balanceDue";
        // What is owed and what is in credit are two sides of one balance, so they move together.
        double net = parent.path(owedField).asDouble() - parent.path("creditBalance").asDouble();
        for (ActivityEntry.FieldChange change : entry.getParentChanges()) {
            double before = number(change.getRawBefore());
            double back = before - number(change.getRawAfter());
            switch (change.getField()) {
                case "totalOwed", "balanceDue" -> net += back;
                case "creditBalance" -> net -= back;
                case "paidThisMonth" -> takeBackUnlisted(parent, change);
                default -> parent.put(change.getField(), Money.cents(Math.max(0, parent.path(change.getField()).asDouble() + back)));
            }
        }
        parent.put(owedField, Money.cents(Math.max(0, net)));
        if (net < -Money.HALF_CENT) parent.put("creditBalance", Money.cents(-net));
        else parent.remove("creditBalance");
        if (member) parent.put("pastDueBalance", Money.cents(Math.min(parent.path("pastDueBalance").asDouble(), Math.max(0, net))));
    }

    private static double number(String raw) {
        try {
            return raw == null ? 0 : Double.parseDouble(raw);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Before 1.2 an import raised "paid this month" with no payment behind it; undoing it takes that amount back out. */
    private static void takeBackUnlisted(com.fasterxml.jackson.databind.node.ObjectNode person, ActivityEntry.FieldChange change) {
        double left = person.path("paidUnlisted").asDouble() - (number(change.getRawAfter()) - number(change.getRawBefore()));
        if (left > Money.HALF_CENT && person.hasNonNull("paidUnlistedMonth")) person.put("paidUnlisted", Money.cents(left));
        else person.remove(List.of("paidUnlisted", "paidUnlistedMonth"));
    }

    /** Takes a removed payment or credit back off the charges and installments it had gone toward. */
    private static void takeBackAllocations(com.fasterxml.jackson.databind.node.ObjectNode person, ActivityEntry entry) {
        for (ActivityEntry.Allocation part : entry.getAllocations()) {
            com.fasterxml.jackson.databind.node.ObjectNode item = findByKey(arrayIn(person, part.collection()), "id", part.itemKey());
            if (item == null) continue;
            item.put("paidAmount", Money.cents(Math.max(0, item.path("paidAmount").asDouble() - part.paid())));
            if ("charges".equals(part.collection())) {
                double remaining = Math.max(0, item.path("amount").asDouble() - item.path("paidAmount").asDouble());
                item.put("pastDueAmount", Money.cents(Math.min(remaining, item.path("pastDueAmount").asDouble() + part.pastDue())));
            } else if (item.get("receipts") instanceof com.fasterxml.jackson.databind.node.ArrayNode receipts) {
                double left = part.paid();
                for (int i = receipts.size() - 1; i >= 0 && left > Money.HALF_CENT; i--) {
                    String key = receipts.get(i).path("paymentKey").asText(null);
                    boolean same = "paymentHistory".equals(entry.getCollection()) ? entry.getItemKey().equals(key) : key == null;
                    if (!same) continue;
                    left -= receipts.get(i).path("amount").asDouble();
                    receipts.remove(i);
                }
            }
        }
    }

    private static com.fasterxml.jackson.databind.node.ArrayNode arrayIn(com.fasterxml.jackson.databind.node.ObjectNode parent, String field) {
        com.fasterxml.jackson.databind.JsonNode existing = parent.get(field);
        if (existing instanceof com.fasterxml.jackson.databind.node.ArrayNode array) return array;
        return parent.putArray(field);
    }

    private static com.fasterxml.jackson.databind.node.ObjectNode findByKey(com.fasterxml.jackson.databind.node.ArrayNode list, String key, String value) {
        if (list == null || value == null) return null;
        for (com.fasterxml.jackson.databind.JsonNode item : list) {
            if (item instanceof com.fasterxml.jackson.databind.node.ObjectNode object && value.equals(object.path(key).asText(null))) {
                return object;
            }
        }
        return null;
    }

    /**
     * After a backup is restored, the log keeps both histories (the restored file's and this computer's) and notes the
     * restore. Balance reconstruction restarts at the restore, since the restore itself replaced every balance.
     */
    private void recordRestore(List<ActivityEntry> previousLog) {
        Map<String, ActivityEntry> merged = new LinkedHashMap<>();
        for (ActivityEntry entry : data.activityLog) if (entry.getId() != null) merged.put(entry.getId(), entry);
        for (ActivityEntry entry : previousLog) if (entry.getId() != null) merged.putIfAbsent(entry.getId(), entry);
        List<ActivityEntry> log = new ArrayList<>(merged.values());
        log.sort(Comparator.comparing(ActivityEntry::getTime));
        String now = java.time.LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString();
        ActivityEntry note = new ActivityEntry();
        note.setId(UUID.randomUUID().toString());
        note.setBatchId(UUID.randomUUID().toString());
        note.setAt(now);
        note.setSource("Restore backup");
        note.setCategory("Imports");
        note.setAction(ActivityEntry.CHANGED);
        note.setEntityType("Backup");
        note.setEntityLabel("Backup file");
        note.setSummary("Data restored from a backup file: " + data.members.size() + (data.members.size() == 1 ? " member, " : " members, ")
                + data.residents.size() + (data.residents.size() == 1 ? " resident, " : " residents, ")
                + data.flowEntries.size() + (data.flowEntries.size() == 1 ? " cash flow entry." : " cash flow entries."));
        log.add(note);
        data.activityLog = log;
        data.activityLogStartedAt = now;
        trimActivityLog();
        activity.reset(activity.snapshot(data));
    }

    private void restoreBackupOrFail(Path target, Exception originalFailure) {
        Path backup = backupPath(target);
        try {
            if (!Files.exists(backup)) {
                throw new IllegalStateException("Dues data is unreadable and no backup is available: " + target,
                        originalFailure);
            }
            DataContainer restored = mapper.readValue(backup.toFile(), DataContainer.class);
            if (restored == null) throw new IllegalStateException("Dues data backup is empty: " + backup);
            data = restored;
            if (Files.exists(target)) { // Kept, in case someone can recover more from it than the backup holds.
                Path unreadable = target.resolveSibling(target.getFileName() + ".unreadable-" + LocalDate.now() + ".json");
                Files.copy(target, unreadable, StandardCopyOption.REPLACE_EXISTING);
                setOwnerOnlyFilePermissions(unreadable);
            }
            Files.copy(backup, target, StandardCopyOption.REPLACE_EXISTING);
            log.warn("Restored dues data from backup {}", backup);
            save();
        } catch (Exception restoreFailure) {
            if (restoreFailure instanceof IllegalStateException stateFailure) throw stateFailure;
            log.error("Unable to restore dues data backup {}", backup, restoreFailure);
            throw new IllegalStateException("Dues data and its backup are unreadable. No data was overwritten.",
                    restoreFailure);
        }
    }

    /** The first time a new version opens a data file, the file is copied as it was. The three latest copies are kept. */
    private void copyBeforeUpgrade(Path file) {
        if (appVersion == null || appVersion.isBlank() || !Files.exists(file)) return;
        String prefix = file.getFileName() + ".before-";
        Path copy = file.resolveSibling(prefix + appVersion + ".json");
        if (Files.exists(copy)) return;
        try {
            Files.copy(file, copy);
            setOwnerOnlyFilePermissions(copy);
            Files.setLastModifiedTime(copy, java.nio.file.attribute.FileTime.from(java.time.Instant.now()));
            try (java.util.stream.Stream<Path> files = Files.list(copy.toAbsolutePath().getParent())) {
                List<Path> copies = files.filter(path -> path.getFileName().toString().startsWith(prefix))
                        .sorted(java.util.Comparator.comparing((Path path) -> path.toFile().lastModified()).reversed()).toList();
                for (Path old : copies.stream().skip(3).toList()) Files.deleteIfExists(old);
            }
        } catch (Exception e) {
            log.warn("Unable to copy the data file before version {} opens it", appVersion, e);
        }
    }

    private Path backupPath(Path target) {
        return target.resolveSibling(target.getFileName() + ".bak");
    }

    private void setOwnerOnlyFilePermissions(Path path) throws Exception {
        try {
            Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
            log.debug("Owner-only POSIX permissions are not supported for {}", path);
        }
    }

    private void moveAtomically(Path source, Path target) throws Exception {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Gives every member without one a unique dues code such as DUES-JSMITH, for Venmo notes. Runs whenever the roster
     * changes, so the save that follows keeps the codes. Returns how many were assigned.
     */
    private int assignMissingDuesCodes() {
        Set<String> taken = new HashSet<>();
        for (Member member : data.members) {
            if (!member.getDuesCode().isBlank()) taken.add(member.getDuesCode().trim().toUpperCase(Locale.ROOT));
        }
        int assigned = 0;
        for (Member member : data.members) {
            if (!member.getDuesCode().isBlank()) continue;
            String code = PaymentMatcher.generateDuesCode(member, taken);
            taken.add(code);
            member.setDuesCode(code);
            assigned++;
        }
        return assigned;
    }

    /** True when another member already uses {@code duesCode} (ignoring case). */
    public synchronized boolean duesCodeTaken(String duesCode, String exceptMemberId) {
        String key = duesCode == null ? "" : duesCode.trim().toUpperCase(Locale.ROOT);
        return !key.isEmpty() && data.members.stream().anyMatch(member -> !Objects.equals(member.getId(), exceptMemberId)
                && key.equals(member.getDuesCode().trim().toUpperCase(Locale.ROOT)));
    }

    private void refreshMemberIndex() {
        assignMissingDuesCodes();
        Map<String, Member> index = new HashMap<>();
        Set<String> recordedPaymentKeys = new HashSet<>();
        for (Member member : data.members) {
            if (member.getId() != null) index.put(member.getId(), member);
            if (member.getPaymentHistory() != null) {
                for (PaymentRecord payment : member.getPaymentHistory()) {
                    if (payment.getIdempotencyKey() != null) recordedPaymentKeys.add(payment.getIdempotencyKey());
                }
            }
        }
        membersById = Map.copyOf(index);
        paymentKeys = Set.copyOf(recordedPaymentKeys);
    }

    public synchronized List<Member> getMembers() {
        ensureNotNull();
        settlePaidMonths();
        refreshPastDueCharges();
        applyLateFees();
        return new ArrayList<>(data.members);
    }

    private void applyLateFees() {
        AppSettings settings = data.settings;
        if (!settings.isLateFeesEnabled() || settings.getLateFeeGraceDays() < 0
                || !Double.isFinite(settings.getLateFeeAmount()) || settings.getLateFeeAmount() <= 0) return;
        LocalDate today = LocalDate.now();
        boolean changed = false;
        for (Member member : data.members) {
            if (member.getCharges() == null) continue;
            for (ChargeRecord charge : member.getCharges()) {
                if (charge.getId() == null || charge.getId().isBlank()) {
                    charge.setId(UUID.randomUUID().toString());
                    changed = true;
                }
            }
            Set<String> assessedChargeIds = member.getCharges().stream()
                    .map(ChargeRecord::getLateFeeForChargeId).filter(Objects::nonNull).collect(Collectors.toSet());
            List<ChargeRecord> newFees = new ArrayList<>();
            for (ChargeRecord charge : member.getCharges()) {
                if (charge.getLateFeeForChargeId() != null || assessedChargeIds.contains(charge.getId())
                        || charge.getDueDate() == null
                        || charge.getRemainingAmount() <= 0.005) continue;
                LocalDate dueDate;
                try {
                    dueDate = LocalDate.parse(charge.getDueDate());
                } catch (DateTimeParseException e) {
                    log.warn("Skipping late fee for charge {} with invalid due date", charge.getId());
                    continue;
                }
                // Paying on the due date, or on the last day of grace, is still on time.
                if (!dueDate.plusDays(settings.getLateFeeGraceDays()).isBefore(today)) continue;
                double amount = "PERCENT".equals(settings.getLateFeeType())
                        ? charge.getRemainingAmount() * settings.getLateFeeAmount() / 100.0
                        : settings.getLateFeeAmount();
                amount = Math.round(amount * 100.0) / 100.0;
                if (!Double.isFinite(amount) || amount <= 0) continue;
                ChargeRecord fee = new ChargeRecord(UUID.randomUUID().toString(), today.toString(),
                        "Late fee: " + charge.getDescription(), amount, amount);
                fee.setDueDate(today.toString());
                fee.setLateFeeForChargeId(charge.getId());
                newFees.add(fee);
                changed = true;
            }
            newFees.forEach(fee -> addCharge(member, fee));
        }
        if (changed) save();
    }

    /**
     * The house resident who is this member: the one linked to them, or (only among residents nobody has linked or
     * marked as a non-member yet) one whose trimmed, case-insensitive name matches.
     */
    public synchronized Optional<Resident> residentForMember(Member member) {
        ensureNotNull();
        if (member == null) return Optional.empty();
        Optional<Resident> linked = data.residents.stream()
                .filter(resident -> member.getId().equals(resident.getLinkedMemberId())).findFirst();
        if (linked.isPresent()) return linked;
        String memberName = normalizeName(member.getName());
        if (memberName.isEmpty()) return Optional.empty();
        return data.residents.stream()
                .filter(resident -> !resident.isLinkDecided() && normalizeName(resident.getName()).equals(memberName))
                .findFirst();
    }

    /**
     * Links residents nobody has decided about yet to the one roster member with the same name (trimmed,
     * case-insensitive). Returns how many were linked. Ambiguous names stay unlinked for the treasurer to pick.
     */
    public synchronized int autoLinkResidents() {
        ensureNotNull();
        int linked = 0;
        for (Resident resident : data.residents) {
            if (resident.isLinkDecided()) continue;
            String name = normalizeName(resident.getName());
            if (name.isEmpty()) continue;
            List<Member> matches = data.members.stream().filter(member -> normalizeName(member.getName()).equals(name)).toList();
            if (matches.size() == 1) {
                resident.setLinkedMemberId(matches.getFirst().getId());
                linked++;
            }
        }
        return linked;
    }

    private static String normalizeName(String name) {
        return name == null ? "" : name.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }
    public synchronized boolean isSociallyCleared(Member member) {
        if (member == null) return false;
        AppSettings settings = getSettings();
        if (member.getClearedUntilDate() != null) {
            try {
                if (!LocalDate.parse(member.getClearedUntilDate()).isBefore(LocalDate.now())) return true;
            } catch (DateTimeParseException e) {
                log.warn("Ignoring invalid social clearance date for member {}", member.getId());
            }
        }
        Resident matchedResident = settings.isSocialClearanceDuesOnly() ? null : residentForMember(member).orElse(null);
        double unpaid = member.getTotalOwed() + (matchedResident == null ? 0 : matchedResident.getBalanceDue());
        if (unpaid <= settings.getSocialClearanceTolerance() + 0.005) return true;
        return "Payment Plan".equalsIgnoreCase(member.getStatus())
                && member.getInstallments() != null && !member.getInstallments().isEmpty()
                && PaymentPlans.current(member).stream().allMatch(installment -> {
                    try {
                        if (installment.isPaid()) return true;
                        if (installment.getDueDate() == null) return false;
                        LocalDate.parse(installment.getDueDate());
                        return !PaymentPlans.isOverdue(member, installment, LocalDate.now());
                    } catch (DateTimeParseException e) {
                        return false;
                    }
                })
                && (matchedResident == null
                    || matchedResident.getBalanceDue() <= settings.getSocialClearanceTolerance() + 0.005);
    }

    public synchronized List<ChairBudget> getChairBudgets() {
        ensureNotNull();
        refreshChairEventLinks();
        return new ArrayList<>(data.chairBudgets);
    }

    /** Recomputes each chair's linked events (Events page events assigned to it), so its totals include them. */
    private void refreshChairEventLinks() {
        Map<String, List<ChairBudget.EventLink>> byChair = new HashMap<>();
        for (PresaleCampaign campaign : data.presaleCampaigns) {
            if (campaign.getChairBudgetId() == null) continue;
            byChair.computeIfAbsent(campaign.getChairBudgetId(), key -> new ArrayList<>())
                    .add(new ChairBudget.EventLink(campaign.getId(), campaign.getName(), campaign.getEventDate(),
                            campaign.isCompleted(), campaign.getGrossRevenue(), campaign.getExpenseTotal()));
        }
        for (ChairBudget budget : data.chairBudgets) {
            budget.linkEvents(byChair.getOrDefault(budget.getId(), List.of()));
        }
    }

    /** null keeps the current holder, blank means no member; otherwise the id must be on the roster. */
    private String resolveChairMember(String chairMemberId, String current) {
        if (chairMemberId == null) return current;
        String id = chairMemberId.trim();
        if (id.isEmpty()) return null;
        if (!membersById.containsKey(id)) throw new IllegalArgumentException("Choose a member from the roster, or No member.");
        return id;
    }

    private static String validateChairDetails(String chairName, double budgetCap, double raiseGoal) {
        String normalized = chairName == null ? "" : chairName.trim();
        if (normalized.isBlank() || normalized.length() > 80 || !Double.isFinite(budgetCap) || budgetCap < 0) {
            throw new IllegalArgumentException("Enter a chair name and a valid non-negative budget cap.");
        }
        if (!Double.isFinite(raiseGoal) || raiseGoal < 0) {
            throw new IllegalArgumentException("Enter a money raised goal of zero or more.");
        }
        return normalized;
    }

    private static String normalizeChairAccent(String accentColor) {
        String normalized = accentColor == null ? "" : accentColor.trim();
        return normalized.matches("#[0-9a-fA-F]{6}") ? normalized.toUpperCase(Locale.ROOT) : null;
    }

    private String nextChairAccentColor() {
        Set<String> used = new HashSet<>();
        for (ChairBudget budget : data.chairBudgets) {
            String color = normalizeChairAccent(budget.getAccentColor());
            if (color != null) used.add(color);
        }
        for (String color : CHAIR_ACCENT_COLORS) {
            if (!used.contains(color)) return color;
        }
        return CHAIR_ACCENT_COLORS.get(data.chairBudgets.size() % CHAIR_ACCENT_COLORS.size());
    }

    public synchronized ChairBudget saveChairBudget(String chairName, double budgetCap) {
        return saveChairBudget(chairName, budgetCap, 0);
    }

    /**
     * Creates a chair budget, or updates the one with the same name (case-insensitive). {@code raiseGoal} is the
     * optional money-raised goal for chairs that bring money in as well as spend it; 0 means no goal.
     */
    public synchronized ChairBudget saveChairBudget(String chairName, double budgetCap, double raiseGoal) {
        return saveChairBudget(chairName, budgetCap, raiseGoal, null);
    }

    /**
     * Creates a chair budget (or updates the one with the same name) and assigns the member who holds it:
     * {@code chairMemberId} blank means no member, null leaves an existing chair's holder unchanged.
     */
    public synchronized ChairBudget saveChairBudget(String chairName, double budgetCap, double raiseGoal, String chairMemberId) {
        ensureNotNull();
        String normalized = validateChairDetails(chairName, budgetCap, raiseGoal);
        ChairBudget budget = data.chairBudgets.stream()
                .filter(item -> item.getChairName().equalsIgnoreCase(normalized)).findFirst().orElse(null);
        String holder = resolveChairMember(chairMemberId, budget == null ? null : budget.getChairMemberId());
        double previousCap = budget == null ? 0 : budget.getBudgetCap();
        double previousGoal = budget == null ? 0 : budget.getRaiseGoal();
        String previousHolder = budget == null ? null : budget.getChairMemberId();
        boolean created = budget == null;
        if (budget == null) {
            budget = new ChairBudget(UUID.randomUUID().toString(), normalized, budgetCap);
            budget.setRaiseGoal(raiseGoal);
            budget.setAccentColor(nextChairAccentColor());
            budget.setChairMemberId(holder);
            data.chairBudgets.add(budget);
        } else {
            budget.setBudgetCap(budgetCap);
            budget.setRaiseGoal(raiseGoal);
            budget.setChairMemberId(holder);
        }
        try {
            save();
        } catch (IllegalStateException e) {
            if (created) data.chairBudgets.remove(budget);
            else {
                budget.setBudgetCap(previousCap);
                budget.setRaiseGoal(previousGoal);
                budget.setChairMemberId(previousHolder);
            }
            throw e;
        }
        return budget;
    }

    /** Updates a chair by id while preserving its charges, money raised, receipts, and stable accent. */
    public synchronized ChairBudget updateChairBudget(String budgetId, String chairName, double budgetCap,
                                                      double raiseGoal, String accentColor) {
        return updateChairBudget(budgetId, chairName, budgetCap, raiseGoal, accentColor, null);
    }

    /** As above, also changing the member who holds the chair (blank for no member, null to leave it unchanged). */
    public synchronized ChairBudget updateChairBudget(String budgetId, String chairName, double budgetCap,
                                                      double raiseGoal, String accentColor, String chairMemberId) {
        ensureNotNull();
        ChairBudget budget = data.chairBudgets.stream()
                .filter(item -> item.getId().equals(budgetId)).findFirst().orElse(null);
        if (budget == null) throw new IllegalArgumentException("That chair position no longer exists.");
        String normalized = validateChairDetails(chairName, budgetCap, raiseGoal);
        boolean duplicateName = data.chairBudgets.stream().anyMatch(item ->
                !budgetId.equals(item.getId()) && normalized.equalsIgnoreCase(item.getChairName()));
        if (duplicateName) throw new IllegalArgumentException("Another chair position already uses that name.");
        String normalizedAccent = accentColor == null || accentColor.isBlank()
                ? budget.getAccentColor() : normalizeChairAccent(accentColor);
        if (normalizeChairAccent(normalizedAccent) == null) {
            throw new IllegalArgumentException("Choose a valid card color.");
        }

        String previousName = budget.getChairName();
        double previousCap = budget.getBudgetCap();
        double previousGoal = budget.getRaiseGoal();
        String previousAccent = budget.getAccentColor();
        String previousHolder = budget.getChairMemberId();
        String holder = resolveChairMember(chairMemberId, previousHolder);
        budget.setChairName(normalized);
        budget.setBudgetCap(budgetCap);
        budget.setRaiseGoal(raiseGoal);
        budget.setAccentColor(normalizeChairAccent(normalizedAccent));
        budget.setChairMemberId(holder);
        saveOrRollback(() -> {
            budget.setChairName(previousName);
            budget.setBudgetCap(previousCap);
            budget.setRaiseGoal(previousGoal);
            budget.setAccentColor(previousAccent);
            budget.setChairMemberId(previousHolder);
        });
        return budget;
    }

    /** Deletes a chair and its activity, then removes only receipt files not referenced by another chair. */
    public synchronized boolean deleteChairBudget(String budgetId) {
        ensureNotNull();
        ChairBudget budget = data.chairBudgets.stream()
                .filter(item -> item.getId().equals(budgetId)).findFirst().orElse(null);
        if (budget == null) return false;
        int previousIndex = data.chairBudgets.indexOf(budget);
        List<String> linkedReceipts = budget.getReimbursements().stream()
                .map(ReimbursementRecord::getReceiptFileName).filter(Objects::nonNull).toList();
        data.chairBudgets.remove(previousIndex);
        // Events this chair ran stay on the Events page, just no longer assigned to a chair.
        List<PresaleCampaign> unlinkedEvents = data.presaleCampaigns.stream()
                .filter(campaign -> budgetId.equals(campaign.getChairBudgetId())).toList();
        unlinkedEvents.forEach(campaign -> campaign.setChairBudgetId(null));
        Set<String> stillLinked = data.chairBudgets.stream()
                .flatMap(item -> item.getReimbursements().stream())
                .map(ReimbursementRecord::getReceiptFileName).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        List<String> receiptsToDelete = linkedReceipts.stream().filter(name -> !stillLinked.contains(name)).toList();
        Map<String, String> removedReceiptData = new LinkedHashMap<>();
        for (String name : receiptsToDelete) {
            if (data.receiptFiles.containsKey(name)) removedReceiptData.put(name, data.receiptFiles.get(name));
            data.receiptFiles.remove(name);
        }
        saveOrRollback(() -> {
            data.chairBudgets.add(previousIndex, budget);
            unlinkedEvents.forEach(campaign -> campaign.setChairBudgetId(budgetId));
            data.receiptFiles.putAll(removedReceiptData);
        });
        for (String name : receiptsToDelete) {
            try {
                deleteReceipt(name);
            } catch (Exception e) {
                log.warn("Unable to remove deleted chair receipt {}; the saved reference was removed", name, e);
            }
        }
        return true;
    }

    /** Records money a chair raised. Returns false if the budget is unknown or the entry is invalid. */
    public synchronized boolean addRaised(String budgetId, RaisedRecord raised) {
        ensureNotNull();
        ChairBudget budget = data.chairBudgets.stream()
                .filter(item -> item.getId().equals(budgetId)).findFirst().orElse(null);
        if (budget == null || raised == null || raised.getDescription() == null || raised.getDescription().isBlank()
                || raised.getDescription().length() > 200 || !Double.isFinite(raised.getAmount())
                || raised.getAmount() <= 0) return false;
        try {
            LocalDate.parse(raised.getDate());
        } catch (DateTimeParseException | NullPointerException e) {
            return false;
        }
        budget.getRaised().add(raised);
        try {
            save();
        } catch (IllegalStateException e) {
            budget.getRaised().remove(raised);
            throw e;
        }
        return true;
    }

    /** Members archived by a semester rollover (no longer on the roster). */
    public synchronized List<Member> getArchivedMembers() {
        ensureNotNull();
        return new ArrayList<>(data.archivedMembers);
    }

    /** Active and archived members, for reports whose history must not shrink after a rollover. */
    public synchronized List<Member> getMembersIncludingArchived() {
        ensureNotNull();
        List<Member> all = new ArrayList<>(data.members);
        all.addAll(data.archivedMembers);
        return all;
    }

    public synchronized List<ChairBudgetPeriod> getChairBudgetHistory() {
        ensureNotNull();
        return new ArrayList<>(data.chairBudgetHistory);
    }

    public static final String CARRYOVER_DESCRIPTION = "Prior Semester Carryover Balance";

    /** What a semester rollover should do. */
    public record RolloverRequest(String termName, List<String> archiveMemberIds, boolean consolidateCharges,
                                  boolean clearExpiredVouches, boolean resetChairBudgets) {}

    /** What a semester rollover did, and where the safety copy of the data was written. */
    public record RolloverResult(int archived, int skippedWithBalance, int consolidatedMembers, double consolidatedTotal,
                                 int clearedVouches, int budgetsReset, Path backupFile) {}

    /**
     * Starts a new semester. A copy of the saved data is written next to the data file first; then, all together or
     * not at all: archives the chosen members (only those with a $0 balance), folds each remaining member's unpaid
     * itemized charges into one "Prior Semester Carryover Balance" charge (same total owed), clears social-clearance
     * vouches that have expired, and optionally closes out chair budget terms. Payment history, cash flow and metric
     * history are all kept.
     */
    public synchronized RolloverResult startNewSemester(RolloverRequest request, LocalDate today) throws java.io.IOException {
        ensureNotNull();
        String term = request.termName() == null ? "" : request.termName().trim();
        if (term.length() > 60) throw new IllegalArgumentException("Keep the term name under 60 characters.");
        Path backup = writePreRolloverBackup(today);
        DataContainer before = mapper.readValue(mapper.writeValueAsBytes(data), DataContainer.class);
        try {
            Set<String> chosen = new HashSet<>(request.archiveMemberIds() == null ? List.of() : request.archiveMemberIds());
            int archived = 0;
            int skipped = 0;
            for (Member member : new ArrayList<>(data.members)) {
                if (!chosen.contains(member.getId())) continue;
                if (Money.positive(member.getTotalOwed())) { skipped++; continue; }
                data.members.remove(member);
                data.archivedMembers.add(member);
                archived++;
            }

            int consolidatedMembers = 0;
            double consolidatedTotal = 0;
            if (request.consolidateCharges()) {
                for (Member member : data.members) {
                    List<ChargeRecord> unpaid = member.getCharges().stream()
                            .filter(charge -> charge.getRemainingAmount() >= Money.HALF_CENT).toList();
                    if (unpaid.isEmpty()) continue;
                    if (unpaid.size() == 1 && unpaid.getFirst().getDescription() != null
                            && unpaid.getFirst().getDescription().startsWith(CARRYOVER_DESCRIPTION)) continue;
                    double remaining = Money.cents(unpaid.stream().mapToDouble(ChargeRecord::getRemainingAmount).sum());
                    double pastDue = Money.cents(unpaid.stream()
                            .mapToDouble(charge -> Math.min(charge.getPastDueAmount(), charge.getRemainingAmount())).sum());
                    ChargeRecord carryover = new ChargeRecord(UUID.randomUUID().toString(), today.toString(),
                            CARRYOVER_DESCRIPTION, remaining, pastDue);
                    member.getCharges().removeAll(unpaid);
                    member.getCharges().add(carryover);
                    consolidatedMembers++;
                    consolidatedTotal += remaining;
                }
            }

            int clearedVouches = 0;
            if (request.clearExpiredVouches()) {
                for (Member member : data.members) {
                    String until = member.getClearedUntilDate();
                    if (until == null || until.isBlank()) continue;
                    try {
                        if (!LocalDate.parse(until).isBefore(today)) continue;
                    } catch (DateTimeParseException e) {
                        // An unreadable vouch date can't be honored either; clear it.
                    }
                    member.setClearedUntilDate(null);
                    clearedVouches++;
                }
            }

            int budgetsReset = 0;
            if (request.resetChairBudgets()) {
                refreshChairEventLinks();
                for (ChairBudget budget : data.chairBudgets) {
                    if (budget.getReimbursements().isEmpty() && budget.getRaised().isEmpty() && budget.getLinkedEvents().isEmpty()) continue;
                    // The closed-out term's totals include the chair's events; those events then stop counting.
                    data.chairBudgetHistory.add(new ChairBudgetPeriod(budget, data.settings.getCurrentTermName(), today.toString()));
                    budget.setReimbursements(new ArrayList<>());
                    budget.setRaised(new ArrayList<>());
                    data.presaleCampaigns.stream().filter(campaign -> budget.getId().equals(campaign.getChairBudgetId()))
                            .forEach(campaign -> campaign.setChairBudgetId(null));
                    budget.linkEvents(List.of());
                    budgetsReset++;
                }
            }

            data.settings.setCurrentTermName(term);
            data.settings.setLastRolloverDate(today.toString());
            refreshMemberIndex();
            save();
            return new RolloverResult(archived, skipped, consolidatedMembers, Money.cents(consolidatedTotal),
                    clearedVouches, budgetsReset, backup);
        } catch (RuntimeException e) {
            data = before;
            refreshMemberIndex();
            throw e;
        }
    }

    /** Copies the current data to "<data file>.pre-rollover-<date-time>.json" (owner-only) before a rollover changes it. */
    private Path writePreRolloverBackup(LocalDate today) throws java.io.IOException {
        Path dataFile = Path.of(DATA_FILE).toAbsolutePath();
        String stamp = today + "-" + java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HHmmss"));
        Path backup = dataFile.resolveSibling(dataFile.getFileName() + ".pre-rollover-" + stamp + ".json");
        Files.createDirectories(backup.getParent());
        Files.write(backup, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(data));
        try {
            setOwnerOnlyFilePermissions(backup);
        } catch (Exception e) {
            log.debug("Owner-only permissions are not supported for {}", backup, e);
        }
        return backup;
    }
    public synchronized List<RecurringBill> getRecurringBills() {
        ensureNotNull();
        return new ArrayList<>(data.recurringBills);
    }

    /**
     * Creates a recurring bill, or updates the one with the same id (its payment history is kept). Throws
     * IllegalArgumentException with a message for the person when a detail is invalid.
     */
    public synchronized RecurringBill saveRecurringBill(RecurringBill details) {
        ensureNotNull();
        String name = details == null || details.getName() == null ? "" : details.getName().trim();
        if (name.isBlank() || name.length() > 100) throw new IllegalArgumentException("Enter a bill name (up to 100 characters).");
        if (!Double.isFinite(details.getAmount()) || details.getAmount() <= 0) throw new IllegalArgumentException("Enter a bill amount greater than zero.");
        if (!RecurringBill.FREQUENCIES.containsKey(details.getFrequency())) throw new IllegalArgumentException("Choose how often the bill repeats.");
        LocalDate start;
        try {
            start = LocalDate.parse(details.getStartDate());
        } catch (DateTimeParseException | NullPointerException e) {
            throw new IllegalArgumentException("Choose the date the bill is first due.");
        }
        if (!details.getEndDate().isBlank()) {
            try {
                if (LocalDate.parse(details.getEndDate()).isBefore(start)) throw new IllegalArgumentException("The end date can't be before the first due date.");
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException("Choose a valid end date, or leave it blank.");
            }
        }
        if (!TransactionCategories.OUTFLOW.contains(details.getCategory())) throw new IllegalArgumentException("Choose a category for this bill.");
        if (details.getPayee().length() > 120) throw new IllegalArgumentException("Keep the payee under 120 characters.");
        if (!RecurringBill.AUTOMATIC.equals(details.getPaymentMode()) && !RecurringBill.MANUAL.equals(details.getPaymentMode())) {
            throw new IllegalArgumentException("Choose whether the bill is paid automatically or manually.");
        }
        List<Integer> reminders = details.getReminderDays().stream().filter(java.util.Objects::nonNull)
                .distinct().sorted(Comparator.reverseOrder()).toList();
        if (reminders.size() > RecurringBill.MAX_REMINDERS
                || reminders.stream().anyMatch(days -> days < 0 || days > RecurringBill.MAX_LEAD_DAYS)) {
            throw new IllegalArgumentException("Choose up to " + RecurringBill.MAX_REMINDERS + " reminders, each between 0 and "
                    + RecurringBill.MAX_LEAD_DAYS + " days before the due date.");
        }
        RecurringBill existing = details.getId() == null ? null
                : data.recurringBills.stream().filter(bill -> bill.getId().equals(details.getId())).findFirst().orElse(null);
        if (existing == null) {
            RecurringBill created = new RecurringBill(details.getId() == null ? UUID.randomUUID().toString() : details.getId(),
                    name, details.getAmount(), details.getFrequency(), start.toString(), details.getEndDate(), details.getCategory(),
                    details.getPayee().trim(), details.getPaymentMode(), reminders, LocalDate.now().toString());
            data.recurringBills.add(created);
            saveOrRollback(() -> data.recurringBills.remove(created));
            return created;
        }
        RecurringBill before = new RecurringBill(existing.getId(), existing.getName(), existing.getAmount(), existing.getFrequency(),
                existing.getStartDate(), existing.getEndDate(), existing.getCategory(), existing.getPayee(), existing.getPaymentMode(),
                existing.getReminderDays(), existing.getCreatedDate());
        existing.setName(name);
        existing.setAmount(details.getAmount());
        existing.setFrequency(details.getFrequency());
        existing.setStartDate(start.toString());
        existing.setEndDate(details.getEndDate());
        existing.setCategory(details.getCategory());
        existing.setPayee(details.getPayee().trim());
        existing.setPaymentMode(details.getPaymentMode());
        existing.setReminderDays(new ArrayList<>(reminders));
        saveOrRollback(() -> {
            existing.setName(before.getName());
            existing.setAmount(before.getAmount());
            existing.setFrequency(before.getFrequency());
            existing.setStartDate(before.getStartDate());
            existing.setEndDate(before.getEndDate());
            existing.setCategory(before.getCategory());
            existing.setPayee(before.getPayee());
            existing.setPaymentMode(before.getPaymentMode());
            existing.setReminderDays(before.getReminderDays());
        });
        return existing;
    }

    /** Deletes a bill and its schedule. Payments already recorded stay in Inflow/Outflow. Returns false if it isn't found. */
    public synchronized boolean deleteRecurringBill(String id) {
        ensureNotNull();
        int index = indexOf(data.recurringBills, bill -> bill.getId().equals(id));
        if (index < 0) return false;
        RecurringBill removed = data.recurringBills.remove(index);
        saveOrRollback(() -> data.recurringBills.add(index, removed));
        return true;
    }

    /**
     * Records a payment of one due date of a bill: an outflow in Inflow/Outflow plus a note on the bill that this due
     * date is done. Returns false if the bill or due date is unknown, the date is already settled, or the amount is invalid.
     */
    public synchronized boolean payRecurringBill(String billId, LocalDate due, LocalDate paidOn, double amount) {
        ensureNotNull();
        RecurringBill bill = data.recurringBills.stream().filter(item -> item.getId().equals(billId)).findFirst().orElse(null);
        if (bill == null || !Double.isFinite(amount) || amount <= 0 || !isOccurrence(bill, due) || bill.settlementFor(due) != null) return false;
        return settle(bill, due, paidOn, amount, false);
    }

    /** Marks one due date as skipped (nothing was paid), so it stops showing as due. Returns false when it can't be skipped. */
    public synchronized boolean skipRecurringBill(String billId, LocalDate due) {
        ensureNotNull();
        RecurringBill bill = data.recurringBills.stream().filter(item -> item.getId().equals(billId)).findFirst().orElse(null);
        if (bill == null || !isOccurrence(bill, due) || bill.settlementFor(due) != null) return false;
        RecurringBill.Settlement skipped = new RecurringBill.Settlement(due.toString(), "SKIPPED", null, 0, false, null);
        bill.getSettlements().add(skipped);
        saveOrRollback(() -> bill.getSettlements().remove(skipped));
        return true;
    }

    /**
     * Records every automatic bill that has come due on or before {@code today} and was not recorded yet, including
     * ones that fell due while the app was closed. Returns how many payments were recorded.
     */
    public synchronized int processRecurringBills(LocalDate today) {
        ensureNotNull();
        List<Runnable> undo = new ArrayList<>();
        int recorded = 0;
        for (RecurringBill bill : data.recurringBills) {
            if (!bill.isAutomatic()) continue;
            for (LocalDate due : bill.pendingBetween(LocalDate.parse(bill.getCreatedDate() == null ? bill.getStartDate() : bill.getCreatedDate()), today)) {
                FlowEntry entry = billEntry(bill, due, due, bill.getAmount(), true);
                data.flowEntries.add(entry);
                RecurringBill.Settlement settlement = new RecurringBill.Settlement(due.toString(), "PAID", due.toString(), bill.getAmount(), true, entry.getId());
                bill.getSettlements().add(settlement);
                undo.add(() -> { data.flowEntries.remove(entry); bill.getSettlements().remove(settlement); });
                recorded++;
            }
        }
        if (recorded == 0) return 0;
        try {
            save();
        } catch (IllegalStateException e) {
            undo.forEach(Runnable::run);
            throw e;
        }
        return recorded;
    }

    private static boolean isOccurrence(RecurringBill bill, LocalDate due) {
        return bill.isTracked(due) && !bill.dueDatesBetween(due, due).isEmpty();
    }

    private boolean settle(RecurringBill bill, LocalDate due, LocalDate paidOn, double amount, boolean automatic) {
        FlowEntry entry = billEntry(bill, due, paidOn, amount, automatic);
        if (data.flowEntries.stream().anyMatch(existing -> entry.getId().equals(existing.getId()))) return false;
        data.flowEntries.add(entry);
        RecurringBill.Settlement settlement = new RecurringBill.Settlement(due.toString(), "PAID", paidOn.toString(), amount, automatic, entry.getId());
        bill.getSettlements().add(settlement);
        saveOrRollback(() -> { data.flowEntries.remove(entry); bill.getSettlements().remove(settlement); });
        return true;
    }

    /** The outflow a bill payment leaves in Inflow/Outflow; its id is fixed per bill and due date so it can never be recorded twice. */
    private static FlowEntry billEntry(RecurringBill bill, LocalDate due, LocalDate paidOn, double amount, boolean automatic) {
        FlowEntry entry = new FlowEntry("bill-" + bill.getId() + "-" + due, paidOn.toString(), bill.getName(), bill.getPayee(),
                -Money.cents(amount), automatic ? "Recurring bill (automatic)" : "Recurring bill");
        entry.setCategory(bill.getCategory());
        entry.setReconciliationStatus("MANUAL");
        return entry;
    }
    public synchronized List<PresaleCampaign> getPresaleCampaigns() {
        ensureNotNull();
        return new ArrayList<>(data.presaleCampaigns);
    }

    public synchronized Optional<PresaleCampaign> findPresaleCampaign(String id) {
        ensureNotNull();
        return data.presaleCampaigns.stream().filter(campaign -> campaign.getId().equals(id)).findFirst();
    }

    /**
     * Creates a pre-sale campaign, or updates the details (not the sales or expenses) of the one with the same id.
     * Throws IllegalArgumentException with a message for the person when a detail is invalid.
     */
    public synchronized PresaleCampaign savePresaleCampaign(PresaleCampaign details) {
        ensureNotNull();
        String name = details == null || details.getName() == null ? "" : details.getName().trim();
        if (name.isBlank() || name.length() > 100) throw new IllegalArgumentException("Enter an event name (up to 100 characters).");
        if (!details.getEventDate().isBlank()) {
            try {
                LocalDate.parse(details.getEventDate());
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException("Choose a valid event date, or leave it blank.");
            }
        }
        if (!Double.isFinite(details.getTicketPrice()) || details.getTicketPrice() < 0
                || !Double.isFinite(details.getRevenueGoal()) || details.getRevenueGoal() < 0) {
            throw new IllegalArgumentException("Enter a ticket price and revenue goal of zero or more.");
        }
        if (details.getPrize().length() > 200) throw new IllegalArgumentException("Keep the prize under 200 characters.");
        String chairId = details.getChairBudgetId();
        if (chairId != null && data.chairBudgets.stream().noneMatch(budget -> budget.getId().equals(chairId))) {
            throw new IllegalArgumentException("Choose a chair position from the list, or No chair.");
        }
        PresaleCampaign existing = details.getId() == null ? null
                : data.presaleCampaigns.stream().filter(campaign -> campaign.getId().equals(details.getId())).findFirst().orElse(null);
        if (existing == null) {
            PresaleCampaign created = new PresaleCampaign(details.getId() == null ? UUID.randomUUID().toString() : details.getId(),
                    name, details.getEventDate(), details.getTicketPrice(), details.getRevenueGoal(), details.getPrize().trim());
            created.setChairBudgetId(chairId);
            data.presaleCampaigns.add(created);
            saveOrRollback(() -> data.presaleCampaigns.remove(created));
            return created;
        }
        PresaleCampaign before = new PresaleCampaign(existing.getId(), existing.getName(), existing.getEventDate(),
                existing.getTicketPrice(), existing.getRevenueGoal(), existing.getPrize());
        String previousChair = existing.getChairBudgetId();
        existing.setName(name);
        existing.setEventDate(details.getEventDate());
        existing.setTicketPrice(details.getTicketPrice());
        existing.setRevenueGoal(details.getRevenueGoal());
        existing.setPrize(details.getPrize().trim());
        existing.setChairBudgetId(chairId);
        saveOrRollback(() -> {
            existing.setName(before.getName());
            existing.setEventDate(before.getEventDate());
            existing.setTicketPrice(before.getTicketPrice());
            existing.setRevenueGoal(before.getRevenueGoal());
            existing.setPrize(before.getPrize());
            existing.setChairBudgetId(previousChair);
        });
        return existing;
    }

    /**
     * Logs a sale of a ticket, wristband, merchandise or custom item. Tickets and wristbands must say whether the guest
     * is male or female; a custom item must be named. Returns false if the campaign is unknown or the sale is invalid.
     */
    public synchronized boolean addPresaleSale(String campaignId, PresaleSale sale) {
        return sale != null && addPresaleSales(campaignId, List.of(sale));
    }

    /**
     * Logs several items sold together (e.g. two tickets and a hoodie) as one save: if any line is invalid, none of
     * them are added. Returns false if the campaign is unknown, the list is empty or any sale is invalid.
     */
    public synchronized boolean addPresaleSales(String campaignId, List<PresaleSale> sales) {
        ensureNotNull();
        PresaleCampaign campaign = findPresaleCampaign(campaignId).orElse(null);
        if (campaign == null || sales == null || sales.isEmpty() || sales.size() > 50
                || !sales.stream().allMatch(this::validPresaleSale)) return false;
        // Male/female only means something for tickets and wristbands.
        sales.stream().filter(sale -> !sale.isAdmission()).forEach(sale -> sale.setGuestType(""));
        int before = campaign.getSales().size();
        campaign.getSales().addAll(sales);
        saveOrRollback(() -> campaign.getSales().subList(before, campaign.getSales().size()).clear());
        return true;
    }

    private boolean validPresaleSale(PresaleSale sale) {
        return sale != null && validDate(sale.getDate()) && sale.getQuantity() >= 1 && sale.getQuantity() <= 10_000
                && Double.isFinite(sale.getUnitPrice()) && sale.getUnitPrice() >= 0 && sale.getBuyerName().length() <= 120
                && sale.getDescription().length() <= 120
                && (PresaleSale.TICKET.equals(sale.getItem()) || PresaleSale.WRISTBAND.equals(sale.getItem())
                        || PresaleSale.MERCH.equals(sale.getItem()) || PresaleSale.OTHER.equals(sale.getItem()))
                && (!sale.isAdmission() || PresaleSale.MALE.equals(sale.getGuestType()) || PresaleSale.FEMALE.equals(sale.getGuestType()))
                && !(PresaleSale.OTHER.equals(sale.getItem()) && sale.getDescription().isBlank())
                && (sale.getSellerMemberId() == null || membersById.containsKey(sale.getSellerMemberId()));
    }

    /** Marks an event complete (it is tucked away under "Completed events" but stays viewable) or reopens it. */
    public synchronized boolean setPresaleCompleted(String campaignId, boolean completed, LocalDate today) {
        ensureNotNull();
        PresaleCampaign campaign = findPresaleCampaign(campaignId).orElse(null);
        if (campaign == null) return false;
        boolean wasCompleted = campaign.isCompleted();
        String wasDate = campaign.getCompletedDate();
        campaign.setCompleted(completed);
        campaign.setCompletedDate(completed ? today.toString() : "");
        saveOrRollback(() -> {
            campaign.setCompleted(wasCompleted);
            campaign.setCompletedDate(wasDate);
        });
        return true;
    }

    /** Logs an event expense. Returns false if the campaign is unknown or the expense is invalid. */
    public synchronized boolean addPresaleExpense(String campaignId, PresaleExpense expense) {
        ensureNotNull();
        PresaleCampaign campaign = findPresaleCampaign(campaignId).orElse(null);
        if (campaign == null || expense == null || !validDate(expense.getDate()) || expense.getDescription() == null
                || expense.getDescription().isBlank() || expense.getDescription().length() > 200
                || !Double.isFinite(expense.getAmount()) || expense.getAmount() <= 0) return false;
        campaign.getExpenses().add(expense);
        saveOrRollback(() -> campaign.getExpenses().remove(expense));
        return true;
    }

    /** Removes a sale logged by mistake. Returns false if it isn't found. */
    public synchronized boolean removePresaleSale(String campaignId, String saleId) {
        ensureNotNull();
        PresaleCampaign campaign = findPresaleCampaign(campaignId).orElse(null);
        if (campaign == null) return false;
        int index = indexOf(campaign.getSales(), sale -> sale.getId().equals(saleId));
        if (index < 0) return false;
        PresaleSale removed = campaign.getSales().remove(index);
        saveOrRollback(() -> campaign.getSales().add(index, removed));
        return true;
    }

    /** Removes an expense logged by mistake. Returns false if it isn't found. */
    public synchronized boolean removePresaleExpense(String campaignId, String expenseId) {
        ensureNotNull();
        PresaleCampaign campaign = findPresaleCampaign(campaignId).orElse(null);
        if (campaign == null) return false;
        int index = indexOf(campaign.getExpenses(), expense -> expense.getId().equals(expenseId));
        if (index < 0) return false;
        PresaleExpense removed = campaign.getExpenses().remove(index);
        saveOrRollback(() -> campaign.getExpenses().add(index, removed));
        return true;
    }

    private static <T> int indexOf(List<T> items, java.util.function.Predicate<T> match) {
        for (int i = 0; i < items.size(); i++) if (match.test(items.get(i))) return i;
        return -1;
    }

    private static boolean validDate(String value) {
        try {
            LocalDate.parse(value);
            return true;
        } catch (DateTimeParseException | NullPointerException e) {
            return false;
        }
    }

    /** Saves; if the save fails, undoes the in-memory change so memory and disk stay in step, then rethrows. */
    private void saveOrRollback(Runnable rollback) {
        try {
            save();
        } catch (IllegalStateException e) {
            rollback.run();
            throw e;
        }
    }

    /** Largest receipt accepted, for photos and PDFs alike. */
    public static final long MAX_RECEIPT_BYTES = 5L * 1024 * 1024;
    public static final String RECEIPT_TOO_LARGE = "That receipt is larger than 5 MB. Choose a smaller file and save the charge again.";
    /** Names given to saved receipts: a random id plus the extension that matches the content. */
    private static final java.util.regex.Pattern RECEIPT_FILE_NAME = java.util.regex.Pattern.compile("[a-f0-9-]{36}\\.(png|jpg|pdf)");
    /** What browsers and operating systems call a PDF; some send nothing or a generic type when no PDF app is installed. */
    private static final Set<String> PDF_CONTENT_TYPES = Set.of("application/pdf", "application/x-pdf", "application/octet-stream", "");

    /**
     * Saves an uploaded receipt and returns the name it is stored under. Photos (PNG/JPEG) are checked, resized and
     * re-encoded; PDFs are checked and then stored exactly as uploaded.
     */
    public synchronized String saveReceipt(MultipartFile file) throws Exception {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("That receipt file is empty. Choose another file.");
        }
        if (file.getSize() > MAX_RECEIPT_BYTES) throw new IllegalArgumentException(RECEIPT_TOO_LARGE);
        byte[] bytes = file.getBytes();
        if (bytes.length > MAX_RECEIPT_BYTES) throw new IllegalArgumentException(RECEIPT_TOO_LARGE);
        String extension;
        String contentType = file.getContentType() == null ? "" : file.getContentType().toLowerCase(Locale.ROOT);
        String originalName = file.getOriginalFilename() == null ? "" : file.getOriginalFilename().toLowerCase(Locale.ROOT);
        if (contentType.equals("application/pdf") || originalName.endsWith(".pdf")) {
            if (!PDF_CONTENT_TYPES.contains(contentType) || !readablePdf(bytes)) {
                throw new IllegalArgumentException("That PDF is damaged or isn't really a PDF. Export or download it again, then retry.");
            }
            // PDFs never go through the photo resizer: the stored file is the uploaded file, byte for byte.
            return writeReceipt(bytes, ".pdf");
        }
        if (contentType.equals("image/png") && bytes.length >= 8 && (bytes[0] & 0xff) == 0x89
                && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') {
            extension = ".png";
        } else if (contentType.equals("image/jpeg") && bytes.length >= 3
                && (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xd8
                && (bytes[2] & 0xff) == 0xff) {
            extension = ".jpg";
        } else {
            throw new IllegalArgumentException("Receipts must be a PDF, PNG or JPEG file.");
        }
        java.awt.image.BufferedImage decoded;
        try (var imageInput = javax.imageio.ImageIO.createImageInputStream(new java.io.ByteArrayInputStream(bytes))) {
            var readers = javax.imageio.ImageIO.getImageReaders(imageInput);
            if (!readers.hasNext()) throw new IllegalArgumentException("Receipt image data could not be decoded.");
            var reader = readers.next();
            try {
                reader.setInput(imageInput, true, true);
                long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                if (pixels <= 0 || pixels > 25_000_000L) {
                    throw new IllegalArgumentException("Receipt images must be 25 megapixels or smaller.");
                }
                decoded = reader.read(0);
            } finally {
                reader.dispose();
            }
        }
        // Resize anything wider than 1600px and re-encode as JPEG so receipts don't bloat the saved data and handoff ZIP.
        ReceiptCompressor.Result compressed = ReceiptCompressor.compress(bytes, decoded, extension);
        return writeReceipt(compressed.bytes(), compressed.extension());
    }

    private String writeReceipt(byte[] bytes, String extension) throws Exception {
        Path directory = receiptDirectory();
        Files.createDirectories(directory);
        try {
            Files.setPosixFilePermissions(directory,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException ignored) {
            log.debug("Owner-only directory permissions are not supported for {}", directory);
        }
        Path target = directory.resolve(UUID.randomUUID() + extension);
        Files.write(target, bytes);
        setOwnerOnlyFilePermissions(target);
        return target.getFileName().toString();
    }

    private static boolean hasPdfHeader(byte[] bytes) {
        // Some generators write a few bytes before the header; PDF readers accept it anywhere in the first kilobyte.
        String start = new String(bytes, 0, Math.min(bytes.length, 1024), java.nio.charset.StandardCharsets.ISO_8859_1);
        return start.contains("%PDF-");
    }

    private static boolean readablePdf(byte[] bytes) {
        if (!hasPdfHeader(bytes)) return false;
        try (var document = org.apache.pdfbox.Loader.loadPDF(bytes)) {
            return document.getNumberOfPages() > 0;
        } catch (org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException e) {
            return true; // a password-protected PDF is still a real one; the viewer asks for the password
        } catch (java.io.IOException | RuntimeException e) {
            log.debug("Rejected an unreadable PDF receipt", e);
            return false;
        }
    }

    public synchronized void deleteReceipt(String fileName) throws Exception {
        if (fileName == null || !RECEIPT_FILE_NAME.matcher(fileName).matches()) return;
        Files.deleteIfExists(receiptDirectory().resolve(fileName).normalize());
    }

    /**
     * Writes receipt files embedded in the saved data back to the receipts folder. With {@code strict} (backup
     * imports) an unreadable receipt rejects the whole import; otherwise (startup) it is logged and skipped.
     */
    private void restoreReceiptFilesFromData(boolean strict) {
        ensureNotNull();
        for (Map.Entry<String, String> receipt : data.receiptFiles.entrySet()) {
            String fileName = receipt.getKey();
            if (fileName == null || !RECEIPT_FILE_NAME.matcher(fileName).matches()) {
                log.warn("Skipping invalid saved receipt reference");
                continue;
            }
            try {
                byte[] content = java.util.Base64.getDecoder().decode(receipt.getValue());
                if (content.length > MAX_RECEIPT_BYTES || !validReceipt(fileName, content)) {
                    throw new IllegalArgumentException("Invalid saved receipt file.");
                }
                Path directory = receiptDirectory();
                Files.createDirectories(directory);
                try {
                    Files.setPosixFilePermissions(directory,
                            java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
                } catch (UnsupportedOperationException ignored) {
                    log.debug("Owner-only directory permissions are not supported for {}", directory);
                }
                Path target = directory.resolve(fileName);
                if (!Files.exists(target)) {
                    Files.write(target, content);
                    setOwnerOnlyFilePermissions(target);
                }
            } catch (Exception e) {
                log.error("Unable to restore saved receipt {}", fileName, e);
                if (strict) throw new IllegalStateException("A saved reimbursement receipt could not be restored.", e);
            }
        }
    }

    private boolean validReceipt(String fileName, byte[] bytes) throws Exception {
        if (fileName.endsWith(".pdf")) return hasPdfHeader(bytes);
        boolean png = fileName.endsWith(".png") && bytes.length >= 8 && (bytes[0] & 0xff) == 0x89
                && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G';
        boolean jpeg = fileName.endsWith(".jpg") && bytes.length >= 3
                && (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xd8 && (bytes[2] & 0xff) == 0xff;
        if (!png && !jpeg) return false;
        try (var input = javax.imageio.ImageIO.createImageInputStream(new java.io.ByteArrayInputStream(bytes))) {
            var readers = javax.imageio.ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return false;
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                if (pixels <= 0 || pixels > 25_000_000L) return false;
                return reader.read(0) != null;
            } finally {
                reader.dispose();
            }
        }
    }

    public synchronized byte[] readReceipt(String fileName) throws Exception {
        if (fileName == null || !RECEIPT_FILE_NAME.matcher(fileName).matches()) {
            throw new IllegalArgumentException("Invalid receipt reference.");
        }
        Path path = receiptDirectory().resolve(fileName).normalize();
        if (!path.getParent().equals(receiptDirectory().toAbsolutePath().normalize())
                || !Files.isRegularFile(path)) throw new java.nio.file.NoSuchFileException(fileName);
        return Files.readAllBytes(path);
    }

    private Path receiptDirectory() {
        return Path.of(DATA_FILE).toAbsolutePath().resolveSibling(Path.of(DATA_FILE).getFileName() + ".receipts");
    }

    /**
     * Adds several individual charges (no receipt, no dues credit) to a chair budget in one save.
     * Returns how many were added, or 0 if the budget is unknown or any charge is invalid (nothing is saved).
     */
    public synchronized int addChairCharges(String budgetId, List<ReimbursementRecord> charges) {
        ensureNotNull();
        ChairBudget budget = data.chairBudgets.stream()
                .filter(item -> item.getId().equals(budgetId)).findFirst().orElse(null);
        if (budget == null || charges == null || charges.isEmpty()) return 0;
        for (ReimbursementRecord charge : charges) {
            if (charge == null || charge.getDescription() == null || charge.getDescription().isBlank()
                    || charge.getDescription().length() > 200 || !Double.isFinite(charge.getAmount())
                    || charge.getAmount() <= 0 || charge.getCreditedMemberId() != null || charge.getReceiptFileName() != null) return 0;
            try {
                LocalDate.parse(charge.getDate());
            } catch (DateTimeParseException | NullPointerException e) {
                return 0;
            }
        }
        budget.getReimbursements().addAll(charges);
        try {
            save();
        } catch (IllegalStateException e) {
            budget.getReimbursements().removeAll(charges);
            throw e;
        }
        return charges.size();
    }

    /** Adds one charge (optionally with a receipt photo or PDF) to a chair's budget. Returns false if it is invalid. */
    public synchronized boolean addReimbursement(String budgetId, ReimbursementRecord reimbursement) {
        ensureNotNull();
        ChairBudget budget = data.chairBudgets.stream()
                .filter(item -> budgetId.equals(item.getId())).findFirst().orElse(null);
        if (budget == null || reimbursement == null || reimbursement.getDescription() == null
                || reimbursement.getDescription().isBlank() || reimbursement.getDescription().length() > 200
                || !Double.isFinite(reimbursement.getAmount()) || reimbursement.getAmount() <= 0
                // Charges no longer credit a member's dues.
                || (reimbursement.getCreditedMemberId() != null && !reimbursement.getCreditedMemberId().isBlank())) return false;
        if (reimbursement.getReceiptFileName() != null) {
            try {
                data.receiptFiles.put(reimbursement.getReceiptFileName(),
                        java.util.Base64.getEncoder().encodeToString(readReceipt(reimbursement.getReceiptFileName())));
            } catch (Exception e) {
                throw new IllegalStateException("The attached receipt could not be added to the saved data.", e);
            }
        }
        budget.getReimbursements().add(reimbursement);
        try {
            save();
            return true;
        } catch (IllegalStateException e) {
            budget.getReimbursements().remove(reimbursement);
            if (reimbursement.getReceiptFileName() != null) data.receiptFiles.remove(reimbursement.getReceiptFileName());
            throw e;
        }
    }
    private void refreshPastDueCharges() {
        LocalDate today = LocalDate.now();
        boolean changed = false;
        for (Member member : data.members) {
            if (member.getCharges() == null) continue;
            boolean memberChanged = false;
            for (ChargeRecord charge : member.getCharges()) {
                if (charge.getDueDate() == null || charge.getDueDate().isBlank()) continue;
                try {
                    if (LocalDate.parse(charge.getDueDate()).isBefore(today)) {
                        double remaining = charge.getRemainingAmount();
                        double additionalPastDue = Math.max(0, remaining - charge.getPastDueAmount());
                        if (additionalPastDue > 0.005) {
                            charge.setPastDueAmount(remaining);
                            member.setPastDueBalance(Math.min(member.getTotalOwed(), member.getPastDueBalance() + additionalPastDue));
                            memberChanged = true;
                        }
                    }
                } catch (DateTimeParseException e) {
                    log.warn("Skipping invalid due date on charge {} for member {}", charge.getId(), member.getId());
                }
            }
            if (memberChanged) {
                member.setStatus(determineStatus(member.getTotalOwed(), member.getPastDueBalance()));
                changed = true;
            }
        }
        if (changed) save();
    }

    public synchronized AppSettings getSettings() {
        ensureNotNull();
        return data.settings;
    }

    public synchronized List<SmsLog> getSmsLogs() {
        ensureNotNull();
        return data.smsLogs;
    }

    public synchronized Optional<Member> findMemberById(String id) {
        return Optional.ofNullable(membersById.get(id));
    }

    public synchronized void addMember(Member member) {
        ensureNotNull();
        Finances.adoptPaidThisMonth(member, YearMonth.now());
        data.members.add(member);
        refreshMemberIndex();
        saveOrRollback(() -> {
            data.members.remove(member);
            refreshMemberIndex();
        });
    }

    /**
     * Takes a member off the roster with their history. A bank or Venmo deposit that was matched to them goes back to
     * waiting for a match, because the money is still in the account.
     */
    public synchronized boolean removeMember(String id) {
        ensureNotNull();
        Member member = membersById.get(id);
        if (member == null) return false;
        List<FlowEntry> deposits = data.flowEntries.stream().filter(entry -> id.equals(entry.getReconciledMemberId())).toList();
        List<ChairBudget> chairs = data.chairBudgets.stream().filter(budget -> id.equals(budget.getChairMemberId())).toList();
        Runnable undo = restorer(deposits);
        int at = data.members.indexOf(member);
        data.members.remove(member);
        deposits.forEach(entry -> {
            entry.setReconciliationStatus("PENDING");
            entry.setReconciledMemberId(null);
            entry.setReconciledPaymentKey(null);
        });
        // A chair held by the removed member goes back to having no member assigned.
        chairs.forEach(budget -> budget.setChairMemberId(null));
        refreshMemberIndex();
        saveOrRollback(() -> {
            data.members.add(at, member);
            chairs.forEach(budget -> budget.setChairMemberId(id));
            undo.run();
        });
        return true;
    }

    public synchronized List<Resident> getResidents() {
        ensureNotNull();
        settlePaidMonths();
        return new ArrayList<>(data.residents);
    }

    public synchronized Optional<Resident> findResidentById(String id) {
        ensureNotNull();
        return data.residents.stream().filter(resident -> resident.getId().equals(id)).findFirst();
    }

    public synchronized void addResident(Resident resident) {
        ensureNotNull();
        Finances.adoptPaidThisMonth(resident, YearMonth.now());
        data.residents.add(resident);
        // A new resident with no link chosen is matched to a roster member by name, like existing ones.
        if (!resident.isLinkDecided()) autoLinkResidents();
        saveOrRollback(() -> data.residents.remove(resident));
    }

    /** Takes a resident off the rent ledger. Rent they paid into the chapter's cash stays in Cash Flow. */
    public synchronized boolean removeResident(String id) {
        ensureNotNull();
        List<Resident> before = new ArrayList<>(data.residents);
        if (!data.residents.removeIf(resident -> id.equals(resident.getId()))) return false;
        saveOrRollback(() -> data.residents = before);
        return true;
    }

    /**
     * Records rent that came in on {@code date}. Paying more than is due leaves a credit for the next charge. With
     * {@code inCash} the money is also added to Cash Flow; leave it off when the same deposit is imported from the bank.
     */
    public synchronized boolean recordRentPayment(String residentId, double amount, LocalDate date, boolean inCash) {
        ensureNotNull();
        Resident resident = findResidentById(residentId).orElse(null);
        if (resident == null || date == null || !Double.isFinite(amount) || !Money.positive(amount)) return false;
        String id = UUID.randomUUID().toString();
        Runnable undo = restorer(resident);
        int entries = data.flowEntries.size();
        resident.getPayments().add(new Resident.RentPayment(id, date.toString(), Money.cents(amount), inCash));
        resident.addToBalance(-amount);
        Finances.settlePaidThisMonth(resident, YearMonth.now());
        if (inCash) {
            FlowEntry entry = new FlowEntry("rent-" + id, date.toString(), "Rent payment", resident.getName(), amount, "Rent ledger");
            entry.setCategory(TransactionCategories.RENT);
            entry.setReconciliationStatus("MANUAL");
            data.flowEntries.add(entry);
        }
        saveOrRollback(() -> {
            data.flowEntries.subList(entries, data.flowEntries.size()).clear();
            undo.run();
        });
        return true;
    }

    /** Adds one itemized charge to each listed resident's rent bill. Returns how many residents were charged (0 if invalid). */
    public synchronized int addResidentCharges(List<String> residentIds, String description, double amount, String dueDate) {
        ensureNotNull();
        if (residentIds == null || residentIds.isEmpty() || description == null || description.isBlank()
                || !Double.isFinite(amount) || amount <= 0) return 0;
        String due = null;
        if (dueDate != null && !dueDate.isBlank()) {
            try {
                due = LocalDate.parse(dueDate).toString();
            } catch (DateTimeParseException e) {
                return 0;
            }
        }
        List<String> ids = residentIds.stream().distinct().toList();
        List<Resident> targets = ids.stream()
                .map(id -> data.residents.stream().filter(resident -> id.equals(resident.getId())).findFirst().orElse(null))
                .filter(Objects::nonNull).toList();
        if (targets.size() != ids.size()) return 0;
        String dueOn = due;
        change(targets, () -> targets.forEach(resident -> {
            ChargeRecord charge = new ChargeRecord(UUID.randomUUID().toString(), LocalDate.now().toString(),
                    description.trim(), amount, 0);
            charge.setDueDate(dueOn);
            resident.getCharges().add(charge);
            resident.addToBalance(amount);
        }));
        return targets.size();
    }

    /** Removes a charge and takes its amount back off the balance. If it was already paid, that money becomes a credit. */
    public synchronized boolean removeResidentCharge(String residentId, String chargeId) {
        ensureNotNull();
        Resident resident = findResidentById(residentId).orElse(null);
        if (resident == null || chargeId == null) return false;
        ChargeRecord charge = resident.getCharges().stream().filter(item -> chargeId.equals(item.getId())).findFirst().orElse(null);
        if (charge == null) return false;
        change(resident, () -> {
            resident.getCharges().remove(charge);
            resident.addToBalance(-charge.getAmount());
        });
        return true;
    }

    public synchronized boolean reserveSmsSlot() {
        ensureNotNull();
        String today = java.time.LocalDate.now().toString();
        String previousDate = data.smsUsageDate;
        int previousCount = data.smsUsageCount;
        if (!today.equals(data.smsUsageDate)) {
            data.smsUsageDate = today;
            data.smsUsageCount = 0;
        }
        if (data.smsUsageCount >= Math.max(0, smsDailyCap)) return false;
        data.smsUsageCount++;
        try {
            save();
        } catch (IllegalStateException e) {
            data.smsUsageDate = previousDate;
            data.smsUsageCount = previousCount;
            throw e;
        }
        return true;
    }

    public synchronized int getSmsRemainingToday() {
        ensureNotNull();
        int used = java.time.LocalDate.now().toString().equals(data.smsUsageDate) ? data.smsUsageCount : 0;
        return Math.max(0, smsDailyCap - used);
    }

    public synchronized void addSmsLog(SmsLog log) {
        ensureNotNull();
        data.smsLogs.add(0, log);
        if (data.smsLogs.size() > 50) {
            data.smsLogs.remove(data.smsLogs.size() - 1);
        }
        save();
    }

    /** What a GreekBill import did. {@code payments} is money recorded as received. */
    public record GreekBillResult(int updated, int added, double payments, double charged) {}

    /**
     * Carries out the changes the treasurer ticked in the import review, all or none. A higher balance is added as a
     * charge and a lower one as a payment or a credit, so the account's history explains the new number and nothing that
     * was already there is replaced. Throws IllegalArgumentException when a choice no longer fits the roster.
     */
    public synchronized GreekBillResult applyGreekBill(List<GreekBillCsvParser.Row> rows, List<GreekBillImportService.Decision> decisions, LocalDate date) {
        ensureNotNull();
        String unchanged = " Nothing was changed.";
        Map<Integer, Member> targets = new LinkedHashMap<>();
        Set<Integer> chosen = new HashSet<>();
        for (GreekBillImportService.Decision decision : decisions) {
            if (decision.row() < 0 || decision.row() >= rows.size() || !chosen.add(decision.row())) {
                throw new IllegalArgumentException("That review doesn't match the file." + unchanged + " Upload the file again.");
            }
            GreekBillCsvParser.Row row = rows.get(decision.row());
            if ("create".equals(decision.action())) {
                if (!row.greekBillId().isEmpty() && data.members.stream().anyMatch(member -> row.greekBillId().equals(member.getGreekBillId()))) {
                    throw new IllegalArgumentException(row.name() + " is already on the roster." + unchanged + " Reload the review.");
                }
                continue;
            }
            Member member = decision.memberId() == null ? null : membersById.get(decision.memberId());
            if (!"update".equals(decision.action()) || member == null) {
                throw new IllegalArgumentException("Choose who " + row.name() + " is, or leave them out." + unchanged);
            }
            if (targets.containsValue(member)) {
                throw new IllegalArgumentException("Two accounts in the file were matched to " + member.getName() + "." + unchanged);
            }
            if (Math.abs(GreekBillImportService.balance(member) - decision.expected()) >= Money.HALF_CENT) {
                throw new IllegalArgumentException(member.getName() + "'s balance changed after this review was opened." + unchanged + " Check it again below.");
            }
            targets.put(decision.row(), member);
        }

        Runnable undo = restorer(targets.values());
        List<Member> before = new ArrayList<>(data.members);
        int added = 0;
        double payments = 0;
        double charged = 0;
        try {
            for (GreekBillImportService.Decision decision : decisions) {
                GreekBillCsvParser.Row row = rows.get(decision.row());
                Member member = targets.get(decision.row());
                if (member == null) {
                    double pastDue = Math.min(row.pastDue() == null ? 0 : row.pastDue(), row.totalOwed());
                    member = new Member(UUID.randomUUID().toString(), row.name(), row.phone() == null ? "" : row.phone().trim(), row.totalOwed(), pastDue,
                            row.paidThisMonth() == null ? 0 : row.paidThisMonth(), determineStatus(row.totalOwed(), pastDue), "Never", false);
                    member.setCreditBalance(Math.max(0, -row.balance()));
                    if (row.roster() != null) member.setMembershipStatus(row.roster());
                    member.setGreekBillId(row.greekBillId());
                    Finances.adoptPaidThisMonth(member, YearMonth.now());
                    data.members.add(member);
                    added++;
                    continue;
                }
                boolean keep = "keep".equals(decision.how());
                double change = keep ? 0 : Money.cents(row.balance() - GreekBillImportService.balance(member));
                if (change >= Money.HALF_CENT) {
                    ChargeRecord charge = newCharge("GreekBill balance update", change, null, false);
                    charge.setDate(date.toString());
                    addCharge(member, charge);
                    charged += change;
                } else if (change <= -Money.HALF_CENT && "adjust".equals(decision.how())) {
                    applyCredit(member, new MemberCredit(UUID.randomUUID().toString(), date.toString(), "GreekBill balance correction", -change, null));
                } else if (change <= -Money.HALF_CENT) {
                    applyPayment(member, new PaymentRecord(date.toString(), -change, "Paid through GreekBill", "greekbill:" + UUID.randomUUID()), null);
                    payments -= change;
                }
                if (row.pastDue() != null && !keep) {
                    member.setPastDueBalance(row.pastDue());
                    capPastDue(member);
                }
                if (!row.greekBillId().isEmpty()) member.setGreekBillId(row.greekBillId());
                if (decision.phone() && row.phone() != null && !row.phone().isBlank()) member.setPhoneNumber(row.phone().trim());
                if (decision.roster() && row.roster() != null) member.setMembershipStatus(row.roster());
            }
            refreshMemberIndex();
            save();
        } catch (RuntimeException e) {
            data.members = before;
            undo.run();
            throw e;
        }
        return new GreekBillResult(targets.size(), added, Money.cents(payments), Money.cents(charged));
    }

    /** The full saved state as pretty-printed JSON, for moving to another computer. */
    public synchronized byte[] exportData() throws Exception {
        ensureNotNull();
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(data);
    }

    /** Replaces all current data with a file produced by {@link #exportData()}. */
    public synchronized void importData(byte[] json) throws Exception {
        DataContainer imported;
        try {
            imported = mapper.readValue(json, DataContainer.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException("That file is not a DuesDesk backup.", e);
        }
        if (imported == null) throw new IllegalArgumentException("That backup file is empty.");
        DataContainer previous = data;
        List<ActivityEntry> previousLog = previous.activityLog == null ? List.of() : new ArrayList<>(previous.activityLog);
        data = imported;
        try {
            ensureNotNull();
            datePaidMonths();
            startTextHistory();
            normalizeMembers();
            restoreReceiptFilesFromData(true);
            refreshMemberIndex();
            autoLinkResidents();
            recordRestore(previousLog);
            save();
        } catch (RuntimeException e) {
            data = previous;
            refreshMemberIndex();
            activity.reset(activity.snapshot(data));
            throw e;
        }
    }

    public synchronized List<FlowEntry> getFlowEntries() {
        ensureNotNull();
        return new ArrayList<>(data.flowEntries);
    }

    /** Saves a hand-recorded inflow/outflow. Returns false if an entry with the same id (a resubmitted form) exists. */
    public synchronized boolean addManualFlowEntry(FlowEntry entry) {
        ensureNotNull();
        if (entry == null || entry.getId() == null || entry.getId().isBlank()) return false;
        if (data.flowEntries.stream().anyMatch(existing -> entry.getId().equals(existing.getId()))) return false;
        data.flowEntries.add(entry);
        try {
            save();
        } catch (IllegalStateException e) {
            data.flowEntries.remove(entry);
            throw e;
        }
        return true;
    }

    public synchronized int[] importBankCsv(MultipartFile file) throws Exception {
        ensureNotNull();
        List<FlowEntry> parsed = BankCsvParser.parse(ImportText.read(file.getBytes()));
        Set<String> existing = data.flowEntries.stream().map(FlowEntry::getId).collect(Collectors.toSet());
        // Bank rows already saved, counted by content, so rows imported under an older ID scheme are still
        // recognized. Each saved row can only absorb one incoming row.
        Map<String, Integer> unmatched = new HashMap<>();
        for (FlowEntry saved : data.flowEntries) {
            if (saved.getId() != null && saved.getId().startsWith("bank-")) {
                unmatched.merge(BankCsvParser.contentKey(saved), 1, Integer::sum);
            }
        }
        List<FlowEntry> added = new ArrayList<>();
        int duplicates = 0;
        for (FlowEntry entry : parsed) {
            String key = BankCsvParser.contentKey(entry);
            if (existing.contains(entry.getId()) || unmatched.getOrDefault(key, 0) > 0) {
                unmatched.computeIfPresent(key, (ignored, count) -> count > 1 ? count - 1 : null);
                duplicates++;
            } else {
                existing.add(entry.getId());
                added.add(entry);
            }
        }
        if (!added.isEmpty()) {
            // Bank deposits always wait for the treasurer: a remembered payer alias only suggests (and badges) the member
            // on the Cash Flow page; nothing touches a balance until the match is confirmed.
            data.flowEntries.addAll(added);
            try {
                save();
            } catch (IllegalStateException e) {
                data.flowEntries.removeAll(added);
                throw e;
            }
        }
        return new int[] {added.size(), duplicates};
    }

    private static final int MAX_PROCESSED_EMAILS = 20_000;

    public synchronized boolean isEmailProcessed(String messageId) {
        ensureNotNull();
        return messageId != null && data.processedEmails.containsKey(messageId);
    }

    public synchronized boolean hasFlowEntry(String flowEntryId) {
        ensureNotNull();
        return data.flowEntries.stream().anyMatch(entry -> entry.getId() != null && entry.getId().equals(flowEntryId));
    }

    /** The processed email that created {@code flowEntryId}, if it came from the Venmo email import. */
    public synchronized Optional<ProcessedEmail> processedEmailForEntry(String flowEntryId) {
        ensureNotNull();
        return data.processedEmails.values().stream()
                .filter(email -> flowEntryId != null && flowEntryId.equals(email.flowEntryId())).findFirst();
    }

    /** The newest receive time among processed emails, used to decide how far back the next sync reads. */
    public synchronized Optional<java.time.Instant> latestProcessedEmailReceivedAt() {
        ensureNotNull();
        java.time.Instant latest = null;
        for (ProcessedEmail email : data.processedEmails.values()) {
            if (email.receivedAt() == null || email.receivedAt().isBlank()) continue;
            try {
                java.time.Instant at = java.time.Instant.parse(email.receivedAt());
                if (latest == null || at.isAfter(latest)) latest = at;
            } catch (DateTimeParseException ignored) {
                // A malformed time does not move the sync window.
            }
        }
        return Optional.ofNullable(latest);
    }

    public synchronized String getLastVenmoEmailAt() {
        ensureNotNull();
        return data.lastVenmoEmailAt;
    }

    public synchronized String getLastVenmoPaymentSummary() {
        ensureNotNull();
        return data.lastVenmoPaymentSummary;
    }

    /** Payer name (normalized) to member ID, remembered from confirmed matches. */
    public synchronized Map<String, String> getCounterpartyAliases() {
        ensureNotNull();
        return Map.copyOf(data.counterpartyAliases);
    }

    /**
     * Saves one Venmo email sync in a single write: the new Cash Flow entries, every processed Message-ID, and the
     * newest-payment summary. An entry whose ID is already saved (say, imported from a Venmo CSV) is not added again.
     * If the save fails nothing is kept, so the same emails are simply read again next time.
     * Returns the entries actually added.
     */
    public synchronized List<FlowEntry> recordProcessedEmails(List<FlowEntry> entries, Map<String, ProcessedEmail> processed,
                                                              java.time.Instant newestPaymentAt, String newestPaymentSummary) {
        ensureNotNull();
        Set<String> existing = data.flowEntries.stream().map(FlowEntry::getId).collect(Collectors.toSet());
        List<FlowEntry> added = new ArrayList<>();
        for (FlowEntry entry : entries) {
            if (existing.add(entry.getId())) added.add(entry);
        }
        Map<String, ProcessedEmail> fresh = new LinkedHashMap<>();
        processed.forEach((messageId, email) -> {
            if (!data.processedEmails.containsKey(messageId)) fresh.put(messageId, email);
        });
        if (added.isEmpty() && fresh.isEmpty()) return List.of();

        String previousEmailAt = data.lastVenmoEmailAt;
        String previousSummary = data.lastVenmoPaymentSummary;
        Map<String, ProcessedEmail> previousProcessed = new LinkedHashMap<>(data.processedEmails);
        data.flowEntries.addAll(added);
        data.processedEmails.putAll(fresh);
        while (data.processedEmails.size() > MAX_PROCESSED_EMAILS) {
            // Oldest first; emails this old are far outside any sync window, so they are never read again.
            data.processedEmails.remove(data.processedEmails.keySet().iterator().next());
        }
        if (newestPaymentAt != null) {
            java.time.Instant previous = null;
            try {
                if (!previousEmailAt.isBlank()) previous = java.time.Instant.parse(previousEmailAt);
            } catch (DateTimeParseException ignored) {
                // Replaced below.
            }
            if (previous == null || newestPaymentAt.isAfter(previous)) {
                data.lastVenmoEmailAt = newestPaymentAt.toString();
                data.lastVenmoPaymentSummary = newestPaymentSummary == null ? "" : newestPaymentSummary;
            }
        }
        try {
            save();
        } catch (IllegalStateException e) {
            data.flowEntries.removeAll(added);
            data.processedEmails = previousProcessed;
            data.lastVenmoEmailAt = previousEmailAt;
            data.lastVenmoPaymentSummary = previousSummary;
            throw e;
        }
        return added;
    }

    /** A file next to the data file (e.g. ".venmo-mail.secret") for things kept out of the main save and backups. */
    public synchronized Path companionFile(String suffix) {
        Path dataFile = Path.of(DATA_FILE).toAbsolutePath();
        return dataFile.resolveSibling(dataFile.getFileName() + suffix);
    }

    public synchronized boolean confirmReconciliation(String flowEntryId, String memberId) {
        return confirmReconciliation(flowEntryId, memberId, true);
    }

    /**
     * Applies a pending imported deposit to a member's balance. With {@code rememberAlias}, the payer name on the
     * transaction is saved as one of the member's {@link Member#getRecognizedPayerAliases() payer aliases}, so future
     * imports from that payer are suggested for this member.
     */
    public synchronized boolean confirmReconciliation(String flowEntryId, String memberId, boolean rememberAlias) {
        return confirmReconciliation(flowEntryId, memberId, rememberAlias, null);
    }

    /** As above, putting the deposit toward {@code installmentId} before the member's other installments. */
    public synchronized boolean confirmReconciliation(String flowEntryId, String memberId, boolean rememberAlias, String installmentId) {
        ensureNotNull();
        FlowEntry entry = data.flowEntries.stream()
                .filter(item -> flowEntryId.equals(item.getId())).findFirst().orElse(null);
        Member member = membersById.get(memberId);
        if (entry == null || member == null || !"PENDING".equals(entry.getReconciliationStatus())
                || !Double.isFinite(entry.getAmount()) || entry.getAmount() <= 0
                || entry.getDate() == null || entry.getDate().length() < 10) return false;
        LocalDate paymentDate;
        try {
            paymentDate = LocalDate.parse(entry.getDate().substring(0, 10));
        } catch (DateTimeParseException e) {
            return false;
        }
        if (member.getPaymentHistory() == null) member.setPaymentHistory(new ArrayList<>());
        String paymentKey = "flow-reconciliation:" + entry.getId();
        if (paymentKeys.contains(paymentKey)) return false;

        Runnable undo = restorer(member, entry);
        String aliasKey = rememberAlias ? normalizeAlias(entry.getCounterparty()) : "";
        String previousAliasMemberId = aliasKey.isBlank() ? null : data.counterpartyAliases.get(aliasKey);
        // The same money may already be on the account, because the installment was marked paid before the deposit was
        // imported. Then the deposit is tied to that payment instead of being counted a second time.
        PaymentRecord recorded = markedPayment(member, entry.getAmount(), paymentDate);
        PaymentRecord payment = recorded != null ? recorded : new PaymentRecord(paymentDate.toString(), entry.getAmount(),
                "Reconciled " + entry.getSource() + ": " + entry.getDescription(), paymentKey);
        if (recorded == null) applyPayment(member, payment, installmentId);
        entry.setReconciliationStatus("RECONCILED");
        entry.setReconciledMemberId(memberId);
        entry.setReconciledPaymentKey(payment.getIdempotencyKey());
        addPaymentKey(paymentKey);
        if (!aliasKey.isBlank()) {
            data.counterpartyAliases.put(aliasKey, memberId);
            addPayerAlias(member, entry.getCounterparty());
        }
        try {
            save();
            return true;
        } catch (IllegalStateException e) {
            undo.run();
            if (!aliasKey.isBlank()) {
                if (previousAliasMemberId == null) data.counterpartyAliases.remove(aliasKey);
                else data.counterpartyAliases.put(aliasKey, previousAliasMemberId);
            }
            throw e;
        }
    }

    public synchronized Optional<Member> findMemberByCounterpartyAlias(String counterparty) {
        ensureNotNull();
        String key = normalizeAlias(counterparty);
        if (key.isBlank()) return Optional.empty();
        String memberId = data.counterpartyAliases.get(key);
        if (memberId != null && findMemberById(memberId).isPresent()) return findMemberById(memberId);
        return data.members.stream()
                .filter(member -> member.getRecognizedPayerAliases().stream().anyMatch(alias -> normalizeAlias(alias).equals(key)))
                .findFirst();
    }

    /** Saves a payer name on a member (skipping duplicates and the member's own name). */
    private void addPayerAlias(Member member, String payerName) {
        String key = normalizeAlias(payerName);
        if (key.isBlank() || key.equals(normalizeAlias(member.getName()))) return;
        boolean known = member.getRecognizedPayerAliases().stream().anyMatch(alias -> normalizeAlias(alias).equals(key));
        if (!known) member.getRecognizedPayerAliases().add(payerName.trim());
    }

    /** Forgets one of a member's payer aliases. Returns false if it wasn't saved. */
    public synchronized boolean removePayerAlias(String memberId, String alias) {
        ensureNotNull();
        Member member = membersById.get(memberId);
        if (member == null) return false;
        String key = normalizeAlias(alias);
        List<String> before = new ArrayList<>(member.getRecognizedPayerAliases());
        boolean removed = member.getRecognizedPayerAliases().removeIf(item -> normalizeAlias(item).equals(key));
        String mapped = data.counterpartyAliases.get(key);
        if (memberId.equals(mapped)) data.counterpartyAliases.remove(key);
        if (!removed && !memberId.equals(mapped)) return false;
        saveOrRollback(() -> {
            member.setRecognizedPayerAliases(before);
            if (memberId.equals(mapped)) data.counterpartyAliases.put(key, mapped);
        });
        return true;
    }

    private String normalizeAlias(String value) {
        if (value == null) return "";
        return java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKD)
                .replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]", "");
    }

    public synchronized boolean ignoreReconciliation(String flowEntryId) {
        FlowEntry entry = data.flowEntries.stream()
                .filter(item -> flowEntryId.equals(item.getId())).findFirst().orElse(null);
        if (entry == null || !"PENDING".equals(entry.getReconciliationStatus())) return false;
        entry.setReconciliationStatus("IGNORED");
        try {
            save();
            return true;
        } catch (IllegalStateException e) {
            entry.setReconciliationStatus("PENDING");
            throw e;
        }
    }

    /** A payment typed into "paid this month" on a profile: dated today, so it counts in cash and in this month's total. */
    static PaymentRecord paymentOnProfile(double amount, LocalDate today) {
        return new PaymentRecord(today.toString(), amount, "Payment entered on the profile", "profile:" + UUID.randomUUID());
    }

    /** Keeps a deposit that isn't dues as other money in, so it still counts in Cash Flow and cash on hand. */
    public synchronized boolean keepAsOtherIncome(String flowEntryId) {
        FlowEntry entry = data.flowEntries.stream()
                .filter(item -> flowEntryId.equals(item.getId())).findFirst().orElse(null);
        if (entry == null || !"PENDING".equals(entry.getReconciliationStatus())) return false;
        change(entry, () -> {
            entry.setReconciliationStatus("MANUAL");
            if (entry.getCategory() == null || entry.getCategory().isBlank()) entry.setCategory(TransactionCategories.OTHER_INCOME);
        });
        return true;
    }

    public synchronized int addBatchCharges(List<String> memberIds, String description, double amount, String dueDate) {
        ensureNotNull();
        if (memberIds == null || memberIds.isEmpty() || description == null || description.isBlank()
                || !Double.isFinite(amount) || amount <= 0) return 0;
        LocalDate due;
        try {
            due = LocalDate.parse(dueDate);
        } catch (DateTimeParseException | NullPointerException e) {
            return 0;
        }
        List<Member> members = memberIds.stream().distinct().map(membersById::get).filter(Objects::nonNull).toList();
        if (members.isEmpty() || members.size() != memberIds.stream().distinct().count()) return 0;
        change(members, () -> members.forEach(member -> addCharge(member, newCharge(description.trim(), amount, due, due.isBefore(LocalDate.now())))));
        return members.size();
    }

    /** Adds one charge to a member's account. Any credit they have goes toward it first. */
    public synchronized boolean addMemberCharge(String memberId, String description, double amount, LocalDate due, boolean pastDue) {
        ensureNotNull();
        Member member = memberId == null ? null : membersById.get(memberId);
        if (member == null || !Double.isFinite(amount) || !Money.positive(amount)) return false;
        change(member, () -> addCharge(member, newCharge(description, amount, due, pastDue)));
        return true;
    }

    /**
     * Takes a charge off a member's account. Money already paid toward it isn't lost: it goes to their other charges, and
     * what is left becomes credit. Returns the charge, or null when it isn't there.
     */
    public synchronized ChargeRecord removeMemberCharge(String memberId, String chargeId) {
        ensureNotNull();
        Member member = memberId == null ? null : membersById.get(memberId);
        ChargeRecord charge = member == null || member.getCharges() == null ? null : member.getCharges().stream()
                .filter(item -> chargeId.equals(item.getId())).findFirst().orElse(null);
        if (charge == null) return null;
        change(member, () -> {
            member.getCharges().remove(charge);
            member.setPastDueBalance(Math.max(0, member.getPastDueBalance() - charge.getPastDueAmount()));
            member.addToBalance(-charge.getAmount());
            allocateChargePayment(member, Math.min(charge.getAmount(), charge.getPaidAmount()));
            capPastDue(member);
        });
        return charge;
    }

    private static ChargeRecord newCharge(String description, double amount, LocalDate due, boolean pastDue) {
        ChargeRecord charge = new ChargeRecord(UUID.randomUUID().toString(), LocalDate.now().toString(), description, amount, pastDue ? amount : 0);
        if (due != null) charge.setDueDate(due.toString());
        return charge;
    }

    /** Every new charge goes through here, so credit is used up and the totals always match. Doesn't save. */
    private void addCharge(Member member, ChargeRecord charge) {
        if (member.getCharges() == null) member.setCharges(new ArrayList<>());
        double fromCredit = Math.min(member.getCreditBalance(), charge.getRemainingAmount());
        member.addToBalance(charge.getAmount());
        if (Money.positive(fromCredit)) {
            charge.setPaidAmount(charge.getPaidAmount() + fromCredit);
            charge.setPastDueAmount(Math.min(charge.getPastDueAmount(), charge.getRemainingAmount()));
        }
        member.getCharges().add(charge);
        member.setPastDueBalance(member.getPastDueBalance() + charge.getPastDueAmount());
        capPastDue(member);
    }

    private void capPastDue(Member member) {
        member.setPastDueBalance(Math.min(member.getPastDueBalance(), member.getTotalOwed()));
        member.setStatus(determineStatus(member.getTotalOwed(), member.getPastDueBalance()));
    }

    /** What happened to one fine or discount; {@code amount} is what was actually applied (discounts stop at $0). */
    public record AdjustmentResult(boolean applied, double amount, String message) {}

    public static final int MAX_CHARGE_PRESETS = 50;

    /**
     * Adds a named fine (a charge, due {@code dueDate} or today) or discount to one member's account.
     * A discount is recorded as a dues credit rather than a payment, so it never shows up as money received; it
     * lowers the balance, settles the earliest charges and installments first, and is capped at what the member owes.
     */
    public synchronized AdjustmentResult addMemberAdjustment(String memberId, String type, String name, double amount,
                                                             String dueDate, LocalDate today) {
        ensureNotNull();
        Member member = memberId == null ? null : membersById.get(memberId);
        String label = name == null ? "" : name.trim();
        if (member == null) return new AdjustmentResult(false, 0, "Choose a member.");
        if (label.isEmpty() || label.length() > 120) return new AdjustmentResult(false, 0, "Name the charge (up to 120 characters).");
        if (!Double.isFinite(amount) || !Money.positive(amount) || amount > 100_000) {
            return new AdjustmentResult(false, 0, "Enter an amount greater than zero.");
        }
        if (member.getCharges() == null) member.setCharges(new ArrayList<>());
        if (member.getInstallments() == null) member.setInstallments(new ArrayList<>());
        Runnable undo = restorer(member);

        double applied;
        if (ChargePreset.DISCOUNT.equals(type)) {
            if (!Money.positive(member.getTotalOwed())) {
                return new AdjustmentResult(false, 0, member.getName() + " has no balance to discount.");
            }
            applied = Money.cents(Math.min(amount, member.getTotalOwed()));
            applyCredit(member, new MemberCredit(UUID.randomUUID().toString(), today.toString(), label, applied, null));
        } else {
            LocalDate due = today;
            if (dueDate != null && !dueDate.isBlank()) {
                try {
                    due = LocalDate.parse(dueDate.trim());
                } catch (DateTimeParseException e) {
                    return new AdjustmentResult(false, 0, "Choose a valid due date.");
                }
            }
            applied = Money.cents(amount);
            double pastDueAmount = due.isBefore(today) ? applied : 0;
            ChargeRecord charge = new ChargeRecord(UUID.randomUUID().toString(), today.toString(), label, applied, pastDueAmount);
            charge.setDueDate(due.toString());
            addCharge(member, charge);
        }
        try {
            save();
        } catch (IllegalStateException e) {
            undo.run();
            throw e;
        }
        String money = String.format(java.util.Locale.US, "$%,.2f", applied);
        if (ChargePreset.DISCOUNT.equals(type)) {
            return new AdjustmentResult(true, applied, "Took " + money + " off " + member.getName() + "'s balance (" + label + ")."
                    + (applied < Money.cents(amount) ? " The discount was capped at what they owed." : ""));
        }
        return new AdjustmentResult(true, applied, "Added " + label + " (" + money + ") to " + member.getName() + "'s account.");
    }

    public synchronized List<ChargePreset> getChargePresets() {
        ensureNotNull();
        return List.copyOf(data.settings.getSavedChargePresets());
    }

    /** Saves a reusable fine or discount; one with the same name and type is updated instead of duplicated. */
    public synchronized boolean saveChargePreset(String name, double amount, String type) {
        ensureNotNull();
        String label = name == null ? "" : name.trim();
        if (label.isEmpty() || label.length() > 120 || !Double.isFinite(amount) || !Money.positive(amount) || amount > 100_000) return false;
        String presetType = ChargePreset.DISCOUNT.equals(type) ? ChargePreset.DISCOUNT : ChargePreset.FINE;
        List<ChargePreset> presets = data.settings.getSavedChargePresets();
        List<ChargePreset> previous = new ArrayList<>(presets);
        ChargePreset existing = presets.stream()
                .filter(p -> p.getType().equals(presetType) && p.getName().equalsIgnoreCase(label)).findFirst().orElse(null);
        double previousAmount = existing == null ? 0 : existing.getAmount();
        if (existing != null) {
            existing.setAmount(amount);
        } else {
            if (presets.size() >= MAX_CHARGE_PRESETS) return false;
            presets.add(new ChargePreset(UUID.randomUUID().toString(), label, amount, presetType));
        }
        try {
            save();
            return true;
        } catch (IllegalStateException e) {
            if (existing != null) existing.setAmount(previousAmount);
            data.settings.setSavedChargePresets(previous);
            throw e;
        }
    }

    public synchronized boolean removeChargePreset(String presetId) {
        ensureNotNull();
        List<ChargePreset> presets = data.settings.getSavedChargePresets();
        List<ChargePreset> previous = new ArrayList<>(presets);
        if (presetId == null || !presets.removeIf(p -> presetId.equals(p.getId()))) return false;
        try {
            save();
            return true;
        } catch (IllegalStateException e) {
            data.settings.setSavedChargePresets(previous);
            throw e;
        }
    }

    public synchronized boolean addInstallments(String memberId, List<PaymentInstallment> installments) {
        Member member = membersById.get(memberId);
        if (member == null || installments == null || installments.isEmpty()) return false;
        double total = installments.stream().mapToDouble(PaymentInstallment::getAmount).sum();
        double alreadyScheduled = member.getInstallments() == null ? 0
                : member.getInstallments().stream().mapToDouble(PaymentInstallment::getRemainingAmount).sum();
        if (!Double.isFinite(total) || total <= 0
                || total + alreadyScheduled > member.getTotalOwed() + 0.005) return false;
        for (PaymentInstallment installment : installments) {
            if (installment.getDueDate() == null || installment.getDescription() == null
                    || installment.getDescription().isBlank() || !Double.isFinite(installment.getAmount())
                    || installment.getAmount() <= 0) return false;
            try {
                LocalDate.parse(installment.getDueDate());
            } catch (DateTimeParseException e) {
                return false;
            }
        }
        if (member.getInstallments() == null) member.setInstallments(new ArrayList<>());
        List<PaymentInstallment> previous = new ArrayList<>(member.getInstallments());
        PaymentPlan previousPlan = member.getPaymentPlan();
        if (previousPlan != null) {
            // Joins the plan in progress; after a finished or canceled one it starts a new plan, whose rhythm is read from the dates.
            if (!PaymentPlans.isActive(member)) member.setPaymentPlan(new PaymentPlan(UUID.randomUUID().toString(), null, 0, null));
            installments.forEach(item -> item.setPlanId(member.getPaymentPlan().getId()));
        }
        member.getInstallments().addAll(installments);
        member.getInstallments().sort(Comparator.comparing(PaymentInstallment::getDueDate));
        try {
            save();
        } catch (IllegalStateException e) {
            member.setInstallments(previous);
            member.setPaymentPlan(previousPlan);
            throw e;
        }
        return true;
    }

    /** One row of the plan editor. {@code id} is set when it edits an installment already on the plan. */
    public record PlanRow(String id, String dueDate, String description, double amount) {}

    /** The whole unpaid schedule as it should be saved. {@code version} is what the editor was opened with. */
    public record PlanRequest(String cadence, int intervalDays, String startDate, String version, List<PlanRow> installments) {}

    public record ChangeResult(boolean ok, String message) {
        static ChangeResult refused(String message) { return new ChangeResult(false, message); }
    }

    /**
     * Creates a member's payment plan, or replaces the unpaid part of the one they have. Rows that carry an id keep
     * that installment (and anything already paid toward it); unpaid installments left out are dropped. Installments
     * that are paid never change.
     */
    public synchronized ChangeResult savePaymentPlan(String memberId, PlanRequest request) {
        ensureNotNull();
        Member member = membersById.get(memberId);
        if (member == null) return ChangeResult.refused("Member not found.");
        if (request == null || request.installments() == null || request.installments().isEmpty()) {
            return ChangeResult.refused("Add at least one installment.");
        }
        if (request.installments().size() > PaymentPlans.MAX_INSTALLMENTS) {
            return ChangeResult.refused("A plan can have up to " + PaymentPlans.MAX_INSTALLMENTS + " unpaid installments.");
        }
        if (!PaymentPlans.CADENCES.contains(request.cadence())) return ChangeResult.refused("Choose how often the plan repeats.");
        boolean everyNDays = PaymentPlans.CUSTOM.equals(request.cadence());
        if (everyNDays && (request.intervalDays() < 1 || request.intervalDays() > 366)) {
            return ChangeResult.refused("Enter a number of days between 1 and 366.");
        }
        if (request.version() != null && !request.version().isBlank() && !request.version().equals(PaymentPlans.version(member))) {
            return ChangeResult.refused("This plan changed while you were editing it, for example because a payment came in. Reload the page and try again.");
        }
        boolean editing = PaymentPlans.isActive(member);
        Map<String, PaymentInstallment> unpaid = new LinkedHashMap<>();
        if (member.getInstallments() != null) {
            member.getInstallments().stream().filter(item -> !item.isPaid()).forEach(item -> unpaid.put(item.getId(), item));
        }
        PaymentPlan previousPlan = member.getPaymentPlan();
        PaymentPlan plan = editing && previousPlan != null ? previousPlan.copy() : new PaymentPlan();
        if (plan.getId() == null) plan.setId(UUID.randomUUID().toString());
        plan.setCadence(request.cadence());
        plan.setIntervalDays(everyNDays ? request.intervalDays() : 0);
        plan.setEndedOn(null);

        List<PaymentInstallment> rows = new ArrayList<>();
        Set<String> used = new HashSet<>();
        double remaining = 0;
        for (PlanRow row : request.installments()) {
            if (row == null || !validDate(row.dueDate())) return ChangeResult.refused("Choose a due date for every installment.");
            if (!Double.isFinite(row.amount()) || !Money.positive(row.amount())) {
                return ChangeResult.refused("Every installment needs an amount above $0.");
            }
            String description = row.description() == null || row.description().isBlank() ? "Payment plan installment" : row.description().trim();
            if (description.length() > 120) return ChangeResult.refused("Keep descriptions under 120 characters.");
            PaymentInstallment item = new PaymentInstallment(UUID.randomUUID().toString(), row.dueDate(), description, row.amount());
            if (row.id() != null && !row.id().isBlank()) {
                PaymentInstallment existing = unpaid.get(row.id());
                if (existing == null || !used.add(row.id())) {
                    return ChangeResult.refused("One of these installments was already paid or removed. Reload the page and try again.");
                }
                item.setId(existing.getId());
                item.setPaidAmount(existing.getPaidAmount());
                item.setReceipts(new ArrayList<>(existing.getReceipts()));
                item.setLastRemindedAt(existing.getLastRemindedAt());
                if (item.isPaid()) {
                    return ChangeResult.refused("The installment due " + row.dueDate() + " already has "
                            + String.format(Locale.US, "$%,.2f", existing.getPaidAmount()) + " paid, so its amount must be higher than that.");
                }
            }
            item.setPlanId(plan.getId());
            remaining += item.getRemainingAmount();
            rows.add(item);
        }
        if (Money.cents(remaining) > member.getTotalOwed() + 0.005) {
            return ChangeResult.refused(String.format(Locale.US, "These installments come to $%,.2f, but %s owes $%,.2f. Lower the amounts to match.",
                    remaining, member.getName(), member.getTotalOwed()));
        }
        rows.sort(PaymentPlans.BY_DATE);
        plan.setStartDate(validDate(request.startDate()) ? request.startDate() : rows.getFirst().getDueDate());
        // Paid installments of the plan being edited stay part of it; those of an earlier, finished plan do not.
        List<PaymentInstallment> updated = settledInstallments(member, used);
        if (editing) {
            Set<String> current = PaymentPlans.current(member).stream().map(PaymentInstallment::getId).collect(Collectors.toSet());
            updated.stream().filter(item -> current.contains(item.getId())).forEach(item -> item.setPlanId(plan.getId()));
        }
        updated.addAll(rows);
        applyPlan(member, plan, updated);
        return new ChangeResult(true, (editing ? "Payment plan updated for " : "Payment plan started for ") + member.getName() + ".");
    }

    /**
     * Copies of the installments that stay when the unpaid schedule is replaced: the paid ones, plus the paid part of
     * any partly paid one that isn't in {@code continuing}, so no recorded payment disappears.
     */
    private static List<PaymentInstallment> settledInstallments(Member member, Set<String> continuing) {
        List<PaymentInstallment> kept = new ArrayList<>();
        if (member.getInstallments() == null) return kept;
        for (PaymentInstallment item : member.getInstallments()) {
            if (!item.isPaid() && (continuing.contains(item.getId()) || !Money.positive(item.getPaidAmount()))) continue;
            PaymentInstallment copy = item.copy();
            if (!copy.isPaid()) copy.setAmount(copy.getPaidAmount());
            kept.add(copy);
        }
        return kept;
    }

    private void applyPlan(Member member, PaymentPlan plan, List<PaymentInstallment> installments) {
        PaymentPlan previousPlan = member.getPaymentPlan();
        List<PaymentInstallment> previous = member.getInstallments();
        installments.sort(PaymentPlans.BY_DATE);
        member.setPaymentPlan(plan);
        member.setInstallments(installments);
        saveOrRollback(() -> {
            member.setPaymentPlan(previousPlan);
            member.setInstallments(previous);
        });
    }

    /** The member's plan record, created (and claimed by their current installments) for a schedule that predates it. */
    private static PaymentPlan planFor(Member member, List<PaymentInstallment> copies) {
        if (member.getPaymentPlan() != null) return member.getPaymentPlan().copy();
        PaymentPlans.Cadence cadence = PaymentPlans.cadence(member);
        PaymentPlan plan = new PaymentPlan(UUID.randomUUID().toString(), cadence.key(),
                PaymentPlans.CUSTOM.equals(cadence.key()) ? cadence.days() : 0, PaymentPlans.current(member).getFirst().getDueDate());
        Set<String> current = PaymentPlans.current(member).stream().map(PaymentInstallment::getId).collect(Collectors.toSet());
        copies.stream().filter(item -> current.contains(item.getId())).forEach(item -> item.setPlanId(plan.getId()));
        return plan;
    }

    /** Puts a plan on hold: nothing is due, projected or texted until it is resumed, and nothing becomes late. */
    public synchronized ChangeResult pausePaymentPlan(String memberId, LocalDate today) {
        ensureNotNull();
        Member member = membersById.get(memberId);
        if (member == null || !PaymentPlans.isActive(member)) return ChangeResult.refused("This member has no active payment plan.");
        if (PaymentPlans.isPaused(member)) return ChangeResult.refused("This plan is already paused.");
        List<PaymentInstallment> installments = new ArrayList<>(member.getInstallments().stream().map(PaymentInstallment::copy).toList());
        PaymentPlan plan = planFor(member, installments);
        plan.setPausedOn(today.toString());
        applyPlan(member, plan, installments);
        return new ChangeResult(true, "Payment plan paused for " + member.getName() + ".");
    }

    /**
     * Restarts a paused plan. When installments came due during the pause, the unpaid ones from then on move later by
     * whole intervals, so the next is due today or after and the rhythm stays. Anything late before the pause stays late.
     */
    public synchronized ChangeResult resumePaymentPlan(String memberId, LocalDate today) {
        ensureNotNull();
        Member member = membersById.get(memberId);
        if (member == null || !PaymentPlans.isPaused(member)) return ChangeResult.refused("This plan isn't paused.");
        List<PaymentInstallment> installments = new ArrayList<>(member.getInstallments().stream().map(PaymentInstallment::copy).toList());
        PaymentPlan plan = planFor(member, installments);
        LocalDate pausedOn = LocalDate.parse(plan.getPausedOn());
        List<PaymentInstallment> held = installments.stream()
                .filter(item -> !item.isPaid() && validDate(item.getDueDate()) && !LocalDate.parse(item.getDueDate()).isBefore(pausedOn))
                .sorted(PaymentPlans.BY_DATE).toList();
        boolean moved = false;
        if (!held.isEmpty()) {
            PaymentPlans.Cadence cadence = PaymentPlans.cadence(member);
            LocalDate first = LocalDate.parse(held.getFirst().getDueDate());
            int steps = 0;
            while (cadence.step(first, steps).isBefore(today)) steps++;
            moved = steps > 0;
            for (PaymentInstallment item : held) item.setDueDate(cadence.step(LocalDate.parse(item.getDueDate()), steps).toString());
        }
        plan.setPausedOn(null);
        applyPlan(member, plan, installments);
        return new ChangeResult(true, "Payment plan resumed for " + member.getName() + "."
                + (moved ? " The remaining due dates moved later to make up for the pause." : ""));
    }

    /** Cancels what is left of a plan. Payments already made stay on record and the balance owed does not change. */
    public synchronized ChangeResult cancelPaymentPlan(String memberId, LocalDate today) {
        ensureNotNull();
        Member member = membersById.get(memberId);
        if (member == null || !PaymentPlans.isActive(member)) return ChangeResult.refused("This member has no active payment plan.");
        PaymentPlan plan = planFor(member, new ArrayList<>());
        List<PaymentInstallment> kept = settledInstallments(member, Set.of());
        plan.setPausedOn(null);
        plan.setEndedOn(today.toString());
        applyPlan(member, plan, kept);
        return new ChangeResult(true, "Payment plan canceled for " + member.getName() + ". Their balance is unchanged.");
    }

    /** What moving someone off the active roster would leave running, or null when nothing needs a second look. */
    public synchronized String statusChangeWarning(Member member, String status) {
        String next = Member.normalizeMembershipStatus(status);
        if (Member.MEMBER.equals(next) || !Member.MEMBER.equals(member.getMembershipStatus())) return null;
        boolean plan = PaymentPlans.isActive(member) && !PaymentPlans.isPaused(member);
        if (!Money.positive(member.getTotalOwed()) && !plan) return null;
        return member.getName() + (Money.positive(member.getTotalOwed())
                ? " still owes " + String.format(Locale.US, "$%,.2f", member.getTotalOwed()) + (plan ? " on an active payment plan." : ".")
                : " has an active payment plan.")
                + " The balance" + (plan ? ", plan" : "") + " and reminders carry on after the move.";
    }

    /** Moves a member between the Members, Inactive and Alumni rosters. */
    public synchronized ChangeResult changeMembershipStatus(String memberId, String status) {
        ensureNotNull();
        Member member = membersById.get(memberId);
        if (member == null) return ChangeResult.refused("Member not found.");
        if (status == null || Member.MEMBERSHIP_STATUSES.stream().noneMatch(status::equals)) return ChangeResult.refused("Choose a valid status.");
        String previous = member.getMembershipStatus();
        if (previous.equals(status)) return new ChangeResult(true, member.getName() + " is already set to " + status + ".");
        member.setMembershipStatus(status);
        saveOrRollback(() -> member.setMembershipStatus(previous));
        return new ChangeResult(true, member.getName() + " is now " + status + ".");
    }

    public synchronized boolean removeInstallment(String memberId, String installmentId) {
        Member member = membersById.get(memberId);
        if (member == null || member.getInstallments() == null) return false;
        PaymentInstallment installment = member.getInstallments().stream()
                .filter(item -> installmentId.equals(item.getId())).findFirst().orElse(null);
        if (installment == null) return false;
        member.getInstallments().remove(installment);
        try {
            save();
            return true;
        } catch (IllegalStateException e) {
            member.getInstallments().add(installment);
            member.getInstallments().sort(Comparator.comparing(PaymentInstallment::getDueDate));
            throw e;
        }
    }

    /**
     * Puts a payment on the account: the balance goes down (past 0 it becomes credit), and the money goes toward the
     * installments and charges, oldest first. Doesn't save.
     */
    private void applyPayment(Member member, PaymentRecord payment, String installmentId) {
        if (member.getPaymentHistory() == null) member.setPaymentHistory(new ArrayList<>());
        member.getPaymentHistory().add(payment);
        settle(member, payment.getAmount(), payment.getDate(), payment.getIdempotencyKey(), installmentId);
        Finances.settlePaidThisMonth(member, YearMonth.now());
    }

    /** Lowers the balance without money coming in: a discount, or a correction. Doesn't save. */
    private void applyCredit(Member member, MemberCredit credit) {
        member.getCredits().add(credit);
        settle(member, credit.getAmount(), credit.getDate(), null, null);
    }

    private void settle(Member member, double amount, String date, String paymentKey, String installmentId) {
        // What is late is paid first.
        member.setPastDueBalance(Math.max(0, member.getPastDueBalance() - amount));
        member.addToBalance(-amount);
        allocateInstallmentPayment(member, amount, date, paymentKey, installmentId);
        allocateChargePayment(member, amount);
        capPastDue(member);
    }

    /**
     * Puts a payment toward the member's installments: {@code firstId} when given (the one being marked paid), then the
     * earliest due. Each installment remembers the payment, which is how the Calendar knows the day it was paid.
     */
    private void allocateInstallmentPayment(Member member, double amount, String date, String paymentKey, String firstId) {
        if (member.getInstallments() == null) return;
        double remaining = amount;
        for (PaymentInstallment installment : member.getInstallments().stream()
                .sorted(Comparator.comparing((PaymentInstallment item) -> !item.getId().equals(firstId))
                        .thenComparing(PaymentInstallment::getDueDate)).toList()) {
            double allocated = Math.min(remaining, installment.getRemainingAmount());
            if (allocated > 0) {
                installment.receive(allocated, date, paymentKey);
                remaining -= allocated;
            }
            if (remaining <= 0.005) break;
        }
    }

    private void allocateChargePayment(Member member, double amount) {
        if (member.getCharges() == null) return;
        double remaining = amount;
        List<ChargeRecord> ordered = member.getCharges().stream()
                .sorted(Comparator.comparing(charge -> charge.getDueDate() == null ? Objects.toString(charge.getDate(), "") : charge.getDueDate()))
                .toList();
        for (ChargeRecord charge : ordered) {
            double allocated = Math.min(remaining, charge.getRemainingAmount());
            if (allocated > 0) {
                charge.setPaidAmount(charge.getPaidAmount() + allocated);
                charge.setPastDueAmount(Math.max(0, charge.getPastDueAmount() - allocated));
                remaining -= allocated;
            }
            if (remaining <= 0.005) break;
        }
    }

    private void addPaymentKey(String key) {
        Set<String> updated = new HashSet<>(paymentKeys);
        updated.add(key);
        paymentKeys = Set.copyOf(updated);
    }

    public synchronized List<MetricSnapshot> getMetricHistory() {
        ensureNotNull();
        return new ArrayList<>(data.metricHistory);
    }

    private void captureMetricSnapshot() {
        LocalDate today = LocalDate.now();
        double recordedPayments = Finances.duesCollected(data.members);
        double outstanding = data.members.stream().mapToDouble(Member::getTotalOwed).sum();
        double pastDue = data.members.stream().mapToDouble(Member::getPastDueBalance).sum();
        double monthlyInflow = data.members.stream().mapToDouble(Member::getPaidThisMonth).sum();
        double pool = recordedPayments + outstanding;
        Map<String, Double> values = new LinkedHashMap<>();
        values.put("collection-velocity-run-rate", monthlyInflow / today.getDayOfMonth());
        values.put("net-collection-rate", Finances.collectionRate(data.members));
        values.put("delinquency-default-rate", pool > 0 ? pastDue / pool * 100 : 0);
        values.put("average-dues-per-member-adpm",
                data.members.isEmpty() ? 0 : recordedPayments / data.members.size());

        int lastIndex = data.metricHistory.size() - 1;
        if (lastIndex >= 0 && today.toString().equals(data.metricHistory.get(lastIndex).date())) {
            data.metricHistory.set(lastIndex, new MetricSnapshot(today.toString(), Map.copyOf(values)));
        } else {
            data.metricHistory.add(new MetricSnapshot(today.toString(), Map.copyOf(values)));
        }
        if (data.metricHistory.size() > 2000) {
            data.metricHistory.subList(0, data.metricHistory.size() - 2000).clear();
        }
    }

    /** Adds new Venmo rows (already-imported Venmo IDs are ignored). Returns {added, duplicates, skipped}. */
    public synchronized int[] importVenmoCsv(MultipartFile file) throws Exception {
        ensureNotNull();
        VenmoCsvParser.Result result = VenmoCsvParser.parse(ImportText.read(file.getBytes()));
        Set<String> existing = data.flowEntries.stream().map(FlowEntry::getId).collect(Collectors.toSet());
        List<FlowEntry> added = new ArrayList<>();
        int duplicates = 0;
        for (FlowEntry entry : result.entries()) {
            if (existing.add(entry.getId())) added.add(entry);
            else duplicates++;
        }
        if (!added.isEmpty()) {
            data.flowEntries.addAll(added);
            boolean autoReconciled = false;
            try {
                for (FlowEntry entry : added) {
                    if (entry.getAmount() <= 0) continue;
                    Optional<Member> match = findMemberByCounterpartyAlias(entry.getCounterparty());
                    if (match.isPresent() && confirmReconciliation(entry.getId(), match.get().getId())) {
                        autoReconciled = true;
                    }
                }
                if (!autoReconciled) save();
            } catch (IllegalStateException e) {
                if (!autoReconciled) data.flowEntries.removeAll(added);
                throw e;
            }
        }
        return new int[] {added.size(), duplicates, result.skipped()};
    }

    public synchronized boolean recordPayment(String memberId, PaymentRecord payment) {
        return recordPayment(memberId, payment, null);
    }

    /** Start of the key on payments recorded by marking an installment paid. */
    private static final String MARKED_PAID_KEY = "installment:";

    /**
     * Records the rest of one installment as paid on {@code paidOn}: a payment on the account like any other, put toward
     * this installment even when an earlier one is still open.
     */
    public synchronized ChangeResult markInstallmentPaid(String memberId, String installmentId, LocalDate paidOn, LocalDate today) {
        ensureNotNull();
        Member member = membersById.get(memberId);
        PaymentInstallment installment = member == null ? null : findInstallment(member, installmentId);
        if (installment == null) return ChangeResult.refused("That installment is no longer on the plan. Reload the page.");
        if (installment.isPaid()) return ChangeResult.refused("That installment is already paid.");
        if (paidOn == null || paidOn.isAfter(today)) return ChangeResult.refused("Choose the day the payment came in, today or earlier.");
        double amount = installment.getRemainingAmount();
        List<PaymentInstallment> plan = PaymentPlans.current(member);
        String description = "Payment plan installment " + (plan.indexOf(installment) + 1) + " of " + plan.size();
        boolean recorded = recordPayment(memberId, new PaymentRecord(paidOn.toString(), amount, description,
                MARKED_PAID_KEY + installmentId + ":" + UUID.randomUUID()), installmentId);
        return recorded ? new ChangeResult(true, String.format(Locale.US, "%s's $%,.2f installment is marked paid on %s.",
                member.getName(), amount, PaymentPlans.shortDate(paidOn, today)))
                : ChangeResult.refused("The payment could not be recorded.");
    }

    /**
     * Marks one installment paid. When the money is already here as an imported deposit waiting to be matched, that
     * deposit is matched to the installment instead, so it is counted once.
     */
    public synchronized ChangeResult settleInstallment(String memberId, String installmentId, LocalDate paidOn, LocalDate today) {
        FlowEntry deposit = waitingDeposit(memberId, installmentId).orElse(null);
        if (deposit != null && confirmReconciliation(deposit.getId(), memberId, false, installmentId)) {
            return new ChangeResult(true, "Marked paid with the " + deposit.getSource() + " deposit that was waiting to be matched.");
        }
        return markInstallmentPaid(memberId, installmentId, paidOn, today);
    }

    /** Keeps a note about a member in the change history. */
    public synchronized ChangeResult addMemberNote(String memberId, String text) {
        ensureNotNull();
        Member member = membersById.get(memberId);
        if (member == null) return ChangeResult.refused("Member not found.");
        if (text == null || text.isBlank()) return ChangeResult.refused("The note is empty.");
        ActivityEntry note = new ActivityEntry();
        note.setId(UUID.randomUUID().toString());
        note.setBatchId(UUID.randomUUID().toString());
        note.setAt(java.time.LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString());
        note.setSource(activitySource());
        note.setCategory("Members");
        note.setAction(ActivityEntry.ADDED);
        note.setEntityType("Note");
        note.setEntityLabel(member.getName());
        note.setMemberId(memberId);
        note.setMemberName(member.getName());
        note.setSummary("Note about " + member.getName() + ": " + text.strip());
        data.activityLog.add(note);
        saveOrRollback(() -> data.activityLog.removeIf(entry -> entry == note));
        return new ChangeResult(true, "Note about " + member.getName() + ": " + text.strip());
    }

    private static PaymentInstallment findInstallment(Member member, String installmentId) {
        return member.getInstallments() == null ? null : member.getInstallments().stream()
                .filter(item -> item.getId().equals(installmentId)).findFirst().orElse(null);
    }

    /** An imported deposit still waiting to be matched that looks like this installment's payment: same member, same amount. */
    public synchronized Optional<FlowEntry> waitingDeposit(String memberId, String installmentId) {
        ensureNotNull();
        Member member = membersById.get(memberId);
        PaymentInstallment installment = member == null ? null : findInstallment(member, installmentId);
        if (installment == null || installment.isPaid()) return Optional.empty();
        String name = PaymentMatcher.normalize(member.getName());
        return data.flowEntries.stream()
                .filter(entry -> "PENDING".equals(entry.getReconciliationStatus())
                        && Math.abs(entry.getAmount() - installment.getRemainingAmount()) < 0.005)
                .filter(entry -> name.equals(PaymentMatcher.normalize(entry.getCounterparty())) || member.equals(PaymentMatcher.match(
                        entry.getCounterparty(), entry.getDescription(), data.members, data.counterpartyAliases).member()))
                .findFirst();
    }

    /**
     * The payment recorded by marking an installment paid that a deposit of this amount and date is the money for: up to
     * three days after the day it was marked with, or six before, and not already tied to another deposit.
     */
    private PaymentRecord markedPayment(Member member, double amount, LocalDate depositDate) {
        Set<String> tied = data.flowEntries.stream().map(FlowEntry::getReconciledPaymentKey).filter(Objects::nonNull).collect(Collectors.toSet());
        return member.getPaymentHistory().stream()
                .filter(item -> item.getIdempotencyKey() != null && item.getIdempotencyKey().startsWith(MARKED_PAID_KEY)
                        && !tied.contains(item.getIdempotencyKey()) && Math.abs(item.getAmount() - amount) < 0.005 && validDate(item.getDate()))
                .filter(item -> {
                    long days = java.time.temporal.ChronoUnit.DAYS.between(LocalDate.parse(item.getDate()), depositDate);
                    return days >= -6 && days <= 3;
                }).findFirst().orElse(null);
    }

    /** True when a reconciled deposit was tied to a payment that was already on the account. */
    public synchronized boolean tiedToRecordedPayment(String flowEntryId) {
        return data.flowEntries.stream().anyMatch(entry -> entry.getId().equals(flowEntryId)
                && entry.getReconciledPaymentKey() != null && entry.getReconciledPaymentKey().startsWith(MARKED_PAID_KEY));
    }

    private static List<PaymentInstallment> copiesOf(List<PaymentInstallment> installments) {
        return new ArrayList<>(installments.stream().map(PaymentInstallment::copy).toList());
    }

    /**
     * Notes that someone was texted: the time on the member (and the installments the text was about) or resident, and a
     * line in the dispatch log. {@code at} is null for a simulated text, which is logged but reaches nobody.
     */
    public synchronized void logText(Member member, List<PaymentInstallment> about, Resident resident, SmsLog entry, String at) {
        ensureNotNull();
        String shown = member != null ? member.getLastTextedDate() : resident.getLastTextedDate();
        String previous = member != null ? member.getLastRemindedAt() : resident.getLastRemindedAt();
        List<String> installmentTimes = about.stream().map(PaymentInstallment::getLastRemindedAt).toList();
        List<TextMessage> texts = new ArrayList<>(data.textHistory);
        if (member != null) member.setLastTextedDate(entry.getTimestamp()); else resident.setLastTextedDate(entry.getTimestamp());
        if (at != null) {
            if (member != null) member.setLastRemindedAt(at); else resident.setLastRemindedAt(at);
            about.forEach(item -> item.setLastRemindedAt(at));
            addText(new TextMessage(UUID.randomUUID().toString(), member != null ? member.getId() : resident.getId(), at, false, entry.getMessage(), entry.getDeliveryMode()));
        }
        try {
            addSmsLog(entry);
        } catch (IllegalStateException e) {
            data.textHistory = texts;
            data.smsLogs.remove(entry);
            if (member != null) { member.setLastTextedDate(shown); member.setLastRemindedAt(previous); }
            else { resident.setLastTextedDate(shown); resident.setLastRemindedAt(previous); }
            for (int i = 0; i < about.size(); i++) about.get(i).setLastRemindedAt(installmentTimes.get(i));
            throw e;
        }
    }

    private synchronized boolean recordPayment(String memberId, PaymentRecord payment, String installmentId) {
        ensureNotNull();
        Member member = membersById.get(memberId);
        if (member == null || payment == null || payment.getDate() == null
                || !Double.isFinite(payment.getAmount()) || payment.getAmount() <= 0
                || payment.getIdempotencyKey() == null || payment.getIdempotencyKey().isBlank()) return false;
        if (!validDate(payment.getDate())) return false;
        if (member.getPaymentHistory() == null) member.setPaymentHistory(new ArrayList<>());
        if (paymentKeys.contains(payment.getIdempotencyKey())) return false;
        if (member.getInstallments() == null) member.setInstallments(new ArrayList<>());
        Runnable undo = restorer(member);
        applyPayment(member, payment, installmentId);
        addPaymentKey(payment.getIdempotencyKey());
        try {
            save();
        } catch (IllegalStateException e) {
            undo.run();
            throw e;
        }
        return true;
    }

    public String determineStatus(double totalOwed, double pastDue) {
        if (!Money.positive(totalOwed)) return "Paid in Full";
        if (Money.positive(pastDue)) return "Delinquent";
        return "Payment Plan";
    }

    public synchronized boolean isReadable() {
        try {
            Path target = Path.of(DATA_FILE).toAbsolutePath();
            return Files.exists(target) ? Files.isReadable(target) : data != null && data.members != null;
        } catch (RuntimeException e) {
            log.error("Unable to inspect dues data store health", e);
            return false;
        }
    }
}
