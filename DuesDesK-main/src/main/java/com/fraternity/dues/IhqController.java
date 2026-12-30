package com.fraternity.dues;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The IHQ Payments page: what was sent to headquarters, what is still owed, and how the rest gets put aside. */
@Controller
public class IhqController {
    static final String PAYEE = "International Headquarters";

    private final Store store;

    public IhqController(Store store) {
        this.store = store;
    }

    /** One payment to headquarters. {@code leftAfter} is what was still owed on the bill once it was sent. */
    public record Payment(LocalDate date, String description, String payee, double amount, double leftAfter) {}

    /** Put {@code amount} aside by {@code by}; {@code ready} is how much of the bill is covered by then. */
    public record SavingStep(LocalDate by, double amount, double ready) {}

    /**
     * {@code sent} is every payment that counts toward the bill. {@code held} is dues collected for the bill and not sent
     * yet, {@code toCollect} the part no dues have come in for. {@code cashAfter} is cash on hand once the rest is sent.
     */
    public record Page(double bill, double sent, double owed, double percent, double overpaid, double held, double heldPercent, double toCollect,
                       double cash, double cashAfter, LocalDate due, String dueText, SpendingAdvisor.IhqSavings savings,
                       List<SavingStep> steps, List<Payment> payments, List<Payment> earlier, List<Finances.Bill> scheduled) {}

    @GetMapping("/ihq")
    public String ihq(Model model) {
        synchronized (store) {
            LocalDate today = LocalDate.now();
            model.addAttribute("ihq", page(store, today));
            model.addAttribute("settings", store.getSettings());
            model.addAttribute("today", today.toString());
            model.addAttribute("requestId", UUID.randomUUID().toString());
        }
        return "ihq";
    }

    static Page page(Store store, LocalDate today) {
        AppSettings settings = store.getSettings();
        SpendingAdvisor.IhqProgress sent = Finances.ihqSent(store);
        SpendingAdvisor.IhqProgress covered = Finances.ihqCovered(store);
        SpendingAdvisor.IhqSavings savings = SpendingAdvisor.ihqSavings(covered, settings.getIhqDueDate(), today);
        double total = Finances.paidToHeadquarters(store);
        double cash = Finances.cashOnHand(store);

        LocalDate start = Finances.day(settings.getIhqStartDate());
        List<FlowEntry> all = new ArrayList<>(Finances.headquartersPayments(store));
        all.sort(Comparator.comparing(entry -> Finances.day(entry.getDate()), Comparator.nullsFirst(Comparator.naturalOrder())));
        List<Payment> payments = new ArrayList<>();
        List<Payment> earlier = new ArrayList<>();
        double left = sent.bill();
        for (FlowEntry entry : all) {
            boolean counts = Finances.since(entry, start);
            if (counts) left = Money.cents(Math.max(0, left + entry.getAmount()));
            (counts ? payments : earlier).add(new Payment(Finances.day(entry.getDate()), entry.getDescription(), entry.getCounterparty(),
                    -entry.getAmount(), left));
        }
        Collections.reverse(payments);
        Collections.reverse(earlier);

        LocalDate due = Finances.day(settings.getIhqDueDate());
        double held = Money.cents(covered.paidOff() - sent.paidOff());
        return new Page(sent.bill(), total, sent.remaining(), sent.percent(), sent.bill() > 0 ? Money.cents(Math.max(0, total - sent.bill())) : 0,
                held, sent.bill() > 0 ? held / sent.bill() * 100 : 0, covered.remaining(), cash, Money.cents(cash - sent.remaining()),
                due, due == null ? "" : PaymentPlans.shortDate(due, today), savings, steps(savings, covered.paidOff()), payments, earlier,
                bills(store, today).stream().filter(Finances.Bill::headquarters).toList());
    }

    /** The monthly amount as a schedule that ends on the due date. The last one is whatever is left, so they add up to the bill. */
    private static List<SavingStep> steps(SpendingAdvisor.IhqSavings savings, double ready) {
        List<SavingStep> steps = new ArrayList<>();
        double left = savings.remaining();
        for (int i = savings.months() - 1; i >= 0; i--) {
            double amount = i == 0 ? left : Math.min(left, savings.monthly());
            left = Money.cents(left - amount);
            ready = Money.cents(ready + amount);
            steps.add(new SavingStep(savings.due().minusMonths(i), Money.cents(amount), ready));
        }
        return steps;
    }

