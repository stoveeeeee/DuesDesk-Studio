package com.fraternity.dues;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

/** Payment plans on the Calendar: scheduled, overdue and paid entries, and no installment counted twice. */
class PlanCalendarTest {
    private static final LocalDate TODAY = LocalDate.now();

    @TempDir Path directory;
    private Store store;

    @BeforeEach
    void setUp() {
        store = open();
        store.addMember(new Member("m1", "Alex Member", "555-000-0000", 600, 0, 0, "Payment Plan", "Never", false));
        plan(TODAY.minusDays(10), TODAY.plusDays(20), TODAY.plusDays(50));
    }

    private Store open() {
        Store store = new Store();
        ReflectionTestUtils.setField(store, "DATA_FILE", directory.resolve("store.json").toString());
        store.init();
        return store;
    }

    private void plan(LocalDate... dates) {
        List<Store.PlanRow> rows = java.util.Arrays.stream(dates).map(date -> new Store.PlanRow(null, date.toString(), "", 200)).toList();
        Store.ChangeResult saved = store.savePaymentPlan("m1", new Store.PlanRequest(PaymentPlans.DATES, 0, rows.getFirst().dueDate(), null, rows));
        assertTrue(saved.ok(), saved.message());
    }

    private Member member() { return store.findMemberById("m1").orElseThrow(); }
    private PaymentInstallment installment(int index) { return member().getInstallments().get(index); }

    /** What the Calendar shows, as "state date amount". */
    private List<String> shown() {
        return PaymentPlans.entries(member(), TODAY).stream().map(entry -> entry.state() + " " + entry.date() + " " + entry.amount()).toList();
    }
    private double collected() { return member().getPaymentHistory().stream().mapToDouble(PaymentRecord::getAmount).sum(); }
    private double expected() {
        return PaymentPlans.entries(member(), TODAY).stream().filter(entry -> !entry.isPaid()).mapToDouble(PaymentPlans.Entry::amount).sum();
    }

    private FlowEntry deposit(String id, String payer, double amount, LocalDate date) {
        FlowEntry entry = new FlowEntry();
        entry.setId(id);
        entry.setDate(date.toString());
        entry.setAmount(amount);
        entry.setCounterparty(payer);
        entry.setDescription("dues");
        entry.setSource("Venmo");
        entry.setReconciliationStatus("PENDING");
        store.recordProcessedEmails(List.of(entry), java.util.Map.of(), null, null);
        return entry;
    }

    @Test
    void unpaidInstallmentsAreScheduledOrOverdueOnTheirDueDate() {
        assertEquals(List.of("overdue " + TODAY.minusDays(10) + " 200.0", "scheduled " + TODAY.plusDays(20) + " 200.0",
                "scheduled " + TODAY.plusDays(50) + " 200.0"), shown());
        assertTrue(store.pausePaymentPlan("m1", TODAY).ok());
        assertEquals(List.of(), shown(), "a paused plan expects nothing");
    }

    @Test
    void markingPaidMovesTheInstallmentToTheDayItWasPaidAndCountsItOnce() {
        LocalDate paidOn = TODAY.minusDays(2);
        assertTrue(store.markInstallmentPaid("m1", installment(1).getId(), paidOn, TODAY).ok());
        assertEquals(List.of("overdue " + TODAY.minusDays(10) + " 200.0", "paid " + paidOn + " 200.0", "scheduled " + TODAY.plusDays(50) + " 200.0"),
                shown(), "the chosen installment is paid, not the earliest");
        assertEquals(200, collected(), 0.001);
        assertEquals(400, expected(), 0.001);
        assertEquals(400, member().getTotalOwed(), 0.001);

        assertFalse(store.markInstallmentPaid("m1", installment(1).getId(), paidOn, TODAY).ok(), "a second click records nothing");
        assertFalse(store.markInstallmentPaid("m1", installment(0).getId(), TODAY.plusDays(1), TODAY).ok(), "not in the future");
        assertEquals(200, collected(), 0.001);

        store = open();
        assertEquals("paid " + paidOn + " 200.0", shown().get(1), "kept after a restart");
    }

    @Test
    void aPartialPaymentIsPartPaidAndPartStillExpected() {
        assertTrue(store.recordPayment("m1", new PaymentRecord(TODAY.toString(), 260, "Dues", "key-1")));
        assertEquals(List.of("paid " + TODAY + " 200.0", "paid " + TODAY + " 60.0", "scheduled " + TODAY.plusDays(20) + " 140.0",
                "scheduled " + TODAY.plusDays(50) + " 200.0"), shown());
        assertEquals(600, collected() + expected(), 0.001);
    }

    @Test
    void aReconciledDepositPaysTheInstallmentOnTheDepositDate() {
        deposit("d1", "Someone Else", 200, TODAY.minusDays(3));
        assertTrue(store.confirmReconciliation("d1", "m1", false));
        assertEquals("paid " + TODAY.minusDays(3) + " 200.0", shown().getFirst());
        assertEquals(200, collected(), 0.001);
    }

