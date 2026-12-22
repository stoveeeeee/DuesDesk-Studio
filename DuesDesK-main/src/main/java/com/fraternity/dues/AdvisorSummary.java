package com.fraternity.dues;

import com.fraternity.dues.FinancialSnapshotService.ChairBudgetLine;
import com.fraternity.dues.FinancialSnapshotService.IhqBill;
import com.fraternity.dues.FinancialSnapshotService.Outcome;
import com.fraternity.dues.FinancialSnapshotService.OutsideSplit;
import com.fraternity.dues.FinancialSnapshotService.ProposedPurchase;
import com.fraternity.dues.FinancialSnapshotService.Scenarios;
import com.fraternity.dues.FinancialSnapshotService.Snapshot;
import com.fraternity.dues.FinancialSnapshotService.Waiting;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.fraternity.dues.FinancialSnapshotService.FITS;
import static com.fraternity.dues.FinancialSnapshotService.TOO_MUCH;
import static com.fraternity.dues.FinancialSnapshotService.money;

/** DuesDesk's own answers from the same snapshot the AI gets, for when no AI is connected or it can't be reached. */
final class AdvisorSummary {
    static final String SPLIT = "What if we split this with another group?";
    static final String WAIT = "How does it look if we wait 2 weeks?";
    static final String OVERDUE = "How many overdue guys need to pay first?";
    static final String IHQ = "Where do we stand on the IHQ bill?";

    private AdvisorSummary() {}

    static List<String> followUps(Snapshot snapshot) {
        List<String> questions = new ArrayList<>();
        if (snapshot.proposedPurchase() != null) questions.addAll(List.of(splitQuestion(snapshot), WAIT));
        if (snapshot.overdueDues().memberCount() > 0) questions.add(snapshot.proposedPurchase() != null ? OVERDUE : "How much is overdue?");
        if (snapshot.proposedPurchase() == null && !snapshot.chairBudgets().isEmpty()) questions.add("How are the chair budgets doing?");
        if (questions.size() < 3 && snapshot.ihqBill() != null) questions.add(IHQ);
        return questions;
    }

    /** A purchase on one chair's budget can be shared with another chair's; anything else, with another group. */
    private static String splitQuestion(Snapshot snapshot) {
        ProposedPurchase buy = snapshot.proposedPurchase();
        if (buy.verdict().equals(TOO_MUCH) || snapshot.chairBudgets().stream().noneMatch(line -> line.category().equals(buy.category()))) return SPLIT;
        return snapshot.chairBudgets().stream().filter(line -> !line.category().equals(buy.category()) && !line.category().startsWith("Budget ")
                        && line.remaining() >= snapshot.scenarios().halfEach())
                .max(java.util.Comparator.comparingDouble(ChairBudgetLine::remaining)).map(line -> "What if we split this with " + line.category() + "?").orElse(SPLIT);
    }

