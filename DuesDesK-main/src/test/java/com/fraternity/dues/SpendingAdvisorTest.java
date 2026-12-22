package com.fraternity.dues;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class SpendingAdvisorTest {

    private Member memberWithPayments(PaymentRecord... payments) {
        Member member = new Member("m", "Alex", "555", 0, 0, 0, "Paid in Full", "Never", false);
        member.setPaymentHistory(List.of(payments));
        return member;
    }

    @Test
    void duesPaymentsComeOffIhqBillAndCapAtTheBill() {
        Member member = memberWithPayments(new PaymentRecord("2026-09-01", 300, "a"),
                new PaymentRecord("2026-10-01", 200, "b"));
        SpendingAdvisor.IhqProgress half = SpendingAdvisor.ihqProgress(List.of(member), 1000, "");
        assertEquals(50.0, half.percent(), 0.001);
        assertEquals(500.0, half.remaining(), 0.001);
        assertEquals(100.0, SpendingAdvisor.ihqProgress(List.of(member), 400, "").percent(), 0.001);
        assertEquals(0.0, SpendingAdvisor.ihqProgress(List.of(member), 0, "").percent(), 0.001);
    }

    @Test
    void semesterStartDateExcludesEarlierPayments() {
        Member member = memberWithPayments(new PaymentRecord("2026-08-01", 300, "old"),
                new PaymentRecord("2026-10-01", 200, "new"));
        assertEquals(200.0, SpendingAdvisor.ihqProgress(List.of(member), 1000, "2026-09-01").paidOff(), 0.001);
    }

    @Test
    void theRestOfTheIhqBillIsSpreadOverTheMonthsUntilItIsDue() {
        java.time.LocalDate today = java.time.LocalDate.of(2026, 12, 22);
        SpendingAdvisor.IhqProgress bill = SpendingAdvisor.ihqProgress(List.of(memberWithPayments(new PaymentRecord("2026-10-01", 200, "a"))), 1200, "");
        assertEquals(250.0, SpendingAdvisor.ihqSavings(bill, "2027-04-22", today).monthly(), 1e-9);
        assertEquals(4, SpendingAdvisor.ihqSavings(bill, "2027-04-22", today).months());
        assertEquals(5, SpendingAdvisor.ihqSavings(bill, "2027-04-23", today).months(), "a part of a month counts as one");
        assertEquals(333.34, SpendingAdvisor.ihqSavings(bill, "2027-03-22", today).monthly(), 1e-9, "never adds up to less than the bill");
        assertEquals(1000.0, SpendingAdvisor.ihqSavings(bill, "2026-12-22", today).monthly(), 1e-9, "due today");
        assertEquals(1, SpendingAdvisor.ihqSavings(bill, "2027-01-05", today).months());

        SpendingAdvisor.IhqSavings late = SpendingAdvisor.ihqSavings(bill, "2026-12-01", today);
        assertEquals(1000.0, late.monthly(), 1e-9);
        assertEquals(0, late.months());
        assertEquals(null, SpendingAdvisor.ihqSavings(bill, "", today).due());
        assertEquals(0.0, SpendingAdvisor.ihqSavings(SpendingAdvisor.ihqProgress(List.of(), 0, ""), "2027-04-22", today).monthly(), 1e-9);
        // Months of different lengths: Jan 31 to Feb 28 is one month, not two.
        assertEquals(1, SpendingAdvisor.ihqSavings(bill, "2027-02-28", java.time.LocalDate.of(2027, 1, 31)).months());
    }
}
