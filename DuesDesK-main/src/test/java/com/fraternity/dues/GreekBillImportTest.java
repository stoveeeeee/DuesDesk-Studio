package com.fraternity.dues;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GreekBillImportTest {

    @TempDir Path folder;

    private static MockMultipartFile upload(String name, byte[] bytes) {
        return new MockMultipartFile("file", name, null, bytes);
    }

    private static MockMultipartFile csv(String text) {
        return upload("roster.csv", text.getBytes(StandardCharsets.UTF_8));
    }

    private Store open() {
        Store store = new Store();
        ReflectionTestUtils.setField(store, "DATA_FILE", folder.resolve("store.json").toString());
        store.init();
        return store;
    }

    private Store withMarcus() throws Exception {
        Store store = open();
        store.importCsv(csv("Name,Phone,Total Owed,Past Due\nMarcus Vance,555-0100,$300,$100\n"));
        return store;
    }

    private static Store.ImportResult importAs(Store store, String text) {
        return Store.withActivitySource(Store.GREEKBILL_IMPORT, () -> {
            try {
                return store.importCsv(csv(text));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private static byte[] pdf() throws Exception {
        try (var document = new org.apache.pdfbox.pdmodel.PDDocument(); var out = new java.io.ByteArrayOutputStream()) {
            document.addPage(new org.apache.pdfbox.pdmodel.PDPage());
            document.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void filesThatAreNotTextAreRefusedAndChangeNothing() throws Exception {
        Store store = withMarcus();
        byte[] saved = Files.readAllBytes(folder.resolve("store.json"));
        // Rows that would have become members before this check.
        byte[] renamed = "a\u0001b,c,d,e\nf\u0000,1,2,3\n".getBytes(StandardCharsets.ISO_8859_1);
        byte[] excel = {'P', 'K', 3, 4, ',', ',', ',', '\n'};
        byte[] oldExcel = {(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, ',', ',', ','};
        for (byte[] bytes : List.of(pdf(), renamed, excel, oldExcel)) {
            for (String name : List.of("greekbill.pdf", "greekbill.csv")) {
                var error = assertThrows(IllegalArgumentException.class, () -> store.importCsv(upload(name, bytes)));
                assertTrue(error.getMessage().contains("Nothing was changed."), error.getMessage());
                assertThrows(IllegalArgumentException.class, () -> store.importVenmoCsv(upload(name, bytes)));
                assertThrows(IllegalArgumentException.class, () -> store.importBankCsv(upload(name, bytes)));
            }
        }
        assertTrue(assertThrows(IllegalArgumentException.class, () -> store.importCsv(upload("x.csv", pdf()))).getMessage().contains("PDF"));
        assertEquals(1, store.getMembers().size());
        assertArrayEquals(saved, Files.readAllBytes(folder.resolve("store.json")));
    }

    @Test
    void textWithoutBalancesIsRefused() throws Exception {
        Store store = withMarcus();
        assertThrows(IllegalArgumentException.class, () -> store.importCsv(csv("Dear brothers, as you know, dues are late, so pay, please\n")));
        assertThrows(IllegalArgumentException.class, () -> store.importCsv(csv("just one line\n")));
        assertEquals(300, store.getMembers().getFirst().getTotalOwed());
        // The layout without a header still works, with blanks, credits and cents.
        assertEquals(3, GreekBillCsvParser.parse("A B|555|$1,200.50|(20.00)\nC D|555||-\nE F|555| 10 |-$5\n").size());
    }

    @Test
    void excelEncodingsKeepAccents() throws Exception {
        Store store = open();
        String text = "Name,Phone,Total Owed,Past Due\nJosé Núñez,555,10,0\n";
        store.importCsv(upload("a.csv", text.getBytes(Charset.forName("windows-1252"))));
        store.importCsv(upload("b.txt", ("\uFEFF" + text).getBytes(StandardCharsets.UTF_16LE)));
        store.importCsv(csv("\uFEFF" + text));
        assertEquals(List.of("José Núñez"), store.getMembers().stream().map(Member::getName).toList());
    }

    @Test
    void anImportCanBeUndone() throws Exception {
        Store store = withMarcus();
        Store.ImportResult result = importAs(store, "Name,Phone,Total Owed,Past Due\nMarcus Vance,999,$0,$0\nFake One,1,5,5\nFake Two,2,6,6\n");
        assertEquals(new Store.ImportResult(2, 1), result);

        Store reopened = open();
        Store.LastImport last = reopened.lastGreekBillImport().orElseThrow();
        assertEquals("2 members added, 1 member updated", last.getSummary());
        Store.UndoResult undo = reopened.undoActivity(last.batchId());
        assertTrue(undo.undone());
        assertEquals("Import undone: 2 members it added were removed, and 1 member went back to the earlier values.", undo.message());

        Member marcus = open().getMembers().getFirst();
        assertEquals(1, open().getMembers().size());
        assertEquals("555-0100", marcus.getPhoneNumber());
        assertEquals(300, marcus.getTotalOwed());
        assertEquals(100, marcus.getPastDueBalance());
        assertEquals("Delinquent", marcus.getStatus());
        assertTrue(open().lastGreekBillImport().isEmpty(), "an import is undone once");
        assertFalse(open().undoActivity(last.batchId()).undone());
    }

    @Test
    void anUndoKeepsWhatWasRecordedSinceTheImport() throws Exception {
        Store store = withMarcus();
        importAs(store, "Name,Phone,Total Owed,Past Due\nMarcus Vance,999,$250,$50\nReal Person,1,50,50\nFake Two,2,6,6\n");
        String real = store.getMembers().stream().filter(m -> m.getName().equals("Real Person")).findFirst().orElseThrow().getId();
        String fake = store.getMembers().stream().filter(m -> m.getName().equals("Fake Two")).findFirst().orElseThrow().getId();
        String marcus = store.getMembers().getFirst().getId();
        assertTrue(store.recordPayment(real, new PaymentRecord(LocalDate.now().toString(), 20, "Cash", "p1")));
        assertTrue(store.recordPayment(marcus, new PaymentRecord(LocalDate.now().toString(), 50, "Cash", "p2")));
        assertTrue(store.removeMember(fake), "a member already deleted by hand doesn't get in the way");

        Store.UndoResult undo = store.undoActivity(store.lastGreekBillImport().orElseThrow().batchId());
        assertTrue(undo.undone());
        assertTrue(undo.message().contains("Real Person") && undo.message().contains("Marcus Vance"), undo.message());
        assertEquals(30, store.findMemberById(real).orElseThrow().getTotalOwed());
        assertEquals(200, store.findMemberById(marcus).orElseThrow().getTotalOwed());
        assertEquals("555-0100", store.findMemberById(marcus).orElseThrow().getPhoneNumber());
    }

    @Test
    void aFailedSaveLeavesTheRosterAsItWas() throws Exception {
        Store store = withMarcus();
        Path blocked = Files.writeString(folder.resolve("blocked"), "x");
        ReflectionTestUtils.setField(store, "DATA_FILE", blocked.resolve("store.json").toString());
        assertThrows(IllegalStateException.class, () -> store.importCsv(csv("Name,Phone,Total Owed,Past Due\nMarcus Vance,9,1,1\nNew,1,2,2\n")));
        assertEquals(1, store.getMembers().size());
        assertEquals(300, store.getMembers().getFirst().getTotalOwed());
    }
}