    /** The answer to "Should we spend it?". */
    static String purchase(Snapshot snapshot) {
        ProposedPurchase buy = snapshot.proposedPurchase();
        Scenarios more = snapshot.scenarios();
        String item = money(buy.amount()) + (buy.description().equals(PurchaseReader.SOMETHING) ? "" : " for " + inSentence(buy.description()));
        double left = buy.availableAfterPurchase();
        ChairBudgetLine budget = snapshot.chairBudgets().stream().filter(line -> line.category().equals(buy.category()) && line.allocated() > 0).findFirst().orElse(null);
        double over = budget == null ? 0 : Money.cents(buy.amount() - budget.remaining());

        StringBuilder text = new StringBuilder();
        if (buy.verdict().equals(FITS)) {
            text.append("Yeah, you can swing ").append(item).append(". You'd still have ").append(money(left)).append(" free after ").append(obligations(snapshot)).append('.');
        } else if (!buy.verdict().equals(TOO_MUCH)) {
            text.append("You can, but ").append(Money.positive(over) ? "it blows the " + buy.category() + " budget by " + money(over) : "it's tight").append(". ")
                    .append(capital(item)).append(" leaves ").append(money(left)).append(" free after ").append(obligations(snapshot)).append('.');
        } else if (snapshot.availableToSpend() < 0) {
            text.append("Not right now. You're already ").append(money(-snapshot.availableToSpend())).append(" short on ").append(obligations(snapshot))
                    .append(", and ").append(item).append(" would make that ").append(money(more.shortBy())).append('.');
        } else if (buy.postPurchaseBalance() < 0) {
            text.append("No, the money isn't there. You have ").append(money(snapshot.cashOnHand())).append(" on hand, and this is ").append(item).append('.');
        } else {
            text.append("I'd hold off. ").append(capital(item)).append(" would leave you ").append(money(more.shortBy())).append(" short on ")
                    .append(obligations(snapshot)).append('.');
        }

        text.append("\n\n").append(standing(snapshot));
        if (buy.verdict().equals(TOO_MUCH)) {
            text.append("\n\n").append(whoHasToPay(snapshot));
            if ("emergency".equals(buy.urgency())) text.append(" If this is a real safety problem, pay only for the fix that can't wait, and get your exec board to sign off first.");
            else if (!"routine".equals(buy.urgency())) text.append(" Ask the vendor for a later date or a smaller deposit while you collect.");
        } else if (Money.positive(snapshot.scheduledInflows().next14Days())) {
            text.append("\n\nAnother ").append(money(snapshot.scheduledInflows().next14Days()))
                    .append(" in plan payments is due in the next 2 weeks. Don't count on it until it lands.");
        }
        return text.toString();
    }

    /** An answer to a typed question, by the subject it names. */
    static String followUp(Snapshot snapshot, String question) {
        String text = question.toLowerCase(Locale.ROOT);
        ProposedPurchase buy = snapshot.proposedPurchase();
        Scenarios more = snapshot.scenarios();
        if (PurchaseReader.needsTotal(question)) return "How many? Tell me the count or the total price and I'll check.";
        if (PurchaseReader.needsPrice(question)) return "What does it cost? Tell me the price, like “Can we spend $500 on it?”, and I'll check.";
        if (snapshot.otherAmountsAsked() != null) {
            List<String> answers = new ArrayList<>();
            for (Outcome other : snapshot.otherAmountsAsked()) answers.add(outcome(other, snapshot));
            return String.join("\n\n", answers);
        }
        if (more != null && has(text, "split", "half", "share", "go in with", "ways")) return split(snapshot, text);
        if (more != null && has(text, "wait", "later", "hold off", "next month", "week")) {
            boolean month = has(text, "month", "30 day", "4 week", "four week");
            Waiting wait = month ? more.ifYouWait30Days() : more.ifYouWait14Days();
            String when = month ? "30 days" : "2 weeks";
            if (buy.verdict().equals(FITS)) return "You don't have to wait. It already fits." + (Money.positive(wait.expectedInstallments())
                    ? "\n\nIf you do, " + money(wait.expectedInstallments()) + " in plan payments is due over the next " + when + ", which would leave you "
                    + leftover(wait.availableAfterPurchase()) + " after buying it." : "");
            if (!Money.positive(wait.expectedInstallments())) return "Waiting " + when + " doesn't change anything by itself. No plan payments are due before then.";
            return (wait.verdict().equals(TOO_MUCH) ? "Still short. " : wait.verdict().equals(FITS) ? "Better. " : "It gets you there, barely. ")
                    + money(wait.expectedInstallments()) + " in plan payments is due over the next " + when + ". If everyone pays on time, this purchase would leave you "
                    + leftover(wait.availableAfterPurchase()) + ".\n\nThat's money you're owed, not money you have, so check again once it lands.";
        }
        if (has(text, "overdue", "owe", "late", "pay first", "past due", "collect", "behind", "guys")) {
            return more == null ? overdue(snapshot) : !Money.positive(more.shortBy())
                    ? "Nobody has to. " + money(buy.amount()) + " already fits.\n\n" + overdue(snapshot) : whoHasToPay(snapshot) + "\n\n" + overdue(snapshot);
        }
        if (has(text, "ihq", "headquarters", "national")) return ihq(snapshot);
        for (ChairBudgetLine line : snapshot.chairBudgets()) {
            if (line.category().length() > 2 && text.contains(line.category().toLowerCase(Locale.ROOT))) return budget(line);
        }
        if (has(text, "budget", "chair")) {
            List<ChairBudgetLine> set = snapshot.chairBudgets().stream().filter(line -> line.allocated() > 0).toList();
            if (set.isEmpty()) return "No chair budgets are set yet. Add them under Finance, then Chair Budgets.";
            ChairBudgetLine most = set.stream().max(java.util.Comparator.comparingDouble(ChairBudgetLine::remaining)).orElseThrow();
            ChairBudgetLine least = set.stream().min(java.util.Comparator.comparingDouble(ChairBudgetLine::remaining)).orElseThrow();
            return most == least ? budget(most) : budget(most) + "\n\n" + budget(least);
        }
        if (has(text, "cash", "how much", "afford", "spend", "money", "balance", "have")) return standing(snapshot);
        return standing(snapshot) + "\n\nOffline, I can answer about a purchase, splitting it, waiting, overdue dues, the IHQ bill and chair budgets.";
    }

