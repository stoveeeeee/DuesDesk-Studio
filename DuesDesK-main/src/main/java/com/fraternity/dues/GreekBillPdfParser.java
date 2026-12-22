package com.fraternity.dues;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Reads GreekBill's "Member Roster - Billing View" PDF. A PDF has no rows or columns, only words at positions, so each
 * word is placed by where it is printed: the header gives the columns (they keep their place on later pages) and every
 * balance in the Total Balance column marks a row. Long names and statuses wrap onto two lines around their row.
 *
 * <p>Nothing is guessed. When a row has no Member ID, an ID has no row, or the balances don't add up to the report's
 * own total, the whole file is refused, because one misplaced word could put a balance on the wrong member.
 */
public final class GreekBillPdfParser {

    private static final int MAX_PAGES = 300;
    private static final String MONEY = "\\(?-?\\$?-?[\\d,]*\\.\\d{2}\\)?";
    private static final String UNCHANGED = " Nothing was changed.";

    /** The report as a header row followed by member rows, like a CSV. {@code total} is the report's own total, or null. */
    public record Table(List<List<String>> records, Double total) {}

    private record Word(String text, double left, double right, double y, double size) {
        double middle() { return (left + right) / 2; }
    }

    private static final class Row {
        final Word anchor;
        final Map<Integer, List<Word>> cells = new HashMap<>();
        boolean total;
        Row(Word anchor) { this.anchor = anchor; }
    }

    private GreekBillPdfParser() {}

    public static boolean isPdf(byte[] bytes) {
        return bytes != null && new String(bytes, 0, Math.min(bytes.length, 1024), java.nio.charset.StandardCharsets.ISO_8859_1).contains("%PDF-");
    }

    public static Table parse(byte[] bytes) {
        List<List<Word>> pages;
        try (PDDocument document = Loader.loadPDF(bytes)) {
            if (document.getNumberOfPages() > MAX_PAGES) throw refused("That PDF has more than " + MAX_PAGES + " pages.");
            pages = new WordReader().read(document);
        } catch (org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException e) {
            throw refused("That PDF is locked with a password. Export it from GreekBill again without one.");
        } catch (IOException e) {
            throw refused("That PDF is damaged and can't be read. Download it from GreekBill again.");
        }
        if (pages.stream().allMatch(List::isEmpty)) {
            throw refused("That PDF is a picture with no text in it, so its balances can't be read. Use the PDF GreekBill makes, not a scan or a photo.");
        }

        List<Word> header = List.of();
        List<Double> lefts = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        int idColumn = -1;
        int balanceColumn = -1;
        List<Row> rows = new ArrayList<>();
        int ids = 0;
        for (List<Word> page : pages) {
            List<Word> band = headerBand(page);
            if (labels.isEmpty()) {
                if (band.isEmpty()) continue;
                header = band;
                readColumns(header, lefts, labels);
                idColumn = labels.indexOf("Member ID");
                balanceColumn = labels.indexOf("Total Balance");
                if (idColumn < 0 || balanceColumn < 0 || !labels.contains("Last Name") || !labels.contains("First Name")) throw notTheReport();
            }
            // Titles above the header, and the notes at the end of the report, aren't rows.
            double top = band.isEmpty() ? Double.NEGATIVE_INFINITY : band.stream().mapToDouble(Word::y).max().orElseThrow();
            List<Word> body = withoutNotes(page.stream().filter(word -> word.y() > top + 0.1).toList());
            List<Row> pageRows = new ArrayList<>();
            for (Word word : body) {
                if (column(word, lefts) == balanceColumn && word.text().matches(MONEY)) pageRows.add(new Row(word));
            }
            for (Word word : body) {
                int column = column(word, lefts);
                Row row = pageRows.stream().min(Comparator.comparingDouble(item -> Math.abs(item.anchor.y() - word.y()))).orElse(null);
                if (row == null || Math.abs(row.anchor.y() - word.y()) > 3 * word.size()) {
                    if (column == idColumn && word.text().matches("\\d{4,}")) throw unreadable();
                    continue;
                }
                if (word.text().equalsIgnoreCase("Total:")) row.total = true;
                else row.cells.computeIfAbsent(column, key -> new ArrayList<>()).add(word);
                if (column == idColumn && word.text().matches("\\d{4,}")) ids++;
            }
            rows.addAll(pageRows);
        }
        if (labels.isEmpty()) throw notTheReport();

        List<List<String>> records = new ArrayList<>();
        records.add(labels);
        Double total = null;
        double sum = 0;
        for (Row row : rows) {
            double balance = GreekBillCsvParser.signedMoney(row.anchor.text());
            if (row.total) {
                total = balance;
                continue;
            }
            List<String> record = new ArrayList<>();
            for (int column = 0; column < labels.size(); column++) record.add(text(row.cells.getOrDefault(column, List.of())));
            if (!record.get(idColumn).matches("\\d{4,}")) throw unreadable();
            if (record.get(labels.indexOf("Last Name")).isBlank() && record.get(labels.indexOf("First Name")).isBlank()) throw unreadable();
            sum += balance;
            records.add(record);
        }
        if (records.size() == 1) throw refused("DuesDesk found no members in that PDF.");
        if (ids != records.size() - 1) throw unreadable();
        if (total != null && Math.abs(Money.cents(sum) - total) >= Money.HALF_CENT) {
            throw refused(String.format(Locale.US, "The balances DuesDesk read add up to $%,.2f, but the report's total is $%,.2f. "
                    + "Import GreekBill's CSV export instead.", sum, total));
        }
        return new Table(records, total);
    }

