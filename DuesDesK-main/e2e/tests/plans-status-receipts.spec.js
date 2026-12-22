// End-to-end checks for PDF receipts, the status pill, and payment plans (editor, Calendar, Cash Flow), in both themes.
// The two projects share one throwaway chapter, so each works on its own members.
const { test, expect } = require('@playwright/test');

const PEOPLE = {
    light: { plan: 'Landon Keller', owes: 'Abel Quinlan', clear: 'Liam Jennings' },
    dark: { plan: 'Tyler Calderon', owes: 'Pablo Joyner', clear: 'Damon Garrett' }
};

/** A one-page PDF with a correct cross-reference table. */
function pdf() {
    const parts = ['<< /Type /Catalog /Pages 2 0 R >>', '<< /Type /Pages /Kids [3 0 R] /Count 1 >>', '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] >>'];
    let out = '%PDF-1.4\n';
    const at = parts.map((body, i) => { const start = out.length; out += `${i + 1} 0 obj\n${body}\nendobj\n`; return start; });
    const xref = out.length;
    out += `xref\n0 4\n0000000000 65535 f \n${at.map(n => String(n).padStart(10, '0') + ' 00000 n \n').join('')}trailer\n<< /Size 4 /Root 1 0 R >>\nstartxref\n${xref}\n%%EOF\n`;
    return Buffer.from(out, 'latin1');
}

test.beforeEach(async ({ page }) => {
    page.on('dialog', dialog => dialog.accept());
    page.failures = [];
    page.on('pageerror', error => page.failures.push(error.message));
});
test.afterEach(async ({ page }) => { expect(page.failures).toEqual([]); });

/** Opens the roster page that lists this member and returns their row. */
async function rosterRow(page, name) {
    for (const url of ['/', '/?page=2']) {
        await page.goto(url);
        const row = page.locator('.member-row:not([data-roster-out])', { has: page.locator('.member-name', { hasText: name }) });
        if (await row.count()) return row;
    }
    throw new Error(name + ' is not on the Members roster');
}
const pick = (page, status) => page.locator('.status-menu button', { hasText: status }).first().click();

test('PDF receipts upload intact and open; oversized and unsupported files are refused', async ({ page, request }, info) => {
    await page.goto('/chair-budgeting');
    const form = page.locator('form[action="/finance/reimbursements"]').first();
    await form.evaluate(el => { for (let node = el; node; node = node.parentElement) { node.hidden = false; node.classList.add('show'); node.removeAttribute('inert'); if (node.tagName === 'DETAILS') node.open = true; } });
    const input = form.locator('[data-receipt-input]');
    const note = form.locator('[data-receipt-note]');

    await input.setInputFiles({ name: 'notes.txt', mimeType: 'text/plain', buffer: Buffer.from('hello') });
    await expect(note).toHaveClass(/is-error/);
    await expect(note).toContainText(/PDF/);
    await input.setInputFiles({ name: 'big.pdf', mimeType: 'application/pdf', buffer: Buffer.concat([pdf(), Buffer.alloc(5 * 1024 * 1024)]) });
    await expect(note).toHaveClass(/is-error/);
    await expect(note).toContainText('5 MB');
    expect(await input.evaluate(el => el.checkValidity())).toBe(false);

    const original = pdf();
    await input.setInputFiles({ name: 'invoice.pdf', mimeType: 'application/pdf', buffer: original });
    await expect(note).not.toHaveClass(/is-error/);
    const label = 'PDF receipt ' + info.project.name;
    const chair = await form.locator('input[type="hidden"]').evaluateAll(els => Object.fromEntries(els.map(el => [el.name, el.value])));
    const send = (name, mimeType, buffer, description) => request.post('/finance/reimbursements', {
        maxRedirects: 0, multipart: { ...chair, date: '2026-10-20', amount: '12.34', description, receipt: { name, mimeType, buffer } }
    });
    expect((await send('invoice.pdf', 'application/pdf', original, label)).status()).toBe(302);
    // The server refuses the same files when the page's own check is skipped, and records nothing.
    for (const bad of [['big.pdf', 'application/pdf', Buffer.concat([original, Buffer.alloc(7 * 1024 * 1024)])], ['notes.txt', 'text/plain', Buffer.from('hello')]]) {
        expect((await send(...bad, 'Refused ' + info.project.name)).status()).toBe(302);
    }
    await page.goto('/chair-budgeting');
    await expect(page.locator('td', { hasText: 'Refused ' + info.project.name })).toHaveCount(0);
    const pill = page.locator('tr', { hasText: label }).locator('a.receipt-pill').first();
    await expect(pill).toHaveClass(/is-pdf/);
    const opened = await request.get(await pill.getAttribute('href'));
    expect(opened.headers()['content-type']).toContain('application/pdf');
    expect(opened.headers()['content-disposition']).toContain('inline');
    expect(Buffer.compare(await opened.body(), original)).toBe(0);
});

