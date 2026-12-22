// End-to-end checks for the monthly IHQ amount on the Dues page and for searching the roster across its pages.
const { test, expect } = require('@playwright/test');

const iso = days => { const d = new Date(); d.setDate(d.getDate() + days); return d.toLocaleDateString('en-CA'); };
const rows = page => page.locator('#rosterTable .member-row:visible');

test.beforeEach(async ({ page }) => {
    page.failures = [];
    page.on('pageerror', error => page.failures.push(error.message));
});
test.afterEach(async ({ page }) => { expect(page.failures).toEqual([]); });

test('the IHQ box says how much to set aside each month', async ({ page }) => {
    await page.request.post('/ihq-bill', { form: { amount: '1000', startDate: iso(0) } });
    await page.goto('/');
    const card = page.locator('.kpi-card', { has: page.locator('[data-stat-key="ihq-monthly"]') }), value = card.locator('.kpi-value');
    await expect(card.locator('.kpi-name')).toHaveText('Set Aside Monthly for IHQ');
    await expect(value).toHaveText('—');
    await expect(card.locator('.kpi-sub')).toContainText('due date');

    await card.locator('button', { hasText: 'Edit' }).click();
    // The date field is replaced by the app's own picker, so its value is set directly.
    await page.locator('#ihqDue').evaluate((input, date) => { input.value = date; input.dispatchEvent(new Event('change', { bubbles: true })); }, iso(10));
    await page.locator('#ihqBillModal button', { hasText: 'Save' }).click();
    await expect(value).toHaveText('$1,000.00');
    await expect(card.locator('.kpi-sub')).toContainText('To have the rest of the bill by');

    const refused = await page.request.post('/ihq-bill', { form: { amount: '1000', startDate: iso(0), dueDate: iso(-5) } });
    expect(await refused.text()).toContain('must be on or after the semester start date');
    await page.goto('/');
    await expect(value).toHaveText('$1,000.00');
});

test('searching finds members on every page and roster', async ({ page }, info) => {
    const word = info.project.name + 'zz';
    for (let i = 0; i < 3; i++) {
        await page.request.post('/add-member', { form: { name: `Zed ${word}${i}`, phoneNumber: `555-73${i}-9${i}41`, totalOwed: '10', pastDueBalance: '0', paidThisMonth: '0' } });
    }
    await page.goto('/?sort=first');
    const search = page.locator('#memberSearchInput'), pager = page.locator('nav[data-roster-part="Member"]'), message = page.locator('#rosterNoMatch');
    await expect(rows(page)).toHaveCount(25);
    await expect(rows(page).filter({ hasText: word })).toHaveCount(0);

    await search.fill(word);
    await expect(rows(page)).toHaveCount(3);
    await expect(pager).toBeHidden();
    await search.fill('5557329241');
    await expect(rows(page)).toHaveCount(1);
    await expect(rows(page)).toContainText(word + '2');

    // A member from another page opens like any other.
    const id = (await rows(page).getAttribute('id')).replace('member-', '');
    await expect(page.locator('#editMember-' + id)).toHaveCount(1);
    await rows(page).locator('[data-text-select]').check();
    await search.fill('nobody at all');
    await expect(message).toHaveText('Nobody on this roster matches “nobody at all”.');
    await search.fill('');
    await expect(rows(page)).toHaveCount(25);
    await expect(pager).toBeVisible();
    await expect(message).toBeHidden();
    await expect(page.locator('#textSelectionCount')).toHaveText('1 member selected');

    // The status buttons cover every page too.
    const all = await page.locator('.member-row[data-roster-group="Member"][data-status="Payment Plan"]').count();
    await page.click('.filter-pill[data-filter="Payment Plan"]');
    await expect(rows(page)).toHaveCount(all);
    await page.click('.filter-pill[data-filter="ALL"]');

    // Moved to another roster while searching: the search says where they went.
    await search.fill(word + '0');
    await expect(rows(page)).toHaveCount(1);
    await rows(page).locator('[data-status-switch]').click();
    await page.getByRole('menuitemradio', { name: 'Alumni' }).click();
    await page.getByRole('button', { name: 'Move to Alumni' }).click(); // Asked because dues are still owed.
    await expect(rows(page)).toHaveCount(0);
    await message.locator('button', { hasText: '1 in Alumni' }).click();
    await expect(rows(page)).toHaveCount(1);
    await expect(search).toHaveValue(word + '0');
});

test('a search still covers the page when the rest cannot be read', async ({ page }) => {
    await page.goto('/');
    const name = (await rows(page).first().locator('.member-name').textContent()).trim();
    await page.route('**/*all=true*', route => route.abort());
    await page.fill('#memberSearchInput', name);
    await expect(page.locator('body')).toContainText('only this page was searched');
    await expect(rows(page).first()).toContainText(name);
});