    @Test
    void aDepositImportedAfterMarkingPaidIsTiedToThatPayment() {
        assertTrue(store.markInstallmentPaid("m1", installment(0).getId(), TODAY, TODAY).ok());
        deposit("d1", "Alex Member", 200, TODAY.minusDays(1));
        assertTrue(store.confirmReconciliation("d1", "m1", false));
        assertTrue(store.tiedToRecordedPayment("d1"));
        assertEquals(200, collected(), 0.001, "the same money is counted once");
        assertEquals(400, member().getTotalOwed(), 0.001);

        // A second deposit of the same amount is other money.
        deposit("d2", "Alex Member", 200, TODAY);
        assertTrue(store.confirmReconciliation("d2", "m1", false));
        assertEquals(400, collected(), 0.001);
        assertEquals(200, expected(), 0.001);
    }

    @Test
    void aDepositAlreadyWaitingIsFoundWhenItsInstallmentIsMarkedPaid() {
        deposit("d1", "Alex Member", 200, TODAY.minusDays(1));
        assertEquals("d1", store.waitingDeposit("m1", installment(1).getId()).orElseThrow().getId());
        assertTrue(store.confirmReconciliation("d1", "m1", false, installment(1).getId()));
        assertEquals("paid " + TODAY.minusDays(1) + " 200.0", shown().get(1));
        assertTrue(store.waitingDeposit("m1", installment(0).getId()).isEmpty());
        deposit("d2", "Stranger", 200, TODAY);
        assertTrue(store.waitingDeposit("m1", installment(0).getId()).isEmpty(), "only this member's deposits");
    }

    @Test
    void aDiscountCoversAnInstallmentWithoutCountingAsMoneyReceived() {
        store.addMemberAdjustment("m1", "DISCOUNT", "Scholarship", 200, "", TODAY);
        PaymentPlans.Entry entry = PaymentPlans.entries(member(), TODAY).getFirst();
        assertEquals("paid", entry.state());
        assertFalse(entry.counted());
        assertTrue(entry.paidText().startsWith("Covered by a discount"), entry.paidText());
    }

    @Test
    void installmentsPaidBeforePaymentsWereNotedTakeTheirDateFromThePaymentHistory() throws Exception {
        LocalDate paidOn = TODAY.minusDays(12);
        assertTrue(store.recordPayment("m1", new PaymentRecord(paidOn.toString(), 200, "Dues", "key-1")));
        Path file = directory.resolve("store.json");
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode saved = (ObjectNode) mapper.readTree(file.toFile());
        saved.withArray("members").get(0).withArray("installments").forEach(item -> ((ObjectNode) item).remove("receipts"));
        mapper.writeValue(file.toFile(), saved);
        assertFalse(Files.readString(file).contains("receipts"));

        store = open();
        PaymentPlans.Entry entry = PaymentPlans.entries(member(), TODAY).getFirst();
        assertEquals(paidOn, entry.date());
        assertTrue(entry.counted());

        member().getPaymentHistory().clear();
        entry = PaymentPlans.entries(member(), TODAY).getFirst();
        assertEquals(TODAY.minusDays(10), entry.date(), "with no payment to go by it stays on its due date");
        assertFalse(entry.counted(), "and adds nothing to that day");
    }

    @Test
    void editingThePlanKeepsPaymentsAndReminderDates() {
        assertTrue(store.recordPayment("m1", new PaymentRecord(TODAY.toString(), 260, "Dues", "key-1")));
        PaymentInstallment part = installment(1);
        part.setLastRemindedAt("2026-01-05T10:00:00");
        assertTrue(store.savePaymentPlan("m1", new Store.PlanRequest(PaymentPlans.DATES, 0, TODAY.plusDays(30).toString(), null,
                List.of(new Store.PlanRow(part.getId(), TODAY.plusDays(30).toString(), "", 340)))).ok());
        PaymentInstallment kept = member().getInstallments().stream().filter(item -> item.getId().equals(part.getId())).findFirst().orElseThrow();
        assertEquals(60, kept.getReceipts().getFirst().amount(), 0.001);
        assertNotNull(kept.getLastRemindedAt());
        assertEquals(340 - 60, expected(), 0.001);
    }

    @Test
    void aFailedSaveLeavesThePlanAsItWas() throws Exception {
        List<String> before = shown();
        ReflectionTestUtils.setField(store, "DATA_FILE", directory.resolve("store.json/blocked/store.json").toString());
        try {
            store.markInstallmentPaid("m1", installment(0).getId(), TODAY, TODAY);
            org.junit.jupiter.api.Assertions.fail("the save should have failed");
        } catch (IllegalStateException expected) {
            assertEquals(before, shown());
            assertEquals(0, collected(), 0.001);
        }
    }
}
