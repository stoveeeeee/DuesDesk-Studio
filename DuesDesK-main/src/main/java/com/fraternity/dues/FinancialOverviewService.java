package com.fraternity.dues;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;

/** Cash and near-term obligation calculations shown above the Financial Overview spending calculator. */
public class FinancialOverviewService {
    public record FinancialSnapshot(
            double overallCash,
            double upcomingBillFees,
            double recurringBillFees,
            double scheduledFees,
            double ihqReserved,
            double spendableCash,
            double duesMissingFromCash,
            double scheduledDuesNextWeek,
            LocalDate asOf,
            LocalDate scheduledDuesThrough,
            long pendingTransactions) {}

    private final Store store;

    public FinancialOverviewService(Store store) {
        this.store = store;
    }

    public FinancialSnapshot snapshot(LocalDate today) {
        List<Member> activeMembers = store.getMembers();
        double overallCash = Finances.cashOnHand(store);

        List<Finances.Bill> bills = Finances.upcomingBills(store, today);
        double upcomingBillFees = Money.cents(bills.stream().filter(bill -> !bill.recurring()).mapToDouble(Finances.Bill::amount).sum());
        double recurringBillFees = Money.cents(bills.stream().filter(Finances.Bill::recurring).mapToDouble(Finances.Bill::amount).sum());
        double scheduledFees = Money.cents(upcomingBillFees + recurringBillFees);
        double ihqReserved = Finances.reservedForHeadquarters(store, bills);
        double spendableCash = Money.cents(overallCash - scheduledFees - ihqReserved);
        double scheduledDues = scheduledDuesBetween(activeMembers, today, today.plusDays(7));
        long pendingTransactions = store.getFlowEntries().stream()
                .filter(entry -> "PENDING".equals(entry.getReconciliationStatus()) && entry.getAmount() > 0).count();

        return new FinancialSnapshot(overallCash, upcomingBillFees, recurringBillFees, scheduledFees,
                ihqReserved, spendableCash, Finances.duesMissingFromCash(store), scheduledDues, today, today.plusDays(7), pendingTransactions);
    }

    private static double scheduledDuesBetween(List<Member> members, LocalDate from, LocalDate through) {
        double total = 0;
        for (Member member : members) {
            for (PaymentInstallment installment : PaymentPlans.collectible(member)) {
                LocalDate due = parseDate(installment.getDueDate());
                if (due != null && !due.isBefore(from) && !due.isAfter(through)) {
                    total += installment.getRemainingAmount();
                }
            }
        }
        return Money.cents(total);
    }

    private static LocalDate parseDate(String value) {
        if (value == null) return null;
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
