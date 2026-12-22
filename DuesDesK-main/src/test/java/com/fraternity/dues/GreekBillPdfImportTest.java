package com.fraternity.dues;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.util.Matrix;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** GreekBill's PDF roster, drawn the way GreekBill draws it but with made-up people, and the review that follows it. */
class GreekBillPdfImportTest {

    private static final double[] LEFTS = {57, 101, 145, 189, 233, 300, 344, 397, 441, 485, 529};
    private static final String[] HEADER = {"Last Name", "First Name", "Member ID", "Status", "Member Type", "Pending Charge", "Payment Plan",
            "Current|Balance", "Total Balance", "Secondary|User", "Auto|Payment"};

    @TempDir Path folder;

    private record Person(String last, String first, String id, String status, String type, String balance) {}

    private static final List<Person> PEOPLE = List.of(
            new Person("ABBOTT", "NOAH", "1000001", "Member", "Member", "$1,234.56"),
            new Person("BRANDT-|WHITFIELD", "OWEN", "1000002", "Member", "Member", "($50.00)"),
            new Person("MCADAMS", "LIAM", "1000003", "Alum/Non-|member", "Graduated/|Alumni", "$0.00"),
            new Person("O'DELL", "SEAN", "1000004", "Alum/Non-|member", "Resigned/|Expelled", "$75.10"),
            new Person("REYES", "MARCO", "1000005", "Member", "Member", "$200.00"),
            new Person("REYES", "MARCO", "1000006", "Member", "Abroad", "$300.00"));

