package com.fraternity.dues;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

@Service
public class SmsService {

    private static final Logger log = LoggerFactory.getLogger(SmsService.class);
    private final Store store;

    /** Null in tests that only need message text: everything is then a dry run. */
    private final SmsProvider provider;
    /** How the latest text went, or null when it was a dry run. A list of texts ends once this says so. */
    private SmsProvider.Result last;

    private static final DateTimeFormatter DISPLAY_FMT = DateTimeFormatter.ofPattern("MMM dd, hh:mm a");
    public record ReminderCandidate(Member member, String dueDate, String reason, double amount) {}

    @Autowired
    public SmsService(Store store, SmsProvider provider) {
        this.store = store;
        this.provider = provider;
    }

    SmsService(Store store) {
        this(store, null);
    }

    public String formatMessage(Member member) {
        return formatMessage(member, null);
    }

    private String formatMessage(Member member, ReminderCandidate candidate) {
        String template = store.getSettings().getSmsTemplate();
        String dueDate = candidate == null || candidate.dueDate().isBlank()
                ? "as soon as possible" : candidate.dueDate();
        String reason = candidate == null ? "past-due balance" : candidate.reason();
        double amount = candidate == null ? member.getPastDueBalance() : candidate.amount();
        String dueAmount = String.format(java.util.Locale.US, "%.2f", amount);
        return payLinks(template, payAmount(member, amount), member.getName() + " - " + (candidate == null ? "Dues" : candidate.reason()))
                .replace("{name}", member.getName())
                .replace("{pastDue}", String.format(java.util.Locale.US, "%.2f", member.getPastDueBalance()))
                .replace("{totalOwed}", String.format(java.util.Locale.US, "%.2f", member.getTotalOwed()))
                .replace("{dueDate}", dueDate)
                .replace("{reason}", reason)
                .replace("{dueAmount}", dueAmount);
    }

    /** Fills any reminder template (each step of the reminder sequence has its own) for one member and one due item. */
    public String formatTemplate(String template, Member member, String dueDate, String reason, double amount) {
        String due = dueDate == null || dueDate.isBlank() ? "as soon as possible" : dueDate;
        String why = reason == null || reason.isBlank() ? "past-due balance" : reason;
        return payLinks(template == null ? "" : template, payAmount(member, amount), member.getName() + " - " + why)
                .replace("{name}", member.getName())
                .replace("{pastDue}", String.format(java.util.Locale.US, "%.2f", member.getPastDueBalance()))
                .replace("{totalOwed}", String.format(java.util.Locale.US, "%.2f", member.getTotalOwed()))
                .replace("{dueDate}", due)
                .replace("{reason}", why)
                .replace("{dueAmount}", String.format(java.util.Locale.US, "%.2f", amount));
    }

    /** What happened to one reminder-sequence text: {@code outcome} is "Text sent", "Simulated text" or why it was not sent. */
    public record SendOutcome(boolean sent, String outcome, Integer quotaRemaining, SmsProvider.Problem problem) {
        /** Not even tried, and nobody else can be texted right now either. */
        static SendOutcome refused(String why) {
            return new SendOutcome(false, why, null, SmsProvider.Problem.SERVICE);
        }

        /** True when a list of texts should end here: no credits left, or nothing can be sent. */
        boolean stop() {
            return new SmsProvider.Result(sent, outcome, quotaRemaining, problem).stop();
        }
    }

    /** Sends one reminder-sequence text, within the daily SMS allowance. */
    public synchronized SendOutcome sendSequenceText(Member member, String body) {
        if (body == null || body.isBlank()) return new SendOutcome(false, "Not sent: the message is empty", null, SmsProvider.Problem.MESSAGE);
        synchronized (store) {
            if (!store.reserveSmsSlot()) return SendOutcome.refused("Not sent: daily text limit reached");
        }
        boolean live = isLiveConfigured();
        SmsProvider.Result sent = dispatch(texted(member, PaymentPlans.remindable(member, LocalDate.now())), member.getName(), member.getPhoneNumber(), body);
        return new SendOutcome(sent.ok(), !sent.ok() ? "Not sent: " + sent.message() : live ? "Text sent" : "Simulated text", sent.quotaRemaining(), sent.problem());
    }

