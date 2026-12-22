package com.fraternity.dues;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.stream.IntStream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

class PaymentPlanTest {
    private static final LocalDate TODAY = LocalDate.now();

    @TempDir Path directory;
    private Store store;
    private String id;

    @BeforeEach
    void setUp() {
        store = open(directory.resolve("store.json"));
        Member member = new Member("m1", "Alex Member", "555-000-0000", 600, 0, 0, "Payment Plan", "Never", false);
        store.addMember(member);
        id = "m1";
    }

    private static Store open(Path file) {
        Store store = new Store();
        ReflectionTestUtils.setField(store, "DATA_FILE", file.toString());
        store.init();
        return store;
    }

    private void pay(double amount) {
        assertTrue(store.recordPayment(id, new PaymentRecord(TODAY.toString(), amount, "Dues", "key-" + amount)));
    }

    private Member member() { return store.findMemberById(id).orElseThrow(); }

    private static Store.PlanRow row(String id, LocalDate due, double amount) {
        return new Store.PlanRow(id, due.toString(), "", amount);
    }

    private Store.ChangeResult save(String cadence, int days, Store.PlanRow... rows) {
        return store.savePaymentPlan(id, new Store.PlanRequest(cadence, days, rows[0].dueDate(), null, List.of(rows)));
    }

    private void monthly(LocalDate start, int count) {
        Store.PlanRow[] rows = IntStream.range(0, count).mapToObj(i -> row(null, start.plusMonths(i), 600.0 / count)).toArray(Store.PlanRow[]::new);
        assertTrue(save(PaymentPlans.MONTHLY, 0, rows).ok());
    }

    private List<String> calendarDates() {
        return PaymentPlans.due(store.getMembers(), TODAY).stream().map(due -> due.date().toString()).toList();
    }

    @Test
    void customPlanIsLabeledRecurringAndSurvivesARestart() {
        assertTrue(save(PaymentPlans.CUSTOM, 10, row(null, TODAY.plusDays(1), 300), row(null, TODAY.plusDays(11), 150), row(null, TODAY.plusDays(21), 150)).ok());
        assertEquals("Recurring • Every 10 days", PaymentPlans.label(member()));

        store = open(directory.resolve("store.json"));
        PaymentPlans.View view = PaymentPlans.view(member(), TODAY);
        assertEquals("Recurring • Every 10 days", view.label());
        assertEquals("On track", view.status());
        assertEquals(TODAY.plusDays(1).toString(), view.nextDue());
        assertEquals(300, view.nextAmount(), 0.001);
        assertEquals(3, calendarDates().size());
    }

    @Test
    void everyCadenceHasItsOwnLabel() {
        for (var expected : List.of(List.of(PaymentPlans.WEEKLY, "Recurring • Weekly"), List.of(PaymentPlans.BIWEEKLY, "Recurring • Biweekly"),
                List.of(PaymentPlans.MONTHLY, "Recurring • Monthly"), List.of(PaymentPlans.DATES, "Recurring • Custom dates"))) {
            assertTrue(save(expected.getFirst(), 0, row(null, TODAY.plusDays(3), 100), row(null, TODAY.plusDays(9), 100)).ok());
            assertEquals(expected.getLast(), PaymentPlans.label(member()));
        }
        assertTrue(save(PaymentPlans.MONTHLY, 0, row(null, TODAY.plusDays(3), 100)).ok());
        assertEquals("One payment", PaymentPlans.label(member()));
    }

    @Test
    void editingOneInstallmentMovesItOnTheCalendarAndLeavesTheOthersAlone() {
        monthly(TODAY.plusDays(5), 3);
        List<PaymentInstallment> before = PaymentPlans.unpaid(member());
        LocalDate moved = TODAY.plusDays(8);
        assertTrue(save(PaymentPlans.MONTHLY, 0, row(before.get(0).getId(), moved, 250), row(before.get(1).getId(), LocalDate.parse(before.get(1).getDueDate()), 200),
                row(before.get(2).getId(), LocalDate.parse(before.get(2).getDueDate()), 150)).ok());
        List<PaymentInstallment> after = PaymentPlans.unpaid(member());
        assertEquals(before.stream().map(PaymentInstallment::getId).toList(), after.stream().map(PaymentInstallment::getId).toList());
        assertEquals(List.of(moved.toString(), before.get(1).getDueDate(), before.get(2).getDueDate()), calendarDates());
        var day = PaymentPlans.dueByDay(store.getMembers(), YearMonth.from(moved), TODAY).get(moved.toString()).getFirst();
        assertEquals(250.0, day.get("amount"));
        assertEquals("/members/m1/plan", day.get("href"));
        assertEquals("1 of 3", day.get("position"));
    }

