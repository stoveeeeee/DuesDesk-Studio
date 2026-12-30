package com.fraternity.dues;

import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * The text queue: who to text, what each message says, and the note that it went out. The treasurer sends each text from
 * their own Messages app, Phone Link or phone, so nothing has to be set up. An {@link SmsProvider} is an optional way to send the same queue.
 */
@Service
public class TextQueueService {

    /** Tokens are filled in the drawer, so the message follows the template as it is typed. A line with an empty link is dropped. */
    public static final String DEFAULT_TEMPLATE = "Hi {firstName}, this is a friendly reminder from the Treasurer: {amountDue} toward your dues (due {nextDueDate}).\nPay here: {paymentLink}";
    public static final int MAX_MESSAGE = 1600;
    private static final DateTimeFormatter LOG_TIME = DateTimeFormatter.ofPattern("MMM dd, hh:mm a", Locale.US);

    private final Store store;
    private final SmsService smsService;

    public TextQueueService(Store store, SmsService smsService) {
        this.store = store;
        this.smsService = smsService;
    }

    /**
     * Who the queue is for: members by id or by balance status, or residents by id or "balance" / "all". {@code message}
     * replaces the template for this queue; {@code installmentId} makes it about one installment.
     */
    public record Request(List<String> memberIds, String status, List<String> residentIds, String residents,
                          String installmentId, String message) {}

    /** {@code message} is a ready-made text (rent, announcements); otherwise the template is filled from the other fields. */
    public record Recipient(String kind, String id, String name, String firstName, String phone, String amountDue, String nextDueDate,
                            String paymentLink, String reason, String texted, List<String> installmentIds, String message) {}

    public record Skipped(String name, String reason) {}

    /** {@code creditsLeft} is null while Automated SMS is off, or until the service has said. */
    public record Queue(String template, String defaultTemplate, boolean autoSend, int remainingToday, Integer creditsLeft,
                        List<Recipient> recipients, List<Skipped> skipped) {}

    /** One text that went out. {@code how} is OPENED (handed to Messages) or SENT (marked sent by hand). */
    public record Sent(String kind, String id, List<String> installmentIds, String message, String how) {}

    public Queue queue(Request request, LocalDate today) {
        synchronized (store) {
            List<Recipient> recipients = new ArrayList<>();
            List<Skipped> skipped = new ArrayList<>();
            List<Member> members = request.status() != null
                    ? store.getMembers().stream().filter(member -> request.status().equals(member.getStatus())).toList()
                    : ids(request.memberIds()).stream().map(id -> store.findMemberById(id).orElse(null)).filter(Objects::nonNull).toList();
            List<Resident> residents = request.residents() != null
                    ? store.getResidents().stream().filter(resident -> "all".equals(request.residents()) || Money.positive(resident.getBalanceDue())).toList()
                    : ids(request.residentIds()).stream().map(id -> store.findResidentById(id).orElse(null)).filter(Objects::nonNull).toList();
            // Someone picked on their own is texted even when muted: mute keeps people out of group reminders.
            boolean group = request.status() != null || request.residents() != null || members.size() + residents.size() > 1;
            for (Member member : members) {
                String problem = problem(member.getPhoneNumber(), group && member.isMuteReminders());
                boolean template = request.message() == null || request.message().isBlank();
                if (problem == null && group && template && !Money.positive(member.getTotalOwed())) problem = "nothing owed";
                if (problem == null) recipients.add(recipient(member, request, today));
                else skipped.add(new Skipped(member.getName(), problem));
            }
            for (Resident resident : residents) {
                String problem = problem(resident.getPhoneNumber(), group && resident.isMuteReminders());
                if (problem == null) recipients.add(recipient(resident, request));
                else skipped.add(new Skipped(resident.getName(), problem));
            }
            SmsService.Credits credits = smsService.credits();
            return new Queue(store.getSettings().getTextQueueTemplate(), DEFAULT_TEMPLATE, smsService.isLiveConfigured(),
                    store.getSmsRemainingToday(), credits == null ? null : credits.left(), recipients, skipped);
        }
    }

    private static List<String> ids(List<String> ids) {
        return ids == null ? List.of() : ids.stream().distinct().toList();
    }

    private static String problem(String phone, boolean muted) {
        if (dialable(phone).replace("+", "").length() < 7) return "no phone number";
        return muted ? "muted" : null;
    }

    /** The phone number as an sms: link and a QR code need it: digits, with a leading + kept. */
    static String dialable(String phone) {
        String value = phone == null ? "" : phone.trim();
        return (value.startsWith("+") ? "+" : "") + value.replaceAll("[^0-9]", "");
    }

    static String firstName(String name) {
        String value = name == null ? "" : name.trim();
        int comma = value.indexOf(',');
        if (comma >= 0 && !value.substring(comma + 1).isBlank()) value = value.substring(comma + 1).trim(); // "Lee, Jordan"
        return value.split("\\s+")[0];
    }

