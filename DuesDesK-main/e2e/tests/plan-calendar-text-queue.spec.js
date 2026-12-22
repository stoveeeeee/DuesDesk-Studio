// End-to-end checks for payment plans on the Calendar (scheduled, overdue, paid, filters, the detail card) and the text queue.
// Each project adds its own members, so the two themes can share one throwaway chapter.
const { test, expect } = require('@playwright/test');

const DAY = 86400000;
const iso = time => new Date(time).toISOString().slice(0, 10);
const now = new Date();
// The first of the month after next: three weekly installments that lie ahead and inside one month.
const AHEAD = Date.UTC(now.getUTCFullYear(), now.getUTCMonth() + 2, 1);

test.beforeEach(async ({ page }) => {
    page.failures = [];
    page.on('pageerror', error => page.failures.push(error.message));
    // Stands in for the desktop window, which hands links to the computer's own apps.
    await page.addInitScript(() => { window.opened = []; window.desktopBridge = { openExternal: uri => window.opened.push(uri), copyToClipboard: text => { window.copied = text; } }; });
});
test.afterEach(async ({ page }) => { expect(page.failures).toEqual([]); });

/** Opens the roster page that lists this member and returns their row. */
async function rosterRow(page, name) {
    for (const url of ['/?page=1', '/?page=2', '/?page=3']) {
        await page.goto(url);
        const row = page.locator('.member-row:not([data-roster-out])', { has: page.locator('.member-name', { hasText: name }) });
        if (await row.count()) return row.first();
    }
    throw new Error(name + ' is not on the Members roster');
}

/** Adds a member with a payment plan and returns their id. */
async function memberWithPlan(page, name, phone, dates, amount) {
    const total = String(dates.length * amount);
    await page.request.post('/add-member', { form: { name, phoneNumber: phone, totalOwed: total, pastDueBalance: '0', paidThisMonth: '0' } });
    const id = (await (await rosterRow(page, name)).getAttribute('id')).replace('member-', '');
    const saved = await page.request.post(`/members/${id}/plan`, { data: {
        cadence: 'DATES', intervalDays: 0, startDate: dates[0], version: null, installments: dates.map(dueDate => ({ id: null, dueDate, description: '', amount }))
    } });
    expect(saved.ok(), await saved.text()).toBe(true);
    return id;
}
const dollars = async locator => Number((await locator.innerText()).replace(/[^0-9.]/g, ''));

test('three installments are scheduled, and marking one paid moves it to collected once', async ({ page }, info) => {
    const name = 'Casey Calendar ' + info.project.name;
    const dates = [0, 7, 14].map(n => iso(AHEAD + n * DAY));
    const id = await memberWithPlan(page, name, '555-010-0001', dates, 150);
    const month = '/calendar?month=' + dates[0].slice(0, 7), thisMonth = '/calendar?month=' + iso(now).slice(0, 7);
    const mine = page.locator(`.plan-event[title^="${name}:"]`);
    const cell = date => page.locator('.day-cell', { has: page.locator(`.day-link[data-peek-key="${date}"]`) });

    await page.goto(thisMonth);
    const today = iso(now);
    const collectedBefore = await cell(today).locator('.day-money.in.not-plan').count() ? await dollars(cell(today).locator('.day-money.in.not-plan strong')) : 0;

    await page.goto(month);
    await expect(mine).toHaveCount(3);
    for (let i = 0; i < 3; i++) await expect(mine.nth(i)).toHaveAttribute('data-state', 'scheduled');
    const scheduledBefore = await dollars(cell(dates[0]).locator('.day-money.due strong'));

    // The detail card: who, which plan, how far along, how much, and what to do.
    await mine.first().click();
    const card = page.locator('#planPop');
    await expect(card).toBeVisible();
    await expect(page.locator('#planPopName')).toHaveText(name);
    await expect(page.locator('#planPopPosition')).toHaveText('Installment 1 of 3');
    await expect(page.locator('#planPopAmount')).toHaveText('$150.00');
    await expect(page.locator('#planPopState')).toHaveText('Scheduled');
    await page.keyboard.press('Escape');
    await expect(card).toBeHidden();
    await expect(mine.first()).toBeFocused();
    await mine.first().click();
    await card.locator('button', { hasText: 'Mark Paid' }).click();
    await expect(page.locator('.alert', { hasText: 'is marked paid' })).toBeVisible();

    // It leaves the scheduled day for the day it was paid.
    await expect(mine).toHaveCount(2);
    const left = cell(dates[0]).locator('.day-money.due strong');
    expect(await left.count() ? await dollars(left) : 0).toBe(scheduledBefore - 150);
    await page.goto(thisMonth);
    await expect(mine).toHaveCount(1);
    await expect(mine).toHaveAttribute('data-state', 'paid');
    expect(await dollars(cell(today).locator('.day-money.in.not-plan strong'))).toBe(collectedBefore + 150);

    // The filters: one kind of entry at a time, with totals to match.
    await page.locator('#planFilter button', { hasText: 'Paid Only' }).click();
    await expect(page.locator('.plan-event[data-state="scheduled"]:visible, .plan-event[data-state="overdue"]:visible, .bill-chip.not-plan:visible')).toHaveCount(0);
    await expect(cell(today).locator('.day-money.in.plan-only')).toBeVisible();
    await expect(cell(today).locator('.day-money.in.not-plan')).toBeHidden();
    await page.locator('#planFilter button', { hasText: 'Scheduled Only' }).click();
    await expect(page.locator('.plan-event[data-state="paid"]:visible')).toHaveCount(0);
    await page.goto(month);
    await expect(page.locator('#planFilter button', { hasText: 'Scheduled Only' })).toHaveAttribute('aria-pressed', 'true');
    await page.locator('#planFilter button', { hasText: 'All' }).click();
    await expect(mine.first()).toBeVisible();

    // The same payment is on the plan, with its date, and can't be recorded twice.
    await page.goto(`/members/${id}/plan`);
    const rows = page.locator('#planTable tbody tr');
    await expect(rows.first()).toContainText('Paid');
    await expect(rows.first().locator('[data-mark-paid]')).toHaveCount(0);
    const mark = rows.nth(1).locator('[data-mark-paid]');
    await mark.click();
    await expect(mark).toHaveText('Paid $150.00 today?');
    await mark.click();
    await expect(rows.nth(1).locator('.badge-status')).toHaveText('Paid');
});

