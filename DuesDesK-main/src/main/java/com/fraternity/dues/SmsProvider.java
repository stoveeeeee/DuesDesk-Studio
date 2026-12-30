package com.fraternity.dues;

import java.time.LocalDateTime;

/**
 * A service that sends texts by itself, for reminders nobody has to tap send on. Optional: the text queue hands texts
 * to the treasurer's own Messages app and needs none of this. To add another service, implement this interface.
 */
public interface SmsProvider {

    /** What kept a text from going out, which decides whether the rest of a list is still worth trying. */
    enum Problem {
        NONE,
        /** Only this person's phone number. Everyone else can still be texted. */
        NUMBER,
        /** The service turned down this message. Other wording may pass. */
        MESSAGE,
        /** The service doesn't accept links from this key. The same message without its link may pass. */
        LINK,
        /** Nothing more can be sent now: no credits, no connection, no key. */
        SERVICE
    }

    /**
     * What happened, in words for the treasurer. An accepted text can still be stopped by the carrier afterwards.
     * {@code quotaRemaining} is the credits left, or null when the service did not say.
     */
    record Result(boolean ok, String message, Integer quotaRemaining, Problem problem) {
        static Result sent(Integer quotaRemaining) {
            return new Result(true, "Text sent", quotaRemaining, Problem.NONE);
        }

        static Result failed(Problem problem, String message) {
            return new Result(false, message, null, problem);
        }

        /** True when a list of texts should end here. */
        boolean stop() {
            return problem == Problem.SERVICE || quotaRemaining != null && quotaRemaining <= 0;
        }
    }

    /** Credits left, as last reported by the service. */
    record Quota(int remaining, LocalDateTime at) {}

    /** "Textbelt": shown in Settings and, in capitals, in the message log. */
    String name();

    /** True when texts really go out. False means dry run: DuesDesk writes them to the log and sends nothing. */
    boolean isConfigured();

    /** Sends one text. {@code to} may be written as on the roster, e.g. (555) 234-5678. Never throws. */
    Result sendSms(String to, String body);

    /** Checks the saved key and the way texts are sent, without sending one or using a credit. Never throws. */
    Result testConnection();

    /** Asks how many credits are left. Never throws. */
    Result checkQuota();

    /** The latest answer about credits since DuesDesk opened, or null. */
    Quota lastQuota();

    /** Drops {@link #lastQuota()}, for when the key changes. */
    void forgetQuota();
}
