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
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap;

/** Automated SMS through Textbelt against a stand-in server: what is sent, what comes back, credits, the key and dry run. */
class TextbeltSmsProviderTest {
    private static final String KEY = "abc123/key+test==";

    private record Call(String request, String body, long at) {}

    @TempDir Path directory;
    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private volatile int status = 200;
    /** What the server answers; null leaves the request unanswered. */
    private volatile String answer = sent(38);
    private HttpServer server;
    private Store store;
    private SmsCredentialStore credentials;

    private static String sent(int left) { return "{\"success\":true,\"textId\":\"12345\",\"quotaRemaining\":" + left + "}"; }
    private static String refused(String error, int left) { return "{\"success\":false,\"error\":\"" + error + "\",\"quotaRemaining\":" + left + "}"; }

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add(new Call(exchange.getRequestMethod() + " " + exchange.getRequestURI(), body, System.nanoTime()));
            if (answer == null) return;
            byte[] reply = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
        store = openStore();
        for (int i = 1; i <= 3; i++) store.addMember(new Member("m" + i, "Member " + i, "(555) 234-000" + i, 600, 100, 0, "Delinquent", "Never", false));
        credentials = new SmsCredentialStore(() -> "system-secret".toCharArray(), store::companionFile, "Test store");
    }

    @AfterEach
    void tearDown() { server.stop(0); }

    private Store openStore() {
        Store opened = new Store();
        ReflectionTestUtils.setField(opened, "DATA_FILE", directory.resolve("store.json").toString());
        opened.init();
        return opened;
    }
    private TextbeltSmsProvider provider(boolean simulation, String environmentKey) {
        return new TextbeltSmsProvider(credentials, simulation, environmentKey, "http://127.0.0.1:" + server.getAddress().getPort(), Duration.ofMillis(400));
    }
    private TextbeltSmsProvider connected() throws Exception {
        credentials.save(KEY.toCharArray(), true);
        return provider(true, "");
    }
    private Member member(int i) { return store.findMemberById("m" + i).orElseThrow(); }
    private static JsonNode json(Call call) throws Exception { return new ObjectMapper().readTree(call.body()); }

    @Test
    void aTextIsSentTheWayTextbeltAsksForIt() throws Exception {
        TextbeltSmsProvider textbelt = connected();
        SmsProvider.Result result = textbelt.sendSms("(555) 234-0001", "Hi José 🎉 \"now\"");
        assertTrue(result.ok());
        assertEquals(38, result.quotaRemaining());
        assertEquals(38, textbelt.lastQuota().remaining());
        assertEquals("POST /text", calls.getFirst().request());
        assertEquals(new ObjectMapper().valueToTree(Map.of("phone", "5552340001", "message", "Hi José 🎉 \"now\"", "key", KEY)), json(calls.getFirst()));
    }

    @Test
    void phoneNumbersAreCleanedOrFlaggedBeforeAnythingIsSent() throws Exception {
        for (String us : new String[] {"555.234.5678", "1 (555) 234-5678", "+1 555 234 5678", " 5552345678 "}) assertEquals("5552345678", TextbeltSmsProvider.phone(us), us);
        assertEquals("+447700900123", TextbeltSmsProvider.phone("+44 7700 900123"));
        for (String bad : new String[] {null, "", "n/a", "555-0101", "055 234 5678", "555 123 4567", "555-234-5678 x9", "+1 555", "447700900123"}) {
            assertNull(TextbeltSmsProvider.phone(bad), bad);
        }
        SmsProvider.Result result = connected().sendSms("555-0101", "Hi");
        assertEquals(SmsProvider.Problem.NUMBER, result.problem());
        assertFalse(result.stop(), "the others can still be texted");
        assertTrue(calls.isEmpty());
    }

    @Test
    void refusalsAreExplainedAndNeverRepeatTheKey() throws Exception {
        TextbeltSmsProvider textbelt = connected();
        answer = refused("Message refused for " + KEY, 20);
        SmsProvider.Result wording = textbelt.sendSms("5552340001", "Hi");
        assertEquals("Textbelt: Message refused for [your key]", wording.message());
        assertEquals(SmsProvider.Problem.MESSAGE, wording.problem());
        answer = refused("Sorry, ability to send URLs via text is limited to verified accounts. Please go to https://textbelt.com/whitelist?key=" + KEY
                + " or email support@textbelt.com with your use case and we will verify your key ASAP.", 20);
        SmsProvider.Result links = textbelt.sendSms("5552340001", "Hi");
        assertEquals("Textbelt won't send links until it approves your key, so this text was not sent. Ask for approval at textbelt.com/whitelist.", links.message());
        assertEquals(SmsProvider.Problem.LINK, links.problem());
        assertFalse(links.stop(), "a text without a link can still go out");
        answer = refused("Invalid phone number", 20);
        assertEquals(SmsProvider.Problem.NUMBER, textbelt.sendSms("5552340001", "Hi").problem());
        answer = refused("Out of quota. Refill at https://textbelt.com/purchase?key=" + KEY, 0);
        SmsProvider.Result empty = textbelt.sendSms("5552340001", "Hi");
        assertTrue(empty.stop());
        assertTrue(empty.message().contains("Buy more, or check the API key"), "Textbelt answers a wrong key the same way");
        assertFalse(empty.message().contains(KEY), "its real answer links to a refill page with the key in the address");
        status = 502;
        answer = "<html>Bad gateway</html>";
        assertTrue(textbelt.sendSms("5552340001", "Hi").stop());
    }

    @Test
    void anUnansweredTextIsNeverSentAgainOnItsOwn() throws Exception {
        answer = null;
        SmsProvider.Result result = connected().sendSms("5552340001", "Hi");
        assertTrue(result.message().contains("may or may not have gone out"), result.message());
        assertTrue(result.stop());
        assertEquals(1, calls.size());
        server.stop(0);
        assertTrue(provider(true, "").sendSms("5552340001", "Hi").message().contains("was not sent"));
    }

    @Test
    void theQuotaCheckReadsCreditsWithoutSending() throws Exception {
        assertFalse(provider(true, "").checkQuota().ok(), "nothing saved yet");
        TextbeltSmsProvider textbelt = connected();
        assertNull(textbelt.lastQuota());
        answer = "{\"success\":true,\"quotaRemaining\":1200}";
        assertEquals("1,200 Textbelt credits left.", textbelt.checkQuota().message());
        assertEquals("GET /quota/abc123%2Fkey%2Btest%3D%3D", calls.getFirst().request());
        assertEquals(1200, textbelt.lastQuota().remaining());
        answer = "{\"success\":true,\"quotaRemaining\":0}";
        assertTrue(textbelt.checkQuota().message().contains("check the API key"));
    }

    @Test
    void theConnectionTestUsesTheTestKeySoNothingIsSpent() throws Exception {
        credentials.save(KEY.toCharArray(), false);
        TextbeltSmsProvider textbelt = provider(true, "");
        SmsProvider.Result result = textbelt.testConnection();
        assertTrue(result.ok(), "works while automatic sending is off");
        assertTrue(result.message().contains("No text was sent"));
        assertEquals(KEY + "_test", json(calls.getFirst()).get("key").asText());
        answer = refused("Out of quota", 0);
        assertFalse(textbelt.testConnection().ok());
    }

    @Test
    void aListIsPacedAndStopsWhenTheCreditsRunOut() throws Exception {
        SmsService sms = new SmsService(store, connected());
        assertEquals(3, sms.sendMessageToMembersByStatus("Delinquent", "Hi {name}").sent());
        for (int i = 1; i < 3; i++) assertTrue(calls.get(i).at() - calls.get(i - 1).at() >= TextbeltSmsProvider.PAUSE.toNanos(), "a pause before text " + (i + 1));
        assertEquals(" 38 Textbelt credits left.", sms.lastSendNote());

        calls.clear();
        answer = sent(0);
        assertEquals(1, sms.sendMessageToMembersByStatus("Delinquent", "Hi {name}").sent());
        assertEquals(1, calls.size());
        assertTrue(sms.lastSendNote().contains("last Textbelt credit"), sms.lastSendNote());
    }

    @Test
    void aBadNumberIsSkippedAndTheListGoesOn() throws Exception {
        member(1).setPhoneNumber("555-0101");
        SmsService.BulkMessageResult result = new SmsService(store, connected()).sendMessageToMembersByStatus("Delinquent", "Hi");
        assertEquals(new SmsService.BulkMessageResult(3, 2, 1), result);
        assertEquals(2, calls.size());
    }

    @Test
    void theReminderSequenceStopsTextingWithoutCreditsAndTriesAgainNextTime() throws Exception {
        for (int i = 1; i <= 3; i++) member(i).setPastDueSince(LocalDate.now().minusDays(8).toString());
        ReminderSequenceService sequence = new ReminderSequenceService(store, new SmsService(store, connected()));
        int due = sequence.preview(LocalDate.now()).size();
        assertEquals(3, due);
        answer = refused("Out of quota", 0);
        ReminderSequenceService.RunResult result = sequence.run(LocalDate.now());
        assertEquals(1, calls.size());
        assertEquals(3, result.notSent());
        assertTrue(result.summary().contains("no texts went out") && result.summary().contains("stopped early"), result.summary());
        assertEquals(due, sequence.preview(LocalDate.now()).size(), "still due");
        answer = sent(10);
        assertEquals(3, sequence.run(LocalDate.now()).texts());
        assertNotNull(member(3).getLastRemindedAt());
    }

    @Test
    void withoutAKeyTextsAreADryRunThatReachesNobody() throws Exception {
        credentials.save(KEY.toCharArray(), false);
        SmsService sms = new SmsService(store, provider(true, KEY));
        assertFalse(sms.isLiveConfigured(), "switched off, and the server's key is held back by simulation mode");
        assertEquals("Simulated text", sms.sendSequenceText(member(1), "Hi").outcome());
        assertTrue(calls.isEmpty());
        assertEquals("SIMULATED", store.getSmsLogs().getFirst().getDeliveryMode());
        assertNull(member(1).getLastRemindedAt());
        assertEquals("", sms.lastSendNote());
        assertTrue(provider(false, KEY).isConfigured(), "a server install can turn it on from its environment");
    }

    @Test
    void theReminderDateIsSavedOnTheMemberAndInstallmentAndSurvivesARestart() throws Exception {
        PaymentInstallment installment = new PaymentInstallment();
        installment.setId("i1");
        installment.setAmount(200);
        installment.setDueDate(LocalDate.now().toString());
        member(1).setInstallments(new java.util.ArrayList<>(List.of(installment)));
        store.save();
        TextQueueService queue = new TextQueueService(store, new SmsService(store, connected()));
        TextQueueService.Sent text = new TextQueueService.Sent("member", "m1", List.of("i1"), "Hi", "SENT");
        answer = refused("Sending URLs is disabled", 38);
        TextQueueService.AutoSent failed = queue.autoSend(text);
        assertEquals("link", failed.next());
        assertNull(member(1).getLastRemindedAt());
        answer = sent(37);
        TextQueueService.AutoSent result = queue.autoSend(text);
        assertTrue(result.ok());
        assertEquals("37 Textbelt credits left.", result.credits());

        Member reopened = openStore().findMemberById("m1").orElseThrow();
        assertTrue(reopened.getLastRemindedAt().startsWith(LocalDate.now().toString()));
        assertEquals(reopened.getLastRemindedAt(), reopened.getInstallments().getFirst().getLastRemindedAt());
        assertTrue(openStore().getSmsLogs().stream().anyMatch(log -> "TEXTBELT LIVE".equals(log.getDeliveryMode())));
        assertNull(member(2).getLastRemindedAt());
    }

    @Test
    void creditsAreCountedByMessagePart() {
        assertEquals(0, TextCredits.needed(" "));
        assertEquals(1, TextCredits.needed("a".repeat(160)));
        assertEquals(2, TextCredits.needed("a".repeat(161)));
        assertEquals(2, TextCredits.needed("a".repeat(306)));
        assertEquals(3, TextCredits.needed("a".repeat(307)));
        assertEquals(2, TextCredits.needed("a".repeat(159) + "€"), "takes the room of two");
        assertEquals(1, TextCredits.needed("a".repeat(68) + "\uD83D\uDE00"));
        assertEquals(2, TextCredits.needed("a".repeat(70) + "’"), "a curly apostrophe shortens the whole text");
    }

    @Test
    void lowCreditsWarnOnceAndRunningOutWarnsEveryDayOnlyWhileTextingIsOn() throws Exception {
        TextbeltSmsProvider textbelt = connected();
        NotificationService alerts = new NotificationService(store, null, new SmsService(store, textbelt));
        LocalDate today = LocalDate.of(2026, 12, 22);
        java.util.function.Function<LocalDate, List<NotificationService.Alert>> credits =
                day -> alerts.currentAlerts(day).stream().filter(alert -> "credits".equals(alert.kind())).toList();
        assertTrue(credits.apply(today).isEmpty(), "nothing is known yet");
        textbelt.checkQuota();
        assertTrue(credits.apply(today).isEmpty(), "38 is above the warning");
        store.getSettings().setSmsLowCredits(38);
        assertEquals("Only 38 Textbelt credits left", credits.apply(today).getFirst().title());
        assertEquals(credits.apply(today).getFirst().key(), credits.apply(today.plusDays(1)).getFirst().key(), "mentioned once a month");

        answer = sent(0);
        assertTrue(new SmsService(store, textbelt).sendQueued(member(1), List.of(), "Hi").sent());
        assertEquals("No texting credits left", credits.apply(today).getFirst().title());
        assertFalse(credits.apply(today).getFirst().key().equals(credits.apply(today.plusDays(1)).getFirst().key()));
        credentials.save(null, false);
        assertTrue(credits.apply(today).isEmpty(), "off means no warnings");
    }

    @Test
    void theKeyIsEncryptedAndStaysOutOfTheDataFileAndExports() throws Exception {
        connected();
        Path file = store.companionFile(SmsCredentialStore.FILE_SUFFIX);
        store.save();
        for (String text : List.of(Files.readString(file), Files.readString(directory.resolve("store.json")),
                new String(store.exportData(), StandardCharsets.UTF_8))) assertFalse(text.contains(KEY));
        credentials.save(null, false);
        assertEquals(KEY, credentials.apiKey(), "turning it off keeps the key");

        SmsCredentialStore otherComputer = new SmsCredentialStore(() -> "other-secret".toCharArray(), store::companionFile, "Test store");
        assertThrows(IllegalStateException.class, otherComputer::apiKey);
        Files.writeString(file, "{ damaged");
        assertNull(credentials.connection(), "a damaged file means not connected, not a crash");
        assertFalse(provider(true, "").testConnection().ok());
    }

    @Test
    void theKeyOnlyTravelsOverHttps() {
        assertThrows(IllegalArgumentException.class, () -> new TextbeltSmsProvider(credentials, true, "", "http://example.com"));
        assertNotNull(new TextbeltSmsProvider(credentials, true, "", "https://textbelt.com"));
    }

    @Test
    void settingsCheckTheKeyAndOfferToRemoveOldSignInDetails() throws Exception {
        TextbeltSmsProvider textbelt = provider(true, "");
        SmsSettingsController settings = new SmsSettingsController(credentials, textbelt, store);
        assertEquals("Enter your Textbelt API key.", toast(settings, ""));
        assertTrue(toast(settings, "has a space in it").contains("doesn't look like"));
        assertTrue(toast(settings, KEY + "_test").contains("without _test"));
        assertNull(credentials.connection());
        assertTrue(toast(settings, KEY).contains("is on"));
        textbelt.checkQuota();
        assertEquals(38, settings.status().quota().remaining());
        assertTrue(toast(settings, "another-key").contains("is on"));
        assertNull(settings.status().quota(), "credits belong to a key");

        for (String suffix : SmsCredentialStore.RETIRED_SUFFIXES) {
            Files.writeString(store.companionFile(suffix), "{\"authToken\":\"old\"}");
            assertTrue(settings.status().retired());
            settings.removeRetired(new RedirectAttributesModelMap());
            assertFalse(settings.status().retired());
        }
        assertTrue(settings.status().live(), "the Textbelt key is kept");
        settings.disconnect(new RedirectAttributesModelMap());
        assertFalse(settings.status().live());
    }

    private static String toast(SmsSettingsController settings, String key) {
        RedirectAttributesModelMap redirect = new RedirectAttributesModelMap();
        settings.save(key, true, null, redirect);
        return (String) redirect.getFlashAttributes().get("toast");
    }
}
