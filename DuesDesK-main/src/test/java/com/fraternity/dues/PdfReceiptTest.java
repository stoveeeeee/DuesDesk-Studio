package com.fraternity.dues;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.Arrays;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

class PdfReceiptTest {
    @TempDir Path directory;

    private Store store(String name) {
        Store store = new Store();
        ReflectionTestUtils.setField(store, "DATA_FILE", directory.resolve(name).resolve("store.json").toString());
        store.init();
        return store;
    }

    private static byte[] pdf() throws Exception {
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            document.addPage(new PDPage());
            document.save(out);
            return out.toByteArray();
        }
    }

    private static String refusal(Store store, String name, String type, byte[] content) {
        return assertThrows(IllegalArgumentException.class,
                () -> store.saveReceipt(new MockMultipartFile("receipt", name, type, content))).getMessage();
    }

    @Test
    void pdfIsStoredByteForByteWhateverTypeTheSystemReports() throws Exception {
        Store store = store("a");
        byte[] pdf = pdf();
        for (String type : new String[] {"application/pdf", "application/octet-stream", null}) {
            String saved = store.saveReceipt(new MockMultipartFile("receipt", "Invoice.PDF", type, pdf));
            assertTrue(saved.endsWith(".pdf"));
            assertArrayEquals(pdf, store.readReceipt(saved));
        }
    }

    @Test
    void pdfReceiptSurvivesABackupAndRestore() throws Exception {
        Store source = store("source");
        byte[] pdf = pdf();
        String saved = source.saveReceipt(new MockMultipartFile("receipt", "r.pdf", "application/pdf", pdf));
        ChairBudget budget = source.saveChairBudget("Rush", 3000);
        source.addReimbursement(budget.getId(), new ReimbursementRecord("r1", "2026-10-01", "Supplies", 20, saved, null));
        Store restored = store("restored");
        restored.importData(source.exportData());
        assertArrayEquals(pdf, restored.readReceipt(saved));
    }

    @Test
    void oversizedDamagedAndUnsupportedFilesAreRefusedWithTheReason() throws Exception {
        Store store = store("a");
        byte[] large = Arrays.copyOf(pdf(), (int) Store.MAX_RECEIPT_BYTES + 1);
        assertEquals(Store.RECEIPT_TOO_LARGE, refusal(store, "big.pdf", "application/pdf", large));
        assertTrue(refusal(store, "fake.pdf", "application/pdf", "hello".getBytes()).contains("isn't really a PDF"));
        assertTrue(refusal(store, "cut.pdf", "application/pdf", "%PDF-1.7 nothing else".getBytes()).contains("damaged"));
        assertEquals("Receipts must be a PDF, PNG or JPEG file.", refusal(store, "notes.txt", "text/plain", "hello".getBytes()));
        assertTrue(refusal(store, "empty.pdf", "application/pdf", new byte[0]).contains("empty"));
    }
}
