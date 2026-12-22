package com.fraternity.dues;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

/** Mobile Access against a stand-in for the sync service, which keeps to the contract in web/README.md. */
class MobileSyncServiceTest {
    private static final LocalDate TODAY = LocalDate.now();
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path directory;
    private Store store;
    private HttpServer server;
    private MobileSyncService sync;
    /** "PUT snapshot", in the order they arrived. */
    private final List<String> calls = Collections.synchronizedList(new ArrayList<>());
    private volatile JsonNode snapshot;
    private volatile String secret, syncId;
    private volatile int phones, failWith;
    private volatile String failOn = "";
    private final ArrayNode actions = JSON.createArrayNode();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/sync/", exchange -> {
            String call = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath().substring("/api/sync/".length());
            byte[] body = exchange.getRequestBody().readAllBytes();
            String key = exchange.getRequestHeaders().getFirst("Authorization"), id = exchange.getRequestHeaders().getFirst("X-DuesDesk-Sync-Id");
            calls.add(call);
            int status = 200;
            ObjectNode answer = JSON.createObjectNode();
            if (call.equals(failOn)) status = failWith;
            else if (secret == null && !call.equals("PUT snapshot") || secret != null && !(secret.equals(key) && syncId.equals(id))) status = 401;
            else switch (call) {
                case "PUT snapshot" -> { secret = key; syncId = id; snapshot = JSON.readTree(body); }
                case "GET actions" -> answer.set("actions", actions.deepCopy());
                case "POST actions/ack" -> {
                    List<String> done = new ArrayList<>();
                    JSON.readTree(body).path("actionIds").forEach(item -> done.add(item.asText()));
                    for (int i = actions.size() - 1; i >= 0; i--) if (done.contains(actions.get(i).path("id").asText())) actions.remove(i);
                }
                case "POST pair/start" -> answer.put("code", "048291").put("expiresAt", Instant.now().plusSeconds(600).toString());
                case "GET pair/status" -> answer.put("phones", phones);
                case "POST pair/revoke" -> { answer.put("revoked", phones); phones = 0; }
                case "DELETE snapshot" -> { secret = null; snapshot = null; actions.removeAll(); }
                default -> status = 404;
            }
            byte[] reply = answer.toString().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
        store = new Store();
        ReflectionTestUtils.setField(store, "DATA_FILE", directory.resolve("store.json").toString());
        store.init();
        store.addMember(new Member("m1", "Alex Example", "555-000-0001", 600.10, 150.05, 0, "Delinquent", "Never", false));
        store.addMember(new Member("m2", "Bailey Sample", "555-000-0002", 0, 0, 0, "Paid", "Never", false));
        store.savePaymentPlan("m1", new Store.PlanRequest(PaymentPlans.DATES, 0, TODAY.minusDays(10).toString(), null, List.of(
                new Store.PlanRow(null, TODAY.minusDays(10).toString(), "", 150.05), new Store.PlanRow(null, TODAY.plusDays(20).toString(), "", 450.05))));
        AppSettings settings = store.getSettings();
        settings.setChapterName("Example Chapter");
        settings.setOpeningCashBalance(1234.56);
        settings.setIhqBillAmount(900);
        settings.setIhqDueDate(TODAY.plusDays(40).toString());
        store.save();
        store.saveChairBudget("Social", 1000);
        sync = service("system-secret");
    }

    @AfterEach
    void tearDown() { server.stop(0); }

    private MobileSyncService service(String rootSecret) {
        return new MobileSyncService(store, rootSecret::toCharArray, store::companionFile, "Test store",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/", Duration.ofSeconds(2), Duration.ZERO);
    }
    private Member member(String id) { return store.findMemberById(id).orElseThrow(); }
    private String installment(int index) { return member("m1").getInstallments().get(index).getId(); }
    private Path file() { return store.companionFile(MobileSyncService.FILE_SUFFIX); }

    private String fromPhone(String type, String... payload) {
        String id = UUID.randomUUID().toString();
        ObjectNode action = actions.addObject().put("id", id).put("type", type).put("createdAt", Instant.now().toString());
        ObjectNode fields = action.putObject("payload");
        for (int i = 0; i < payload.length; i += 2) fields.put(payload[i], payload[i + 1]);
        return id;
    }
    private String markPaid(int index, LocalDate day) {
        return fromPhone("MARK_PAYMENT_PAID", "memberId", "m1", "installmentId", installment(index), "paidOn", day.toString());
    }

    @Test
    void nothingIsSentUntilItIsEnabled() {
        sync.check();
        sync.sendLastChanges();
        assertTrue(calls.isEmpty());
        assertFalse(sync.status().on());
        assertFalse(Files.exists(file()));
    }

    @Test
    void enablingSendsTheChapterAndPairingShowsACode() throws Exception {
        assertThrows(MobileSyncService.SyncException.class, sync::pair);
        assertEquals(List.of(), calls);
        sync.enable();
        assertEquals(List.of("GET actions", "PUT snapshot"), calls);
        MobileSyncService.Link link = sync.pair();
        assertEquals(List.of("GET actions", "POST pair/start", "GET pair/status"), calls.subList(2, calls.size()));
        assertTrue(link.expiresInSeconds() > 590 && link.expiresInSeconds() <= 600, "" + link.expiresInSeconds());
        assertEquals("048291", link.code());
        assertTrue(link.url().endsWith("/mobile?code=048291") && !link.url().contains("//mobile"), link.url());
        assertTrue(secret.matches("Bearer [0-9a-f]{64}"));
        assertEquals(syncId, UUID.fromString(syncId).toString());

        assertEquals("Example Chapter", snapshot.at("/summary/chapterName").asText());
        assertEquals(123456, snapshot.at("/summary/cashOnHandCents").asLong());
        assertEquals(Math.round(Finances.cashOnHand(store) * 100), snapshot.at("/summary/cashOnHandCents").asLong());
        assertEquals(15005, snapshot.at("/summary/overdueCents").asLong());
        assertEquals("[90000,0,\"" + TODAY.plusDays(40) + "\"]", JSON.createArrayNode().add(snapshot.at("/summary/ihq/totalCents"))
                .add(snapshot.at("/summary/ihq/collectedCents")).add(snapshot.at("/summary/ihq/dueDate")).toString());
        assertEquals("{\"id\":\"m1\",\"name\":\"Alex Example\",\"status\":\"Member\",\"balanceCents\":60010,\"overdueCents\":15005}", snapshot.at("/members/0").toString());
        assertEquals(1, snapshot.path("paymentPlans").size(), "only members who still have something to pay on a plan");
        assertEquals("[true,false]", JSON.valueToTree(snapshot.at("/paymentPlans/0/installments").findValues("overdue")).toString());
        assertEquals(store.isSociallyCleared(member("m1")), snapshot.at("/socialClearance/0/cleared").asBoolean());
        assertEquals("[100000,0]", JSON.createArrayNode().add(snapshot.at("/chairBudgets/0/capCents")).add(snapshot.at("/chairBudgets/0/spentCents")).toString());
        assertFalse(snapshot.toString().contains("555"), "phone numbers stay here");
    }

    @Test
    void theKeyIsEncryptedAndInNoBackupOrExport() throws Exception {
        sync.enable();
        String key = secret.substring("Bearer ".length());
        assertFalse(Files.readString(file()).contains(key));
        store.save();
        BackupEncryptionService encryption = new BackupEncryptionService();
        List<String> copies = new ArrayList<>(List.of(Files.readString(directory.resolve("store.json")), new String(store.exportData(), StandardCharsets.UTF_8)));
        copies.add(new String(encryption.decrypt(encryption.encrypt(store.exportData(), "correct horse".toCharArray()), "correct horse".toCharArray()), StandardCharsets.UTF_8));

        List<String> names = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(new java.io.ByteArrayInputStream(new FinanceDocumentService(store).handoffPackage("correct horse".toCharArray())))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                names.add(entry.getName());
                byte[] content = zip.readAllBytes();
                copies.add(new String(entry.getName().endsWith(".ddbk") ? encryption.decrypt(content, "correct horse".toCharArray()) : content, StandardCharsets.ISO_8859_1));
            }
        }
        assertEquals(3, names.size(), "the backup, the summary and the instructions: " + names);
        // The data file's own backup copy sits beside it, and holds no key either.
        try (var files = Files.list(directory)) {
            for (Path each : files.filter(Files::isRegularFile).filter(each -> !each.equals(file())).toList()) copies.add(Files.readString(each, StandardCharsets.ISO_8859_1));
        }
        for (String copy : copies) {
            assertFalse(copy.contains(key) || copy.contains(syncId) || copy.contains("syncSecret"));
        }
        assertTrue(copies.get(2).contains("Alex Example"), "the backups were really read");
    }

    @Test
    void aPaymentMarkedWhileTheLaptopIsClosedIsRecordedWhenItOpensAndStays() throws Exception {
        sync.enable();
        sync.sendLastChanges(); // DuesDesk quits.
        markPaid(0, TODAY);
        assertEquals(600.10, member("m1").getTotalOwed(), 0.001);

        reopen();
        service("system-secret").check(); // The first check after it opens.
        assertEquals(450.05, member("m1").getTotalOwed(), 0.001);
        assertEquals(45005, snapshot.at("/members/0/balanceCents").asLong());
        assertTrue(actions.isEmpty());

        reopen();
        service("system-secret").check();
        assertEquals(450.05, member("m1").getTotalOwed(), 0.001);
        assertEquals(1, member("m1").getPaymentHistory().size());
        assertTrue(member("m1").getInstallments().getFirst().isPaid());
    }
    private void reopen() {
        store = new Store();
        ReflectionTestUtils.setField(store, "DATA_FILE", directory.resolve("store.json").toString());
        store.init();
    }

    @Test
    void beingOfflineChangesNothingAndTheNextCycleCatchesUp() throws Exception {
        sync.enable();
        ReflectionTestUtils.setField(sync, "origin", "http://127.0.0.1:1");
        ReflectionTestUtils.setField(sync, "nextCheck", Instant.EPOCH);
        sync.check(); // Nothing is thrown.
        assertTrue(sync.status().problem().contains("internet connection"));
        assertTrue(store.changeMembershipStatus("m2", "Alumni").ok());
        sync.check(); // Not yet: it waits for the next cycle.
        Instant next = (Instant) ReflectionTestUtils.getField(sync, "nextCheck");
        assertTrue(Duration.between(Instant.now(), next).toSeconds() <= 60);

        ReflectionTestUtils.setField(sync, "origin", "http://127.0.0.1:" + server.getAddress().getPort());
        ReflectionTestUtils.setField(sync, "nextCheck", Instant.EPOCH);
        sync.check();
        assertEquals("", sync.status().problem());
        assertEquals("Alumni", snapshot.at("/members/1/status").asText());
    }

    @Test
    void aChangeIsSentOnceSavingHasSettled() throws Exception {
        MobileSyncService patient = new MobileSyncService(store, "system-secret"::toCharArray, store::companionFile, "Test store",
                "http://127.0.0.1:" + server.getAddress().getPort(), Duration.ofSeconds(2), MobileSyncService.QUIET);
        patient.enable();
        calls.clear();
        store.changeMembershipStatus("m2", "Inactive");
        patient.check();
        assertEquals(List.of(), calls, "more may be coming");
        Files.setLastModifiedTime(directory.resolve("store.json"), java.nio.file.attribute.FileTime.from(Instant.now().minusSeconds(4)));
        patient.check();
        assertEquals(List.of("GET actions", "PUT snapshot"), calls);
    }

    @Test
    void theKeyOnlyFollowsTheSitesOwnRedirect() {
        String home = "https://duesdeskapp.com";
        assertEquals("https://www.duesdeskapp.com", MobileSyncService.twin(home, "https://www.duesdeskapp.com/api/sync/snapshot"));
        assertEquals(home, MobileSyncService.twin("https://www.duesdeskapp.com", "https://duesdeskapp.com/api/sync/snapshot"));
        for (String elsewhere : List.of("http://www.duesdeskapp.com/", "https://www.duesdeskapp.com.example.org/", "https://example.org/", "https://www.duesdeskapp.com:8443/",
                "https://me@www.duesdeskapp.com/", "//example.org/", "/login", "not a url")) assertEquals(null, MobileSyncService.twin(home, elsewhere), elsewhere);
    }

    @Test
    void aPaymentMarkedOnThePhoneIsRecordedOnceThenSentThenAcknowledged() throws Exception {
        sync.enable();
        calls.clear();
        double cash = Finances.cashOnHand(store);
        markPaid(0, TODAY.minusDays(1));
        sync.syncNow();

        assertEquals(List.of("GET actions", "PUT snapshot", "POST actions/ack"), calls);
        assertTrue(actions.isEmpty());
        assertEquals(450.05, member("m1").getTotalOwed(), 0.001);
        assertEquals(0, member("m1").getPastDueBalance(), 0.001);
        assertEquals(cash + 150.05, Finances.cashOnHand(store), 0.001);
        PaymentRecord payment = member("m1").getPaymentHistory().getLast();
        assertEquals(TODAY.minusDays(1).toString(), payment.getDate());
        assertEquals("[45005,0]", JSON.createArrayNode().add(snapshot.at("/members/0/balanceCents")).add(snapshot.at("/summary/overdueCents")).toString());
        assertEquals(MobileSyncService.ACTIVITY, store.getActivityLog().stream().filter(entry -> "m1".equals(entry.getMemberId())).map(ActivityEntry::getSource).reduce((a, b) -> b).orElseThrow());
        assertTrue(sync.status().changes().getFirst().text().startsWith("Alex Example's $150.05 installment is marked paid"), sync.status().changes().toString());
    }

    @Test
    void aSyncCutShortNeverMakesAChangeTwice() throws Exception {
        sync.enable();
        fromPhone("UPDATE_MEMBER_STATUS", "memberId", "m2", "status", "Alumni");
        failOn = "POST actions/ack";
        failWith = 500;
        assertThrows(MobileSyncService.SyncException.class, sync::syncNow);
        assertEquals("Alumni", member("m2").getMembershipStatus());
        store.changeMembershipStatus("m2", "Member"); // The treasurer puts it back on the laptop.

        failOn = "";
        MobileSyncService restarted = service("system-secret");
        restarted.syncNow();
        assertEquals("Member", member("m2").getMembershipStatus());
        assertEquals("Member", snapshot.at("/members/1/status").asText());
        assertTrue(actions.isEmpty());
        assertEquals("", restarted.status().problem());
    }

    @Test
    void aWaitingDepositIsUsedInsteadOfASecondPayment() throws Exception {
        FlowEntry deposit = new FlowEntry();
        deposit.setId("d1");
        deposit.setDate(TODAY.toString());
        deposit.setSource("Venmo");
        deposit.setCounterparty("Alex Example");
        deposit.setDescription("dues");
        deposit.setAmount(150.05);
        deposit.setReconciliationStatus("PENDING");
        store.recordProcessedEmails(List.of(deposit), java.util.Map.of(), null, null);
        double cash = Finances.cashOnHand(store);
        sync.enable();
        markPaid(0, TODAY);
        sync.syncNow();
        assertEquals(cash, Finances.cashOnHand(store), 0.001, "the deposit was already in cash");
        assertEquals(450.05, member("m1").getTotalOwed(), 0.001);
        assertTrue(sync.status().changes().getFirst().text().startsWith("Alex Example: Marked paid with the Venmo deposit"));
    }

    @Test
    void changesThatNoLongerFitAreSkippedAndSaid() throws Exception {
        sync.enable();
        markPaid(0, TODAY.plusDays(1)); // The phone is in a later time zone.
        markPaid(0, TODAY);
        fromPhone("UPDATE_MEMBER_STATUS", "memberId", "gone", "status", "Alumni");
        fromPhone("UPDATE_MEMBER_STATUS", "memberId", "m2", "status", "President");
        fromPhone("ADD_MEMBER_NOTE", "memberId", "m2", "note", "Pays on Fridays");
        String unknown = fromPhone("SEND_TEXT", "memberId", "m2");
        sync.syncNow();

        assertEquals(TODAY.toString(), member("m1").getPaymentHistory().getLast().getDate());
        assertEquals(1, member("m1").getPaymentHistory().size());
        assertEquals(List.of(true, false, false, false, true), sync.status().changes().reversed().stream().map(MobileSyncService.Change::ok).toList());
        assertEquals("A payment for Alex Example was skipped. That installment is already paid.", sync.status().changes().get(3).text());
        assertEquals("Note about Bailey Sample: Pays on Fridays", store.getActivityLog().getLast().getSummary());
        assertEquals(1, actions.size(), "a change this version doesn't know waits for one that does");
        assertEquals(unknown, actions.get(0).path("id").asText());
    }

    @Test
    void aChangeThatCanNotBeSavedStaysOnTheServer() throws Exception {
        sync.enable();
        calls.clear();
        markPaid(0, TODAY);
        Object path = ReflectionTestUtils.getField(store, "DATA_FILE");
        Path blocked = Files.writeString(directory.resolve("a-file"), "");
        Path secretFile = file();
        MobileSyncService elsewhere = new MobileSyncService(store, "system-secret"::toCharArray, suffix -> suffix.isEmpty() ? directory.resolve("store.json") : secretFile,
                "Test store", "http://127.0.0.1:" + server.getAddress().getPort(), Duration.ofSeconds(2), Duration.ZERO);
        ReflectionTestUtils.setField(store, "DATA_FILE", blocked.resolve("store.json").toString());
        assertThrows(MobileSyncService.SyncException.class, elsewhere::syncNow);
        ReflectionTestUtils.setField(store, "DATA_FILE", path);
        assertEquals(List.of("GET actions"), calls);
        assertEquals(1, actions.size());
        assertEquals(600.10, member("m1").getTotalOwed(), 0.001);
        assertTrue(elsewhere.status().problem().contains("could not be saved"));
        elsewhere.syncNow();
        assertEquals(450.05, member("m1").getTotalOwed(), 0.001);
        assertTrue(actions.isEmpty());
    }

    @Test
    void theBackgroundCheckOnlySendsRealChanges() throws Exception {
        sync.enable();
        calls.clear();
        sync.check();
        store.save(); // Written again with the same figures.
        touch();
        sync.check();
        assertEquals(List.of(), calls);
        store.changeMembershipStatus("m2", "Inactive");
        touch();
        sync.check();
        assertEquals(List.of("GET actions", "PUT snapshot"), calls);
        assertEquals("Inactive", snapshot.at("/members/1/status").asText());

        calls.clear();
        store.changeMembershipStatus("m2", "Alumni");
        touch();
        sync.sendLastChanges();
        assertEquals(List.of("PUT snapshot"), calls);
        assertEquals("Alumni", snapshot.at("/members/1/status").asText());
    }
    /** Some disks keep a file's time only to the second. */
    private void touch() throws Exception {
        Path data = directory.resolve("store.json");
        Files.setLastModifiedTime(data, java.nio.file.attribute.FileTime.from(Files.getLastModifiedTime(data).toInstant().plusSeconds(2)));
    }

    @Test
    void turningOffDeletesTheOnlineCopyEvenLater() throws Exception {
        sync.enable();
        failOn = "DELETE snapshot";
        failWith = 503;
        assertTrue(sync.turnOff().contains("keep trying"));
        assertTrue(sync.status().leaving() && !sync.status().on());
        calls.clear();
        store.changeMembershipStatus("m2", "Inactive");
        sync.check();
        sync.syncNow();
        sync.sendLastChanges();
        assertEquals(List.of(), calls, "nothing is sent once it is off");
        assertEquals("Member", snapshot.at("/members/1/status").asText());

        failOn = "";
        service("system-secret").check(); // The next time DuesDesk opens.
        assertEquals(null, snapshot);
        assertFalse(Files.exists(file()));
        assertEquals("Mobile Access is off.", sync.turnOff());
        String before = syncId;
        sync.enable();
        assertFalse(before.equals(syncId), "linking again starts fresh");
    }

    @Test
    void aFirstLinkThatFailsLeavesItOff() {
        failOn = "GET actions";
        failWith = 404;
        assertEquals("Mobile Access isn't available yet. Try again later.", assertThrows(MobileSyncService.SyncException.class, sync::enable).getMessage());
        assertFalse(Files.exists(file()));
        server.stop(0);
        assertTrue(assertThrows(MobileSyncService.SyncException.class, sync::enable).getMessage().contains("internet connection"));
        assertFalse(Files.exists(file()));
        assertFalse(sync.status().on());
    }

    @Test
    void aKeyFromAnotherComputerCanBeTurnedOffAndReplaced() throws Exception {
        sync.enable();
        MobileSyncService other = service("another-computer");
        other.check();
        assertTrue(other.status().problem().contains("can't be read"), other.status().problem());
        assertTrue(other.turnOff().contains("90 days"));
        assertFalse(Files.exists(file()));
        Files.writeString(file(), "not json");
        assertTrue(other.status().on());
        other.turnOff();
        assertFalse(Files.exists(file()));
    }

    @Test
    void unlinkingCountsThePhones() throws Exception {
        phones = 2;
        sync.enable();
        assertEquals(2, sync.pair().phones());
        assertEquals(2, sync.status().phones());
        assertEquals(2, sync.unlinkPhones());
        assertEquals(0, sync.status().phones());
        assertTrue(sync.status().on());
    }
}