    @Test
    void paidAndPartlyPaidInstallmentsKeepTheirPaymentsWhenThePlanIsEdited() {
        monthly(TODAY.plusDays(5), 3);
        pay(260);
        List<PaymentInstallment> unpaid = PaymentPlans.unpaid(member());
        assertEquals(2, unpaid.size());
        assertEquals(60, unpaid.getFirst().getPaidAmount(), 0.001);
        assertFalse(save(PaymentPlans.MONTHLY, 0, row(unpaid.get(0).getId(), TODAY.plusDays(40), 50)).ok(), "less than what is already paid on it");

        assertTrue(save(PaymentPlans.WEEKLY, 0, row(unpaid.get(0).getId(), TODAY.plusDays(7), 200), row(null, TODAY.plusDays(14), 100), row(null, TODAY.plusDays(21), 100)).ok());
        PaymentPlans.View view = PaymentPlans.view(member(), TODAY);
        assertEquals("Recurring • Weekly", view.label());
        assertEquals(4, view.count());
        assertEquals(1, view.paidCount());
        assertEquals(260, view.paid(), 0.001);
        assertEquals(340, view.remaining(), 0.001);
    }

    @Test
    void anEditorOpenedBeforeAPaymentCameInCannotOverwriteThePlan() {
        monthly(TODAY.plusDays(5), 3);
        String version = PaymentPlans.version(member());
        String first = PaymentPlans.unpaid(member()).getFirst().getId();
        pay(50);
        var result = store.savePaymentPlan(id, new Store.PlanRequest(PaymentPlans.MONTHLY, 0, null, version, List.of(row(first, TODAY.plusDays(5), 100))));
        assertFalse(result.ok());
        assertTrue(result.message().contains("changed while you were editing"));
        assertEquals(3, member().getInstallments().size());
    }

    @Test
    void refusesPlansThatDoNotAddUp() {
        assertTrue(save(PaymentPlans.MONTHLY, 0, row(null, TODAY, 600.01)).message().contains("owes $600.00"));
        assertFalse(save(PaymentPlans.MONTHLY, 0, row(null, TODAY, 0)).ok());
        assertFalse(save(PaymentPlans.CUSTOM, 0, row(null, TODAY, 10)).ok());
        assertFalse(save("YEARLY", 0, row(null, TODAY, 10)).ok());
        assertFalse(save(PaymentPlans.DATES, 0, new Store.PlanRow(null, "soon", "", 10)).ok());
        assertFalse(store.savePaymentPlan(id, new Store.PlanRequest(PaymentPlans.WEEKLY, 0, null, null, List.of())).ok());
        assertTrue(member().getInstallments().isEmpty());
        assertNull(member().getPaymentPlan());
    }

    @Test
    void payingAnInstallmentTakesItOffTheCalendar() {
        monthly(TODAY.plusDays(5), 3);
        pay(200);
        assertEquals(List.of(TODAY.plusDays(5).plusMonths(1).toString(), TODAY.plusDays(5).plusMonths(2).toString()), calendarDates());
    }

    @Test
    void pausedPlanAsksForNothingAndResumesOnTheSameRhythm() {
        LocalDate start = TODAY.minusDays(3);
        assertTrue(save(PaymentPlans.WEEKLY, 0, row(null, start, 200), row(null, start.plusWeeks(1), 200), row(null, start.plusWeeks(2), 200)).ok());
        assertTrue(store.pausePaymentPlan(id, start.minusDays(1)).ok());
        assertEquals("Paused", PaymentPlans.view(member(), TODAY).status());
        assertTrue(calendarDates().isEmpty());
        assertEquals(0, PaymentPlans.projection(store.getMembers(), TODAY).scheduled(), 0.001);
        assertEquals(600, PaymentPlans.projection(store.getMembers(), TODAY).pausedAmount(), 0.001);
        assertEquals(0, PaymentPlans.view(member(), TODAY).overdueCount(), "time on hold doesn't make it late");
        assertFalse(store.pausePaymentPlan(id, TODAY).ok());

        assertTrue(store.resumePaymentPlan(id, TODAY).ok());
        assertEquals(List.of(start.plusWeeks(1).toString(), start.plusWeeks(2).toString(), start.plusWeeks(3).toString()), calendarDates());
    }