    private Recipient recipient(Member member, Request request, LocalDate today) {
        String custom = request.message() == null || request.message().isBlank() ? null : request.message().trim();
        PaymentInstallment one = request.installmentId() == null || member.getInstallments() == null ? null : member.getInstallments().stream()
                .filter(item -> item.getId().equals(request.installmentId())).findFirst().orElse(null);
        // An installment that has just been paid is no longer something to ask for.
        if (one != null && one.isPaid()) one = null;
        List<PaymentInstallment> about = one != null ? List.of(one) : PaymentPlans.remindable(member, today);

        double amount;
        LocalDate due;
        if (!about.isEmpty()) {
            amount = about.stream().mapToDouble(PaymentInstallment::getRemainingAmount).sum();
            due = PaymentPlans.date(about.get(0).getDueDate());
            if (one == null && PaymentPlans.isOverdue(member, about.get(0), today)) amount = Math.max(amount, member.getPastDueBalance());
        } else {
            ChargeRecord charge = nextCharge(member);
            due = charge == null ? null : PaymentPlans.date(charge.getDueDate());
            amount = Money.positive(member.getPastDueBalance()) ? member.getPastDueBalance()
                    : charge != null ? charge.getRemainingAmount() : member.getTotalOwed();
        }
        amount = Money.cents(amount);
        String when = due == null ? "now" : PaymentPlans.shortDate(due, today);
        String reason = !Money.positive(amount) ? "Nothing owed" : due == null ? "Balance due"
                : due.isBefore(today) ? "Overdue since " + when : "Due " + when;
        String first = firstName(member.getName());
        if (custom == null && !Money.positive(amount)) custom = "Hi " + first + ", ";
        else if (custom != null) custom = smsService.fillCustomMessage(member, custom);
        List<String> installmentIds = request.message() != null || !Money.positive(amount) ? List.of()
                : about.stream().map(PaymentInstallment::getId).toList();
        return new Recipient("member", member.getId(), member.getName(), first, dialable(member.getPhoneNumber()), dollars(amount), when,
                payLink(amount, member.getName() + " - Dues"), reason, member.getTextedLabel(), installmentIds, custom);
    }

    private Recipient recipient(Resident resident, Request request) {
        boolean owes = Money.positive(resident.getBalanceDue());
        String first = firstName(resident.getName());
        String message = request.message() != null && !request.message().isBlank() ? smsService.fillCustomMessage(resident, request.message().trim())
                : owes ? smsService.formatRentMessage(resident) : "Hi " + first + ", ";
        return new Recipient("resident", resident.getId(), resident.getName(), first, dialable(resident.getPhoneNumber()),
                dollars(resident.getBalanceDue()), "now", "", owes ? "Rent balance due" : "No rent balance", resident.getTextedLabel(), List.of(), message);
    }

    /** The unpaid charge with the earliest due date. */
    private static ChargeRecord nextCharge(Member member) {
        if (member.getCharges() == null) return null;
        return member.getCharges().stream()
                .filter(charge -> Money.positive(charge.getRemainingAmount()) && PaymentPlans.date(charge.getDueDate()) != null)
                .min(java.util.Comparator.comparing(charge -> PaymentPlans.date(charge.getDueDate()))).orElse(null);
    }

    private static String dollars(double amount) {
        return String.format(Locale.US, "$%,.2f", amount);
    }

    /** One link to pay with: the first payment account set up in Settings, or "" when there is none. */
    private String payLink(double amount, String note) {
        for (PaymentLinks.Handle handle : store.getSettings().getChapterCashServiceHandles()) {
            if (PaymentLinks.cleanHandle(handle.getHandle()).isEmpty()) continue;
            String url = PaymentLinks.link(handle.getService(), handle.getHandle(), amount, note);
            return url.isEmpty() ? handle.getServiceName() + " " + handle.getHandle().trim() : url;
        }
        return "";
    }

    /** Notes a text the treasurer sent from their own device: the time on the person and installments, and the dispatch log. */
    public Store.ChangeResult log(Sent sent) {
        String mode = "OPENED".equals(sent.how()) ? "MESSAGES APP" : "SENT BY HAND";
        LocalDateTime now = LocalDateTime.now().withNano(0);
        synchronized (store) {
            String body = sent.message() == null ? "" : sent.message().length() > MAX_MESSAGE ? sent.message().substring(0, MAX_MESSAGE) : sent.message();
            if ("resident".equals(sent.kind())) {
                Resident resident = store.findResidentById(sent.id()).orElse(null);
                if (resident == null) return Store.ChangeResult.refused("That resident is no longer in the house.");
                store.logText(null, List.of(), resident, new SmsLog(now.format(LOG_TIME), resident.getName(), resident.getPhoneNumber(), body, mode), now.toString());
            } else {
                Member member = store.findMemberById(sent.id()).orElse(null);
                if (member == null) return Store.ChangeResult.refused("That member is no longer on the roster.");
                store.logText(member, installments(member, sent), null,
                        new SmsLog(now.format(LOG_TIME), member.getName(), member.getPhoneNumber(), body, mode), now.toString());
            }
        }
        return new Store.ChangeResult(true, textedLabel(now.toString(), ""));
    }