    /** The words around "Status", "Last" and "First": a header label is one line in the middle of the band, or two around it. */
    private static List<Word> headerBand(List<Word> page) {
        for (Word status : page) {
            if (!status.text().equalsIgnoreCase("Status")) continue;
            List<Word> band = page.stream().filter(word -> Math.abs(word.y() - status.y()) <= 2 * status.size()).toList();
            if (List.of("last", "first", "balance").stream().allMatch(label -> band.stream().anyMatch(word -> word.text().equalsIgnoreCase(label)))) return band;
        }
        return List.of();
    }

    private static void readColumns(List<Word> header, List<Double> lefts, List<String> labels) {
        List<Word> ordered = header.stream().sorted(Comparator.comparingDouble(Word::left)).toList();
        List<Word> column = new ArrayList<>();
        double right = 0;
        for (Word word : ordered) {
            if (!column.isEmpty() && word.left() > right + word.size()) {
                lefts.add(column.getFirst().left());
                labels.add(text(column));
                column.clear();
                right = 0;
            }
            column.add(word);
            right = Math.max(right, word.right());
        }
        if (!column.isEmpty()) {
            lefts.add(column.getFirst().left());
            labels.add(text(column));
        }
    }

    private static List<Word> withoutNotes(List<Word> words) {
        TreeMap<Double, List<Word>> lines = new TreeMap<>();
        for (Word word : words) {
            Double near = lines.floorKey(word.y() + 0.5);
            lines.computeIfAbsent(near != null && word.y() - near < 1 ? near : (Double) word.y(), key -> new ArrayList<>()).add(word);
        }
        double end = Double.POSITIVE_INFINITY;
        for (Map.Entry<Double, List<Word>> line : lines.entrySet()) {
            String text = text(line.getValue()).toLowerCase(Locale.ROOT);
            if (text.contains("exported on:") || text.contains("exported by:") || text.contains("greekbill, inc")) {
                end = line.getKey();
                break;
            }
        }
        double last = end;
        return words.stream().filter(word -> word.y() < last - 0.6).toList();
    }

    /** The column whose space holds the middle of the word: text starts at the column's edge, and amounts are centred in it. */
    private static int column(Word word, List<Double> lefts) {
        int column = 0;
        while (column + 1 < lefts.size() && word.middle() >= lefts.get(column + 1) - word.size() / 2) column++;
        return column;
    }

    /** Words in reading order. A line that ends in a hyphen runs straight on: "Smith-" and "Jones" is one name. */
    private static String text(List<Word> words) {
        StringBuilder text = new StringBuilder();
        Word previous = null;
        for (Word word : words.stream().sorted(Comparator.comparingDouble((Word item) -> Math.round(item.y())).thenComparingDouble(Word::left)).toList()) {
            boolean wrapped = previous != null && Math.abs(previous.y() - word.y()) > 1 && previous.text().endsWith("-");
            if (previous != null && !wrapped) text.append(' ');
            text.append(word.text());
            previous = word;
        }
        return text.toString();
    }

    private static IllegalArgumentException refused(String message) { return new IllegalArgumentException(message + UNCHANGED); }

    private static IllegalArgumentException notTheReport() {
        return refused("That PDF isn't GreekBill's Member Roster billing view. In GreekBill, open the member roster, choose the billing view and export that.");
    }

    private static IllegalArgumentException unreadable() {
        return refused("DuesDesk couldn't match every balance in that PDF to a member, so none were used. Import GreekBill's CSV export instead.");
    }

    /** Collects the words on each page with where they are printed, in points from the top left. */
    private static final class WordReader extends PDFTextStripper {
        private final List<List<Word>> pages = new ArrayList<>();
        private final List<TextPosition> letters = new ArrayList<>();

        List<List<Word>> read(PDDocument document) throws IOException {
            for (int page = 1; page <= document.getNumberOfPages(); page++) {
                letters.clear();
                setStartPage(page);
                setEndPage(page);
                getText(document);
                pages.add(words());
            }
            return pages;
        }

        @Override protected void processTextPosition(TextPosition letter) { letters.add(letter); }

        private List<Word> words() {
            List<TextPosition> ordered = letters.stream().sorted(Comparator.comparingDouble((TextPosition letter) -> Math.round(letter.getYDirAdj() * 2))
                    .thenComparingDouble(TextPosition::getXDirAdj)).toList();
            List<Word> words = new ArrayList<>();
            StringBuilder text = new StringBuilder();
            double left = 0, right = 0, y = 0, size = 0;
            for (TextPosition letter : ordered) {
                String value = letter.getUnicode() == null ? "" : letter.getUnicode();
                // The printed height. GreekBill shrinks the page, and the font's own size doesn't show that.
                double letterSize = Math.max(1, Math.abs(letter.getYScale()));
                boolean blank = value.isBlank();
                if (!text.isEmpty() && (blank || Math.abs(letter.getYDirAdj() - y) > 1 || letter.getXDirAdj() > right + 0.2 * letterSize
                        || letter.getXDirAdj() < left)) {
                    words.add(new Word(text.toString(), left, right, y, size));
                    text.setLength(0);
                }
                if (blank) continue;
                if (text.isEmpty()) {
                    left = letter.getXDirAdj();
                    y = letter.getYDirAdj();
                    size = letterSize;
                }
                text.append(value);
                right = letter.getXDirAdj() + letter.getWidthDirAdj();
            }
            if (!text.isEmpty()) words.add(new Word(text.toString(), left, right, y, size));
            return words;
        }
    }
}