    private static String split(Snapshot snapshot, String text) {
        Scenarios more = snapshot.scenarios();
        for (int i = 0; i < snapshot.chairBudgets().size(); i++) {
            ChairBudgetLine line = snapshot.chairBudgets().get(i);
            if (line.category().length() < 3 || !text.contains(line.category().toLowerCase(Locale.ROOT)) || line.category().equals(snapshot.proposedPurchase().category())) continue;
            double after = more.chairBudgets().get(i).remainingIfItPaysHalf();
            return "It helps the budgets, not the bank account. Half is " + money(more.halfEach()) + ", which leaves " + line.category() + " "
                    + (after < 0 ? money(-after) + " over budget" : money(after) + " to work with") + ".\n\nThe chapter still pays the full "
                    + money(snapshot.proposedPurchase().amount()) + ", so you'd still end up " + leftover(snapshot.proposedPurchase().availableAfterPurchase()) + ".";
        }
        int ways = has(text, "3 way", "three way", "third") ? 3 : has(text, "4 way", "four way", "quarter") ? 4 : 2;
        OutsideSplit share = more.splitWithAnotherGroup().get(ways - 2);
        return (share.verdict().equals(TOO_MUCH) ? "Not enough. " : share.verdict().equals(FITS) ? "That works. " : "That gets you there, but it's tight. ")
                + "Split " + ways + " ways with another group, your share is " + money(share.chapterShare()) + ". That leaves you " + leftover(share.availableAfterPurchase())
                + ".\n\nGet their " + (ways == 2 ? "half" : "share") + " in writing before you put down a deposit.";
    }

    private static String outcome(Outcome other, Snapshot snapshot) {
        return (other.verdict().equals(TOO_MUCH) ? money(other.amount()) + " doesn't fit. It" : other.verdict().equals(FITS) ? money(other.amount()) + " works. It"
                : money(other.amount()) + " fits, but it's tight. It") + " would leave you " + leftover(other.availableAfterPurchase()) + " after " + obligations(snapshot) + ".";
    }

    private static String standing(Snapshot snapshot) {
        StringBuilder text = new StringBuilder("You have ").append(money(snapshot.cashOnHand())).append(" on hand.");
        IhqBill ihq = snapshot.ihqBill();
        boolean owesIhq = ihq != null && Money.positive(ihq.remaining());
        if (owesIhq) text.append(' ').append(money(ihq.remaining())).append(" still has to go to IHQ").append(due(ihq)).append('.');
        if (Money.positive(snapshot.otherBillsScheduled())) {
            text.append(' ').append(money(snapshot.otherBillsScheduled())).append(owesIhq ? " more is spoken for by other bills." : " is spoken for by upcoming bills.");
        }
        return text.append(snapshot.availableToSpend() < 0 ? " That puts you " + money(-snapshot.availableToSpend()) + " short before you buy anything."
                : " That leaves " + money(snapshot.availableToSpend()) + " you can spend.").toString();
    }