    public String formatRentMessage(Resident resident) {
        return payLinks(store.getSettings().getRentSmsTemplate(), resident.getBalanceDue(), rentNote(resident))
                .replace("{name}", resident.getName())
                .replace("{room}", resident.getRoom() == null || resident.getRoom().isBlank() ? "your room" : resident.getRoom())
                .replace("{balanceDue}", String.format(java.util.Locale.US, "%.2f", resident.getBalanceDue()));
    }

    /** The amount a pay link asks for: what is due now, or the whole balance when nothing is past due yet. */
    private static double payAmount(Member member, double due) {
        return Money.positive(due) ? due : member.getTotalOwed();
    }

    private static String rentNote(Resident resident) {
        return resident.getName() + " - Rent" + (resident.getRoom() == null || resident.getRoom().isBlank() ? "" : " (" + resident.getRoom() + ")");
    }

    /** Fills {{venmo_link}}, {{cashapp_link}}, {{paypal_link}} and {{pay_links}} from the chapter's payment handles. */
    private String payLinks(String message, double amount, String note) {
        AppSettings settings = store.getSettings();
        return PaymentLinks.fill(message, settings == null ? java.util.List.of() : settings.getChapterCashServiceHandles(), amount, note);
    }

    public synchronized boolean sendReminderToMember(Member member) {
        return sendReminderToMember(member, null);
    }

    public record BulkMessageResult(int eligible, int sent, int failed) {}

    public synchronized BulkMessageResult sendMessageToMembersByStatus(String status, String message) {
        java.util.List<Member> recipients = store.getMembers().stream()
                .filter(member -> status.equals(member.getStatus()) && !member.isMuteReminders())
                .toList();
        int sent = 0;
        int failed = 0;
        last = null;
        for (Member member : recipients) {
            if (store.getSmsRemainingToday() <= 0 || stopped()) break;
            if (sendCustomMessageToMember(member, message)) sent++;
            else failed++;
        }
        return new BulkMessageResult(recipients.size(), sent, failed);
    }

    public synchronized boolean sendCustomMessageToMember(Member member, String message) {
        if (message == null || message.isBlank()) return false;
        String messageBody = fillCustomMessage(member, message);
        synchronized (store) {
            if (!store.reserveSmsSlot()) {
                log.warn("Daily SMS limit reached; custom message not sent.");
                return false;
            }
        }
        return dispatch(texted(member, List.of()), member.getName(), member.getPhoneNumber(), messageBody).ok();
    }

    private synchronized boolean sendReminderToMember(Member member, ReminderCandidate candidate) {
        String messageBody;
        synchronized (store) {
            if (!store.reserveSmsSlot()) {
                log.warn("Daily SMS limit reached; reminder not sent.");
                return false;
            }
            messageBody = formatMessage(member, candidate);
        }
        return dispatch(texted(member, PaymentPlans.remindable(member, LocalDate.now())), member.getName(), member.getPhoneNumber(), messageBody).ok();
    }

    public synchronized boolean sendRentReminder(Resident resident) {
        return sendToResident(resident, null);
    }

    /** Sends {@code customMessage}, or the rent reminder template when it is null/blank. */
    public synchronized boolean sendToResident(Resident resident, String customMessage) {
        String messageBody;
        synchronized (store) {
            if (!store.reserveSmsSlot()) {
                log.warn("Daily SMS limit reached; message not sent.");
                return false;
            }
            messageBody = customMessage == null || customMessage.isBlank()
                    ? formatRentMessage(resident)
                    : fillCustomMessage(resident, customMessage);
        }
        return dispatch(texted(resident), resident.getName(), resident.getPhoneNumber(), messageBody).ok();
    }

    public synchronized int sendRentRemindersToAllWithBalance() {
        int count = 0;
        last = null;
        for (Resident resident : store.getResidents()) {
            if (stopped()) break;
            if (Money.positive(resident.getBalanceDue()) && !resident.isMuteReminders() && sendRentReminder(resident)) count++;
        }
        return count;
    }

    public synchronized int broadcastToResidents(String message) {
        int count = 0;
        last = null;
        for (Resident resident : store.getResidents()) {
            if (stopped()) break;
            if (!resident.isMuteReminders() && sendToResident(resident, message)) count++;
        }
        return count;
    }

    /** A message written for a group, with {name} and the payment links filled in for one person. */
    String fillCustomMessage(Member member, String message) {
        return payLinks(message, payAmount(member, member.getPastDueBalance()), member.getName() + " - Dues").replace("{name}", member.getName());
    }

