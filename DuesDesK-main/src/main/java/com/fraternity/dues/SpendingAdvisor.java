package com.fraternity.dues;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;

/** Pure calculations behind the IHQ bill stat and the kinds of purchase. */
public final class SpendingAdvisor {

    private SpendingAdvisor() {}

    public record IhqProgress(double bill, double paidOff, double remaining, double percent) {}

    /** Dues payments dated on/after {@code startDate} (blank = all recorded) are put toward the IHQ bill first. */
    public static IhqProgress ihqCovered(List<Member> members, double bill, String startDate) {
        return ihqCovered(members, bill, startDate, 0);
    }

    /** How much of the bill was really sent to headquarters. Dues that came in for it do not count until they are sent. */
    public static IhqProgress ihqSent(double bill, double paidToHeadquarters) {
        if (!(bill > 0)) return new IhqProgress(0, 0, 0, 0);
        double sent = Money.cents(Math.min(bill, Math.max(0, paidToHeadquarters)));
        return new IhqProgress(bill, sent, Money.cents(bill - sent), sent / bill * 100);
    }

    /**
     * How much of the bill there is money for, sent or not, which is what the monthly set-aside goes by.
     * {@code paidToHeadquarters} is what was really sent. The bill is covered by whichever is more.
     */
    public static IhqProgress ihqCovered(List<Member> members, double bill, String startDate, double paidToHeadquarters) {
        LocalDate start = null;
        try {
            if (startDate != null && !startDate.isBlank()) start = LocalDate.parse(startDate);
        } catch (DateTimeParseException ignored) {
            // Treat an unreadable date as "count everything".
        }
        double collected = 0;
        for (Member member : members) {
            if (member.getPaymentHistory() == null) continue;
            for (PaymentRecord payment : member.getPaymentHistory()) {
                if (start != null) {
                    LocalDate paymentDate = parseDate(payment.getDate());
                    if (paymentDate == null || paymentDate.isBefore(start)) continue;
                }
                collected += payment.getAmount();
            }
        }
        // Dues marked paid without a payment count from the month they were marked.
        for (Member member : members) {
            if (member.getPaidUnlistedMonth() != null && (start == null
                    || !YearMonth.parse(member.getPaidUnlistedMonth()).isBefore(YearMonth.from(start)))) collected += member.getPaidUnlisted();
        }
        if (!(bill > 0)) return new IhqProgress(0, 0, 0, 0);
        double paidOff = Money.cents(Math.min(bill, Math.max(collected, paidToHeadquarters)));
        return new IhqProgress(bill, paidOff, Money.cents(bill - paidOff), paidOff / bill * 100);
    }

    /**
     * What to put aside each month so the rest of the IHQ bill is ready by its due date. {@code months} is 0 when there
     * is nothing to spread: no bill, no due date, nothing left, or a due date that has passed.
     */
    public record IhqSavings(double monthly, int months, LocalDate due, double remaining) {}

    public static IhqSavings ihqSavings(IhqProgress progress, String dueDate, LocalDate today) {
        LocalDate due = parseDate(dueDate);
        double remaining = Money.cents(progress.remaining());
        if (due == null || !Money.positive(remaining) || due.isBefore(today)) return new IhqSavings(remaining, 0, due, remaining);
        // A part of a month counts as one, so the last amount is set aside before the bill is due, never after.
        long months = java.time.temporal.ChronoUnit.MONTHS.between(today, due);
        if (today.plusMonths(months).isBefore(due) || months == 0) months++;
        // Rounded up to the cent, so the amounts never add up to less than the bill.
        return new IhqSavings(Math.ceil(remaining / months * 100 - 1e-6) / 100, (int) months, due, remaining);
    }

    /** The kind of purchase its description suggests, for one that isn't charged to a chair's budget. */
    static String purposeCategory(String purpose) {
        String text = purpose == null ? "" : purpose.toLowerCase(Locale.ROOT);
        if (containsAny(text, "fire", "flood", "gas leak", "water leak", "electrical hazard",
                "safety", "injury", "emergency", "urgent repair", "broken pipe")) return "Safety or emergency repair";
        if (containsAny(text, "insurance", "permit", "license", "licence", "compliance",
                "tax", "legal", "required fee", "ihq", "headquarters")) return "Required fee";
        if (containsAny(text, "utility", "utilities", "rent", "venue", "maintenance", "repair",
                "equipment", "supplies", "plumbing", "roof", "heating", "cooling", "software")) return "Chapter operations";
        if (containsAny(text, "fundraiser", "fundraising", "ticket sales", "merchandise",
                "advertising", "sponsorship", "revenue", "sales campaign")) return "Fundraising";
        if (containsAny(text, "party", "social", "banquet", "decoration", "decor", "gift",
                "swag", "shirt", "entertainment", "recreational", "optional trip", "retreat")) return "Social or optional";
        return "Other";
    }

    private static boolean containsAny(String value, String... phrases) {
        for (String phrase : phrases) {
            if (value.contains(phrase)) return true;
        }
        return false;
    }

    private static LocalDate parseDate(String value) {
        if (value == null || value.length() < 10) return null;
        try {
            return LocalDate.parse(value.substring(0, 10));
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