    private static String whoHasToPay(Snapshot snapshot) {
        int late = snapshot.overdueDues().memberCount();
        if (late == 0) return "Nobody is overdue, so there's no late money to chase. You'd need a cheaper option or another source.";
        Integer needed = snapshot.scenarios().overdueMembersNeeded();
        String owe = late == 1 ? "1 overdue member owes " : late + " overdue members owe ";
        owe += money(snapshot.overdueDues().total()) + (late == 1 ? "" : " between them");
        if (needed == null) return owe + ". Even if every one of them paid today, you'd still be short.";
        return owe + ". " + (needed == 1 ? "If the biggest balance got paid" : "If the " + needed + " biggest balances got paid") + ", you could cover this.";
    }

    private static String overdue(Snapshot snapshot) {
        int late = snapshot.overdueDues().memberCount();
        return (late == 0 ? "Nobody is overdue right now." : late + (late == 1 ? " member is" : " members are") + " overdue, for "
                + money(snapshot.overdueDues().total()) + " in total.") + " Your collection rate is " + percent(snapshot.overdueDues().collectionRatePercent()) + ".";
    }

    private static String ihq(Snapshot snapshot) {
        IhqBill ihq = snapshot.ihqBill();
        if (ihq == null) return "No IHQ bill is set. Add the amount and due date on the Dues page, and I'll keep that money set aside.";
        if (!Money.positive(ihq.remaining())) return "You're done. The full " + money(ihq.total()) + " has been sent to IHQ.";
        return "You still have " + money(ihq.remaining()) + " to send to IHQ" + due(ihq) + ".\n\nDues collected so far cover " + money(ihq.coveredByDuesCollected()) + " of the "
                + money(ihq.total()) + " bill. " + (snapshot.cashOnHand() >= ihq.remaining() ? "You have the cash for it, so keep it untouched."
                : "You only have " + money(snapshot.cashOnHand()) + " on hand, so that comes before anything new.");
    }

    private static String budget(ChairBudgetLine line) {
        return line.remaining() < 0 ? line.category() + " is " + money(-line.remaining()) + " over its " + money(line.allocated()) + " budget."
                : line.category() + " has " + money(line.remaining()) + " left of its " + money(line.allocated()) + " budget.";
    }

    private static String due(IhqBill ihq) {
        if (ihq.dueDate() == null) return "";
        long days = ihq.daysUntilDue();
        return " by " + PaymentPlans.shortDate(LocalDate.parse(ihq.dueDate()), LocalDate.now())
                + (days < 0 ? ", which has already passed" : days == 0 ? ", which is today" : days == 1 ? ", which is tomorrow" : " (" + days + " days)");
    }

    /** What the money is needed for first. */
    private static String obligations(Snapshot snapshot) {
        boolean ihq = snapshot.ihqBill() != null && Money.positive(snapshot.ihqBill().remaining());
        boolean bills = Money.positive(snapshot.otherBillsScheduled());
        return ihq && bills ? "your bills and the IHQ money" : ihq ? "the IHQ money" : bills ? "your upcoming bills" : "it";
    }

    private static String leftover(double left) {
        return left < 0 ? money(-left) + " short" : money(left) + " free";
    }

    static String percent(double value) {
        return (value == Math.rint(value) ? String.format(Locale.US, "%.0f", value) : String.format(Locale.US, "%.1f", value)) + "%";
    }

    private static final Pattern FIRST = Pattern.compile("^(\\p{Lu})(?=\\p{Ll}|\\s)");

    /** "Rush shirts." reads "rush shirts" in the middle of a sentence; "DJ" stays as it is. */
    private static String inSentence(String description) {
        String text = description.strip().replaceAll("[.!?\\s]+$", "");
        Matcher first = FIRST.matcher(text);
        return first.find() ? first.group(1).toLowerCase(Locale.ROOT) + text.substring(1) : text;
    }

    private static String capital(String text) {
        return text.isEmpty() ? text : text.substring(0, 1).toUpperCase(Locale.ROOT) + text.substring(1);
    }

    private static boolean has(String text, String... words) {
        for (String word : words) if (Pattern.compile("(?<!\\p{L})" + Pattern.quote(word)).matcher(text).find()) return true;
        return false;
    }
}
