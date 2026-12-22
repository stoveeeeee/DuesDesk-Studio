package com.fraternity.dues;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Takes the people out of anything typed before it leaves this computer: every name DuesDesk knows (members, alumni,
 * residents, payers and ticket buyers), and any email, phone number, @handle, link or ID number.
 */
final class NameScrubber {
    static final String PERSON = "a member";
    static final String REMOVED = "[removed]";

    private static final Pattern CONTACT = Pattern.compile("(?iu)\\S+@\\S+\\.\\S+|(?<!\\S)@[\\w.-]+|https?://\\S+|www\\.\\S+");
    private static final Pattern PHONE = Pattern.compile("(?<![\\d$.,])(?:\\+?\\d{1,3}[\\s.-]?)?\\(?\\d{3}\\)?[\\s.-]?\\d{3}[\\s.-]\\d{4}(?!\\d)|(?<![\\d$.,])\\d{3}[.-]\\d{4}(?!\\d)|(?<![\\d$.,])\\+?\\d{7,}(?!\\d)");
    private static final Pattern WORD = Pattern.compile("\\p{L}[\\p{L}\\p{M}]*(?:['’](?!s\\b)\\p{L}+)*");
    /** Names that are also everyday words here. They count as a name only where they are written like one. */
    private static final Set<String> EVERYDAY = new HashSet<>(List.of(("will bill mark grant chase may drew rich art page case price cash rent hall house field young long "
            + "white brown green black gray king best rose summer autumn hunter hope faith grace joy miles lane wood woods stone banks rivers park parks rush "
            + "day week love good little small short sharp early guy dean major judge pledge cook baker mason porter turner walker fisher frank earnest rob pat "
            + "gene jack sandy rusty chip buck penny max sue don van ford chance trip skip cliff clay forest holly ivy april june august social church north "
            + "west east south winter winters spring bush marsh pool ball bell booth event power sales fair noble so do go an la le de da al bo jo ty ed my "
            + "van von der den del of the and or to in on is it at be we he me us no as by if up am pm ma pa jr sr ii iii iv").split(" ")));
    /** After "Will" or "Rush" at the start of a sentence, these show it is somebody rather than the everyday word. */
    private static final Set<String> AFTER_NAME = Set.of("owes", "owe", "owed", "paid", "pays", "pay", "is", "isnt", "was", "has", "hasnt", "had", "said", "says", "wants", "wanted",
            "needs", "can", "cant", "still", "didnt", "doesnt", "should", "and", "or", "never", "already", "just", "also", "asked", "covered", "bought", "ordered", "fronted");
    /** A word before "Bill" or "House" that shows it is a thing. */
    private static final Set<String> BEFORE_THING = Set.of("the", "a", "an", "our", "this", "that", "ihq", "my", "your", "each", "every", "one", "chapter");

    private final Set<String> parts = new HashSet<>();
    private final Set<String> pairs = new HashSet<>();
    private final String chapter;

    NameScrubber(Collection<String> names, String chapter) {
        for (String name : names) {
            if (name == null) continue;
            List<String> words = new ArrayList<>();
            Matcher word = WORD.matcher(name);
            while (word.find()) words.add(plain(word.group()));
            for (int i = 0; i < words.size(); i++) {
                if (words.get(i).length() > 1) parts.add(words.get(i));
                for (int j = 0; j < words.size(); j++) if (i != j) pairs.add(words.get(i) + " " + words.get(j));
            }
        }
        this.chapter = chapter == null || chapter.strip().length() < 3 ? null : chapter.strip();
    }

    static NameScrubber of(Store store) {
        List<String> names = new ArrayList<>();
        for (Member member : store.getMembersIncludingArchived()) {
            names.add(member.getName());
            names.addAll(member.getRecognizedPayerAliases());
        }
        for (Resident resident : store.getResidents()) names.add(resident.getName());
        for (PresaleCampaign event : store.getPresaleCampaigns()) {
            if (event.getSales() != null) for (PresaleSale sale : event.getSales()) names.add(sale.getBuyerName());
        }
        return new NameScrubber(names, store.getSettings().getChapterName());
    }

    /** What someone wrote, in the same words but without the people in it. */
    String text(String written) {
        return scrub(written, false);
    }

    /** A budget's or category's own name, such as "House" or "Social (a member)". */
    String label(String written) {
        return scrub(written, true);
    }

    private String scrub(String written, boolean label) {
        if (written == null || written.isBlank()) return "";
        String value = Normalizer.normalize(written, Normalizer.Form.NFC).replaceAll("[\\p{Cntrl}\\p{Cf}]", " ").strip();
        value = CONTACT.matcher(value).replaceAll(REMOVED);
        value = PHONE.matcher(value).replaceAll(REMOVED);
        if (chapter != null) value = Pattern.compile("(?iu)(?<!\\p{L})" + Pattern.quote(chapter) + "(?!\\p{L})").matcher(value).replaceAll("our chapter");

        List<int[]> words = new ArrayList<>();
        Matcher finder = WORD.matcher(value);
        while (finder.find()) words.add(new int[]{finder.start(), finder.end()});
        List<String> plain = new ArrayList<>();
        for (int[] word : words) plain.add(plain(value.substring(word[0], word[1])));
        boolean shouting = value.equals(value.toUpperCase(Locale.ROOT));
        boolean[] name = new boolean[words.size()];
        for (int i = 0; i < words.size(); i++) {
            String word = plain.get(i);
            if (!parts.contains(word)) continue;
            if (!EVERYDAY.contains(word) && word.length() > 2) { name[i] = true; continue; }
            if (label || shouting || !Character.isUpperCase(value.charAt(words.get(i)[0]))) continue;
            boolean starts = i == 0 || value.substring(words.get(i - 1)[1], words.get(i)[0]).matches("(?s).*[.!?:\\n\"“(].*");
            String next = i + 1 < words.size() ? plain.get(i + 1) : "";
            boolean owns = value.substring(words.get(i)[1]).matches("(?s)['’]s\\b.*");
            name[i] = starts ? owns || AFTER_NAME.contains(next)
                    : !BEFORE_THING.contains(plain.get(i - 1));
        }
        for (int i = 0; i + 1 < words.size(); i++) {
            // The two halves of one person's name, next to each other, are that person however they are written.
            if (value.substring(words.get(i)[1], words.get(i + 1)[0]).matches("[\\s,.-]{1,3}") && pairs.contains(plain.get(i) + " " + plain.get(i + 1))) {
                name[i] = name[i + 1] = true;
            }
        }
        // The initial in "Alex J. Smith".
        for (int i = 1; i + 1 < words.size(); i++) if (plain.get(i).length() == 1 && name[i - 1] && name[i + 1]) name[i] = true;
        StringBuilder result = new StringBuilder();
        int at = 0;
        for (int i = 0; i < words.size(); i++) {
            if (!name[i]) continue;
            result.append(value, at, words.get(i)[0]).append(PERSON);
            // "Alex J. Smith" and "Smith, Alex" are one person.
            while (i + 1 < words.size() && name[i + 1] && value.substring(words.get(i)[1], words.get(i + 1)[0]).matches("\\.?\\s+|\\s*,\\s*|-")) i++;
            at = words.get(i)[1];
        }
        return result.append(value.substring(at)).toString().replaceAll("[ \\t]{2,}", " ").strip();
    }

    private static String plain(String word) {
        return Normalizer.normalize(word, Normalizer.Form.NFD).replaceAll("[\\p{M}'’]", "").toLowerCase(Locale.ROOT);
    }
}
