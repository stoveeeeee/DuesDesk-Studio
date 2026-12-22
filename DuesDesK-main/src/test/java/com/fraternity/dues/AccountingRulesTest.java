package com.fraternity.dues;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.ui.ExtendedModelMap;
import org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** The money rules, checked on a real store: nothing is lost, counted twice, or different from one page to the next. */
class AccountingRulesTest {

    private static final LocalDate TODAY = LocalDate.now();

    @TempDir Path folder;
    private Store store;

    @BeforeEach
    void setUp() { store = open("store.json"); }

    private Store open(String file) {
        Store opened = new Store();
        ReflectionTestUtils.setField(opened, "DATA_FILE", folder.resolve(file).toString());
        opened.init();
        return opened;
    }

    private Member add(String id, double owed, double pastDue) {
        store.addMember(new Member(id, "Person " + id, "5550100", owed, pastDue, 0, "Payment Plan", "Never", false));
        return store.findMemberById(id).orElseThrow();
    }

    private static PaymentRecord payment(double amount, String key) { return new PaymentRecord(TODAY.toString(), amount, "Cash", key); }

    private static FlowEntry deposit(String id, double amount) {
        FlowEntry entry = new FlowEntry(id, TODAY.toString(), "Deposit", "Someone", amount, "Bank");
        entry.setReconciliationStatus("PENDING");
        return entry;
    }

    @Test
    void anOverpaymentIsKeptAsCreditAndUsedByTheNextCharge() {
        Member member = add("a", 100, 40);
        assertTrue(store.recordPayment("a", payment(130, "k")));
        assertEquals(0, member.getTotalOwed());
        assertEquals(0, member.getPastDueBalance());
        assertEquals(30, member.getCreditBalance());
        assertTrue(store.addMemberCharge("a", "Formal", 50, TODAY.plusDays(5), false));
        assertEquals(20, member.getTotalOwed());
        assertEquals(0, member.getCreditBalance());
        assertEquals(20, member.getCharges().getFirst().getRemainingAmount(), "the credit went toward the charge");
        assertEquals(130, Finances.duesCollected(member));
        assertEquals(130, Finances.cashOnHand(store));
    }

    @Test
    void removingAChargeThatWasPaidLeavesTheMoneyWithTheMember() {
        Member member = add("a", 0, 0);
        store.addMemberCharge("a", "Shirt", 25, TODAY.plusDays(5), false);
        store.recordPayment("a", payment(25, "k"));
        store.removeMemberCharge("a", member.getCharges().getFirst().getId());
        assertEquals(0, member.getTotalOwed());
        assertEquals(25, member.getCreditBalance());
        assertEquals(25, Finances.duesCollected(member));
    }

    @Test
    void anImportedDepositIsCountedOnceBeforeAndAfterItIsMatched() {
        add("a", 100, 0);
        store.addManualFlowEntry(deposit("d1", 60));
        store.addManualFlowEntry(deposit("d2", 15));
        store.addManualFlowEntry(deposit("d3", 9));
        assertEquals(84, Finances.cashOnHand(store));
        assertTrue(store.confirmReconciliation("d1", "a"));
        assertEquals(84, Finances.cashOnHand(store));
        assertTrue(store.keepAsOtherIncome("d2"));
        assertEquals(84, Finances.cashOnHand(store));
        assertTrue(store.ignoreReconciliation("d3"));
        assertEquals(75, Finances.cashOnHand(store));
        assertEquals(60, Finances.duesCollected(store.getMembers()));
        assertFalse(store.confirmReconciliation("d1", "a"), "matched once");
        assertTrue(store.removeMember("a"));
        assertEquals(75, Finances.cashOnHand(store), "the bank deposit is still real after the member is deleted");
    }

    @Test
    void paidThisMonthComesFromPaymentsAndStartsOverEachMonth() {
        Member member = add("a", 500, 0);
        store.recordPayment("a", new PaymentRecord(TODAY.minusMonths(2).toString(), 100, "Cash", "old"));
        store.recordPayment("a", payment(40, "new"));
        assertEquals(40, store.getMembers().getFirst().getPaidThisMonth());
        assertEquals(40, Finances.duesCollectedThisMonth(store));
        assertEquals(140, Finances.duesCollected(member));
    }

