package com.fraternity.dues;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The advisor against a real store and a stand-in AI service on this computer. */
class AiAdvisorServiceTest {
    private static final String KEY = "test-key-123456";
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Call(String path, String authorization, String body) {
        JsonNode json() throws Exception { return JSON.readTree(body); }
    }

    @TempDir Path directory;
    private final LocalDate today = LocalDate.now();
    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private final Deque<String> answers = new ConcurrentLinkedDeque<>();
    private volatile int status = 200;
    private HttpServer server;
    private Store store;
    private AiCredentialStore credentials;
    private FinancialSnapshotService snapshots;
    private String social;

    private static String says(String reply, String... followUps) {
        try {
            String content = JSON.writeValueAsString(Map.of("reply", reply, "followUps", List.of(followUps)));
            return JSON.writeValueAsString(Map.of("choices", List.of(Map.of("message", Map.of("content", content)))));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            calls.add(new Call(exchange.getRequestURI().getPath(), exchange.getRequestHeaders().getFirst("Authorization"),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            String answer = answers.size() > 1 ? answers.pollFirst() : answers.peekFirst();
            if (answer == null) return; // Never answers.
            byte[] reply = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
        store = new Store();
        ReflectionTestUtils.setField(store, "DATA_FILE", directory.resolve("store.json").toString());
        store.init();
        // Cash 5,000 + 100 paid; IHQ 2,000 due in 24 days; a 300 bill before it. So 2,800 can be spent.
        Member jake = new Member("m1", "Jake Morrison", "(555) 234-0001", 700, 700, 0, "Delinquent", "Never", false);
        Member jose = new Member("m2", "José Núñez", "(555) 234-0002", 250.50, 250.50, 0, "Delinquent", "Never", false);
        Member plan = new Member("m3", "Wendell Ashcroft", "(555) 234-0003", 500, 0, 0, "Payment Plan", "Never", false);
        for (Member member : List.of(jake, jose, plan)) store.addMember(member);
        Member saved = store.findMemberById("m3").orElseThrow();
        store.change(saved, () -> {
            saved.setPaymentHistory(new ArrayList<>(List.of(new PaymentRecord(today.toString(), 100, "Secret note from Aunt Carol"))));
            saved.setInstallments(new ArrayList<>(List.of(new PaymentInstallment("a", today.plusDays(14).toString(), "Dues", 200),
                    new PaymentInstallment("b", today.plusDays(30).toString(), "Dues", 300))));
        });
        AppSettings settings = store.getSettings();
        settings.setOpeningCashBalance(5000);
        settings.setIhqBillAmount(2000);
        settings.setIhqDueDate(today.plusDays(24).toString());
        settings.setUpcomingBills("Insurance | " + today.plusDays(5) + " | 300");
        store.save();
        social = store.saveChairBudget("Social", 1000).getId();
        store.saveChairBudget("Jake", 200);
        credentials = new AiCredentialStore(() -> "system-secret".toCharArray(), store::companionFile, "Test store");
        snapshots = new FinancialSnapshotService(store);
    }

    @AfterEach
    void tearDown() { server.stop(0); }

    private AiAdvisorService advisor(String proxy) {
        return new AiAdvisorService(snapshots, store, credentials, proxy, AiAdvisorService.GEMINI, AiAdvisorService.GEMINI_MODEL, "", Duration.ofMillis(600));
    }
    private String address() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"; }
    private AiAdvisorService connected() throws Exception {
        credentials.save(KEY.toCharArray(), address(), "test-model");
        return advisor("");
    }
    private FinancialSnapshotService.Purchase shirts(double amount) {
        return new FinancialSnapshotService.Purchase(amount, "Rush shirts for Jake and José, call 555-234-0001", "soon", social);
    }

    private static String buy(double amount) {
        return "Can we spend " + FinancialSnapshotService.money(amount) + " on rush shirts from the Social budget soon?";
    }

    @Test
    void theSnapshotUsesTheSameAmountsAsTheOtherPages() {
        FinancialSnapshotService.Snapshot snapshot = snapshots.build(shirts(850), null, today);
        FinancialOverviewService.FinancialSnapshot page = new FinancialOverviewService(store).snapshot(today);
        assertEquals(page.overallCash(), snapshot.cashOnHand());
        assertEquals(page.spendableCash(), snapshot.availableToSpend());
        assertEquals(5100, snapshot.cashOnHand());
        assertEquals(2800, snapshot.availableToSpend());
        assertEquals(Money.cents(snapshot.cashOnHand() - snapshot.ihqBill().remaining() - snapshot.otherBillsScheduled()), snapshot.availableToSpend());
        assertEquals(24L, snapshot.ihqBill().daysUntilDue());
        assertEquals(new FinancialSnapshotService.ScheduledInflows(200, 500), snapshot.scheduledInflows());
        assertEquals(PaymentPlans.projection(store.getMembers(), today).next30(), snapshot.scheduledInflows().next30Days());
        assertEquals(950.50, snapshot.overdueDues().total());
        assertEquals(2, snapshot.overdueDues().memberCount());

        assertEquals(4250, snapshot.proposedPurchase().postPurchaseBalance());
        assertEquals(1950, snapshot.proposedPurchase().availableAfterPurchase());
        assertTrue(snapshot.proposedPurchase().leavesEnoughForIhq());
        assertEquals("Social", snapshot.proposedPurchase().category());
        assertEquals("fits", snapshot.proposedPurchase().verdict());
        assertEquals(150, snapshot.scenarios().chairBudgets().getFirst().remainingIfItPaysAll());
        assertEquals(425, snapshot.scenarios().splitWithAnotherGroup().getFirst().chapterShare());
    }

    @Test
    void theVerdictFollowsTheMoney() {
        assertEquals("tight", snapshots.build(shirts(1001), null, today).proposedPurchase().verdict(), "over the chair's own budget");
        assertEquals("tight", snapshots.build(shirts(2800), null, today).proposedPurchase().verdict());
        FinancialSnapshotService.Snapshot over = snapshots.build(shirts(3400), null, today);
        assertEquals("does not fit", over.proposedPurchase().verdict());
        assertFalse(over.proposedPurchase().leavesEnoughForIhq());
        assertEquals(600, over.scenarios().shortBy());
        assertEquals(1, over.scenarios().overdueMembersNeeded());
        assertEquals(2, snapshots.build(shirts(3700), null, today).scenarios().overdueMembersNeeded());
        assertNull(snapshots.build(shirts(4000), null, today).scenarios().overdueMembersNeeded(), "even everyone paying is not enough");
        assertEquals(-100, over.scenarios().ifYouWait30Days().availableAfterPurchase());
        assertEquals(1133.34, snapshots.build(shirts(3400), null, today).scenarios().splitWithAnotherGroup().get(1).chapterShare(), "never adds up to less than the price");
    }

    @Test
    void anEmptyChapterStillGetsAnAnswer() {
        Store empty = StoreMock.create();
        org.mockito.Mockito.when(empty.getSettings()).thenReturn(new AppSettings());
        FinancialSnapshotService.Snapshot snapshot = new FinancialSnapshotService(empty).build(new FinancialSnapshotService.Purchase(50, "snacks", "routine", null), null, today);
        assertNull(snapshot.ihqBill());
        assertEquals("No, the money isn't there. You have $0 on hand, and this is $50 for snacks.", AdvisorSummary.purchase(snapshot).split("\n\n")[0]);
        for (String question : AdvisorSummary.followUps(snapshot)) assertFalse(AdvisorSummary.followUp(snapshot, question).isBlank());
        assertTrue(AdvisorSummary.followUp(snapshot, "ihq?").startsWith("No IHQ bill is set"));
    }

    @Test
    void nothingAboutAPersonIsSent() throws Exception {
        answers.add(says("Yeah, you can swing $850."));
        AiAdvisorService advisor = connected();
        AiAdvisorService.Conversation conversation = new AiAdvisorService.Conversation();
        advisor.ask(conversation, "Should we spend $850 on Rush shirts for Jake and José, call 555-234-0001?", today);
        AiAdvisorService.Answer answer = advisor.ask(conversation, "What if Jake Morrison and nunez pay, or wendell? jake@example.com", today);
        assertEquals("What if Jake Morrison and nunez pay, or wendell? jake@example.com", answer.asked(), "the treasurer still sees their own words");
        assertEquals(2, calls.size());
        for (Call call : calls) {
            String sent = call.body().toLowerCase(java.util.Locale.ROOT);
            for (String secret : List.of("jake", "morrison", "jos", "nunez", "núñez", "wendell", "ashcroft", "carol", "555", "234-0001", "example.com", "m1\"", "insurance")) {
                assertFalse(sent.contains(secret), secret);
            }
        }
        JsonNode messages = calls.getLast().json().path("messages");
        assertEquals("Should we spend $850 on Rush shirts for a member and a member, call [removed]?", messages.get(1).path("content").asText());
        assertTrue(messages.get(0).path("content").asText().contains("\"category\":\"Budget 2\""), "a budget named after a person");
    }

    @Test
    void theAiIsAskedInTheChatFormatAndRemembersTheLastSevenQuestions() throws Exception {
        answers.add(says("Certainly! Yeah, you can swing **$850**.\n\nThat leaves $1,950.", "What if we split this with Social?", "Can we do $999?", "How many overdue guys need to pay first?"));
        AiAdvisorService advisor = connected();
        AiAdvisorService.Conversation conversation = new AiAdvisorService.Conversation();
        AiAdvisorService.Answer answer = advisor.ask(conversation, buy(850), today);
        assertEquals("ai", answer.source());
        assertEquals("Yeah, you can swing $850.\n\nThat leaves $1,950.", answer.reply());
        assertEquals(List.of("What if we split this with Social?", "How many overdue guys need to pay first?"), answer.followUps(), "a question with a made-up figure is dropped");
        Call call = calls.getFirst();
        assertEquals("/v1/chat/completions", call.path());
        assertEquals("Bearer " + KEY, call.authorization());
        assertEquals("test-model", call.json().path("model").asText());
        assertEquals("json_object", call.json().path("response_format").path("type").asText());

        for (int i = 0; i < 9; i++) advisor.ask(conversation, "How about it " + "again ".repeat(i) + "?", today);
        assertEquals(1 + 7 * 2 + 1, calls.getLast().json().path("messages").size());
        assertEquals(7, advisor.history(conversation).size());
        advisor.ask(conversation, buy(100), today);
        assertEquals(7, advisor.history(conversation).size(), "a new purchase carries the conversation on");
        assertEquals(100, advisor.history(conversation).getLast().purchase().amount());
        assertNull(advisor.history(conversation).getFirst().purchase());
        advisor.clear(conversation);
        assertTrue(advisor.history(conversation).isEmpty());
    }

    @Test
    void aFigureThatIsNotInTheBooksIsNeverShown() throws Exception {
        AiAdvisorService advisor = connected();
        answers.add(says("Yeah, that leaves you $1,975."));
        answers.add(says("Yeah, that leaves you $1,950."));
        AiAdvisorService.Answer corrected = advisor.ask(new AiAdvisorService.Conversation(), buy(850), today);
        assertEquals("Yeah, that leaves you $1,950.", corrected.reply());
        assertTrue(calls.get(1).body().contains("$1,975"), "it is told what was wrong");

        answers.clear();
        answers.add(says("Yeah, that leaves you $1,975."));
        AiAdvisorService.Answer replaced = advisor.ask(new AiAdvisorService.Conversation(), buy(850), today);
        assertEquals("duesdesk", replaced.source());
        assertTrue(replaced.reply().startsWith("Yeah, you can swing $850 for rush shirts"), replaced.reply());
        assertTrue(replaced.note().contains("got a figure wrong"));

        answers.clear();
        answers.add(says("Yeah, go for it."));
        assertEquals("duesdesk", advisor.ask(new AiAdvisorService.Conversation(), buy(3400), today).source(), "a yes to something that does not fit");
    }

    @Test
    void repliesAreTidied() {
        assertEquals("You'd have $132,155.20 left, or $1.5k.", AiAdvisorService.tidy("Great question! you'd have **$132,155.2** left, or $1.5k."));
        assertTrue(AiAdvisorService.PROMPT.startsWith("You are the financial advisor inside DuesDesk"), "advisor-proxy only answers instructions that start like this");
    }

    @Test
    void theGuardKnowsTheWaysAFigureIsWritten() {
        AdvisorGuard guard = new AdvisorGuard(JSON.valueToTree(snapshots.build(shirts(850), List.of(600.0), today)), List.of("what about $600?"));
        for (String fine : List.of("$5,100 on hand", "$5.1k on hand", "$950 or $950.50 or $951", "2 overdue guys", "two members", "24 days", "2 weeks",
                "850 bucks", "$600 works", "one guy", "the " + today.plusDays(24).getDayOfMonth() + "th")) assertEquals(List.of(), guard.unknown(fine), fine);
        for (String wrong : List.of("$5,101", "$6k", "3 overdue guys", "five members", "9 days", "77%", "849 dollars", "$1.2 million")) assertEquals(1, guard.unknown(wrong).size(), wrong);
        assertEquals(List.of(600.0, 1200.0), AdvisorGuard.amounts("what about $600, or 1.2k in 2 weeks with 30 guys by the 15th?"));
        assertEquals(List.of(500.0), AdvisorGuard.amounts("could we do 500 for Formal 2027"));
        assertEquals(List.of(), AdvisorGuard.amounts("wait 2 weeks, 3 ways, 50%"));
    }

    @Test
    void withoutAnAiEveryQuestionStillGetsAnAnswer() {
        AiAdvisorService advisor = advisor("");
        AiAdvisorService.Conversation conversation = new AiAdvisorService.Conversation();
        AiAdvisorService.Answer answer = advisor.ask(conversation, buy(3400), today);
        assertEquals("duesdesk", answer.source());
        assertNull(answer.note());
        assertTrue(answer.reply().startsWith("I'd hold off. $3,400 for rush shirts"), answer.reply());
        assertTrue(answer.reply().contains("If the biggest balance got paid, you could cover this."), answer.reply());
        assertEquals(3, answer.followUps().size());
        assertTrue(advisor.ask(conversation, AdvisorSummary.SPLIT, today).reply().startsWith("That works. Split 2 ways with another group, your share is $1,700."));
        assertTrue(advisor.ask(conversation, "How does it look if we wait 2 weeks?", today).reply().startsWith("Still short. $200"));
        assertEquals(1, advisor.history(conversation).getLast().followUps().size(), "questions already asked are not suggested again");
        assertTrue(advisor.ask(conversation, "ok what about $600?", today).reply().startsWith("$600 works. It would leave you $2,200 free"));
        assertTrue(advisor.ask(conversation, "is ihq ok", today).reply().startsWith("You still have $2,000 to send to IHQ"));
        assertTrue(advisor.ask(conversation, "how's social doing", today).reply().equals("Social has $1,000 left of its $1,000 budget."));
        assertFalse(advisor.ask(conversation, "tell me a joke", today).reply().isBlank());
        assertEquals(0, calls.size());

        // DuesDesk's own answers pass the check the AI's have to.
        for (double amount : new double[]{850, 1001, 2800, 3400, 3700, 4000, 6000}) {
            FinancialSnapshotService.Snapshot snapshot = snapshots.build(shirts(amount), null, today);
            AdvisorGuard guard = new AdvisorGuard(JSON.valueToTree(snapshot), List.of());
            List<String> texts = new ArrayList<>(List.of(AdvisorSummary.purchase(snapshot)));
            for (String question : List.of("split", "split with social", "3 ways", "wait", "wait a month", "overdue", "ihq", "cash", "?")) texts.add(AdvisorSummary.followUp(snapshot, question));
            for (String text : texts) assertEquals(List.of(), guard.unknown(text).stream().filter(figure -> !figure.contains(String.valueOf(amount))
                    && !text.contains("over budget") && !text.contains("blows the")).toList(), text);
        }
    }

    @Test
    void anUnreachableOrRefusingServiceFallsBackAndSaysWhy() throws Exception {
        AiAdvisorService advisor = connected();
        AiAdvisorService.Answer slow = advisor.ask(new AiAdvisorService.Conversation(), buy(850), today);
        assertEquals("duesdesk", slow.source());
        assertTrue(slow.note().startsWith("Couldn't reach the AI"));

        answers.add("[{\"error\":{\"code\":400,\"message\":\"Please pass a valid API key\"}}]");
        status = 400;
        assertTrue(advisor.ask(new AiAdvisorService.Conversation(), buy(850), today).note().contains("didn't accept your key"));
        answers.clear();
        answers.add("{\"error\":{\"message\":\"No, " + KEY + " can't do that\"}}");
        for (Map.Entry<Integer, String> refusal : Map.of(400, "No, [your key] can't do that", 401, "didn't accept your key", 404, "Check the model name", 429, "out of requests", 503, "having trouble").entrySet()) {
            status = refusal.getKey();
            AiAdvisorService.Answer refused = advisor.ask(new AiAdvisorService.Conversation(), buy(850), today);
            assertEquals("duesdesk", refused.source());
            assertTrue(refused.note().contains(refusal.getValue()), refused.note());
        }
        server.stop(0);
        assertTrue(advisor.test().startsWith("Couldn't reach the AI."), advisor.test());
    }

    @Test
    void aProxyNeedsNoKey() throws Exception {
        answers.add(says("Yeah, you can."));
        AiAdvisorService advisor = advisor(address() + "/chat/completions");
        assertEquals("duesdesk", advisor.settings().service());
        assertEquals("ai", advisor.ask(new AiAdvisorService.Conversation(), buy(850), today).source());
        assertNull(calls.getFirst().authorization());
        assertEquals("/v1/chat/completions", calls.getFirst().path());
        for (String bad : List.of("http://example.com/v1", "https://user:pw@example.com", "ftp://example.com", "https://", "https://example.com/v1?key=1")) assertFalse(AiAdvisorService.validEndpoint(bad), bad);
    }

    @Test
    void theKeyIsEncryptedOutsideTheDataFileAndStaysWithItsService() throws Exception {
        AiAdvisorController controller = new AiAdvisorController(advisor(""), credentials);
        assertEquals("off", controller.status().service());
        assertTrue(save(controller, "gemini", "", "").contains("Enter your API key"));
        save(controller, "gemini", "", KEY);
        assertEquals(new AiCredentialStore.Connection(AiAdvisorService.GEMINI, AiAdvisorService.GEMINI_MODEL, true, false), credentials.connection());
        assertEquals(KEY, credentials.apiKey());
        try (var files = Files.list(directory)) {
            for (Path file : files.toList()) assertFalse(Files.readString(file).contains(KEY), file.toString());
        }
        assertFalse(new String(store.exportData(), StandardCharsets.UTF_8).contains("gemini"));
        assertTrue(save(controller, "groq", "", "").contains("Enter the key for the new service"));
        assertTrue(save(controller, "other", "https://evil.example/v1", "").contains("Enter the key for the new service"));
        assertEquals(AiAdvisorService.GEMINI, credentials.connection().endpoint());
        save(controller, "gemini", "", "");
        assertEquals(KEY, credentials.apiKey(), "saving without a key keeps the old one");
        save(controller, "duesdesk", "", "");
        assertNull(credentials.connection());
        assertTrue(save(controller, "other", "http://example.com", "").contains("https://"));
        save(controller, "other", "https://proxy.example/v1/", "");
        assertEquals("https://proxy.example/v1", credentials.connection().endpoint());
        assertNull(credentials.apiKey());
    }

    @Test
    void theSharedServiceNeedsNoSetupAndCanBeTurnedOff() throws Exception {
        answers.add(says("Yeah, you can."));
        AiAdvisorService advisor = advisor(address());
        AiAdvisorController controller = new AiAdvisorController(advisor, credentials);
        assertEquals("duesdesk", controller.status().service());
        save(controller, "gemini", "", KEY);
        assertEquals("gemini", controller.status().service());
        save(controller, "off", "", "");
        assertNull(credentials.apiKey(), "turning it off forgets the key");
        assertEquals("off", controller.status().service());
        AiAdvisorService.Answer quiet = advisor.ask(new AiAdvisorService.Conversation(), buy(850), today);
        assertEquals("duesdesk", quiet.source());
        assertNull(quiet.note());
        assertEquals(0, calls.size(), "nothing is sent while it is off");
        save(controller, "duesdesk", "", "");
        assertEquals("ai", advisor.ask(new AiAdvisorService.Conversation(), buy(850), today).source());

        // Nobody who uses the app can fix the shared service, so it doesn't talk about keys.
        status = 401;
        assertEquals("The AI isn't available right now, so this answer is DuesDesk's own.", advisor.ask(new AiAdvisorService.Conversation(), buy(850), today).note());
    }

    private static String save(AiAdvisorController controller, String service, String endpoint, String key) {
        RedirectAttributesModelMap redirect = new RedirectAttributesModelMap();
        controller.save(service, endpoint, "other".equals(service) ? "some-model" : "", key, redirect);
        return (String) redirect.getFlashAttributes().get("toast");
    }
}
