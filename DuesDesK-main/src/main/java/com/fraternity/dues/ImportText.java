package com.fraternity.dues;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * Reads an uploaded CSV or text export. A PDF, Excel workbook or photo is refused here, before any data changes:
 * split at its commas, a PDF's raw bytes look like rows of members with unreadable names and made-up balances.
 */
final class ImportText {

    private static final String UNCHANGED = " Nothing was changed.";

    private ImportText() {}

    static String read(byte[] bytes) {
        if (bytes == null || bytes.length == 0) throw new IllegalArgumentException("That file is empty." + UNCHANGED);
        String start = new String(bytes, 0, Math.min(bytes.length, 1024), StandardCharsets.ISO_8859_1);
        if (start.contains("%PDF-")) {
            throw new IllegalArgumentException("That's a PDF, and DuesDesk can only read CSV or text exports here."
                    + UNCHANGED + " Export the same list as a CSV and upload that.");
        }
        if (start.startsWith("PK\u0003\u0004") || start.startsWith("\u00D0\u00CF\u0011\u00E0")) {
            throw new IllegalArgumentException("That's an Excel file or another packaged file, and DuesDesk can only read CSV or text exports here."
                    + UNCHANGED + " Open it in Excel, choose Save As, pick CSV and upload that.");
        }
        // Excel's "Unicode Text" export.
        if (start.startsWith("\u00FF\u00FE")) return checked(new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE));
        if (start.startsWith("\u00FE\u00FF")) return checked(new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE));
        try {
            return checked(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
        } catch (CharacterCodingException e) {
            // Excel on Windows saves plain "CSV" in this encoding, so a name like José arrives intact.
            return checked(new String(bytes, Charset.forName("windows-1252")));
        }
    }

    /** Text files hold no control characters besides tabs, line breaks and the odd page break or end-of-file mark. */
    private static String checked(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 && c != '\t' && c != '\n' && c != '\r' && c != '\f' && !(c == 0x1A && i == text.length() - 1)) {
                throw new IllegalArgumentException("That file isn't a CSV or text export." + UNCHANGED);
            }
        }
        return text;
    }
}