    @Test
    void cancelingKeepsPaymentsAndTheBalanceAndTheNextPlanStartsFresh() {
        monthly(TODAY.plusDays(5), 3);
        pay(250);
        assertTrue(store.cancelPaymentPlan(id, TODAY).ok());
        assertEquals(350, member().getTotalOwed(), 0.001);
        assertEquals(250, member().getInstallments().stream().mapToDouble(PaymentInstallment::getPaidAmount).sum(), 0.001);
        assertTrue(calendarDates().isEmpty());
        assertFalse(PaymentPlans.view(member(), TODAY).exists());

        assertTrue(save(PaymentPlans.BIWEEKLY, 0, row(null, TODAY.plusDays(2), 175), row(null, TODAY.plusDays(16), 175)).ok());
        PaymentPlans.View view = PaymentPlans.view(member(), TODAY);
        assertEquals(2, view.count());
        assertEquals(0, view.paidCount());
    }

    @Test
    void schedulesSavedBeforePlansHadARecordStillLoadAndGetALabel() throws Exception {
        String json = """
                {"members":[{"id":"old","name":"Old Member","phoneNumber":"555","totalOwed":200,"status":"Payment Plan","installments":[
                 {"id":"a","dueDate":"2024-09-30","description":"Fall","amount":100,"paidAmount":100},
                 {"id":"b","dueDate":"2024-10-30","description":"Fall","amount":100,"paidAmount":100},
                 {"id":"c","dueDate":"2026-01-31","description":"Spring","amount":100,"paidAmount":100},
                 {"id":"d","dueDate":"2026-02-28","description":"Spring","amount":100,"paidAmount":0},
                 {"id":"e","dueDate":"2026-03-31","description":"Spring","amount":100,"paidAmount":0}]}]}""";
        Path file = directory.resolve("old.json");
        Files.writeString(file, json);
        Store old = open(file);
        Member member = old.findMemberById("old").orElseThrow();
        assertNull(member.getPaymentPlan());
        assertEquals("Recurring • Monthly", PaymentPlans.label(member));
        assertEquals(List.of("c", "d", "e"), PaymentPlans.current(member).stream().map(PaymentInstallment::getId).toList());

        assertTrue(old.pausePaymentPlan("old", LocalDate.of(2026, 2, 1)).ok());
        member = old.findMemberById("old").orElseThrow();
        assertEquals(5, member.getInstallments().size());
        assertEquals(List.of("c", "d", "e"), PaymentPlans.current(member).stream().map(PaymentInstallment::getId).toList());
    }

    @Test
    void agreementStatesTheCadence() throws Exception {
        monthly(TODAY.plusDays(5), 3);
        try (var document = Loader.loadPDF(new PaymentPlanAgreementService().agreementPdf(member(), store.getSettings(), TODAY))) {
            assertTrue(new PDFTextStripper().getText(document).contains("Recurring • Monthly"));
        }
    }

    @Test
    void statusChangeIsSavedAndAsksOnlyWhenSomethingIsStillOpen() {
        assertTrue(store.statusChangeWarning(member(), Member.ALUMNI).contains("$600.00"));
        assertNull(store.statusChangeWarning(member(), Member.MEMBER));
        assertTrue(store.changeMembershipStatus(id, Member.ALUMNI).ok());
        assertFalse(store.changeMembershipStatus(id, "Pledge").ok());
        assertFalse(store.changeMembershipStatus("nobody", Member.MEMBER).ok());
        store = open(directory.resolve("store.json"));
        assertEquals(Member.ALUMNI, member().getMembershipStatus());
        assertNull(store.statusChangeWarning(member(), Member.MEMBER));

        store.addMember(new Member("m2", "Paid Member", "555", 0, 0, 0, "Paid in Full", "Never", false));
        assertNull(store.statusChangeWarning(store.findMemberById("m2").orElseThrow(), Member.INACTIVE));
        assertNotEquals(Member.ALUMNI, store.findMemberById("m2").orElseThrow().getMembershipStatus());
    }
}
