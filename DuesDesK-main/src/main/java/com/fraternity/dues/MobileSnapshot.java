package com.fraternity.dues;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * What a linked phone shows, in the shape of {@code web/lib/sync/types.ts}. Every figure comes from the same place as on
 * the desktop's pages, in whole cents. Phone numbers, email addresses and payment history are not part of it.
 */
public record MobileSnapshot(String updatedAt, Summary summary, List<Person> members, List<Plan> paymentPlans,
                             List<Clearance> socialClearance, List<Budget> chairBudgets) {
    private static final long MOST_CENTS = 1_000_000_000_00L;

    public record Summary(String chapterName, long cashOnHandCents, long overdueCents, Ihq ihq) {}
    public record Ihq(long totalCents, long collectedCents, String dueDate) {}
    public record Person(String id, String name, String status, long balanceCents, long overdueCents) {}
    public record Installment(String id, String dueDate, long amountCents, long paidCents, boolean overdue) {}
    public record Plan(String id, String memberId, String cadence, List<Installment> installments) {}
    public record Clearance(String memberId, boolean cleared) {}
    public record Budget(String id, String name, long capCents, long spentCents) {}

    static MobileSnapshot of(Store store, Instant now, LocalDate today) {
        synchronized (store) { // One moment: no change can land between two of the figures.
            List<Member> members = store.getMembers();
            AppSettings settings = store.getSettings();
            List<Person> people = members.stream().map(member -> new Person(member.getId(), text(member.getName(), 200, "Unnamed member"),
                    member.getMembershipStatus(), owed(member.getTotalOwed()), owed(member.getPastDueBalance()))).toList();
            SpendingAdvisor.IhqProgress ihq = Finances.ihqProgress(store);
            Summary summary = new Summary(text(settings.getChapterName(), 120, ""), cents(Finances.cashOnHand(store)),
                    people.stream().mapToLong(Person::overdueCents).sum(),
                    ihq.bill() <= 0 ? null : new Ihq(owed(ihq.bill()), owed(ihq.paidOff()), day(settings.getIhqDueDate())));
            return new MobileSnapshot(now.toString(), summary, people,
                    members.stream().filter(member -> !PaymentPlans.unpaid(member).isEmpty()).map(member -> plan(member, today)).toList(),
                    members.stream().map(member -> new Clearance(member.getId(), store.isSociallyCleared(member))).toList(),
                    store.getChairBudgets().stream().map(chair -> new Budget(chair.getId(), text(chair.getChairName(), 120, "Unnamed chair"),
                            owed(chair.getBudgetCap()), owed(chair.getSpent()))).toList());
        }
    }

    private static Plan plan(Member member, LocalDate today) {
        PaymentPlan saved = member.getPaymentPlan();
        return new Plan(saved == null || saved.getId() == null ? "plan-" + member.getId() : saved.getId(), member.getId(), PaymentPlans.cadence(member).label(),
                PaymentPlans.current(member).stream().filter(item -> item.getId() != null && day(item.getDueDate()) != null)
                        .map(item -> new Installment(item.getId(), item.getDueDate(), owed(item.getAmount()), owed(item.getPaidAmount()),
                                PaymentPlans.isOverdue(member, item, today))).toList());
    }

    private static long cents(double amount) {
        return Math.clamp(Math.round(amount * 100), -MOST_CENTS, MOST_CENTS);
    }

    /** An amount the phone never shows below zero. */
    private static long owed(double amount) {
        return Math.max(0, cents(amount));
    }

    private static String text(String value, int max, String blank) {
        String text = value == null || value.isBlank() ? blank : value.strip();
        return text.length() > max ? text.substring(0, max) : text;
    }

    private static String day(String value) {
        try {
            return value == null || value.isBlank() ? null : LocalDate.parse(value).toString();
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