test('three members with overdue installments are texted from the queue without any setup', async ({ page }, info) => {
    const theme = info.project.name, ids = [];
    for (let i = 1; i <= 3; i++) {
        ids.push(await memberWithPlan(page, `Owen Queue${i} ${theme}`, `(555) 020-000${i}`, [iso(Date.now() - 9 * DAY), iso(AHEAD)], 100 + i));
    }
    // Pick them with the boxes. The choice survives changing pages, filtering and searching.
    for (let i = 1; i <= 3; i++) await (await rosterRow(page, `Owen Queue${i} ${theme}`)).locator('[data-text-select]').check();
    await page.fill('#memberSearchInput', 'nobody at all');
    await page.fill('#memberSearchInput', '');
    await expect(page.locator('#textSelectionCount')).toHaveText('3 members selected');
    await page.click('#textSelected');

    const queue = page.locator('#textQueue');
    await expect(queue).toBeVisible();
    await expect(page.locator('#tqCount')).toHaveText('1 of 3');
    const message = await page.locator('#tqMessage').inputValue();
    expect(message).toContain('Hi Owen');
    expect(message).toContain('$101.00');
    expect(message).not.toContain('{');
    expect(await page.locator('#tqOpen').getAttribute('href')).toBe('sms:5550200001?&body=' + encodeURIComponent(message));

    // The QR code draws, and follows what is typed.
    await page.click('#tqQrToggle');
    const code = page.locator('#tqQrCode svg path');
    await expect(code).toHaveCount(1);
    const drawn = await code.getAttribute('d');
    await page.fill('#tqMessage', message + ' Thanks!');
    await expect(code).not.toHaveAttribute('d', drawn);

    // The template changes everyone still following it; a message edited by hand is left alone.
    await page.locator('#tqTemplate summary').click();
    await page.fill('#tqTemplateText', 'Yo {firstName}, {amountDue} by {nextDueDate}.');
    await expect(page.locator('#tqMessage')).toHaveValue(message + ' Thanks!');

    await page.click('#tqCopy');
    expect(await page.evaluate(() => window.copied)).toBe(message + ' Thanks!');
    await page.click('#tqOpen');
    await expect(page.locator('#tqTexted')).toHaveText(/^Texted /);
    expect(await page.evaluate(() => window.opened)).toEqual(['sms:5550200001?&body=' + encodeURIComponent(message + ' Thanks!')]);
    await page.click('#tqNext');
    await expect(page.locator('#tqCount')).toHaveText('2 of 3');
    await expect(page.locator('#tqMessage')).toHaveValue(/^Yo Owen, \$102\.00 by /);
    await page.keyboard.press('Control+Enter');
    await expect(page.locator('#tqCount')).toHaveText('3 of 3');
    await page.click('#tqSkip');
    await expect(page.locator('#tqStatus')).toContainText('2 of 3 texted');
    await page.click('#tqNext');
    await expect(queue).toBeHidden();

    // The dates show at once, and after the page is loaded again; the one that was skipped has none.
    await expect(page.locator('#textSelectionBar')).toBeHidden();
    for (let i = 1; i <= 3; i++) {
        await expect((await rosterRow(page, `Owen Queue${i} ${theme}`)).locator('[data-texted-for]')).toHaveText(i < 3 ? /^Texted / : 'Never');
    }
    await page.goto(`/members/${ids[0]}/plan`);
    await expect(page.locator('#planTable tbody tr').first().locator('[data-texted-installment]')).toHaveText(/^Texted /);
    await expect(page.locator('#planTable tbody tr').nth(1).locator('[data-texted-installment]')).toBeHidden();

    // Each text was logged once, though the first used two buttons. The Calendar's card opens the same queue.
    await page.goto('/settings');
    await expect(page.locator('.log-item', { hasText: `Owen Queue1 ${theme}` })).toHaveCount(1);
    await page.goto('/calendar?month=' + iso(Date.now() - 9 * DAY).slice(0, 7));
    await page.locator('#planFilter button', { hasText: 'Overdue' }).click();
    await page.locator(`.plan-event[title^="Owen Queue3 ${theme}:"]`).evaluate(el => el.click());
    await expect(page.locator('#planPopState')).toHaveText('Overdue');
    await page.locator('#planPop button', { hasText: 'Send Text Reminder' }).click();
    await expect(page.locator('#tqName')).toHaveText(`Owen Queue3 ${theme}`);
    await page.keyboard.press('Escape');
    await expect(queue).toBeHidden();
});
