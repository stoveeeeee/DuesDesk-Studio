package com.fraternity.dues;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks an AI answer against the snapshot it was given: every dollar amount, percentage, head count, number of days and
 * day of the month must be in there, or in what the treasurer typed. An answer that fails is never shown.
 */
final class AdvisorGuard {
    private static final Pattern NUMBER = Pattern.compile("(?<![\\w.])(\\d[\\d,]*(?:\\.\\d+)?)(?:\\s?(k)\\b)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern MONEY = Pattern.compile("\\$\\s?(\\d[\\d,]*(?:\\.\\d+)?)(?:\\s?(k|m|thousand|grand|million)\\b)?|(?<![\\d.,$])(\\d[\\d,]*(?:\\.\\d+)?)(?:\\s?(k|grand|thousand))?\\s(?:dollars|bucks)\\b|(?<![\\d.,$])(\\d[\\d,]*(?:\\.\\d+)?)\\s?(k|grand)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PERCENT = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s?(?:%|percent\\b)", Pattern.CASE_INSENSITIVE);
    private static final String COUNT = "(\\d+|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve)";
    private static final Pattern PEOPLE = Pattern.compile("(?<![$\\d.,])\\b" + COUNT + "\\s(?:(?:of|the|your|those|other|more|overdue|late|delinquent|biggest|largest|past-due)\\s){0,3}(?:members?|guys?|brothers?|people|dudes?|balances)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DAYS = Pattern.compile("(?<![$\\d.,])\\b" + COUNT + "[\\s-](days?|weeks?)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern DAY_OF_MONTH = Pattern.compile("\\b(\\d{1,2})(?:st|nd|rd|th)\\b|\\b(?:jan|feb|mar|apr|may|jun|jul|aug|sept?|oct|nov|dec)[a-z]*\\.?\\s(\\d{1,2})\\b(?!,?\\d)", Pattern.CASE_INSENSITIVE);
    private static final Map<String, Integer> WORDS = Map.ofEntries(Map.entry("two", 2), Map.entry("three", 3), Map.entry("four", 4), Map.entry("five", 5),
            Map.entry("six", 6), Map.entry("seven", 7), Map.entry("eight", 8), Map.entry("nine", 9), Map.entry("ten", 10), Map.entry("eleven", 11), Map.entry("twelve", 12));

    private final Set<Double> amounts = new TreeSet<>();
    private final Set<Double> percents = new TreeSet<>();
    private final Set<Double> people = new TreeSet<>();
    private final Set<Double> days = new TreeSet<>(Set.of(7.0, 14.0, 28.0, 30.0));
    private final Set<Integer> monthDays = new TreeSet<>();

    /** {@code typed} is what the treasurer wrote in this conversation: repeating their own figure is fine. */
    AdvisorGuard(JsonNode snapshot, List<String> typed) {
        collect("", snapshot);
        for (String text : typed) {
            Matcher number = NUMBER.matcher(text);
            while (number.find()) {
                double value = value(number.group(1)) * (number.group(2) == null ? 1 : 1000);
                for (Set<Double> known : List.of(amounts, percents, people, days)) known.add(value);
            }
            Matcher day = DAY_OF_MONTH.matcher(text);
            while (day.find()) monthDays.add(Integer.parseInt(day.group(1) != null ? day.group(1) : day.group(2)));
        }
    }

    private void collect(String field, JsonNode node) {
        if (node.isNumber()) {
            Set<Double> known = switch (field) {
                case "collectionRatePercent" -> percents;
                case "memberCount", "overdueMembersNeeded" -> people;
                case "daysUntilDue" -> days;
                case "ways" -> null;
                default -> amounts;
            };
            if (known != null) known.add(Math.abs(node.asDouble()));
        }
        else if (node.isTextual() && node.asText().matches("\\d{4}-\\d{2}-\\d{2}")) monthDays.add(LocalDate.parse(node.asText()).getDayOfMonth());
        else if (node.isTextual()) {
            // A budget or purchase can have a number in its name, such as "Formal 2027".
            Matcher number = NUMBER.matcher(node.asText());
            while (number.find()) amounts.add(value(number.group(1)));
        }
        if (node.isObject()) node.fields().forEachRemaining(item -> collect(item.getKey(), item.getValue()));
        else node.forEach(item -> collect(field, item));
    }

    /** The figures in {@code text} that are not in the snapshot. */
    List<String> unknown(String text) {
        List<String> found = new ArrayList<>();
        Matcher money = MONEY.matcher(text);
        while (money.find()) {
            int at = money.group(1) != null ? 1 : money.group(3) != null ? 3 : 5;
            if (!isMoney(money.group(at), money.group(at + 1))) found.add(money.group().strip());
        }
        Matcher percent = PERCENT.matcher(text);
        while (percent.find()) if (!isRounded(percents, percent.group(1))) found.add(percent.group().strip());
        Matcher people = PEOPLE.matcher(text);
        while (people.find()) if (!this.people.contains(count(people.group(1)))) found.add(people.group().strip());
        Matcher days = DAYS.matcher(text);
        while (days.find()) {
            double count = count(days.group(1)) * (days.group(2).toLowerCase(Locale.ROOT).startsWith("week") ? 7 : 1);
            if (!this.days.contains(count)) found.add(days.group().strip());
        }
        Matcher date = DAY_OF_MONTH.matcher(text);
        while (date.find()) if (!monthDays.contains(Integer.parseInt(date.group(1) != null ? date.group(1) : date.group(2)))) found.add(date.group().strip());
        return found;
    }

    private boolean isMoney(String written, String unit) {
        if (unit == null) return isRounded(amounts, written);
        double scale = unit.toLowerCase(Locale.ROOT).startsWith("m") ? 1_000_000 : 1000;
        int decimals = written.contains(".") ? written.length() - written.indexOf('.') - 1 : 0;
        // "$12k" stands for anything that rounds to it.
        double step = scale / Math.pow(10, decimals);
        double value = value(written) * scale;
        return amounts.stream().anyMatch(amount -> Math.abs(amount - value) <= step / 2);
    }

    /** The exact figure, or the figure without its cents. */
    private static boolean isRounded(Set<Double> known, String written) {
        double value = value(written);
        boolean whole = !written.contains(".");
        return known.stream().anyMatch(amount -> Math.abs(amount - value) < Money.HALF_CENT
                || whole && (Math.round(amount) == value || Math.floor(amount) == value));
    }

    private static double value(String written) {
        try {
            return Double.parseDouble(written.replace(",", ""));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static double count(String written) {
        Integer word = WORDS.get(written.toLowerCase(Locale.ROOT));
        return word != null ? word : value(written);
    }

    private static final Pattern ASKED = Pattern.compile("(\\$)?\\s?(?<![\\w.,])(\\d[\\d,]*(?:\\.\\d{1,2})?)(?:\\s?(k|grand)\\b)?(?!\\d)(?!\\s?(?:%|percent|st\\b|nd\\b|rd\\b|th\\b|days?\\b|weeks?\\b|months?\\b|ways?\\b|people\\b|guys?\\b|members?\\b|brothers?\\b|am\\b|pm\\b|[:/-]\\d))",
            Pattern.CASE_INSENSITIVE);

    /** The amounts of money in a question such as "what about $600, or 1.2k?". */
    static List<Double> amounts(String question) {
        List<Double> amounts = new ArrayList<>();
        Matcher asked = ASKED.matcher(question);
        while (asked.find()) {
            double amount = value(asked.group(2)) * (asked.group(3) == null ? 1 : 1000);
            boolean money = asked.group(1) != null || asked.group(3) != null;
            // A bare small number or a year is rarely a price.
            if (!money && (amount < 25 || amount >= 2000 && amount < 2100 && !asked.group(2).contains(","))) continue;
            if (amount > 0 && amount <= FinancialSnapshotService.LARGEST) amounts.add(Money.cents(amount));
        }
        return amounts;
    }
}