test('the status pill saves at once, and asks only when money is still owed', async ({ page }, info) => {
    const { owes, clear } = PEOPLE[info.project.name];
    const row = await rosterRow(page, clear);
    const members = page.locator('a[data-roster-group="Member"] .seg-count');
    const inactive = page.locator('a[data-roster-group="Inactive"]');
    const before = { members: Number(await members.innerText()), inactive: Number(await inactive.locator('.seg-count').innerText()) };

    await page.evaluate(() => { window.stillHere = true; });
    await row.locator('[data-status-switch]').click();
    await pick(page, 'Inactive');
    await expect(page.locator('.is-floating-toast')).toContainText(`${clear} is now Inactive`);
    await expect(members).toHaveText(String(before.members - 1));
    await expect(inactive.locator('.seg-count')).toHaveText(String(before.inactive + 1));
    await expect(page.locator('.member-row:visible .member-name', { hasText: clear })).toHaveCount(0);
    await inactive.click();
    const moved = page.locator('.member-row:visible', { hasText: clear });
    await expect(moved.locator('[data-status-switch]')).toHaveText(/Inactive/);
    expect(await page.evaluate(() => window.stillHere), 'no page reload').toBe(true);

    // Back again from the profile header, using the keyboard.
    await moved.locator('.member-name').click();
    const profile = page.locator('.modal.show');
    await profile.locator('[data-status-switch]').click();
    await page.keyboard.press('ArrowUp');
    await page.keyboard.press('Enter');
    await expect(profile.locator('[data-status-switch]')).toHaveText(/Member/);
    await expect(members).toHaveText(String(before.members));
    await profile.locator('.btn-close').click();

    const debtor = await rosterRow(page, owes);
    await debtor.locator('[data-status-switch]').click();
    await pick(page, 'Alumni');
    await expect(page.locator('.status-menu-note')).toContainText('still owes');
    await page.locator('.status-menu button', { hasText: 'Keep as Member' }).click();
    await expect(debtor.locator('[data-status-switch]')).toHaveText(/Member/);
    await debtor.locator('[data-status-switch]').click();
    await pick(page, 'Alumni');
    await page.locator('.status-menu button', { hasText: 'Move to Alumni' }).click();
    await expect(page.locator('.is-floating-toast').last()).toContainText('is now Alumni');
    await page.goto('/?group=alumni');
    await expect(page.locator('.member-row:visible', { hasText: owes })).toHaveCount(1);
});

