package com.fraternity.dues;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap;

/** The Telnyx connection against a stand-in server: what is sent, what comes back, how the key is kept, and dry run. */
class TelnyxSmsProviderTest {
    private static final String KEY = "KEY0123456789_test";
    private static final String ACCEPTED = "{\"data\":{\"id\":\"1\",\"to\":[{\"status\":\"queued\"}],\"errors\":[]}}";

    private record Call(String method, String uri, String authorization, String idempotencyKey, String body) {}

    @TempDir Path directory;
    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private volatile int status = 200;
    private volatile String answer = ACCEPTED;
    /** How many requests to leave unanswered before replying. */
    private volatile int silent;
    private HttpServer server;
    private Store store;
    private SmsCredentialStore credentials;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add(new Call(exchange.getRequestMethod(), exchange.getRequestURI().toString(), exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst("Idempotency-Key"), body));
            if (silent-- > 0) return;
            byte[] reply = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
        store = new Store();
        ReflectionTestUtils.setField(store, "DATA_FILE", directory.resolve("store.json").toString());
        store.init();
        store.addMember(new Member("m1", "Alex Member", "(555) 000-0001", 600, 100, 0, "Delinquent", "Never", false));
        credentials = new SmsCredentialStore(() -> "system-secret".toCharArray(), store::companionFile, "Test store");
    }

    @AfterEach
    void tearDown() { server.stop(0); }

    private TelnyxSmsProvider provider(boolean simulation, String environmentKey) {
        return new TelnyxSmsProvider(credentials, simulation, environmentKey, "+15550009999",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v2", Duration.ofMillis(400));
    }
    private TelnyxSmsProvider connected() throws Exception {
        credentials.save(KEY.toCharArray(), "+15550008888", true);
        return provider(true, "");
    }
    private Member member() { return store.findMemberById("m1").orElseThrow(); }

    @Test
    void aTextIsSentTheWayTelnyxAsksForIt() throws Exception {
        assertEquals(new SmsProvider.Result(true, "Text sent"), connected().sendSms("(555) 000-0001", "Hi José 🎉 \"now\""));
        Call call = calls.getFirst();
        assertEquals("POST /v2/messages Bearer " + KEY, call.method() + " " + call.uri() + " " + call.authorization());
        JsonNode body = new ObjectMapper().readTree(call.body());
        assertEquals("+15550008888", body.get("from").asText());
        assertEquals("+15550000001", body.get("to").asText());
        assertEquals("Hi José 🎉 \"now\"", body.get("text").asText());
        assertNotNull(call.idempotencyKey());
    }

    @Test
    void phoneNumbersAreCompletedOrRefusedBeforeAnythingIsSent() throws Exception {
        assertEquals("+15551234567", TelnyxSmsProvider.e164("555.123.4567"));
        assertEquals("+15551234567", TelnyxSmsProvider.e164("1 (555) 123-4567"));
        assertEquals("+447700900123", TelnyxSmsProvider.e164("+44 7700 900123"));
        for (String bad : new String[] {null, "", "n/a", "555-0101", "055 123 4567", "+1"}) assertNull(TelnyxSmsProvider.e164(bad), bad);
        assertFalse(connected().sendSms("555-0101", "Hi").ok());
        assertTrue(calls.isEmpty());
    }

    @Test
    void anUnansweredRequestIsRetriedOnceAsTheSameText() throws Exception {
        TelnyxSmsProvider telnyx = connected();
        silent = 1;
        assertTrue(telnyx.sendSms("5550000001", "Hi").ok());
        assertEquals(2, calls.size());
        assertEquals(calls.get(0).idempotencyKey(), calls.get(1).idempotencyKey(), "so Telnyx can't send it twice");
        silent = 5;
        SmsProvider.Result result = telnyx.sendSms("5550000001", "Hi");
        assertFalse(result.ok());
        assertTrue(result.message().contains("may not have gone out"), result.message());
        assertEquals(4, calls.size());
    }

    @Test
    void telnyxErrorsAreShownInItsOwnWordsAndNeverTheKey() throws Exception {
        TelnyxSmsProvider telnyx = connected();
        status = 400;
        answer = "{\"errors\":[{\"code\":\"40010\",\"title\":\"Not 10DLC registered\",\"detail\":\"The sending number is not registered.\"}]}";
        assertEquals("Telnyx: The sending number is not registered. (code 40010)", telnyx.sendSms("5550000001", "Hi").message());
        status = 401;
        assertTrue(telnyx.sendSms("5550000001", "Hi").message().contains("API key"));
        status = 429;
        assertTrue(telnyx.sendSms("5550000001", "Hi").message().contains("how fast"));
        status = 502;
        answer = "<html>Bad gateway</html>";
        assertEquals("Telnyx answered with an error (502).", telnyx.sendSms("5550000001", "Hi").message());
        status = 200;
        answer = "{\"data\":{\"to\":[{\"status\":\"sending_failed\"}],\"errors\":[{\"code\":\"1\",\"title\":\"Blocked\"}]}}";
        assertEquals("Telnyx: Blocked (code 1)", telnyx.sendSms("5550000001", "Hi").message());
        assertTrue(calls.stream().allMatch(call -> call.authorization().endsWith(KEY)), "the key was used,");
        answer = "{\"errors\":[]}";
        assertFalse(telnyx.sendSms("5550000001", "Hi").message().contains(KEY), "but is never repeated in a message");
    }

    @Test
    void testingTheConnectionLooksUpTheNumberAndSendsNothing() throws Exception {
        assertFalse(provider(true, "").testConnection().ok());
        TelnyxSmsProvider telnyx = connected();
        answer = "{\"data\":[{\"phone_number\":\"+15550008888\",\"messaging_profile_id\":\"p1\"}]}";
        assertTrue(telnyx.testConnection().ok());
        assertEquals("GET /v2/phone_numbers/messaging?filter%5Bphone_number%5D=%2B15550008888", calls.getFirst().method() + " " + calls.getFirst().uri());
        answer = "{\"data\":[{\"phone_number\":\"+15550008888\",\"messaging_profile_id\":null}]}";
        assertTrue(telnyx.testConnection().message().contains("no messaging profile"));
        answer = "{\"data\":[]}";
        assertTrue(telnyx.testConnection().message().contains("not a number on that Telnyx account"));
        assertTrue(calls.stream().noneMatch(call -> call.method().equals("POST")));
    }

    @Test
    void withoutAConnectionTextsAreADryRunThatReachesNobody() throws Exception {
        credentials.save(KEY.toCharArray(), "+15550008888", false);
        SmsService sms = new SmsService(store, provider(true, KEY));
        assertFalse(sms.isLiveConfigured(), "switched off, and the server's key is held back by simulation mode");
        assertEquals("Simulated text", sms.sendSequenceText(member(), "Hi").outcome());
        assertTrue(calls.isEmpty());
        assertEquals("SIMULATED", store.getSmsLogs().getFirst().getDeliveryMode());
        assertNull(member().getLastRemindedAt());
        assertTrue(provider(false, KEY).isConfigured(), "a server install can turn it on from its environment");
    }

    @Test
    void aSentTextIsLoggedAndDatedAndARefusedOneSaysWhy() throws Exception {
        SmsService sms = new SmsService(store, connected());
        status = 400;
        answer = "{\"errors\":[{\"code\":\"40300\",\"title\":\"Blocked\"}]}";
        SmsService.SendOutcome refused = sms.sendQueued(member(), List.of(), "Hi");
        assertEquals("Telnyx: Blocked (code 40300)", refused.outcome());
        assertEquals("FAILED", store.getSmsLogs().getFirst().getDeliveryMode());
        assertNull(member().getLastRemindedAt());
        status = 200;
        answer = ACCEPTED;
        assertTrue(sms.sendQueued(member(), List.of(), "Hi").sent());
        assertTrue(store.getSmsLogs().stream().anyMatch(log -> "TELNYX LIVE".equals(log.getDeliveryMode())));
        assertNotNull(member().getLastRemindedAt());
    }

    @Test
    void theKeyIsEncryptedAndStaysOutOfTheDataFileAndExports() throws Exception {
        connected();
        Path file = store.companionFile(SmsCredentialStore.FILE_SUFFIX);
        store.save();
        for (String text : List.of(Files.readString(file), Files.readString(directory.resolve("store.json")),
                new String(store.exportData(), StandardCharsets.UTF_8))) assertFalse(text.contains(KEY));
        assertEquals(KEY, credentials.apiKey());
        credentials.save(null, "+15550007777", false);
        assertEquals(KEY, credentials.apiKey(), "changing the number keeps the key");
        assertEquals(new SmsCredentialStore.Connection("+15550007777", false), credentials.connection());

        SmsCredentialStore otherComputer = new SmsCredentialStore(() -> "other-secret".toCharArray(), store::companionFile, "Test store");
        assertThrows(IllegalStateException.class, otherComputer::apiKey);
        Files.writeString(file, "{ damaged");
        assertNull(credentials.connection(), "a damaged file means not connected, not a crash");
        assertFalse(provider(true, "").testConnection().ok());
    }

    @Test
    void theKeyOnlyTravelsOverHttps() {
        assertThrows(IllegalArgumentException.class, () -> new TelnyxSmsProvider(credentials, true, "", "", "http://example.com/v2"));
        assertNotNull(new TelnyxSmsProvider(credentials, true, "", "", "https://api.telnyx.com/v2"));
    }

    @Test
    void settingsCheckWhatIsEnteredAndOfferToRemoveOldTwilioDetails() throws Exception {
        SmsSettingsController settings = new SmsSettingsController(credentials, provider(true, ""));
        assertEquals("Enter your Telnyx API key.", toast(settings, "", "5550008888"));
        assertTrue(toast(settings, "has a space in it", "5550008888").contains("doesn't look like"));
        assertTrue(toast(settings, KEY, "555").contains("sender number"));
        assertNull(credentials.connection());
        assertTrue(toast(settings, KEY, "(555) 000-8888").contains("is on"));
        assertEquals("+15550008888", settings.status().fromNumber());

        Files.writeString(store.companionFile(SmsCredentialStore.TWILIO_SUFFIX), "{\"authToken\":\"old\"}");
        assertTrue(settings.status().oldTwilio());
        settings.removeTwilio(new RedirectAttributesModelMap());
        assertFalse(settings.status().oldTwilio());
        settings.disconnect(new RedirectAttributesModelMap());
        assertFalse(settings.status().live());
    }

    private static String toast(SmsSettingsController settings, String key, String from) {
        RedirectAttributesModelMap redirect = new RedirectAttributesModelMap();
        settings.save(key, from, true, redirect);
        return (String) redirect.getFlashAttributes().get("toast");
    }
}
