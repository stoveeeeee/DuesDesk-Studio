package com.fraternity.dues;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

class TextQueueServiceTest {
    private static final LocalDate TODAY = LocalDate.now();

    @TempDir Path directory;
    private Store store;
    private TextQueueService service;

    @BeforeEach
    void setUp() {
        open();
        store.addMember(member("m1", "Alex Member", "(555) 000-0001", 600, false));
        store.addMember(member("m2", "Lee, Jordan", "+1 555 000 0002", 300, false));
        store.addMember(member("m3", "Pat Muted", "555-000-0003", 100, true));
        store.addMember(member("m4", "Sam Nophone", "n/a", 100, false));
        List<Store.PlanRow> rows = List.of(new Store.PlanRow(null, TODAY.minusDays(20).toString(), "", 150),
                new Store.PlanRow(null, TODAY.minusDays(5).toString(), "", 150), new Store.PlanRow(null, TODAY.plusDays(25).toString(), "", 300));
        assertTrue(store.savePaymentPlan("m1", new Store.PlanRequest(PaymentPlans.DATES, 0, rows.getFirst().dueDate(), null, rows)).ok());
    }

    private void open() {
        store = new Store();
        ReflectionTestUtils.setField(store, "DATA_FILE", directory.resolve("store.json").toString());
        store.init();
        SmsService sms = new SmsService(store);
        service = new TextQueueService(store, sms);
    }

    private static Member member(String id, String name, String phone, double owed, boolean muted) {
        return new Member(id, name, phone, owed, 0, 0, "Payment Plan", "Never", muted);
    }

    private TextQueueService.Queue queue(String installmentId, String message, String... ids) {
        return service.queue(new TextQueueService.Request(List.of(ids), null, null, null, installmentId, message), TODAY);
    }

    @Test
    void aGroupQueueHoldsWhoCanBeTextedAndSaysWhoWasLeftOut() {
        TextQueueService.Queue queue = queue(null, null, "m1", "m2", "m3", "m4", "gone", "m1");
        assertEquals(List.of("m1", "m2"), queue.recipients().stream().map(TextQueueService.Recipient::id).toList());
        assertEquals(List.of("Pat Muted: muted", "Sam Nophone: no phone number"), queue.skipped().stream().map(item -> item.name() + ": " + item.reason()).toList());
        assertFalse(queue.autoSend(), "nothing is set up, and nothing has to be");

        TextQueueService.Recipient alex = queue.recipients().getFirst();
        assertEquals("Alex", alex.firstName());
        assertEquals("5550000001", alex.phone());
        assertEquals("$300.00", alex.amountDue(), "both overdue installments");
        assertEquals(PaymentPlans.shortDate(TODAY.minusDays(20), TODAY), alex.nextDueDate());
        assertEquals(2, alex.installmentIds().size());
        assertEquals("Jordan", queue.recipients().getLast().firstName());
        assertEquals("+15550000002", queue.recipients().getLast().phone());
        assertEquals(1, queue(null, null, "m3").recipients().size(), "a muted member picked on their own can be texted");
    }

    @Test
    void aTextCanBeAboutOneInstallmentAndCarriesThePaymentLink() {
        store.getSettings().setChapterCashServiceHandles(List.of(new PaymentLinks.Handle(PaymentLinks.VENMO, "@Chapter")));
        String last = store.findMemberById("m1").orElseThrow().getInstallments().getLast().getId();
        TextQueueService.Recipient alex = queue(last, null, "m1").recipients().getFirst();
        assertEquals("$300.00", alex.amountDue());
        assertEquals(PaymentPlans.shortDate(TODAY.plusDays(25), TODAY), alex.nextDueDate());
        assertEquals(List.of(last), alex.installmentIds());
        assertTrue(alex.paymentLink().contains("recipients=Chapter&amount=300.00"), alex.paymentLink());
        assertNull(alex.message(), "the drawer fills the template");
        assertEquals("Hey Alex Member!", queue(null, "Hey {name}!", "m1").recipients().getFirst().message());
    }

