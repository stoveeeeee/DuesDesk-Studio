package com.fraternity.dues;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/**
 * Sends texts through Telnyx's REST API (v2) with the JDK's own HTTP client. The connection comes from Settings or, for a
 * server install, from TELNYX_API_KEY and TELNYX_FROM_NUMBER with SMS_SIMULATION_MODE=false.
 */
@Component
public class TelnyxSmsProvider implements SmsProvider {
    private static final Logger log = LoggerFactory.getLogger(TelnyxSmsProvider.class);

    private record Account(String apiKey, String fromNumber) {}

    private final SmsCredentialStore credentials;
    private final Account environment;
    private final String baseUrl;
    private final Duration timeout;
    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();

    @org.springframework.beans.factory.annotation.Autowired
    public TelnyxSmsProvider(SmsCredentialStore credentials,
                             @Value("${sms.simulation.mode:true}") boolean simulationMode,
                             @Value("${telnyx.api-key:}") String apiKey,
                             @Value("${telnyx.from-number:}") String fromNumber,
                             @Value("${telnyx.base-url:https://api.telnyx.com/v2}") String baseUrl) {
        this(credentials, simulationMode, apiKey, fromNumber, baseUrl, Duration.ofSeconds(10));
    }

    TelnyxSmsProvider(SmsCredentialStore credentials, boolean simulationMode, String apiKey, String fromNumber, String baseUrl, Duration timeout) {
        // The API key travels with every request, so it only ever goes over HTTPS or to a test server on this computer.
        if (!baseUrl.matches("https://.+|http://(127\\.0\\.0\\.1|localhost)(:\\d+)?(/.*)?")) {
            throw new IllegalArgumentException("telnyx.base-url must start with https://");
        }
        this.credentials = credentials;
        String from = e164(fromNumber);
        this.environment = simulationMode || apiKey == null || apiKey.isBlank() || from == null ? null : new Account(apiKey.trim(), from);
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /** The number in the form phone networks need, +15551234567, or null. Ten digits are taken as a US number. */
    static String e164(String phone) {
        String value = TextQueueService.dialable(phone);
        if (value.matches("\\+[1-9]\\d{7,14}")) return value;
        if (value.matches("[2-9]\\d{9}")) return "+1" + value;
        return value.matches("1[2-9]\\d{9}") ? "+" + value : null;
    }

    @Override
    public String name() {
        return "Telnyx";
    }

    @Override
    public boolean isConfigured() {
        SmsCredentialStore.Connection saved = credentials.connection();
        return saved != null && saved.enabled() || environment != null;
    }

    @Override
    public Result sendSms(String to, String body) {
        String recipient = e164(to);
        if (recipient == null) return new Result(false, "That phone number is incomplete. Use ten digits, or + and the country code.");
        try {
            SmsCredentialStore.Connection saved = credentials.connection();
            Account account = saved != null && saved.enabled() ? saved(saved) : environment;
            if (account == null) return new Result(false, "Automated Bulk SMS is not set up.");
            // The same key on a retry lets Telnyx recognize the text, so an unanswered request can't send it twice.
            HttpRequest request = request(account, "/messages")
                    .header("Content-Type", "application/json")
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(
                            Map.of("from", account.fromNumber(), "to", recipient, "text", body)), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response;
            try {
                response = call(request);
            } catch (IOException e) {
                log.info("Telnyx did not answer; asking once more.");
                response = call(request);
            }
            Result refused = refusal(response);
            if (refused != null) return refused;
            JsonNode message = json(response).path("data");
            String status = message.path("to").path(0).path("status").asText("");
            if (status.endsWith("_failed") || !message.path("errors").isEmpty()) return new Result(false, reason(message.path("errors"), "Telnyx could not send the text."));
            return new Result(true, "Text sent");
        } catch (Exception e) {
            return failure(e, "Telnyx did not answer, so the text may not have gone out. Check your connection and the Telnyx message log before sending it again.");
        }
    }

    @Override
    public Result testConnection() {
        try {
            SmsCredentialStore.Connection saved = credentials.connection();
            Account account = saved != null ? saved(saved) : environment;
            if (account == null) return new Result(false, "Save an API key and sender number first.");
            HttpResponse<String> response = call(request(account, "/phone_numbers/messaging?"
                    + URLEncoder.encode("filter[phone_number]", StandardCharsets.UTF_8) + "=" + URLEncoder.encode(account.fromNumber(), StandardCharsets.UTF_8))
                    .GET().build());
            Result refused = refusal(response);
            if (refused != null) return refused;
            for (JsonNode number : json(response).path("data")) {
                if (!account.fromNumber().equals(number.path("phone_number").asText())) continue;
                if (number.path("messaging_profile_id").asText("").isBlank() || number.path("messaging_profile_id").isNull()) {
                    return new Result(false, "The API key works, but " + account.fromNumber() + " has no messaging profile. Assign one to it in Telnyx.");
                }
                return new Result(true, "Connected to Telnyx with " + account.fromNumber() + ". No text was sent. US carriers also need an approved 10DLC campaign for this number.");
            }
            return new Result(false, "The API key works, but " + account.fromNumber() + " is not a number on that Telnyx account.");
        } catch (Exception e) {
            return failure(e, "Couldn't reach Telnyx. Check your internet connection and try again.");
        }
    }

    private Account saved(SmsCredentialStore.Connection connection) throws Exception {
        return new Account(credentials.apiKey(), connection.fromNumber());
    }

    private HttpRequest.Builder request(Account account, String path) {
        return HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(timeout)
                .header("Authorization", "Bearer " + account.apiKey()).header("Accept", "application/json");
    }

    private HttpResponse<String> call(HttpRequest request) throws IOException, InterruptedException {
        return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /** Why Telnyx turned the request down, or null when it accepted it. */
    private Result refusal(HttpResponse<String> response) {
        int status = response.statusCode();
        if (status / 100 == 2) return null;
        if (status == 401) return new Result(false, "Telnyx didn't accept the API key. Check it in Settings.");
        if (status == 429) return new Result(false, "Telnyx is limiting how fast texts go out. Wait a minute, then continue.");
        return new Result(false, reason(json(response).path("errors"), "Telnyx answered with an error (" + status + ")."));
    }

    /** Telnyx's own words. Its documents disagree on what some codes mean, so the code is shown and not interpreted. */
    private static String reason(JsonNode errors, String fallback) {
        JsonNode error = errors.path(0);
        String text = error.path("detail").asText("").isBlank() ? error.path("title").asText("") : error.path("detail").asText();
        if (text.isBlank()) return fallback;
        String code = error.path("code").asText("");
        return "Telnyx: " + (text.length() > 300 ? text.substring(0, 300) + "…" : text) + (code.isBlank() ? "" : " (code " + code + ")");
    }

    private JsonNode json(HttpResponse<String> response) {
        try {
            JsonNode body = mapper.readTree(response.body());
            return body == null ? mapper.createObjectNode() : body;
        } catch (IOException e) {
            return mapper.createObjectNode();
        }
    }

    private static Result failure(Exception e, String unreachable) {
        if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        log.warn("The Telnyx request failed: {}", e.getClass().getSimpleName()); // Not the message, which can quote a header.
        return new Result(false, e instanceof IllegalStateException ? e.getMessage() : unreachable);
    }
}