    /**
     * What one automatic send came to. {@code next} tells a list what to do: "go" on, "skip" a phone number that can't be
     * texted, or "stop". "link" stops it too, but the text may pass without its link. {@code credits} is what is left, or "" when unknown.
     */
    public record AutoSent(boolean ok, String message, String next, String credits, Integer creditsLeft) {
        static AutoSent refused(String message) {
            return new AutoSent(false, message, "stop", "", null);
        }
    }

    /** Sends one queued text through the SMS provider. Refused unless a live connection is on: the queue never pretends to send. */
    public AutoSent autoSend(Sent sent) {
        if (!smsService.isLiveConfigured()) return AutoSent.refused("Automated SMS is off. Turn it on in Settings, or open the text in Messages.");
        if (sent.message() == null || sent.message().isBlank() || sent.message().length() > MAX_MESSAGE) {
            return AutoSent.refused("Enter a message of up to 1,600 characters.");
        }
        SmsService.SendOutcome outcome;
        if ("resident".equals(sent.kind())) {
            Resident resident = store.findResidentById(sent.id()).orElse(null);
            if (resident == null) return AutoSent.refused("That resident is no longer in the house.");
            outcome = smsService.sendQueued(resident, sent.message());
        } else {
            Member member = store.findMemberById(sent.id()).orElse(null);
            if (member == null) return AutoSent.refused("That member is no longer on the roster.");
            outcome = smsService.sendQueued(member, installments(member, sent), sent.message());
        }
        String next = outcome.stop() ? "stop" : outcome.sent() ? "go" : outcome.problem() == SmsProvider.Problem.NUMBER ? "skip"
                : outcome.problem() == SmsProvider.Problem.LINK ? "link" : "stop";
        return new AutoSent(outcome.sent(), outcome.sent() ? textedLabel(LocalDateTime.now().toString(), "") : outcome.outcome(), next,
                outcome.quotaRemaining() == null ? "" : TextbeltSmsProvider.credits(outcome.quotaRemaining()) + ".", outcome.quotaRemaining());
    }

    private static List<PaymentInstallment> installments(Member member, Sent sent) {
        List<String> ids = ids(sent.installmentIds());
        return member.getInstallments() == null ? List.of() : member.getInstallments().stream().filter(item -> ids.contains(item.getId())).toList();
    }

    /** "Texted Dec 22 · replied" once they answered the last text; otherwise as {@link #textedLabel(String, String)}. */
    static String textedLabel(String at, String repliedAt, String fallback) {
        String label = textedLabel(at, fallback);
        boolean replied = at != null && !at.isBlank() && repliedAt != null && repliedAt.compareTo(at) >= 0;
        return replied ? label + " · replied" : label;
    }

    /** One line of a conversation, ready to show. */
    public record Line(String id, boolean reply, String body, String when, String how) {}

    /** A conversation, oldest first, with where it stands: "Replied Dec 22", "No reply yet" or "Not texted yet". */
    public record Conversation(boolean ok, String message, String status, String tone, String texted, List<Line> lines) {}

    public Conversation conversation(String personId) {
        synchronized (store) {
            List<TextMessage> texts = store.getTexts(personId);
            LocalDate today = LocalDate.now();
            String status = "Not texted yet";
            String tone = "neutral";
            if (!texts.isEmpty()) {
                TextMessage last = texts.getLast();
                LocalDate day = LocalDateTime.parse(last.at()).toLocalDate();
                long days = java.time.temporal.ChronoUnit.DAYS.between(day, today);
                tone = last.reply() ? "paid" : days >= 3 ? "warning" : "neutral";
                status = last.reply() ? "Replied " + PaymentPlans.shortDate(day, today)
                        : "No reply yet" + (days < 1 ? "" : days == 1 ? ", 1 day" : ", " + days + " days");
            }
            String texted = store.findMemberById(personId).map(Member::getTextedLabel)
                    .orElseGet(() -> store.findResidentById(personId).map(Resident::getTextedLabel).orElse(""));
            return new Conversation(true, "", status, tone, texted, texts.stream()
                    .map(item -> new Line(item.id(), item.reply(), item.body(), item.when(), item.howText())).toList());
        }
    }

    /** Notes a reply; the treasurer may leave out what it said. */
    public Conversation reply(String personId, String body) {
        String text = body == null ? "" : body.strip();
        if (personId == null) return refused("That person is no longer in DuesDesk.");
        if (text.length() > MAX_MESSAGE) return refused("Keep the reply under 1,600 characters.");
        if (!store.recordReply(personId, text)) return refused("That person is no longer in DuesDesk.");
        return conversation(personId);
    }

    public Conversation removeText(String personId, String messageId) {
        if (!store.removeText(messageId)) return refused("That text was already removed.");
        return conversation(personId);
    }

    private static Conversation refused(String message) { return new Conversation(false, message, "", "", "", List.of()); }

    /** "Texted Dec 22" for a saved time, with the year once it is not this one; {@code fallback} when there is none. */
    static String textedLabel(String at, String fallback) {
        if (at == null || at.isBlank()) return fallback;
        try {
            return "Texted " + PaymentPlans.shortDate(LocalDateTime.parse(at).toLocalDate(), LocalDate.now());
        } catch (DateTimeParseException e) {
            return fallback;
        }
    }
}