    /** {@code perPage} rows go on each page; only the first page has the header, as in GreekBill's file. */
    static byte[] pdf(List<Person> people, String total, int perPage) {
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            PDPageContentStream page = null;
            double y = 0;
            for (int i = 0; i <= people.size(); i++) {
                if (i % perPage == 0 && i < people.size()) {
                    if (page != null) page.close();
                    PDPage sheet = new PDPage(PDRectangle.A4);
                    document.addPage(sheet);
                    page = new PDPageContentStream(document, sheet);
                    if (i == 0) {
                        write(page, font, 260, 35, "Organization : Example Chapter", 6);
                        write(page, font, 268, 52, "Member Roster Billing View", 5);
                        for (int c = 0; c < HEADER.length; c++) cell(page, font, LEFTS[c], 69.5, HEADER[c]);
                    }
                    y = i == 0 ? 85 : 40;
                }
                if (i == people.size()) {
                    write(page, font, LEFTS[0], y, "Total:", 4.5);
                    write(page, font, 312, y, "$0.00", 4.5);
                    write(page, font, 408, y, total, 4.5);
                    write(page, font, 452, y, total, 4.5);
                    write(page, font, 57, y + 14, "Exported on: 12/22/2026", 4.5);
                    write(page, font, 57, y + 20, "Exported by: Example Person", 4.5);
                    write(page, font, 280, y + 26, "GreekBill, Inc. 1000 Example Street", 4.5);
                    page.close();
                    break;
                }
                Person p = people.get(i);
                String[] cells = {p.last(), p.first(), p.id(), p.status(), p.type()};
                for (int c = 0; c < cells.length; c++) cell(page, font, LEFTS[c], y, cells[c]);
                write(page, font, 312, y, "$0.00", 4.5);
                write(page, font, 350, y, "No", 4.5);
                write(page, font, 405, y, p.balance(), 4.5);
                write(page, font, 449, y, p.balance(), 4.5);
                write(page, font, 531, y, "No", 4.5);
                y += 12;
            }
            document.save(out);
            return out.toByteArray();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void cell(PDPageContentStream page, PDType1Font font, double x, double y, String text) throws java.io.IOException {
        String[] lines = text.split("\\|");
        if (lines.length == 1) write(page, font, x, y, text, 4.5);
        else for (int i = 0; i < 2; i++) write(page, font, x, y - 3 + 6 * i, lines[i], 4.5);
    }

    /** The page is scaled down, so the font's own size is not the size it is printed at. */
    private static void write(PDPageContentStream page, PDType1Font font, double x, double y, String text, double size) throws java.io.IOException {
        page.beginText();
        page.setFont(font, (float) (size / .3));
        page.setTextMatrix(new Matrix(.3f, 0, 0, .3f, (float) x, (float) (PDRectangle.A4.getHeight() - y)));
        page.showText(text);
        page.endText();
    }

    private static byte[] standard() { return pdf(PEOPLE, "$1,759.66", 4); }

    private Store open() {
        Store store = new Store();
        ReflectionTestUtils.setField(store, "DATA_FILE", folder.resolve("store.json").toString());
        store.init();
        return store;
    }

    private static Member member(String id, String name, double owed) {
        return new Member(id, name, "555-0100", owed, 0, 0, owed > 0 ? "Payment Plan" : "Paid in Full", "Never", false);
    }

    private static GreekBillImportService.Item item(GreekBillImportService.Review review, String greekBillId) {
        return review.items().stream().filter(item -> item.greekBillId().equals(greekBillId)).findFirst().orElseThrow();
    }

    private static GreekBillImportService.Decision update(GreekBillImportService.Item item, String memberId, String how, double expected) {
        return new GreekBillImportService.Decision(item.row(), "update", memberId, how, expected, false, false);
    }

    @Test
    void everyRowIsReadFromBothPages() {
        GreekBillCsvParser.Roster roster = GreekBillCsvParser.read(standard());
        assertEquals(1759.66, roster.total());
        assertEquals(List.of("Noah Abbott", "Owen Brandt-Whitfield", "Liam McAdams", "Sean O'Dell", "Marco Reyes", "Marco Reyes"),
                roster.rows().stream().map(GreekBillCsvParser.Row::name).toList());
        assertEquals(List.of(1234.56, -50.0, 0.0, 75.10, 200.0, 300.0), roster.rows().stream().map(GreekBillCsvParser.Row::balance).toList());
        assertEquals(List.of("Member", "Member", "Alumni", "Inactive", "Member", "Member"), roster.rows().stream().map(GreekBillCsvParser.Row::roster).toList());
        assertEquals("1000006", roster.rows().getLast().greekBillId());
        assertNull(roster.rows().getFirst().phone(), "the PDF has no phone numbers, so none may be cleared");
        assertNull(roster.rows().getFirst().pastDue());
    }

    @Test
    void aFileThatDoesNotAddUpOrIsAnotherReportIsRefused() {
        assertRefused(pdf(PEOPLE, "$1,900.00", 4), "add up");
        List<Person> noId = new ArrayList<>(PEOPLE);
        noId.set(2, new Person("MCADAMS", "LIAM", "", "Member", "Member", "$0.00"));
        assertRefused(pdf(noId, "$1,759.66", 4), "couldn't match every balance");
        List<Person> noBalance = new ArrayList<>(PEOPLE);
        noBalance.set(2, new Person("MCADAMS", "LIAM", "1000003", "Member", "Member", ""));
        assertRefused(pdf(noBalance, "$1,759.66", 4), "couldn't match every balance");
        byte[] cut = java.util.Arrays.copyOf(standard(), 600);
        assertThrows(IllegalArgumentException.class, () -> GreekBillCsvParser.read(cut));
        List<Person> twice = new ArrayList<>(PEOPLE);
        twice.set(5, new Person("REYES", "MARCO", "1000005", "Member", "Member", "$300.00"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new GreekBillImportService(open()).open("a.pdf", pdf(twice, "$1,759.66", 4)))
                .getMessage().contains("twice"));
    }

    private static void assertRefused(byte[] file, String words) {
        String message = assertThrows(IllegalArgumentException.class, () -> GreekBillCsvParser.read(file)).getMessage();
        assertTrue(message.contains(words) && message.contains("Nothing was changed."), message);
    }

    @Test
    void theReviewSaysWhoChangesAndAsksWhenItCannotTell() {
        Store store = open();
        store.addMember(member("noah", "Abbott, Noah", 1000));
        store.addMember(member("owen", "Owen Brandt Whitfield", 0));
        store.addMember(member("liam", "Liam McAdams", 0));
        store.addMember(member("sean", "Shawn O'Dell", 75.10));
        store.addMember(member("marco", "Marco Reyes", 200));
        store.addMember(member("other", "Zed Other", 40));
        GreekBillImportService imports = new GreekBillImportService(store);
        GreekBillImportService.Review review = imports.review(imports.open("roster.pdf", standard()));

        assertEquals(6, review.accounts());
        assertTrue(review.totalChecked());
        assertEquals("noah", item(review, "1000001").memberId());
        assertEquals(234.56, item(review, "1000001").getChange());
        assertTrue(item(review, "1000001").ticked());
        assertEquals(-50, item(review, "1000002").after());
        assertEquals("Alumni", item(review, "1000003").roster(), "a different roster is offered");
        assertFalse(item(review, "1000003").ticked(), "but never ticked for them");
        for (String twin : List.of("1000004", "1000005", "1000006")) assertEquals("ASK", item(review, twin).state(), twin);
        assertEquals("sean", item(review, "1000004").candidates().getFirst().id());
        assertEquals(List.of("Zed Other"), review.missing().stream().map(Member::getName).toList());
        assertEquals(1000, store.getMembers().getFirst().getTotalOwed(), "reading the file changes nothing");
    }

    @Test
    void onlyTickedAccountsChangeAndTheBooksShowWhy() {
        Store store = open();
        Member noah = member("noah", "Noah Abbott", 1500);
        noah.setPaymentHistory(new ArrayList<>(List.of(new PaymentRecord("2026-09-01", 100, "Cash", "old"))));
        noah.setEmail("noah@example.com");
        store.addMember(noah);
        store.addMember(member("owen", "Owen Brandt-Whitfield", 0));
        store.addMember(member("one", "Marco Reyes", 100));
        store.addMember(member("two", "Marco Reyes", 500));
        double cash = Finances.cashOnHand(store);
        GreekBillImportService imports = new GreekBillImportService(store);
        String token = imports.open("roster.pdf", standard());
        GreekBillImportService.Review review = imports.review(token);
        Store.GreekBillResult result = imports.apply(token, List.of(
                update(item(review, "1000001"), "noah", "payment", 1500),
                update(item(review, "1000002"), "owen", "adjust", 0),
                update(item(review, "1000005"), "one", "charge", 100),
                update(item(review, "1000006"), "two", "keep", 500)), LocalDate.now());

        assertEquals(new Store.GreekBillResult(4, 0, 265.44, 100), result);
        assertNull(imports.review(token), "a review is used once");
        Store saved = open();
        Member after = saved.findMemberById("noah").orElseThrow();
        assertEquals(1234.56, after.getTotalOwed());
        assertEquals(2, after.getPaymentHistory().size(), "earlier payments stay");
        assertEquals("noah@example.com", after.getEmail());
        assertEquals("555-0100", after.getPhoneNumber());
        assertEquals("1000001", after.getGreekBillId());
        assertEquals(50, saved.findMemberById("owen").orElseThrow().getCreditBalance());
        assertEquals(0, saved.findMemberById("owen").orElseThrow().getTotalOwed());
        assertEquals(200, saved.findMemberById("one").orElseThrow().getTotalOwed());
        assertEquals(500, saved.findMemberById("two").orElseThrow().getTotalOwed());
        assertEquals(4, saved.getMembers().size(), "nobody is added without being ticked");
        assertEquals(cash + 265.44, Finances.cashOnHand(saved), .001);

        // Next month both people called Marco Reyes are told apart by their ID, and an unchanged file has nothing to ask about them.
        GreekBillImportService again = new GreekBillImportService(saved);
        GreekBillImportService.Review second = again.review(again.open("roster.pdf", standard()));
        assertEquals("one", item(second, "1000005").memberId());
        assertEquals("two", item(second, "1000006").memberId());
        for (String id : List.of("1000001", "1000002", "1000005")) assertEquals("SAME", item(second, id).state(), id);
    }

    @Test
    void aPaymentGreekBillHasNotSeenIsNotUndoneByDefault() {
        Store store = open();
        Member noah = member("noah", "Noah Abbott", 1234.56);
        store.addMember(noah);
        assertTrue(store.recordPayment("noah", new PaymentRecord(LocalDate.now().toString(), 34.56, "Cash", "p")));
        GreekBillImportService imports = new GreekBillImportService(store);
        GreekBillImportService.Item item = item(imports.review(imports.open("roster.pdf", standard())), "1000001");
        assertEquals("CHANGE", item.state());
        assertFalse(item.ticked());
        assertTrue(item.note().contains("$34.56"), item.note());
    }

    @Test
    void choicesThatNoLongerFitChangeNothing() {
        Store store = open();
        store.addMember(member("noah", "Noah Abbott", 1500));
        store.addMember(member("owen", "Owen Brandt-Whitfield", 10));
        GreekBillImportService imports = new GreekBillImportService(store);
        String token = imports.open("roster.pdf", standard());
        GreekBillImportService.Review review = imports.review(token);
        store.recordPayment("noah", new PaymentRecord(LocalDate.now().toString(), 5, "Cash", "p"));
        List<GreekBillImportService.Decision> stale = List.of(update(item(review, "1000002"), "owen", "payment", 10),
                update(item(review, "1000001"), "noah", "payment", 1500));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> imports.apply(token, stale, LocalDate.now())).getMessage().contains("Noah Abbott"));
        assertThrows(IllegalArgumentException.class, () -> imports.apply(token, List.of(update(item(review, "1000001"), "noah", "payment", 1495),
                update(item(review, "1000002"), "noah", "payment", 1495)), LocalDate.now()), "one member can't take two rows");
        assertThrows(IllegalArgumentException.class, () -> imports.apply(token, List.of(update(item(review, "1000001"), "gone", "payment", 0)), LocalDate.now()));
        assertThrows(IllegalArgumentException.class, () -> imports.apply(token, List.of(), LocalDate.now()));
        assertEquals(1495, store.findMemberById("noah").orElseThrow().getTotalOwed());
        assertEquals(10, store.findMemberById("owen").orElseThrow().getTotalOwed());
        assertNotNull(imports.review(token), "the review stays open to try again");
    }

    @Test
    void undoingTheImportTakesBackThePaymentAndTheCredit() {
        Store store = open();
        store.addMember(member("noah", "Noah Abbott", 1500));
        store.addMember(member("owen", "Owen Brandt-Whitfield", 20));
        double cash = Finances.cashOnHand(store);
        GreekBillImportService imports = new GreekBillImportService(store);
        String token = imports.open("roster.pdf", standard());
        GreekBillImportService.Review review = imports.review(token);
        Store.withActivitySource(Store.GREEKBILL_IMPORT, () -> imports.apply(token, List.of(
                update(item(review, "1000001"), "noah", "payment", 1500), update(item(review, "1000002"), "owen", "payment", 20),
                new GreekBillImportService.Decision(item(review, "1000004").row(), "create", null, "payment", 0, false, false)), LocalDate.now()));
        assertEquals("Inactive", store.getMembers().getLast().getMembershipStatus());
        Store.UndoResult undo = store.undoActivity(store.lastGreekBillImport().orElseThrow().batchId());
        assertTrue(undo.undone(), undo.message());
        Store saved = open();
        assertEquals(2, saved.getMembers().size());
        assertEquals(1500, saved.findMemberById("noah").orElseThrow().getTotalOwed());
        assertEquals(20, saved.findMemberById("owen").orElseThrow().getTotalOwed());
        assertEquals(0, saved.findMemberById("owen").orElseThrow().getCreditBalance());
        assertEquals(cash, Finances.cashOnHand(saved), .001);
    }
}
