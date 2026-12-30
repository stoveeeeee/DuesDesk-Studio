package com.fraternity.dues;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;

/**
 * Sends texts through Textbelt with the JDK's own HTTP client. Outbound only. The key comes from Settings or, for a
 * server install, from TEXTBELT_API_KEY with SMS_SIMULATION_MODE=false.
 */
@Component
public class TextbeltSmsProvider implements SmsProvider {
    private static final Logger log = LoggerFactory.getLogger(TextbeltSmsProvider.class);
    /** Textbelt checks a request made with this ending on the key like a real one, but sends nothing and takes no credit. */
    static final String TEST_ENDING = "_test";
    /** The pause after each text, so a long list doesn't reach Textbelt all at once. */
    static final Duration PAUSE = Duration.ofMillis(300);
    private static final java.util.regex.Pattern LINK_REFUSED = java.util.regex.Pattern.compile("\\b(urls?|links?)\\b|whitelist");

    private final SmsCredentialStore credentials;
    private final String environmentKey;
    private final String baseUrl;
    private final Duration timeout;
    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();
    private volatile Quota lastQuota;
    /** {@link System#nanoTime()} of the last answer; null before the first text. */
    private Long lastSend;

    @Autowired
    public TextbeltSmsProvider(SmsCredentialStore credentials,
                               @Value("${sms.simulation.mode:true}") boolean simulationMode,
                               @Value("${textbelt.api-key:}") String apiKey,
                               @Value("${textbelt.base-url:https://textbelt.com}") String baseUrl) {
        this(credentials, simulationMode, apiKey, baseUrl, Duration.ofSeconds(15));
    }

