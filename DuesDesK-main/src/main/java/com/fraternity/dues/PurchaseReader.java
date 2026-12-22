package com.fraternity.dues;

import com.fraternity.dues.FinancialSnapshotService.Purchase;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Finds the purchase in a sentence such as "Can we spend $850 on rush shirts from the Social budget?". */
final class PurchaseReader {
    static final String SOMETHING = "this";
    private static final String AMOUNT = "\\$?\\s?\\d[\\d,]*(?:\\.\\d{1,2})?(?:\\s?(?:k|grand))?(?:\\s(?:dollars|bucks))?";
    private static final Pattern BUYING = Pattern.compile("\\b(?:spend|spending|buy|buying|afford|purchase|purchasing|pay\\s(?:for|to)|paying\\sfor|get|getting|order|ordering|book|booking|drop|rent|renting|hire|swing|cover|costs?|costing|replace|fix)\\b");
    /** Money coming in, or an amount that is not a price. */
    private static final Pattern INCOME = Pattern.compile("\\b(?:pays|paid|collect(?:s|ed)?|raise[sd]?|brings?|brought|owes?|owed|comes?\\sin|came\\sin|deposit(?:s|ed)?)\\b|\\bpay(?!\\s(?:for|to))\\b");
    private static final Pattern SPENT_ON = Pattern.compile("(?:\\b(?:spend|spending|drop|afford)\\s)?" + "(?<price>" + AMOUNT + ")\\s+(?:on|for|to\\s(?:get|buy|fix|replace|rent|book|hire|cover))\\s+(?<item>.+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern BOUGHT_FOR = Pattern.compile("\\b(?:buy|buying|get|getting|order|ordering|book|booking|rent|renting|hire|replace|fix|afford|purchase|pay\\sfor)\\s+(?<item>.+?),?\\s+(?:for|at|(?:that|which)\\scosts?|costing|if\\s(?:it|they|it's|they're)(?:\\scosts?)?)\\s+(?:about\\s|around\\s)?(?<price>" + AMOUNT + ")", Pattern.CASE_INSENSITIVE);
    private static final Pattern PRICED = Pattern.compile("\\b(?:a|an|the|this|that|our|some)\\s+(?<price>" + AMOUNT + ")\\s+(?<item>\\p{L}.+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern SMALL = Pattern.compile("\\b(?:spend|afford|drop|for)\\s+(\\d{1,2}(?:\\.\\d{2})?)(?=\\s+(?:on|for|dollars|bucks))", Pattern.CASE_INSENSITIVE);
    private static final Pattern EACH = Pattern.compile("(?:\\b(?:at|for)\\s)?(" + AMOUNT + ")\\s?(?:each\\b|apiece\\b|per\\s(?!month|week|year|semester)\\p{L}+|(?:a|/)\\s?(?:person|head|piece|guy|shirt|ticket|plate|unit)\\b)", Pattern.CASE_INSENSITIVE);
    private static final Pattern MANY = Pattern.compile("\\b(\\d{1,4})\\s(?!dollars|bucks|days?\\b|weeks?\\b|months?\\b)\\p{L}+(?:\\s(?!at\\b|for\\b|from\\b|by\\b|soon\\b|that\\b)\\p{L}+)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILLER = Pattern.compile("(?i)^(?:it|that|this|them|these|those|one|instead|now|today|the same|everything|all of it)\\b.*|^(?:mon|tues|wednes|thurs|fri|satur|sun)day\\b.*");

    private PurchaseReader() {}

    /** The purchase this message asks about, or null when it has none of its own (a follow-up, or no price). */
    static Purchase read(String message, Purchase current, Collection<ChairBudget> budgets) {
        String text = message.replace('’', '\'').replaceAll("\\s+", " ").strip();
        String lower = text.toLowerCase(Locale.ROOT);
        List<Double> amounts = AdvisorGuard.amounts(text);
        if (amounts.isEmpty()) {
            Matcher small = SMALL.matcher(text);
            if (!small.find()) return null;
            amounts = List.of(Double.parseDouble(small.group(1)));
        }
        if (INCOME.matcher(lower).find()) return null;
        Each each = each(text);
        if (each != null) {
            // "40 shirts at $12 each": the total is what counts, and DuesDesk works it out.
            if (each.count() == 0) return null;
            return new Purchase(Money.cents(each.count() * each.price()), each.item(), urgency(lower), budget(lower, budgets));
        }
        Found found = found(text);
        String item = found == null ? null : found.item();
        // "What about $600?" is about the purchase already on the table.
        if (item == null && (current != null || !BUYING.matcher(lower).find())) return null;
        return new Purchase(found == null ? amounts.getFirst() : found.price(), item == null ? SOMETHING : item, urgency(lower), budget(lower, budgets));
    }

    /** True for "can we get new couches?": something to buy, but no price yet. */
    static boolean needsPrice(String message) {
        String lower = message.toLowerCase(Locale.ROOT).replace('’', '\'');
        return Pattern.compile("\\b(?:can|could|should) (?:we|i)(?: even)? (?:buy|afford|get|order|book|rent|hire|replace|pay for)\\b").matcher(lower).find()
                && AdvisorGuard.amounts(message).isEmpty();
    }

    /** True for "$12 a shirt": a price for one, without how many. */
    static boolean needsTotal(String message) {
        Each each = each(message.replaceAll("\\s+", " ").strip());
        return each != null && each.count() == 0;
    }

    private record Found(double price, String item) {}
    private record Each(int count, String item, double price) {}

    private static Each each(String text) {
        Matcher price = EACH.matcher(text);
        if (!price.find()) return null;
        List<Double> amount = AdvisorGuard.amounts("$" + price.group(1).replace("$", "").strip());
        if (amount.isEmpty()) return null;
        Matcher many = MANY.matcher(text.substring(0, price.start()) + " " + text.substring(price.end()));
        return many.find() ? new Each(Integer.parseInt(many.group(1)), many.group().strip(), amount.getFirst()) : new Each(0, "", amount.getFirst());
    }

    private static Found found(String text) {
        for (Pattern pattern : List.of(BOUGHT_FOR, SPENT_ON, PRICED)) {
            Matcher found = pattern.matcher(text);
            if (!found.find()) continue;
            String item = found.group("item").split("[?!;\\n]|\\.(?:\\s|$)|,\\s| - ")[0]
                    .replaceFirst("(?i)\\s+(?:out of|from|using|under|with)\\s+(?:the\\s)?[\\p{L}& ]{2,40}\\s(?:budget|money|chair)\\b.*$", "")
                    .replaceFirst("(?i)\\s+(?:right now|asap|today|tomorrow|tonight|soon|this week|next week|this weekend|this month|next month|this semester|before\\s.*|by\\s(?:the\\s)?\\p{L}*\\s?\\d.*|and still\\s.*|ok(?:ay)?|fine|worth it|doable|too much|a good idea|reasonable|or\\s(?:should|do|is)\\s.*)$", "")
                    .strip();
            if (item.isEmpty() || FILLER.matcher(item).matches()) continue;
            List<Double> price = AdvisorGuard.amounts("$" + found.group("price").replace("$", "").strip());
            if (!price.isEmpty()) return new Found(price.getFirst(), item.length() > 160 ? item.substring(0, 160).strip() : item);
        }
        return null;
    }

    private static String urgency(String lower) {
        if (lower.matches("(?s).*\\bemergency\\b.*")) return "emergency";
        if (lower.matches("(?s).*\\b(?:urgent|urgently|asap|right now|today|tonight)\\b.*")) return "urgent";
        return lower.matches("(?s).*\\b(?:soon|tomorrow|this week|this weekend|next week)\\b.*") ? "soon" : "routine";
    }

    /** The chair's budget it should come out of, when the message says so. */
    private static String budget(String lower, Collection<ChairBudget> budgets) {
        for (ChairBudget budget : budgets) {
            String name = budget.getChairName() == null ? "" : Pattern.quote(budget.getChairName().toLowerCase(Locale.ROOT).strip());
            if (!name.isEmpty() && Pattern.compile("(?<!\\p{L})" + name + "(?:'s)?\\s(?:budget|money|chair)\\b|\\b(?:out of|from|using|under)\\s(?:the\\s)?" + name + "(?!\\p{L})").matcher(lower).find()) return budget.getId();
        }
        return null;
    }
}