    @Test
    void aFileFromBeforeKeepsItsAmountsAndItsOldPaidThisMonthIsNotShownAsNew() throws Exception {
        String old = """
                {"members":[{"id":"m","name":"Marcus Vance","phoneNumber":"555","totalOwed":200,"pastDueBalance":50,"paidThisMonth":150,"status":"Delinquent",
                  "lastTextedDate":"Never","muteReminders":false,"paymentHistory":[{"date":"2025-03-02","amount":100,"description":"Dues","idempotencyKey":"k1"}]}],
                 "settings":{"openingCashBalance":1000},"metricHistory":[{"date":"2025-03-10","values":{}}],
                 "smsLogs":[{"timestamp":"Mar 09, 02:15 PM","memberName":"Marcus Vance","phoneNumber":"555","message":"Hi","deliveryMode":"SENT BY HAND","date":"2025-03-09"},
                   {"timestamp":"Mar 08, 02:15 PM","memberName":"Marcus Vance","phoneNumber":"555","message":"Not sent","deliveryMode":"SIMULATED","date":"2025-03-08"}]}""";
        Files.writeString(folder.resolve("old.json"), old);
        Store updated = open("old.json");
        Store restored = open("restored.json");
        restored.importData(old.getBytes(StandardCharsets.UTF_8));
        for (Store each : List.of(updated, restored, open("restored.json"))) {
            Member member = each.getMembers().getFirst();
            assertEquals(200, member.getTotalOwed());
            assertEquals(50, member.getPastDueBalance());
            assertEquals(0, member.getPaidThisMonth(), "that was March");
            assertEquals(150, Finances.duesCollected(member), "and still counts as collected");
            assertEquals(1100, Finances.cashOnHand(each));
            assertEquals(50, Finances.duesMissingFromCash(each));
            assertEquals(List.of("Hi"), each.getTexts("m").stream().map(TextMessage::body).toList());
            assertEquals("2025-03-09T14:15", each.getTexts("m").getFirst().at());
        }
    }

    @Test
    void aLateFeeWaitsForTheGracePeriodAndIsAddedOnce() {
        Member member = add("a", 0, 0);
        store.getSettings().setLateFeesEnabled(true);
        store.getSettings().setLateFeeGraceDays(3);
        store.addMemberCharge("a", "Dues", 100, TODAY.minusDays(3), true);
        assertEquals(100, store.getMembers().getFirst().getTotalOwed());
        member.getCharges().getFirst().setDueDate(TODAY.minusDays(4).toString());
        store.getMembers();
        store.getMembers();
        assertEquals(2, member.getCharges().size());
        assertTrue(member.getPastDueBalance() <= member.getTotalOwed());
    }

    @Test
    void rentGoesToCashFlowOnlyWhenItIsNotThereAlready() {
        store.addResident(new Resident("r", "Room Mate", "", "2", 500, 500, 0));
        assertTrue(store.recordRentPayment("r", 200, TODAY, true));
        assertEquals(200, Finances.cashOnHand(store));
        assertTrue(store.recordRentPayment("r", 350, TODAY, false));
        assertEquals(200, Finances.cashOnHand(store));
        Resident resident = store.findResidentById("r").orElseThrow();
        assertEquals(0, resident.getBalanceDue());
        assertEquals(50, resident.getCreditBalance());
        assertEquals(550, resident.getPaidThisMonth());
        assertEquals(0, Finances.duesCollectedThisMonth(store), "rent is not dues");
    }

    @Test
    void aFailedSaveChangesNothing() throws Exception {
        Member member = add("a", 100, 40);
        store.addMemberCharge("a", "Shirt", 25, TODAY.plusDays(5), false);
        String charge = member.getCharges().getFirst().getId();
        byte[] before = store.exportData();
        Path blocked = Files.writeString(folder.resolve("blocked"), "x");
        ReflectionTestUtils.setField(store, "DATA_FILE", blocked.resolve("store.json").toString());
        List<Runnable> changes = List.of(() -> store.recordPayment("a", payment(10, "k")), () -> store.addMemberCharge("a", "X", 5, TODAY, false),
                () -> store.removeMemberCharge("a", charge), () -> store.removeMember("a"), () -> store.recordReply("a", "ok"),
                () -> store.addMember(new Member("b", "B", "", 1, 0, 0, "Payment Plan", "Never", false)),
                () -> store.change(member, () -> member.setTotalOwed(1)));
        for (Runnable change : changes) assertThrows(IllegalStateException.class, change::run);
        assertEquals(new String(before, StandardCharsets.UTF_8), new String(store.exportData(), StandardCharsets.UTF_8));
    }

