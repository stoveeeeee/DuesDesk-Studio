package com.fraternity.dues;

import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * One line of someone's text conversation. {@code at} is an ISO local date-time. {@code reply} is true for a text they
 * sent back, whose {@code body} may be empty when the treasurer only noted that they answered. {@code how} says how a
 * text went out, as in the message log.
 */
public record TextMessage(String id, String personId, String at, boolean reply, String body, String how) {

    /** Shown under the text: "Dec 22, 3:04 PM". */
    @JsonIgnore
    public String when() {
        try {
            java.time.LocalDateTime time = java.time.LocalDateTime.parse(at);
            return PaymentPlans.shortDate(time.toLocalDate(), java.time.LocalDate.now())
                    + time.format(java.time.format.DateTimeFormatter.ofPattern(", h:mm a", java.util.Locale.US));
        } catch (java.time.format.DateTimeParseException | NullPointerException e) {
            return "";
        }
    }

    @JsonIgnore
    public String howText() {
        if (reply) return "Reply";
        return switch (how == null ? "" : how) {
            case "MESSAGES APP" -> "Opened in Messages";
            case "SENT BY HAND" -> "Sent by you";
            default -> how != null && how.endsWith(" LIVE") ? "Sent automatically" : "Sent";
        };
    }
}
