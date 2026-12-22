package com.fraternity.dues;

/**
 * A service that sends texts by itself, for reminders nobody has to tap send on. Optional: the text queue hands texts
 * to the treasurer's own Messages app and needs none of this. To add another service, implement this interface.
 */
public interface SmsProvider {

    /** What happened, in words for the treasurer. An accepted text can still be stopped by the carrier afterwards. */
    record Result(boolean ok, String message) {}

    /** "Telnyx": shown in Settings and, in capitals, in the message log. */
    String name();

    /** True when texts really go out. False means dry run: DuesDesk writes them to the log and sends nothing. */
    boolean isConfigured();

    /** Sends one text. {@code to} may be written as on the roster, e.g. (555) 123-4567. Never throws. */
    Result sendSms(String to, String body);

    /** Checks the saved connection without sending a text. Never throws. */
    Result testConnection();
}