    @Test
    void anyMixOfChangesKeepsTheBooksInBalance() {
        Random random = new Random(7);
        for (int i = 0; i < 6; i++) add("m" + i, 100 * i, 50 * i);
        double billed = Finances.owed(store.getMembers());
        double collected = 0;
        for (int step = 0; step < 400; step++) {
            String id = "m" + random.nextInt(6);
            Member member = store.findMemberById(id).orElseThrow();
            double amount = Money.cents(random.nextInt(1, 20_000) / 100.0);
            switch (random.nextInt(3)) {
                case 0 -> { assertTrue(store.recordPayment(id, payment(amount, "p" + step))); collected += amount; }
                case 1 -> { assertTrue(store.addMemberCharge(id, "Charge", amount, TODAY.plusDays(random.nextInt(-9, 9)), random.nextBoolean())); billed += amount; }
                default -> {
                    if (member.getCharges().isEmpty()) continue;
                    ChargeRecord charge = member.getCharges().get(random.nextInt(member.getCharges().size()));
                    billed -= charge.getAmount();
                    store.removeMemberCharge(id, charge.getId());
                }
            }
            for (Member each : store.getMembers()) {
                assertTrue(each.getTotalOwed() >= 0 && each.getCreditBalance() >= 0, "never below zero");
                assertTrue(each.getTotalOwed() < .005 || each.getCreditBalance() < .005, "never owes and has credit at once");
                assertTrue(each.getPastDueBalance() <= each.getTotalOwed() + .001, "late money is part of what is owed");
                assertTrue(each.getCharges().stream().mapToDouble(ChargeRecord::getRemainingAmount).sum() <= each.getTotalOwed() + .01,
                        "unpaid charges are part of what is owed, step " + (step));
            }
        }
        List<Member> members = store.getMembers();
        double credit = members.stream().mapToDouble(Member::getCreditBalance).sum();
        assertEquals(billed, collected + Finances.owed(members) - credit, .01, "everything billed is either paid, owed, or offset by credit");
        assertEquals(collected, Finances.cashOnHand(store), .01);
        assertEquals(collected, open("store.json").getMembers().stream().mapToDouble(Finances::duesCollected).sum(), .01);
    }

    @Test
    void everyPageShowsTheSameAmounts() {
        store.getSettings().setOpeningCashBalance(250);
        store.getSettings().setIhqBillAmount(1000);
        add("a", 300, 100);
        add("b", 80, 0);
        store.recordPayment("a", payment(125.55, "k"));
        store.recordPayment("b", payment(100, "k2"));
        store.addManualFlowEntry(new FlowEntry("out", TODAY.toString(), "Pizza", "Shop", -30, "Manual"));
        store.addManualFlowEntry(deposit("d", 45));
        DashboardController pages = new DashboardController(store, new SmsService(store));

        ExtendedModelMap dues = new ExtendedModelMap();
        pages.dashboard(1, null, dues);
        ExtendedModelMap numbers = new ExtendedModelMap();
        pages.numbers(null, numbers);
        ExtendedModelMap flow = new ExtendedModelMap();
        pages.flow("all", null, null, flow);
        var snapshot = (FinancialOverviewService.FinancialSnapshot) numbers.getAttribute("financialSnapshot");

        assertEquals(490.55, Finances.cashOnHand(store));
        assertEquals(490.55, snapshot.overallCash());
        assertEquals(490.55, 250 + ((Number) flow.getAttribute("net")).doubleValue(), .001, "opening cash plus all of Cash Flow");
        assertEquals(174.45, ((Number) dues.getAttribute("totalOwed")).doubleValue(), .001);
        assertEquals(Finances.collectionRate(store.getMembers()), ((Number) dues.getAttribute("collectionRate")).doubleValue(), .001);
        String shown = ((List<?>) numbers.getAttribute("metricGroups")).stream().flatMap(group -> ((DashboardController.MetricGroup) group).getMetrics().stream())
                .map(metric -> metric.getName() + "=" + metric.getValue()).toList().toString();
        assertTrue(shown.contains("Net Collection Rate=56.4%"), shown);
        assertTrue(((String) dues.getAttribute("duesSummary")).contains("Collection rate: 56.4%"), (String) dues.getAttribute("duesSummary"));
        assertTrue(((String) dues.getAttribute("duesSummary")).contains("Outstanding balance: $174.45"));
        assertTrue(((String) dues.getAttribute("duesSummary")).contains("Collected this month: $225.55"));
    }

    @Test
    void aStatementAddsUpToTheBalance() throws Exception {
        Member member = add("a", 200, 0);
        store.addMemberCharge("a", "Formal", 60, TODAY, false);
        store.recordPayment("a", payment(300, "k"));
        String csv = new String(new MemberDocumentService(() -> "Example").statementCsv(member), StandardCharsets.UTF_8);
        assertEquals(40, member.getCreditBalance());
        assertTrue(csv.contains("200") && csv.contains("60") && csv.contains("300"), csv);
    }

    @Test
    void editingAMemberCannotLoseAPayment() {
        Member member = add("a", 200, 0);
        store.recordPayment("a", payment(50, "k"));
        DashboardController pages = new DashboardController(store, new SmsService(store));
        RedirectAttributesModelMap redirect = new RedirectAttributesModelMap();
        pages.editMember("a", "Person a", "", 150, 0, 20, null, null, null, null, null, redirect);
        assertEquals(50, member.getPaidThisMonth());
        assertTrue(String.valueOf(redirect.getFlashAttributes().get("toast")).startsWith("Nothing was saved"));
        pages.editMember("a", "Person a", "", 150, 0, 80, null, null, null, null, null, new RedirectAttributesModelMap());
        assertEquals(80, member.getPaidThisMonth());
        assertEquals(2, member.getPaymentHistory().size());
        assertEquals(80, Finances.cashOnHand(store));
    }
}