    @Test
    void loggingATextIsKeptOnTheMemberAndInstallmentsAfterARestart() {
        TextQueueService.Recipient alex = queue(null, null, "m1").recipients().getFirst();
        Store.ChangeResult logged = service.log(new TextQueueService.Sent("member", "m1", alex.installmentIds(), "Hi Alex", "OPENED"));
        assertTrue(logged.ok());
        assertEquals("Texted " + PaymentPlans.shortDate(TODAY, TODAY), logged.message());
        assertTrue(store.getActivityLog().stream().noneMatch(entry -> String.valueOf(entry.getEntityLabel()).contains("lastRemindedAt")));

        open();
        Member saved = store.findMemberById("m1").orElseThrow();
        assertTrue(saved.getLastRemindedAt().startsWith(TODAY.toString()));
        assertEquals(logged.message(), saved.getTextedLabel());
        assertEquals(2, saved.getInstallments().stream().filter(item -> item.getLastRemindedAt() != null).count());
        assertEquals("MESSAGES APP", store.getSmsLogs().getFirst().getDeliveryMode());
        assertNull(store.findMemberById("m2").orElseThrow().getLastRemindedAt());
        assertEquals("Never", store.findMemberById("m2").orElseThrow().getTextedLabel());
        assertFalse(service.log(new TextQueueService.Sent("member", "gone", List.of(), "Hi", "SENT")).ok());
    }

    @Test
    void autoSendIsRefusedInsteadOfSimulatedWhenNoProviderIsOn() {
        assertFalse(service.autoSend(new TextQueueService.Sent("member", "m1", List.of(), "Hi", "SENT")).ok());
        assertEquals("Never", store.findMemberById("m1").orElseThrow().getLastTextedDate());
        assertTrue(store.getSmsLogs().isEmpty());
    }

    @Test
    void residentsGetTheRentMessage() {
        Resident resident = new Resident("r1", "Robin Resident", "555-000-0009", "12", 500, 125, 0);
        store.addResident(resident);
        TextQueueService.Queue queue = service.queue(new TextQueueService.Request(null, null, null, "balance", null, null), TODAY);
        assertTrue(queue.recipients().getFirst().message().contains("125.00"), queue.recipients().getFirst().message());
        assertTrue(service.log(new TextQueueService.Sent("resident", "r1", null, "Hi", "SENT")).ok());
        assertTrue(store.findResidentById("r1").orElseThrow().getLastRemindedAt().startsWith(TODAY.toString()));
    }

    @Test
    void theConversationShowsWhetherTheyAnswered() {
        assertEquals("Not texted yet", service.conversation("m1").status());
        service.log(new TextQueueService.Sent("member", "m1", List.of(), "Dues are late", "SENT"));
        assertEquals("No reply yet", service.conversation("m1").status());
        TextQueueService.Conversation answered = service.reply("m1", "  Paying Friday  ");
        assertTrue(answered.ok());
        assertTrue(answered.status().startsWith("Replied "), answered.status());
        assertTrue(answered.texted().endsWith("· replied"), answered.texted());

        open();
        assertEquals(List.of("Dues are late", "Paying Friday"), service.conversation("m1").lines().stream().map(TextQueueService.Line::body).toList());
        assertEquals("Sent by you", service.conversation("m1").lines().getFirst().how());
        assertTrue(service.conversation("m2").lines().isEmpty(), "each person has their own");
        assertTrue(service.reply("m2", "").ok(), "a reply can be noted without what it said");
        assertFalse(service.reply("gone", "Hi").ok());
        assertFalse(service.reply("m1", "x".repeat(1601)).ok());

        for (TextQueueService.Line line : service.conversation("m1").lines()) assertTrue(service.removeText("m1", line.id()).ok());
        assertEquals("Not texted yet", service.conversation("m1").status());
        assertEquals("Never", store.findMemberById("m1").orElseThrow().getTextedLabel(), "a text that never went out leaves no trace");
        assertFalse(service.removeText("m1", "gone").ok());
    }

    @Test
    void aLongConversationKeepsTheNewestTexts() {
        for (int i = 0; i < 205; i++) store.addText(new TextMessage("t" + i, "m1", TODAY.atTime(1, 0).plusSeconds(i).toString(), false, "Text " + i, "SENT BY HAND"));
        assertEquals(200, store.getTexts("m1").size());
        assertEquals("Text 204", store.getTexts("m1").getLast().body());
        assertEquals("Text 5", store.getTexts("m1").getFirst().body());
    }
}
