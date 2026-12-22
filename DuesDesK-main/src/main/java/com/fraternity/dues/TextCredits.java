package com.fraternity.dues;

/**
 * About how many credits a text uses. A text of up to 160 plain characters is one part; an emoji or another character
 * outside the basic phone alphabet shortens that to 70. Longer texts are split, with a little of each part used to join
 * them. The text queue's page script counts the same way, so the two must change together.
 */
final class TextCredits {

    private static final String PLAIN = "@£$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ !\"#¤%&'()*+,-./0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà";
    /** Characters that take the room of two. */
    private static final String DOUBLE = "^{}\\[~]|€";

    private TextCredits() {}

    static int needed(String text) {
        if (text == null || text.isBlank()) return 0;
        int size = 0;
        for (char c : text.toCharArray()) {
            if (PLAIN.indexOf(c) >= 0) size++;
            else if (DOUBLE.indexOf(c) >= 0) size += 2;
            else return parts(text.length(), 70, 67);
        }
        return parts(size, 160, 153);
    }

    private static int parts(int size, int alone, int joined) {
        return size <= alone ? 1 : (size + joined - 1) / joined;
    }
}