    String fillCustomMessage(Resident resident, String message) {
        return payLinks(message, resident.getBalanceDue(), rentNote(resident)).replace("{name}", resident.getName());
    }

    /** Sends one text from the text queue exactly as written, within the daily SMS allowance. */
    public synchronized SendOutcome sendQueued(Member member, List<PaymentInstallment> about, String body) {
        return sendQueued(texted(member, about), member.getName(), member.getPhoneNumber(), body);
    }

    public synchronized SendOutcome sendQueued(Resident resident, String body) {
        return sendQueued(texted(resident), resident.getName(), resident.getPhoneNumber(), body);
    }

    private SendOutcome sendQueued(Texted markTexted, String name, String phone, String body) {
        synchronized (store) {
            if (!store.reserveSmsSlot()) return SendOutcome.refused("The daily text limit is reached. Open the rest in Messages.");
        }
        SmsProvider.Result sent = dispatch(markTexted, name, phone, body);
        return new SendOutcome(sent.ok(), sent.message(), sent.quotaRemaining(), sent.problem());
    }

    /** Notes when someone was texted: the display text, and the time ({@code at}), which is null for a simulated text. */
    private interface Texted {
        void at(String shown, String at);
        String personId();
    }

    private static Texted texted(Member member, List<PaymentInstallment> about) {
        return new Texted() {
            @Override public void at(String shown, String at) {
                member.setLastTextedDate(shown);
                if (at == null) return;
                member.setLastRemindedAt(at);
                about.forEach(item -> item.setLastRemindedAt(at));
            }
            @Override public String personId() { return member.getId(); }
        };
    }

    private static Texted texted(Resident resident) {
        return new Texted() {
            @Override public void at(String shown, String at) {
                resident.setLastTextedDate(shown);
                if (at != null) resident.setLastRemindedAt(at);
            }
            @Override public String personId() { return resident.getId(); }
        };
    }

    /** Sends one text through the provider or, when none is on, only writes it to the log (a dry run). */
    private SmsProvider.Result dispatch(Texted markTexted, String name, String phoneNumber, String body) {
        String now = LocalDateTime.now().format(DISPLAY_FMT);
        if (!isLiveConfigured()) {
            log.info("Simulated text written to the log.");
            last = null;
            synchronized (store) {
                markTexted.at(now, null);
                store.addSmsLog(new SmsLog(now, name, phoneNumber, body, "SIMULATED"));
            }
            return new SmsProvider.Result(true, "Simulated text", null, SmsProvider.Problem.NONE);
        }
        SmsProvider.Result sent = provider.sendSms(phoneNumber, body);
        last = sent;
        synchronized (store) {
            if (sent.ok()) {
                String at = LocalDateTime.now().withNano(0).toString();
                markTexted.at(now, at);
                store.addText(new TextMessage(java.util.UUID.randomUUID().toString(), markTexted.personId(), at, false, body, provider.name().toUpperCase(java.util.Locale.ROOT) + " LIVE"));
            }
            store.addSmsLog(sent.ok() ? new SmsLog(now, name, phoneNumber, body, provider.name().toUpperCase(java.util.Locale.ROOT) + " LIVE")
                    : new SmsLog(now, name, phoneNumber, "ERROR: " + sent.message(), "FAILED"));
        }
        return sent;
    }

    private boolean stopped() {
        return last != null && last.stop();
    }

    /** The end of a "sent N texts" message: why it stopped early or how many credits are left. Empty after a dry run. */
    public synchronized String lastSendNote() {
        return last == null ? "" : note(last.ok(), last.message(), last.quotaRemaining(), last.stop());
    }

    static String note(boolean ok, String message, Integer quotaRemaining, boolean stop) {
        if (!ok && stop) return " It stopped early: " + message.replaceFirst("^Not sent: ", "");
        if (stop) return " That used the last Textbelt credit, so any texts after it were not sent.";
        return quotaRemaining == null ? "" : " " + TextbeltSmsProvider.credits(quotaRemaining) + ".";
    }

    /** Credits left with the texting service, or null when none is on or it has not said yet. */
    public Credits credits() {
        SmsProvider.Quota quota = isLiveConfigured() ? provider.lastQuota() : null;
        return quota == null ? null : new Credits(quota.remaining(), store.getSettings().lowCreditWarning());
    }

