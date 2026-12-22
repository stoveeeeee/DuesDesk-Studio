package com.fraternity.dues;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ui.ExtendedModelMap;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

class FinancialOverviewTemplateTest {
    private final SpringTemplateEngine templateEngine;

    FinancialOverviewTemplateTest() {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding(StandardCharsets.UTF_8.name());
        templateEngine = new SpringTemplateEngine();
        templateEngine.setTemplateResolver(resolver);
    }

    @Test
    void cashCardsRenderAboveTheCalculatorWithValuesAndAccuracyGuidance() {
        Member member = new Member("m1", "Alex Member", "555", 0, 0, 0, "Payment Plan", "Never", false);
        member.setPaymentHistory(List.of(new PaymentRecord("2026-10-01", 100, "Dues")));
        member.setInstallments(List.of(
                new PaymentInstallment("week", LocalDate.now().plusDays(1).toString(), "Weekly dues", 50),
                new PaymentInstallment("later", LocalDate.now().plusDays(30).toString(), "Later dues", 60)));
        FlowEntry pending = new FlowEntry("pending", "2026-10-20", "Deposit", "Alex", 10, "Bank");
        pending.setReconciliationStatus("PENDING");
        AppSettings settings = new AppSettings();
        settings.setOpeningCashBalance(1000);
        Store store = StoreMock.create();
        when(store.getMembers()).thenReturn(List.of(member));
        when(store.getArchivedMembers()).thenReturn(List.of());
        when(store.getFlowEntries()).thenReturn(List.of(pending));
        when(store.getRecurringBills()).thenReturn(List.of());
        when(store.getSettings()).thenReturn(settings);
        ExtendedModelMap model = new ExtendedModelMap();

        new DashboardController(store, new SmsService(store)).numbers(null, model);
        verify(store).processRecurringBills(any(LocalDate.class));
        FinancialOverviewService.FinancialSnapshot snapshot =
                (FinancialOverviewService.FinancialSnapshot) model.getAttribute("financialSnapshot");
        assertEquals(1110, snapshot.overallCash(), 0.001);
        assertEquals(1110, snapshot.spendableCash(), 0.001);
        assertEquals(50, snapshot.scheduledDuesNextWeek(), 0.001);

        new DashboardController(store, new SmsService(store)).numbers(
                1500.0, "Emergency plumbing repair", "emergency", model);
        model.addAttribute("appearanceMode", "light");
        var servletContext = new org.springframework.mock.web.MockServletContext();
        var request = new org.springframework.mock.web.MockHttpServletRequest(servletContext);
        var response = new org.springframework.mock.web.MockHttpServletResponse();
        var exchange = org.thymeleaf.web.servlet.JakartaServletWebApplication.buildApplication(servletContext)
                .buildExchange(request, response);
        WebContext context = new WebContext(exchange, java.util.Locale.ENGLISH, model);
        String html = templateEngine.process("numbers", context);

        assertTrue(html.contains("Cash on hand"));
        assertTrue(html.contains("Cash available to spend"));
        assertTrue(html.contains("Expected dues within one week"));
        assertTrue(html.contains("$1,110.00"));
        assertTrue(html.contains("$50.00"));
        assertTrue(html.contains("All transactions must be up to date for these balances to be accurate."));
        assertTrue(html.contains("input.type = 'text'"));
        assertTrue(html.contains("document.addEventListener('DOMContentLoaded', enableCommaNumberInputs)"));
        assertTrue(html.contains("Enter a number; use commas only as thousands separators"));
        assertTrue(html.contains("What is it for?"));
        assertTrue(html.contains("Emergency plumbing repair"));
        assertTrue(html.contains("Ask the advisor"));
        assertTrue(html.contains("data-run=\"true\""), "a link with a purchase in it still gets its answer");
        assertTrue(html.contains(".ledger-fullscreen.is-fullscreen .table-responsive { flex: 0 1 auto; min-height: 0; max-height: 100%; }"));
        assertTrue(html.contains(".table-responsive > .table { margin-bottom: 0; }"));
        assertTrue(html.contains("target.parentElement.insertBefore(portalPlaceholder, target)"));
        assertTrue(html.contains("portalPlaceholder.parentNode.insertBefore(target, portalPlaceholder)"));
        assertTrue(html.contains("1 transaction needs reconciliation"));
        assertTrue(html.contains("Review Cash Flow"));
        assertTrue(html.indexOf("Cash on hand") < html.indexOf("id=\"spendCalculator\""));
    }

    @Test
    void calculatorParsesCommaFormattedAmountFromRequest() {
        Member member = new Member("m1", "Alex Member", "555", 0, 0, 0, "Payment Plan", "Never", false);
        member.setPaymentHistory(List.of(new PaymentRecord("2026-10-01", 100, "Dues")));
        AppSettings settings = new AppSettings();
        settings.setOpeningCashBalance(2000);
        Store store = StoreMock.create();
        when(store.getMembers()).thenReturn(List.of(member));
        when(store.getArchivedMembers()).thenReturn(List.of());
        when(store.getFlowEntries()).thenReturn(List.of());
        when(store.getRecurringBills()).thenReturn(List.of());
        when(store.getSettings()).thenReturn(settings);
        ExtendedModelMap model = new ExtendedModelMap();

        String view = new DashboardController(store, new SmsService(store))
                .numbers("1,000", "plumbing repair", "soon", model);

        assertEquals("numbers", view);
        assertEquals(1000.0, model.getAttribute("expense"));
        assertEquals("plumbing repair", model.getAttribute("expensePurpose"));
        assertEquals(null, model.getAttribute("expenseError"));
    }

    @Test
    void calculatorShowsValidationForMalformedCommaFormattedAmount() {
        Store store = StoreMock.create();
        when(store.getMembers()).thenReturn(List.of());
        when(store.getArchivedMembers()).thenReturn(List.of());
        when(store.getFlowEntries()).thenReturn(List.of());
        when(store.getRecurringBills()).thenReturn(List.of());
        when(store.getSettings()).thenReturn(new AppSettings());
        ExtendedModelMap model = new ExtendedModelMap();

        new DashboardController(store, new SmsService(store))
                .numbers("1,00", "plumbing repair", "soon", model);

        assertEquals("1,00", model.getAttribute("expenseInput"));
        assertEquals("Enter a valid amount; use commas only as thousands separators (for example, 1,000.00).",
                model.getAttribute("expenseError"));
    }
}
