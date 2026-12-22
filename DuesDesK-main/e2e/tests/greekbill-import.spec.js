// A GreekBill upload changes nothing until the review is applied, and an import can be undone in one click.
const { test, expect } = require('@playwright/test');
const { rosterPdf } = require('./roster-pdf');

test.beforeEach(async ({ page }) => {
    page.on('dialog', dialog => dialog.accept());
    page.failures = [];
    page.on('pageerror', error => page.failures.push(error.message));
});
test.afterEach(async ({ page }) => { expect(page.failures).toEqual([]); });

async function upload(page, name, body) {
    await page.goto('/upload-docs');
    await page.getByLabel('GreekBill PDF or CSV file').setInputFiles({ name, mimeType: 'application/octet-stream', buffer: Buffer.isBuffer(body) ? body : Buffer.from(body, 'latin1') });
    await page.getByRole('button', { name: 'Upload & review' }).click();
}
const memberCount = async page => {
    await page.goto('/');
    return page.locator('[data-roster-group="Member"][data-count]').first().getAttribute('data-count');
};

test('a PDF that is not a GreekBill roster is refused and adds no members', async ({ page }) => {
    const before = await memberCount(page);
    await upload(page, 'greekbill.pdf', '%PDF-1.7\nx\x9c\x01,\x02,5,6,7\n\x80\x81,1,2,3\n');
    await expect(page.locator('.alert-warning')).toContainText('That PDF');
    await expect(page.locator('.alert-warning')).toContainText('Nothing was changed.');
    expect(await memberCount(page)).toBe(before);
});

test('an import can be undone, and a very long name keeps every column on screen', async ({ page }, info) => {
    const before = await memberCount(page);
    const long = `AAA ${info.project.name} ` + 'Wolfeschlegelsteinhausen'.repeat(12);
    await upload(page, 'roster.csv', `Name,Phone,Total Owed,Past Due\n${long},${'5'.repeat(200)},999999,999999\n`);
    await page.getByRole('button', { name: 'Apply' }).click();
    await expect(page.locator('.alert-success')).toContainText('1 added');
    await expect(page.locator('#undoImportForm')).toContainText('1 member added');

    let row;
    for (let number = 1; number <= 4 && !row; number++) {
        await page.goto(`/?page=${number}`);
        const found = page.locator('.member-row:not([data-roster-out])', { hasText: long });
        if (await found.count()) row = found;
    }
    const table = await row.evaluate(el => { const t = el.closest('table'); return { width: t.offsetWidth, room: t.parentElement.clientWidth }; });
    expect(table.width).toBeLessThanOrEqual(table.room + 1);
    const covered = await page.locator('.attention-list .list-row').evaluateAll(rows => rows.filter(r =>
        r.querySelector('.row-id').getBoundingClientRect().right > r.querySelector('.row-end').getBoundingClientRect().left + 1).length);
    expect(covered).toBe(0);

    await page.goto('/upload-docs');
    await page.getByRole('button', { name: 'Undo import' }).click();
    await expect(page.locator('.alert-success')).toContainText('1 member it added was removed');
    expect(await memberCount(page)).toBe(before);
});

test('a PDF is compared account by account, and only what is ticked changes', async ({ page }, info) => {
    const last = 'Zz' + info.project.name;
    const id = n => (info.project.name === 'dark' ? '55000' : '44000') + n;
    // Four accounts to compare with, from an earlier file.
    await upload(page, 'first.pdf', rosterPdf([
        { last, first: 'Paid', id: id('01'), balance: 300 }, { last, first: 'Owes', id: id('02'), balance: 100 },
        { last, first: 'Same', id: id('03'), balance: 40 }, { last, first: 'Left', id: id('04'), balance: 25 }]));
    await expect(page.getByRole('region', { name: 'Not on your roster yet' }).locator('.import-row')).toHaveCount(4);
    await expect(page.getByText("Adds up to the report's total")).toBeVisible();
    await page.getByRole('button', { name: 'Apply' }).click();
    await expect(page.locator('.alert-success')).toContainText('4 added');
    const before = await memberCount(page);

    await upload(page, 'second.pdf', rosterPdf([
        { last, first: 'Paid', id: id('01'), balance: 180.5 }, { last, first: 'Owes', id: id('02'), balance: 160 },
        { last, first: 'Same', id: id('03'), balance: 40 }, { last, first: 'Left', id: id('04'), balance: -10 },
        { last: 'Tran', first: 'Hen', id: id('05'), balance: 12 }]));
    const row = name => page.locator('.import-row', { hasText: `${name} ${last}` });
    await expect(row('Paid')).toContainText('$300.00');
    await expect(row('Paid')).toContainText('$180.50');
    await expect(page.locator('details', { hasText: 'already match' })).toBeVisible();
    await row('Left').getByRole('checkbox', { name: /Include/ }).uncheck();
    await expect(row('Left')).toContainText('Stays at $25.00');
    await expect(page.locator('#importSummary')).toHaveText('2 accounts updated, $119.50 recorded as paid, $60.00 added to balances');
    // Someone DuesDesk can't place is a question. Answering it shows what would change; leaving it alone changes nothing.
    await expect(page.locator('#importTotal')).toContainText('1 account needs an answer');
    const ask = page.getByRole('region', { name: 'Needs your answer' }).locator('.import-row');
    const who = ask.locator('[data-who]');
    await who.selectOption({ index: 1 }, { force: true });
    await expect(ask).toContainText('New balance $12.00');
    await expect(page.locator('#importSummary')).toContainText('3 accounts updated');
    await who.selectOption('', { force: true });
    await expect(ask).toContainText('Left out until you choose');
    await page.getByRole('button', { name: 'Apply' }).click();
    await expect(page.locator('.alert-success')).toContainText('$119.50 recorded as paid');

    // The same file again: only the account that was left alone still differs.
    await upload(page, 'second.pdf', rosterPdf([
        { last, first: 'Paid', id: id('01'), balance: 180.5 }, { last, first: 'Owes', id: id('02'), balance: 160 },
        { last, first: 'Same', id: id('03'), balance: 40 }, { last, first: 'Left', id: id('04'), balance: -10 }]));
    await expect(page.getByRole('region', { name: 'Different from DuesDesk' }).locator('.import-row')).toHaveCount(1);
    await expect(row('Left')).toContainText('$10.00 credit');
    await page.getByRole('button', { name: 'Cancel import' }).click();
    await expect(page.locator('.alert-success')).toContainText('Nothing was changed');
    expect(await memberCount(page)).toBe(before);
});