    public record Credits(int left, int warnAt) {
        public boolean isLow() { return left <= warnAt; }
        /** "38 Textbelt credits left". */
        public String getLabel() { return (isLow() && left > 0 ? "Only " : "") + TextbeltSmsProvider.credits(left); }
    }

    /** Asks the service about credits when the last answer is over an hour old, so a warning doesn't wait for a text to fail. */
    @org.springframework.scheduling.annotation.Scheduled(initialDelayString = "${sms.credit-check.delay:15000}", fixedDelay = 300_000)
    public void refreshCredits() {
        if (!isLiveConfigured()) return;
        SmsProvider.Quota quota = provider.lastQuota();
        if (quota == null || quota.at().isBefore(LocalDateTime.now().minusHours(1))) provider.checkQuota();
    }

    /** True when an SMS provider is on. The text queue works either way. */
    public boolean isLiveConfigured() {
        return provider != null && provider.isConfigured();
    }

    public synchronized java.util.List<ReminderCandidate> reminderPreview() {
        LocalDate today = LocalDate.now();
        AppSettings settings = store.getSettings();
        LocalDate beforeDate = today.plusDays(Math.max(0, settings.getReminderDaysBeforeDue()));
        LocalDate afterDate = today.minusDays(Math.max(0, settings.getReminderDaysAfterDue()));
        java.util.Map<String, ReminderCandidate> candidates = new java.util.LinkedHashMap<>();
        for (Member member : store.getMembers()) {
            if (member.isMuteReminders()) continue;
            if (member.getCharges() != null) {
                for (ChargeRecord charge : member.getCharges()) {
                    if (charge.getDueDate() == null || charge.getDueDate().isBlank()) continue;
                    LocalDate dueDate;
                    try {
                        dueDate = LocalDate.parse(charge.getDueDate());
                    } catch (java.time.format.DateTimeParseException e) {
                        log.warn("Skipping invalid charge due date for member {}", member.getId());
                        continue;
                    }
                    boolean upcoming = dueDate.equals(beforeDate);
                    boolean overdue = dueDate.equals(afterDate);
                    if ((upcoming || overdue) && Money.positive(member.getTotalOwed()) && Money.positive(charge.getRemainingAmount())) {
                        candidates.putIfAbsent(member.getId(), new ReminderCandidate(member, dueDate.toString(),
                                upcoming ? "Due soon: " + charge.getDescription() : "Past due: " + charge.getDescription(),
                                charge.getRemainingAmount()));
                    }
                }
            }
            if (member.getInstallments() != null) {
                // A paused plan asks for nothing, so its installments don't trigger reminders.
                for (PaymentInstallment installment : PaymentPlans.collectible(member)) {
                    if (!Money.positive(member.getTotalOwed())) continue;
                    try {
                        LocalDate dueDate = LocalDate.parse(installment.getDueDate());
                        boolean upcoming = dueDate.equals(beforeDate);
                        boolean overdue = dueDate.equals(afterDate);
                        if (upcoming || overdue) {
                            candidates.putIfAbsent(member.getId(), new ReminderCandidate(member, dueDate.toString(),
                                    upcoming ? "Installment due soon" : "Installment past due",
                                    installment.getRemainingAmount()));
                        }
                    } catch (java.time.format.DateTimeParseException e) {
                        log.warn("Skipping invalid installment due date for member {}", member.getId());
                    }
                }
            }
            boolean hasActiveDatedArrangement = (member.getCharges() != null
                    && member.getCharges().stream().anyMatch(charge -> Money.positive(charge.getRemainingAmount())
                    && charge.getDueDate() != null && !charge.getDueDate().isBlank()))
                    || (member.getInstallments() != null
                    && member.getInstallments().stream().anyMatch(installment -> !installment.isPaid()));
            if (Money.positive(member.getPastDueBalance()) && !hasActiveDatedArrangement) {
                candidates.putIfAbsent(member.getId(), new ReminderCandidate(member, "", "Past-due balance", member.getPastDueBalance()));
            }
        }
        return java.util.List.copyOf(candidates.values());
    }

    public synchronized int sendReminderPreview() {
        int sent = 0;
        last = null;
        for (ReminderCandidate candidate : reminderPreview()) {
            if (stopped()) break;
            if (sendReminderToMember(candidate.member(), candidate)) sent++;
        }
        return sent;
    }
}