    TextbeltSmsProvider(SmsCredentialStore credentials, boolean simulationMode, String apiKey, String baseUrl, Duration timeout) {
        // The API key travels with every request, so it only ever goes over HTTPS or to a test server on this computer.
        if (!baseUrl.matches("https://.+|http://(127\\.0\\.0\\.1|localhost)(:\\d+)?(/.*)?")) {
            throw new IllegalArgumentException("textbelt.base-url must start with https://");
        }
        this.credentials = credentials;
        this.environmentKey = simulationMode || apiKey == null || apiKey.isBlank() ? null : apiKey.trim();
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /**
     * The number the way Textbelt takes it, or null when it can't be a phone number: ten digits for the US and Canada,
     * + and the country code elsewhere.
     */
    static String phone(String written) {
        String value = TextQueueService.dialable(written);
        String local = value.replaceFirst("^\\+?1(?=\\d{10}$)", "");
        if (local.matches("[2-9]\\d{2}[2-9]\\d{6}")) return local;
        return value.matches("\\+[2-9]\\d{7,14}") ? value : null;
    }

    /** "38 Textbelt credits left". */
    static String credits(int left) {
        return (left <= 0 ? "No" : String.format(java.util.Locale.US, "%,d", left)) + " Textbelt " + (left == 1 ? "credit" : "credits") + " left";
    }

    @Override
    public String name() {
        return "Textbelt";
    }

    @Override
    public boolean isConfigured() {
        SmsCredentialStore.Connection saved = credentials.connection();
        return saved != null && saved.enabled() || environmentKey != null;
    }

    @Override
    public synchronized Result sendSms(String to, String body) {
        String phone = phone(to);
        if (phone == null) return Result.failed(Problem.NUMBER, "That phone number is not complete. Use ten digits, or + and the country code.");
        String key;
        try {
            SmsCredentialStore.Connection saved = credentials.connection();
            key = saved != null && saved.enabled() ? credentials.apiKey() : environmentKey;
            if (key == null) return Result.failed(Problem.SERVICE, "Automated SMS is not set up.");
            pause();
        } catch (Exception e) {
            return failure(e, "The text was not sent.");
        }
        try {
            return post(key, phone, body, key);
        } catch (ConnectException | HttpConnectTimeoutException e) {
            return failure(e, "Couldn't reach Textbelt, so the text was not sent. Check your internet connection.");
        } catch (Exception e) {
            // Never retried: Textbelt can't tell a retry from a second text.
            return failure(e, "Textbelt did not answer, so this text may or may not have gone out. Check your credits before sending it again.");
        } finally {
            lastSend = System.nanoTime();
        }
    }

    @Override
    public Result testConnection() {
        try {
            String key = checkedKey();
            if (key == null) return Result.failed(Problem.SERVICE, "Save your Textbelt API key first.");
            Result result = post(key + TEST_ENDING, "5555555555", "DuesDesk test message", key);
            if (!result.ok()) return result;
            return new Result(true, "Textbelt accepted the test. No text was sent and no credits were used."
                    + (result.quotaRemaining() == null ? "" : " " + credits(result.quotaRemaining()) + ".")
                    // Textbelt's test accepts links from any key, so it can't show whether this one is whitelisted.
                    + " The test can't tell whether your key may send links.", result.quotaRemaining(), Problem.NONE);
        } catch (Exception e) {
            return failure(e, "Couldn't reach Textbelt. Check your internet connection and try again.");
        }
    }

    @Override
    public Result checkQuota() {
        try {
            String key = checkedKey();
            if (key == null) return Result.failed(Problem.SERVICE, "Save your Textbelt API key first.");
            HttpResponse<String> response = call(HttpRequest.newBuilder(URI.create(
                    baseUrl + "/quota/" + URLEncoder.encode(key, StandardCharsets.UTF_8).replace("+", "%20"))).GET());
            JsonNode answer = json(response);
            Integer left = remember(answer);
            if (!answer.path("success").asBoolean(false) || left == null) return refused(answer, response.statusCode(), left, key);
            return new Result(true, left > 0 ? credits(left) + "." : "Textbelt reports no credits for this key. If you have bought some, check the API key.",
                    left, Problem.NONE);
        } catch (Exception e) {
            return failure(e, "Couldn't reach Textbelt. Check your internet connection and try again.");
        }
    }

    @Override
    public Quota lastQuota() {
        return lastQuota;
    }

    @Override
    public void forgetQuota() {
        lastQuota = null;
    }

    /** The key the Settings buttons check: the saved one, even while Automated SMS is switched off. */
    private String checkedKey() throws Exception {
        return credentials.connection() != null ? credentials.apiKey() : environmentKey;
    }

    private void pause() throws InterruptedException {
        if (lastSend == null) return;
        long wait = PAUSE.toNanos() - (System.nanoTime() - lastSend);
        if (wait > 0) Thread.sleep(Duration.ofNanos(wait));
    }

    private Result post(String key, String phone, String body, String secret) throws IOException, InterruptedException {
        HttpResponse<String> response = call(HttpRequest.newBuilder(URI.create(baseUrl + "/text"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(
                        Map.of("phone", phone, "message", body, "key", key)), StandardCharsets.UTF_8)));
        JsonNode answer = json(response);
        Integer left = remember(answer);
        if (!answer.path("success").asBoolean(false)) return refused(answer, response.statusCode(), left, secret);
        log.info("Textbelt accepted text {}.", answer.path("textId").asText("(no id)").replaceAll("[^\\w-]", ""));
        return Result.sent(left);
    }

    private HttpResponse<String> call(HttpRequest.Builder request) throws IOException, InterruptedException {
        return http.send(request.timeout(timeout).header("Accept", "application/json").build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private Integer remember(JsonNode answer) {
        if (!answer.path("quotaRemaining").isNumber()) return null;
        int left = Math.max(0, answer.path("quotaRemaining").asInt());
        lastQuota = new Quota(left, LocalDateTime.now());
        return left;
    }

    /** Why Textbelt turned the request down, in its own words and without the key, which this text must never carry into the log. */
    private static Result refused(JsonNode answer, int status, Integer left, String key) {
        String error = answer.path("error").asText("").trim().replace(key, "[your key]")
                .replace(URLEncoder.encode(key, StandardCharsets.UTF_8), "[your key]");
        if (error.length() > 300) error = error.substring(0, 300) + "…";
        // Textbelt gives this same answer for an empty balance and for a key it doesn't know.
        String words = error.toLowerCase(java.util.Locale.ROOT);
        boolean number = words.contains("phone");
        if (left != null && left == 0 || words.contains("quota") && !number) {
            return new Result(false, "Textbelt has no credits for this key. Buy more, or check the API key in Settings.", left, Problem.SERVICE);
        }
        if (error.isEmpty()) {
            return new Result(false, status == 429 ? "Textbelt is limiting how fast texts go out. Wait a minute, then continue."
                    : "Textbelt gave an answer DuesDesk can't read (" + status + ").", left, Problem.SERVICE);
        }
        // "Sorry, ability to send URLs via text is limited to verified accounts. Please go to https://textbelt.com/whitelist?key=..."
        if (LINK_REFUSED.matcher(words).find()) {
            return new Result(false, "Textbelt won't send links until it approves your key, so this text was not sent. Ask for approval at textbelt.com/whitelist.", left, Problem.LINK);
        }
        return new Result(false, "Textbelt: " + error, left, number ? Problem.NUMBER : Problem.MESSAGE);
    }

    private JsonNode json(HttpResponse<String> response) {
        try {
            JsonNode body = mapper.readTree(response.body());
            return body == null ? mapper.createObjectNode() : body;
        } catch (IOException e) {
            return mapper.createObjectNode();
        }
    }

    private static Result failure(Exception e, String message) {
        if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        log.warn("The Textbelt request failed: {}", e.getClass().getSimpleName()); // Not the message, which can quote the address and its key.
        return Result.failed(Problem.SERVICE, e instanceof IllegalStateException ? e.getMessage() : message);
    }
}
