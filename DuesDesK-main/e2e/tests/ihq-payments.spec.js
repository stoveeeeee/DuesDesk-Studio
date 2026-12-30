// End-to-end checks for the IHQ page: opened from the Dues box, a sent payment lowers what is owed, and the calendar shows it.
const { test, expect } = require('@playwright/test');

const iso = days => { const d = new Date(); d.setDate(d.getDate() + days); return d.toLocaleDateString('en-CA'); };
const today = iso(0);

test.beforeEach(async ({ page }) => {
    page.failures = [];
    page.on('pageerror', error => page.failures.push(error.message));
});
test.afterEach(async ({ page }) => { expect(page.failures).toEqual([]); });

test('only a payment that was sent fills the box, and it comes off what is owed', async ({ page }) => {
    await page.request.post('/ihq-bill', { form: { amount: '10000', startDate: today, dueDate: today } });
    await page.goto('/');
    const card = page.locator('.kpi-card', { has: page.locator('[data-stat-key="ihq"]') });
    await expect(card.locator('.kpi-value')).toHaveText('0.0%');
    // Dues come in: money is ready, nothing was sent.
    const id = (await page.locator('#rosterTable .member-row').first().getAttribute('id')).replace('member-', '');
    await page.request.post('/payments', { form: { memberId: id, date: today, amount: '1500', description: 'Dues', idempotencyKey: 'ihq-dues-' + Date.now() } });
    await page.reload();
    await expect(card.locator('.kpi-value')).toHaveText('0.0%');

    // The buttons in the box still work; the rest of it opens the page.
    await card.locator('button', { hasText: 'Edit' }).click();
    await expect(page.locator('#ihqBillModal')).toBeVisible();
    // Bootstrap ignores Close while the dialog is still opening.
    await expect(async () => {
        await page.locator('#ihqBillModal .btn-close').click({ timeout: 1000 });
        await expect(page.locator('#ihqBillModal')).toBeHidden({ timeout: 1000 });
    }).toPass();
    await card.click({ position: { x: 60, y: 75 } });
    await expect(page).toHaveURL(/\/ihq$/);
    await expect(page.locator('#ihqHeld')).toContainText('$1,500.00');

    await page.click('button:has-text("Record Payment")');
    await page.fill('#ihqPayAmount', '2000');
    await page.fill('#ihqPayNote', 'Fall fees');
    await page.click('button:has-text("Save Payment")');
    await expect(page.locator('.alert-success')).toContainText('$8,000.00 still owed');
    await expect(page.locator('#ihqSentTotal')).toHaveText('$2,000.00');
    await expect(page.locator('#ihqOwed')).toHaveText('$8,000.00');
    await expect(page.locator('#ihqPayments tbody tr')).toHaveCount(1);
    await expect(page.locator('#ihqPayments tbody tr')).toContainText('Fall fees');
    await page.goto('/');
    await expect(card.locator('.kpi-value')).toHaveText('20.0%');

    await page.goto('/calendar');
    const cell = page.locator('.day-cell.today');
    await expect(cell.locator('.badge-ihq-sent')).toHaveText('IHQ sent');
    await expect(cell.locator('.badge-ihq-due')).toHaveText('IHQ due');
    await page.click('#planFilter [data-plan-filter="plans"]');
    await expect(cell.locator('.badge-ihq-sent')).toBeHidden();
    await page.click('#planFilter [data-plan-filter="all"]');
    await cell.locator('.badge-ihq-due').click();
    await expect(page).toHaveURL(/\/ihq$/);

    // Editing the bill from here comes back here.
    await page.click('button:has-text("Edit Bill")');
    await page.fill('#ihqAmount', '2000');
    await page.locator('#ihqBillModal button', { hasText: 'Save' }).click();
    await expect(page).toHaveURL(/\/ihq$/);
    await expect(page.locator('#ihqOwed')).toHaveText('$0.00');
    await page.goto('/calendar');
    await expect(page.locator('.badge-ihq-due:not(.status-pill)')).toHaveCount(0);
});
