package com.fraternity.dues;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Reads a member's payment plan: which installments belong to it, how often it repeats, what is due next. The roster,
 * the plan page, the agreement, the Calendar and the Cash Flow projection all ask here, straight from the saved
 * installments, so an edit, payment, pause or cancellation shows everywhere at once and nothing has to be kept in sync.
 */
public final class PaymentPlans {
    private PaymentPlans() {}

    public static final String WEEKLY = "WEEKLY";
    public static final String BIWEEKLY = "BIWEEKLY";
    public static final String MONTHLY = "MONTHLY";
    /** Every N days. */
    public static final String CUSTOM = "CUSTOM";
    /** Hand-picked due dates with no fixed interval. */
    public static final String DATES = "DATES";
    public static final List<String> CADENCES = List.of(WEEKLY, BIWEEKLY, MONTHLY, CUSTOM, DATES);
    public static final int MAX_INSTALLMENTS = 60;

    private static final DateTimeFormatter SHORT = DateTimeFormatter.ofPattern("MMM d", Locale.US);
    private static final DateTimeFormatter SHORT_YEAR = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US);

    /** How often a plan repeats; {@code days} is only meaningful for {@link #CUSTOM}. */
    public record Cadence(String key, int days) {
        public String label() {
            return switch (key) {
                case WEEKLY -> "Weekly";
                case BIWEEKLY -> "Biweekly";
                case MONTHLY -> "Monthly";
                case CUSTOM -> days == 1 ? "Every day" : "Every " + days + " days";
                default -> "Custom dates";
            };
        }

        /** The date {@code steps} intervals after {@code from}; month ends clamp (Jan 31, Feb 28, Mar 31). */
        LocalDate step(LocalDate from, int steps) {
            return switch (key) {
                case WEEKLY -> from.plusWeeks(steps);
                case BIWEEKLY -> from.plusWeeks(2L * steps);
                case MONTHLY -> from.plusMonths(steps);
                case CUSTOM -> from.plusDays((long) Math.max(1, days) * steps);
                default -> from.plusDays(steps);
            };
        }
    }

    /** Everything the roster pill, the profile card and the plan page show about one plan. */
    public record View(boolean active, boolean paused, boolean complete, boolean recurring, String cadenceKey, int intervalDays,
                       String cadenceLabel, String label, String status, String tone, String nextDue, String nextDueText,
                       double nextAmount, int count, int paidCount, double total, double paid, double remaining,
                       int overdueCount, double overdueAmount, int percent, String pausedOn) {
        /** A plan with something left to pay, or one that has just been finished. */
        public boolean exists() { return active || complete; }
    }

    /** One unpaid installment on its due date, for the Calendar and the Cash Flow projection. */
    public record Due(String memberId, String memberName, LocalDate date, double amount, String description,
                      String planLabel, int number, int count, boolean overdue) {
        public String href() { return "/members/" + memberId + "/plan"; }
        public String dateText() { return shortDate(date, LocalDate.now()); }
    }

    /** Plan income expected ahead of {@code today}. Overdue installments are counted apart from the upcoming ones. */
    public record Projection(double next7, double next30, double next90, double scheduled, double overdue,
                             int activePlans, int onTrackPlans, int pausedPlans, double pausedAmount,
                             List<Due> upcoming, List<Due> late) {
        public boolean isEmpty() { return activePlans == 0 && pausedPlans == 0; }
    }

    private static List<PaymentInstallment> all(Member member) {
        return member == null || member.getInstallments() == null ? List.of() : member.getInstallments();
    }

    private static LocalDate date(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    static final Comparator<PaymentInstallment> BY_DATE =
            Comparator.comparing(item -> item.getDueDate() == null ? "" : item.getDueDate());

    /**
     * The installments of the member's current plan, earliest first. Paid installments of an earlier plan stay on the
     * account (and its statement) but are left out here. Schedules saved before plans had a record keep every past
     * plan in one list, so there the current plan starts after the last long break that follows only paid installments.
     */
    public static List<PaymentInstallment> current(Member member) {
        PaymentPlan plan = member == null ? null : member.getPaymentPlan();
        if (plan == null) return latestRun(all(member).stream().sorted(BY_DATE).toList());
        return all(member).stream()
                .filter(item -> !item.isPaid() || plan == null || plan.getId() == null || plan.getId().equals(item.getPlanId()))
                .sorted(BY_DATE).toList();
    }

    /** A break counts as the start of a new plan when it is over 45 days and clearly longer than the usual spacing. */
    private static List<PaymentInstallment> latestRun(List<PaymentInstallment> items) {
        int from = 0;
        for (int i = 1; i < items.size() && items.get(i - 1).isPaid(); i++) {
            long gap = gap(items, i);
            long usual = i + 1 < items.size() ? gap(items, i + 1) : i > 1 ? gap(items, i - 1) : gap;
            if (gap > 45 && gap > usual * 1.5) from = i;
        }
        return items.subList(from, items.size());
    }

    private static long gap(List<PaymentInstallment> items, int i) {
        LocalDate before = date(items.get(i - 1).getDueDate()), after = date(items.get(i).getDueDate());
        return before == null || after == null ? 0 : ChronoUnit.DAYS.between(before, after);
    }

    public static List<PaymentInstallment> unpaid(Member member) {
        return all(member).stream().filter(item -> !item.isPaid()).sorted(BY_DATE).toList();
    }

    public static boolean isActive(Member member) {
        return all(member).stream().anyMatch(item -> !item.isPaid());
    }

    public static boolean isPaused(Member member) {
        return isActive(member) && pausedOn(member) != null;
    }

    private static LocalDate pausedOn(Member member) {
        return member == null || member.getPaymentPlan() == null ? null : date(member.getPaymentPlan().getPausedOn());
    }

    /** Unpaid installments that are actually being asked for: none while the plan is paused. */
    public static List<PaymentInstallment> collectible(Member member) {
        return isPaused(member) ? List.of() : unpaid(member);
    }

    /** Late, as of today or, for a paused plan, as of the day it was paused (time on hold doesn't make it late). */
    public static boolean isOverdue(Member member, PaymentInstallment installment, LocalDate today) {
        LocalDate due = installment.isPaid() ? null : date(installment.getDueDate());
        if (due == null) return false;
        LocalDate paused = pausedOn(member);
        return due.isBefore(paused != null && paused.isBefore(today) ? paused : today);
    }

    /** The saved cadence, or the one the installment dates follow. */
    public static Cadence cadence(Member member) {
        PaymentPlan plan = member == null ? null : member.getPaymentPlan();
        if (plan != null && plan.getCadence() != null && CADENCES.contains(plan.getCadence())) {
            return new Cadence(plan.getCadence(), Math.max(1, plan.getIntervalDays()));
        }
        return infer(current(member).stream().map(item -> date(item.getDueDate())).toList());
    }

    static Cadence infer(List<LocalDate> dates) {
        List<LocalDate> sorted = dates.stream().filter(java.util.Objects::nonNull).distinct().sorted().toList();
        if (sorted.size() < 2) return new Cadence(DATES, 1);
        LocalDate first = sorted.getFirst();
        boolean monthly = true;
        long gap = ChronoUnit.DAYS.between(first, sorted.get(1));
        boolean even = true;
        for (int i = 1; i < sorted.size(); i++) {
            LocalDate day = sorted.get(i), month = first.plusMonths(i);
            // The 30th, 31st, 30th is "the last day of the month".
            boolean lastDays = first.getDayOfMonth() == first.lengthOfMonth() && day.getDayOfMonth() == day.lengthOfMonth();
            monthly &= day.equals(month) || (lastDays && YearMonth.from(day).equals(YearMonth.from(month)));
            even &= ChronoUnit.DAYS.between(sorted.get(i - 1), sorted.get(i)) == gap;
        }
        if (monthly) return new Cadence(MONTHLY, 1);
        if (!even || gap > 366) return new Cadence(DATES, 1);
        return gap == 7 ? new Cadence(WEEKLY, 7) : gap == 14 ? new Cadence(BIWEEKLY, 14) : new Cadence(CUSTOM, (int) gap);
    }

    /** "Recurring • Monthly", or "One payment" for a plan with a single installment. */
    public static String label(Member member) {
        return current(member).size() > 1 ? "Recurring • " + cadence(member).label() : "One payment";
    }

    public static View view(Member member, LocalDate today) {
        List<PaymentInstallment> items = current(member);
        PaymentPlan plan = member.getPaymentPlan();
        boolean active = isActive(member);
        boolean ended = plan != null && plan.getEndedOn() != null;
        boolean complete = !active && !ended && !items.isEmpty();
        boolean paused = isPaused(member);
        double total = 0, paid = 0, remaining = 0, late = 0;
        int paidCount = 0, lateCount = 0;
        PaymentInstallment next = null;
        for (PaymentInstallment item : items) {
            total += item.getAmount();
            paid += Math.min(item.getAmount(), item.getPaidAmount());
            remaining += item.getRemainingAmount();
            if (item.isPaid()) { paidCount++; continue; }
            if (next == null) next = item;
            if (isOverdue(member, item, today)) { lateCount++; late += item.getRemainingAmount(); }
        }
        LocalDate nextDate = next == null ? null : date(next.getDueDate());
        String nextText = nextDate == null ? "" : shortDate(nextDate, today);
        Cadence cadence = cadence(member);
        String status;
        String tone;
        if (complete) { status = "Paid off"; tone = "paid"; }
        else if (!active) { status = "No active plan"; tone = "neutral"; }
        else if (paused) { status = "Paused"; tone = "neutral"; }
        else if (lateCount > 0) { status = lateCount == 1 ? "1 overdue" : lateCount + " overdue"; tone = "delinquent"; }
        else if (today.equals(nextDate)) { status = "Due today"; tone = "warning"; }
        else { status = "On track"; tone = "plan"; }
        int percent = total <= 0 ? 0 : (int) Math.max(0, Math.min(100, Math.floor(paid / total * 100 + 1e-9)));
        return new View(active, paused, complete, items.size() > 1, cadence.key(), cadence.days(), cadence.label(), label(member),
                status, tone, nextDate == null ? null : nextDate.toString(), nextText, next == null ? 0 : next.getRemainingAmount(),
                items.size(), paidCount, Money.cents(total), Money.cents(paid), Money.cents(remaining), lateCount, Money.cents(late),
                percent, paused ? plan.getPausedOn() : null);
    }

    /** Changes whenever the unpaid schedule does, so an editor opened before a payment came in can't overwrite it. */
    public static String version(Member member) {
        StringBuilder text = new StringBuilder();
        for (PaymentInstallment item : unpaid(member)) {
            text.append(item.getId()).append('|').append(item.getDueDate()).append('|').append(item.getAmount()).append('|')
                    .append(item.getPaidAmount()).append('|').append(item.getDescription()).append('\n');
        }
        return Integer.toHexString(text.toString().hashCode());
    }

    /** Every installment still expected from the members' running plans, earliest first (overdue ones included). */
    public static List<Due> due(Collection<Member> members, LocalDate today) {
        List<Due> rows = new ArrayList<>();
        for (Member member : members) {
            List<PaymentInstallment> collectible = collectible(member);
            if (collectible.isEmpty()) continue;
            List<PaymentInstallment> items = current(member);
            String label = label(member);
            for (PaymentInstallment item : collectible) {
                LocalDate date = date(item.getDueDate());
                if (date == null) continue;
                rows.add(new Due(member.getId(), member.getName(), date, item.getRemainingAmount(),
                        item.getDescription() == null || item.getDescription().isBlank() ? "Payment plan installment" : item.getDescription(),
                        label, items.indexOf(item) + 1, items.size(), date.isBefore(today)));
            }
        }
        rows.sort(Comparator.comparing(Due::date).thenComparing(row -> row.memberName() == null ? "" : row.memberName()));
        return rows;
    }

    /** The month's expected installments keyed by day, in the shape the Calendar's scripts use. */
    public static Map<String, List<Map<String, Object>>> dueByDay(Collection<Member> members, YearMonth month, LocalDate today) {
        Map<String, List<Map<String, Object>>> byDay = new LinkedHashMap<>();
        for (Due due : due(members, today)) {
            if (!YearMonth.from(due.date()).equals(month)) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("memberId", due.memberId());
            item.put("name", due.memberName());
            item.put("amount", due.amount());
            item.put("description", due.description());
            item.put("label", due.planLabel());
            item.put("position", due.number() + " of " + due.count());
            item.put("overdue", due.overdue());
            item.put("href", due.href());
            byDay.computeIfAbsent(due.date().toString(), key -> new ArrayList<>()).add(item);
        }
        return byDay;
    }

    public static Projection projection(Collection<Member> members, LocalDate today) {
        double week = 0, month = 0, quarter = 0, all = 0, late = 0, held = 0;
        int active = 0, onTrack = 0, paused = 0;
        for (Member member : members) {
            if (isPaused(member)) {
                paused++;
                held += unpaid(member).stream().mapToDouble(PaymentInstallment::getRemainingAmount).sum();
            } else if (isActive(member)) {
                active++;
                if (unpaid(member).stream().noneMatch(item -> isOverdue(member, item, today))) onTrack++;
            }
        }
        List<Due> upcoming = new ArrayList<>();
        List<Due> behind = new ArrayList<>();
        for (Due due : due(members, today)) {
            if (due.overdue()) { behind.add(due); late += due.amount(); continue; }
            upcoming.add(due);
            long days = ChronoUnit.DAYS.between(today, due.date());
            all += due.amount();
            if (days <= 7) week += due.amount();
            if (days <= 30) month += due.amount();
            if (days <= 90) quarter += due.amount();
        }
        return new Projection(Money.cents(week), Money.cents(month), Money.cents(quarter), Money.cents(all), Money.cents(late),
                active, onTrack, paused, Money.cents(held), upcoming, behind);
    }

    static String shortDate(LocalDate date, LocalDate today) {
        return date.format(date.getYear() == today.getYear() ? SHORT : SHORT_YEAR);
    }

    /** One line for the activity log, e.g. "Monthly from 2026-12-28, paused 2027-01-05". */
    static String describe(com.fasterxml.jackson.databind.JsonNode plan) {
        String key = plan.path("cadence").asText("");
        String text = CADENCES.contains(key) ? new Cadence(key, Math.max(1, plan.path("intervalDays").asInt(1))).label() : "Installments";
        if (plan.hasNonNull("startDate")) text += " from " + plan.get("startDate").asText();
        if (plan.hasNonNull("pausedOn")) text += ", paused " + plan.get("pausedOn").asText();
        if (plan.hasNonNull("endedOn")) text += ", canceled " + plan.get("endedOn").asText();
        return text;
    }
}