test('a custom recurring plan fills the Calendar and Cash Flow, and edits move it', async ({ page }, info) => {
    const { plan } = PEOPLE[info.project.name];
    const row = await rosterRow(page, plan);
    await row.locator('.table-actions-menu button').first().click();
    await row.locator('a.dropdown-item', { hasText: 'Payment plan' }).click();
    await expect(page.locator('#planForm')).toBeVisible();
    const planUrl = new URL(page.url()).pathname;
    const amounts = page.locator('#planRows .plan-amount input');

    await page.locator('#planEditor .dd-select-trigger').click();
    await page.locator('.dd-select-menu .dropdown-item', { hasText: 'Every so many days' }).click();
    await page.fill('#planInterval', '10');
    await page.fill('#planCount', '3');
    await amounts.first().fill('200');
    const iso = date => new Date(date).toISOString().slice(0, 10);
    // First of the month after next, so every installment lies ahead and inside one month.
    const now = new Date();
    const first = Date.UTC(now.getUTCFullYear(), now.getUTCMonth() + 2, 1);
    await page.evaluate(value => { const el = document.getElementById('planStart'); el.value = value; el.dispatchEvent(new Event('change', { bubbles: true })); }, iso(first));
    const values = (await amounts.evaluateAll(els => els.map(el => Number(el.value.replace(/,/g, '')))));
    expect(values[0]).toBe(200);
    expect(Math.abs(values[1] - values[2])).toBeLessThan(0.011);
    await page.click('#planSave');
    await expect(page.locator('[data-plan-label]')).toHaveText('Recurring • Every 10 days');
    await expect(page.locator('#planTable tbody tr')).toHaveCount(3);

    // Every installment is on the Calendar, on its own day.
    const day = 86400000;
    const days = [0, 10, 20].map(n => iso(first + n * day));
    const events = page.locator('.plan-event[title^="' + plan + '"]');
    const eventDays = () => events.evaluateAll(els => els.map(el => el.closest('.day-cell').querySelector('.day-link').dataset.peekKey));
    await page.goto('/calendar?month=' + days[0].slice(0, 7));
    expect(await eventDays()).toEqual(days);
    await page.locator('label[for="togglePlans"]').click();
    await expect(events.first()).toBeHidden();
    await page.locator('label[for="togglePlans"]').click();
    await events.nth(1).click();
    await expect(page.locator('#planPopPosition')).toHaveText('Installment 2 of 3');
    await page.locator('#planPop a', { hasText: 'View Member Plan' }).click();
    await expect(page).toHaveURL(new RegExp(planUrl + '$'));

    // Editing one installment changes only that one, on the plan and on the Calendar.
    await page.locator('[data-plan-edit]').click();
    const third = await amounts.nth(2).inputValue();
    await amounts.nth(1).fill('50');
    await expect(amounts.nth(2)).toHaveValue(third);
    await page.locator('#planRows input[type="date"]').nth(1).evaluate((el, value) => { el.value = value; el.dispatchEvent(new Event('change', { bubbles: true })); }, iso(first + 13 * day));
    await page.click('#planSave');
    await expect(page.locator('#planTable tbody tr').nth(1)).toContainText('$50.00');
    await page.goto('/calendar?month=' + days[0].slice(0, 7));
    expect(await eventDays()).toEqual([days[0], iso(first + 13 * day), days[2]]);
    await expect(events.nth(1)).toHaveAttribute('title', /\$50\.00/);

    // The roster pill and Cash Flow show it; pausing takes it off, resuming puts it back, canceling removes it.
    const planned = await rosterRow(page, plan);
    await expect(planned.locator('a.plan-pill')).toContainText('Recurring • Every 10 days · Next');
    const projected = async () => { await page.goto('/numbers/flow'); return page.locator('#planProjection .plan-window-value').nth(2).innerText(); };
    const running = await projected();
    await expect(page.locator('#planProjection a.plan-line').first()).toBeVisible();
    await page.goto(planUrl);
    await page.locator('button', { hasText: 'Pause' }).click();
    await expect(page.locator('.badge-status', { hasText: 'Paused' })).toBeVisible();
    await page.goto('/calendar?month=' + days[0].slice(0, 7));
    await expect(events).toHaveCount(0);
    expect(await projected()).not.toBe(running);
    await page.goto(planUrl);
    await page.locator('button', { hasText: 'Resume plan' }).click();
    await page.goto('/calendar?month=' + days[0].slice(0, 7));
    await expect(events).toHaveCount(3);
    expect(await projected()).toBe(running);
    await page.goto(planUrl);
    await page.locator('button', { hasText: 'Cancel plan' }).click();
    await expect(page.locator('#planForm')).toBeVisible();
    await page.goto('/calendar?month=' + days[0].slice(0, 7));
    await expect(events).toHaveCount(0);
});
