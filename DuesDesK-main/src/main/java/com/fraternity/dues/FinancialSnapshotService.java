package com.fraternity.dues;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Every figure the financial advisor may use, worked out here from {@link Finances} so it matches the other pages.
 * The snapshot is the only thing about the chapter's books that leaves this computer. It holds totals and counts, never
 * a person: free text (what a purchase is for, a budget's name) goes through {@link NameScrubber} first.
 */
@Service
public class FinancialSnapshotService {
    static final double LARGEST = 10_000_000;
    /** A purchase that leaves less than this part of the cash is called tight. */
    private static final double TIGHT = 0.10;

    /** What someone asks about. {@code budgetId} may be blank. */
    public record Purchase(double amount, String purpose, String urgency, String budgetId) {}

    /** {@code remaining} is what still has to be sent to headquarters; dues that cover it stay in the account until then. */
    public record IhqBill(double total, double remaining, double coveredByDuesCollected, String dueDate, Long daysUntilDue) {}

    public record ScheduledInflows(double next14Days, double next30Days) {}

    public record OverdueDues(double total, int memberCount, double collectionRatePercent) {}

    public record ChairBudgetLine(String category, double allocated, double spent, double remaining) {}

    /** {@code availableAfterPurchase} is what is left once the IHQ bill and the other bills are covered too. */
    public record ProposedPurchase(double amount, String category, String description, String urgency, double postPurchaseBalance,
                                   boolean leavesEnoughForIhq, double availableAfterPurchase, String verdict) {}

    /** One amount against the same books. {@code overdueMembersNeeded} is null when even all of them would not cover it. */
    public record Outcome(double amount, double postPurchaseBalance, double availableAfterPurchase, boolean leavesEnoughForIhq,
                          String verdict, double shortBy, Integer overdueMembersNeeded) {}

    public record OutsideSplit(int ways, double chapterShare, double postPurchaseBalance, double availableAfterPurchase, String verdict) {}

    public record BudgetEffect(String category, double remainingIfItPaysAll, double remainingIfItPaysHalf) {}

    public record Waiting(double expectedInstallments, double availableAfterPurchase, String verdict) {}

    /** Answers to the usual follow-up questions, so nobody has to calculate them later. */
    public record Scenarios(double shortBy, Integer overdueMembersNeeded, List<OutsideSplit> splitWithAnotherGroup, double halfEach,
                            List<BudgetEffect> chairBudgets, Waiting ifYouWait14Days, Waiting ifYouWait30Days) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Snapshot(String asOf, double cashOnHand, @JsonInclude(JsonInclude.Include.ALWAYS) IhqBill ihqBill, double otherBillsScheduled,
                           double availableToSpend, ScheduledInflows scheduledInflows, OverdueDues overdueDues,
                           List<ChairBudgetLine> chairBudgets, ProposedPurchase proposedPurchase, Scenarios scenarios, List<Outcome> otherAmountsAsked) {}

    static final String FITS = "fits", TIGHT_FIT = "tight", TOO_MUCH = "does not fit";

    private final Store store;

    public FinancialSnapshotService(Store store) {
        this.store = store;
    }

    /** What is wrong with a purchase someone typed, or null. */
    String problem(Purchase purchase) {
        if (!Double.isFinite(purchase.amount()) || purchase.amount() < 0.01 || purchase.amount() > LARGEST) return "Enter an expense amount greater than zero.";
        if (purchase.purpose() == null || purchase.purpose().isBlank() || purchase.purpose().length() > 160) return "Describe the purchase in 1 to 160 characters.";
        if (!List.of("routine", "soon", "urgent", "emergency").contains(purchase.urgency())) return "Choose a valid urgency level.";
        return null;
    }

    /** {@code purchase} and {@code otherAmounts} (from a follow-up such as "what about $600?") may be null or empty. */
    public Snapshot build(Purchase purchase, Collection<Double> otherAmounts, LocalDate today) {
        synchronized (store) {
            store.processRecurringBills(today);
            return new Books(today).snapshot(purchase, otherAmounts == null ? List.of() : otherAmounts);
        }
    }

    /** The chapter's figures on one day. */
    private final class Books {
        final LocalDate today;
        final NameScrubber scrubber = NameScrubber.of(store);
        final double cash;
        final double available;
        final double otherBills;
        /** Bills that go out before the IHQ bill does, so they use its money first. */
        final double billsBeforeIhq;
        final IhqBill ihq;
        final ScheduledInflows inflows;
        final OverdueDues overdue;
        final List<Double> balances;
        final List<ChairBudget> budgets = store.getChairBudgets();

        Books(LocalDate today) {
            this.today = today;
            List<Member> members = store.getMembers();
            FinancialOverviewService.FinancialSnapshot page = new FinancialOverviewService(store).snapshot(today);
            cash = page.overallCash();
            available = page.spendableCash();
            List<Finances.Bill> bills = Finances.upcomingBills(store, today);
            List<Finances.Bill> toIhq = bills.stream().filter(Finances.Bill::headquarters).toList();
            double listed = Money.cents(toIhq.stream().mapToDouble(Finances.Bill::amount).sum());
            double owedToIhq = Money.cents(page.ihqReserved() + listed);
            otherBills = Money.cents(page.scheduledFees() - listed);
            SpendingAdvisor.IhqProgress progress = Finances.ihqProgress(store);
            LocalDate due = Finances.day(store.getSettings().getIhqDueDate());
            if (due == null && !toIhq.isEmpty()) due = toIhq.getFirst().due();
            LocalDate ihqDue = due;
            ihq = progress.bill() > 0 || owedToIhq > 0
                    ? new IhqBill(Money.cents(Math.max(progress.bill(), owedToIhq)), owedToIhq, progress.paidOff(), due == null ? null : due.toString(),
                            due == null ? null : ChronoUnit.DAYS.between(today, due)) : null;
            billsBeforeIhq = Money.cents(bills.stream().filter(bill -> !bill.headquarters() && (ihqDue == null || !bill.due().isAfter(ihqDue)))
                    .mapToDouble(Finances.Bill::amount).sum());
            double two = 0, month = 0;
            for (PaymentPlans.Due item : PaymentPlans.due(members, today)) {
                if (item.overdue()) continue;
                long days = ChronoUnit.DAYS.between(today, item.date());
                if (days <= 14) two += item.amount();
                if (days <= 30) month += item.amount();
            }
            inflows = new ScheduledInflows(Money.cents(two), Money.cents(month));
            balances = members.stream().map(Member::getPastDueBalance).filter(Money::positive).sorted(Comparator.reverseOrder()).toList();
            overdue = new OverdueDues(Money.cents(balances.stream().mapToDouble(Double::doubleValue).sum()), balances.size(),
                    Math.round(Finances.collectionRate(members) * 10) / 10.0);
        }

        Snapshot snapshot(Purchase purchase, Collection<Double> otherAmounts) {
            List<ChairBudgetLine> lines = new ArrayList<>();
            for (int i = 0; i < budgets.size(); i++) {
                ChairBudget budget = budgets.get(i);
                lines.add(new ChairBudgetLine(category(i), budget.getBudgetCap(), budget.getSpent(), budget.getRemaining()));
            }
            List<Outcome> others = otherAmounts.stream().distinct().limit(3).map(this::outcome).toList();
            return new Snapshot(today.toString(), cash, ihq, otherBills, available, inflows, overdue, lines,
                    purchase == null ? null : proposed(purchase), purchase == null ? null : scenarios(purchase.amount()), others.isEmpty() ? null : others);
        }

        private String category(int index) {
            String name = scrubber.label(budgets.get(index).getChairName());
            return name.isBlank() || name.equals(NameScrubber.PERSON) || name.equals(NameScrubber.REMOVED) ? "Budget " + (index + 1) : name;
        }

        private ProposedPurchase proposed(Purchase purchase) {
            Outcome outcome = outcome(purchase.amount());
            String category = SpendingAdvisor.purposeCategory(purchase.purpose());
            String verdict = outcome.verdict();
            for (int i = 0; i < budgets.size(); i++) {
                ChairBudget budget = budgets.get(i);
                if (!budget.getId().equals(purchase.budgetId())) continue;
                category = category(i);
                // The cash can be there while the chair's own budget is not.
                if (verdict.equals(FITS) && budget.getBudgetCap() > 0 && Money.cents(budget.getRemaining() - purchase.amount()) < 0) verdict = TIGHT_FIT;
            }
            return new ProposedPurchase(outcome.amount(), category, scrubber.text(purchase.purpose()), purchase.urgency(),
                    outcome.postPurchaseBalance(), outcome.leavesEnoughForIhq(), outcome.availableAfterPurchase(), verdict);
        }

        private Outcome outcome(double typed) {
            double amount = Money.cents(typed);
            double after = Money.cents(cash - amount);
            double left = Money.cents(available - amount);
            boolean ihqSafe = ihq == null || !Money.positive(ihq.remaining()) || Money.cents(after - billsBeforeIhq - ihq.remaining()) >= 0;
            double shortBy = Math.max(0, -left) + 0.0;
            return new Outcome(amount, after, left, ihqSafe, verdict(left), shortBy, overdueMembersNeeded(shortBy));
        }

        private String verdict(double left) {
            return left < 0 ? TOO_MUCH : left < Money.cents(cash * TIGHT) ? TIGHT_FIT : FITS;
        }

        /** The fewest overdue members whose balances cover the gap, starting with the largest. */
        private Integer overdueMembersNeeded(double shortBy) {
            double found = 0;
            int count = 0;
            for (double balance : balances) {
                if (Money.cents(found) >= shortBy) break;
                found += balance;
                count++;
            }
            return Money.cents(found) >= shortBy ? (Integer) count : null;
        }

        private Scenarios scenarios(double amount) {
            List<OutsideSplit> splits = new ArrayList<>();
            for (int ways = 2; ways <= 4; ways++) {
                // Rounded up to the cent, so the shares never add up to less than the price.
                Outcome share = outcome(share(amount, ways));
                splits.add(new OutsideSplit(ways, share.amount(), share.postPurchaseBalance(), share.availableAfterPurchase(), share.verdict()));
            }
            List<BudgetEffect> effects = new ArrayList<>();
            for (int i = 0; i < budgets.size(); i++) {
                double remaining = budgets.get(i).getRemaining();
                effects.add(new BudgetEffect(category(i), Money.cents(remaining - amount), Money.cents(remaining - share(amount, 2))));
            }
            Outcome now = outcome(amount);
            return new Scenarios(now.shortBy(), now.overdueMembersNeeded(), splits, share(amount, 2), effects,
                    waiting(now, inflows.next14Days()), waiting(now, inflows.next30Days()));
        }

        private Waiting waiting(Outcome now, double expected) {
            double left = Money.cents(now.availableAfterPurchase() + expected);
            return new Waiting(expected, left, verdict(left));
        }
    }

    private static double share(double amount, int ways) {
        return Math.ceil(Money.cents(amount) / ways * 100 - 1e-6) / 100;
    }

    /** "$850", "$1,234.56", "-$20". */
    static String money(double value) {
        double cents = Money.cents(Math.abs(value));
        return (value <= -Money.HALF_CENT ? "-$" : "$") + String.format(Locale.US, cents == Math.rint(cents) ? "%,.0f" : "%,.2f", cents);
    }
}