    private static List<Finances.Bill> bills(Store store, LocalDate today) {
        try {
            return Finances.upcomingBills(store, today);
        } catch (IllegalStateException e) {
            return List.of(); // A mistyped bill in Settings is reported there, and must not close these pages.
        }
    }

    /** One IHQ marker on a calendar day. {@code state} is "sent", "due" or "overdue". */
    public record CalendarEvent(String state, String text, String title) {}

    /** What is still owed, on the day the bill is due. Null once it is sent, or when it is scheduled as recurring bills. */
    static Map<String, Object> calendarDue(Store store, YearMonth month, LocalDate today) {
        AppSettings settings = store.getSettings();
        LocalDate due = settings == null ? null : Finances.day(settings.getIhqDueDate());
        if (due == null || !YearMonth.from(due).equals(month)) return null;
        double owed = Finances.reservedForHeadquarters(store, bills(store, today));
        if (!Money.positive(owed)) return null;
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", "ihq");
        item.put("name", "IHQ bill");
        item.put("amount", owed);
        item.put("mode", "IHQ");
        item.put("overdue", due.isBefore(today));
        return item;
    }

    static Map<LocalDate, List<CalendarEvent>> calendar(Store store, YearMonth month, LocalDate today) {
        Map<LocalDate, List<CalendarEvent>> days = new LinkedHashMap<>();
        for (FlowEntry entry : Finances.headquartersPayments(store)) {
            LocalDate day = Finances.day(entry.getDate());
            if (day == null || !YearMonth.from(day).equals(month)) continue;
            String amount = brief(-entry.getAmount());
            days.computeIfAbsent(day, key -> new ArrayList<>()).add(new CalendarEvent("sent", "IHQ sent", amount + " sent to IHQ: " + entry.getDescription()));
        }
        Map<String, Object> due = calendarDue(store, month, today);
        if (due != null) {
            boolean late = Boolean.TRUE.equals(due.get("overdue"));
            days.computeIfAbsent(Finances.day(store.getSettings().getIhqDueDate()), key -> new ArrayList<>())
                    .add(new CalendarEvent(late ? "overdue" : "due", late ? "IHQ late" : "IHQ due",
                            brief((double) due.get("amount")) + " still owed to IHQ" + (late ? ", past due" : ", due this day")));
        }
        return days;
    }

    private static String brief(double amount) {
        return new DashboardController.CalendarDay(null, 0, 0).brief(amount);
    }

    /** Records money that was sent to headquarters. It comes off cash and off what is still owed. */
    @PostMapping("/ihq/payments")
    public String recordPayment(@RequestParam double amount, @RequestParam String date,
                                @RequestParam(defaultValue = "") String description,
                                @RequestParam String idempotencyKey, RedirectAttributes redirect) {
        redirect.addFlashAttribute("toast", record(amount, date, description, idempotencyKey));
        return "redirect:/ihq";
    }

    private String record(double amount, String date, String description, String idempotencyKey) {
        LocalDate day;
        try {
            day = LocalDate.parse(date);
        } catch (DateTimeParseException e) {
            return "Choose the date the payment was sent.";
        }
        if (day.isAfter(LocalDate.now())) return "That date is in the future. Record the payment once it has been sent.";
        if (!Money.allowed(amount) || !Money.positive(amount)) return "Enter an amount greater than zero.";
        if (description.length() > 200) return "Keep the description under 200 characters.";
        if (idempotencyKey.isBlank()) return "The payment was not recorded. Reload the page and try again.";
        synchronized (store) {
            FlowEntry entry = new FlowEntry("manual-" + idempotencyKey, day.toString(), description.isBlank() ? "IHQ payment" : description.trim(),
                    PAYEE, -amount, "Manual entry");
            entry.setCategory(TransactionCategories.HEADQUARTERS);
            entry.setReconciliationStatus("MANUAL");
            if (!store.addManualFlowEntry(entry)) return "This payment was already recorded.";
            String sent = String.format(java.util.Locale.US, "$%,.2f", amount);
            LocalDate start = Finances.day(store.getSettings().getIhqStartDate());
            if (!Finances.since(entry, start)) {
                return sent + " recorded. It is dated before the semester start, so it does not count toward this bill.";
            }
            SpendingAdvisor.IhqProgress now = Finances.ihqSent(store);
            if (!(now.bill() > 0)) return sent + " to IHQ recorded.";
            return sent + " to IHQ recorded. " + (Money.positive(now.remaining())
                    ? String.format(java.util.Locale.US, "$%,.2f still owed.", now.remaining()) : "The bill is paid in full.");
        }
    }
}
