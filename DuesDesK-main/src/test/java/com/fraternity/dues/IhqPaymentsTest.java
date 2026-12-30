package com.fraternity.dues;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.YearMonth;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap;

/** The IHQ bill: only money that was sent counts as paid, and what is owed, set aside and on the calendar follows from it. */
class IhqPaymentsTest {
    private static final LocalDate TODAY = LocalDate.now();

    @TempDir Path directory;
    private Store store;
    private IhqController pages;

    @BeforeEach
    void setUp() {
        store = new Store();
        ReflectionTestUtils.setField(store, "DATA_FILE", directory.resolve("store.json").toString());
        store.init();
        store.getSettings().setOpeningCashBalance(0);
        store.getSettings().setIhqBillAmount(10000);
        store.getSettings().setIhqStartDate(TODAY.minusDays(30).toString());
        store.addMember(new Member("m1", "Jo Lee", "(555) 234-0001", 6000, 0, 0, "Paid in Full", "Never", false));
        pages = new IhqController(store);
    }

    private String send(double amount, LocalDate date, String key) {
        RedirectAttributesModelMap redirect = new RedirectAttributesModelMap();
        pages.recordPayment(amount, date.toString(), "", key, redirect);
        return (String) redirect.getFlashAttributes().get("toast");
    }
    private IhqController.Page page() { return IhqController.page(store, TODAY); }

    @Test
    void duesComingInAreSetAsideAndOnlyASentPaymentCountsAsPaid() {
        store.recordPayment("m1", new PaymentRecord(TODAY.toString(), 5000, "Dues", "k"));
        assertEquals(0, Finances.ihqSent(store).percent(), "nothing has been sent");
        assertEquals(5000, page().held());
        assertEquals(10000, page().owed());

        assertEquals("$2,000.00 to IHQ recorded. $8,000.00 still owed.", send(2000, TODAY, "a"));
        IhqController.Page page = page();
        assertEquals(20, page.percent(), .001);
        assertEquals(8000, page.owed());
        assertEquals(3000, page.held(), "what was sent is no longer held");
        assertEquals(5000, page.toCollect());
        assertEquals(3000, page.cash(), "it left the account");
        assertEquals(page.bill(), page.sent() + page.held() + page.toCollect(), .001);
        assertEquals(8000, Finances.reservedForHeadquarters(store, java.util.List.of()));

        assertEquals("This payment was already recorded.", send(2000, TODAY, "a"));
        assertEquals("$9,000.00 to IHQ recorded. The bill is paid in full.", send(9000, TODAY, "b"));
        assertEquals(100, page().percent());
        assertEquals(1000, page().overpaid());
        assertEquals(0, page().payments().getFirst().leftAfter());
    }

    @Test
    void paymentsFromBeforeTheSemesterAreListedButDoNotCount() {
        assertTrue(send(700, TODAY.minusDays(60), "old").contains("does not count toward this bill"));
        send(100, TODAY.minusDays(3), "one");
        send(200, TODAY.minusDays(1), "two");
        IhqController.Page page = page();
        assertEquals(300, page.sent());
        assertEquals(java.util.List.of(9700.0, 9900.0), page.payments().stream().map(IhqController.Payment::leftAfter).toList(), "newest first");
        assertEquals(1, page.earlier().size());
        for (String refused : java.util.List.of(send(100, TODAY.plusDays(1), "x"), send(0, TODAY, "y"), send(-5, TODAY, "z"))) {
            assertTrue(!refused.contains("recorded."), refused);
        }
        assertEquals(300, page().sent());
    }

    @Test
    void theMonthlyPlanAddsUpToTheBillAndEndsOnTheDueDate() {
        LocalDate due = TODAY.plusDays(80);
        store.getSettings().setIhqDueDate(due.toString());
        store.recordPayment("m1", new PaymentRecord(TODAY.toString(), 1000, "Dues", "k"));
        IhqController.Page page = page();
        assertEquals(9000, page.steps().stream().mapToDouble(IhqController.SavingStep::amount).sum(), .001);
        assertEquals(due, page.steps().getLast().by());
        assertEquals(10000, page.steps().getLast().ready(), .001);
        assertTrue(page.steps().getFirst().by().isAfter(TODAY));
    }

    @Test
    void theCalendarMarksPaymentsAndTheDueDateUntilTheBillIsPaid() {
        store.getSettings().setIhqDueDate(TODAY.toString());
        YearMonth month = YearMonth.from(TODAY);
        assertEquals(10000.0, IhqController.calendarDue(store, month, TODAY).get("amount"));
        assertEquals("due", IhqController.calendar(store, month, TODAY).get(TODAY).getFirst().state());
        assertEquals("overdue", IhqController.calendar(store, month, TODAY.plusDays(1)).get(TODAY).getFirst().state());
        assertNull(IhqController.calendarDue(store, month.plusMonths(1), TODAY));
        send(10000, TODAY, "all");
        assertNull(IhqController.calendarDue(store, month, TODAY));
        assertEquals(java.util.List.of("IHQ sent"), IhqController.calendar(store, month, TODAY).get(TODAY).stream().map(IhqController.CalendarEvent::text).toList());
    }
}
