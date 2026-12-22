// A GreekBill upload that isn't a spreadsheet export changes nothing, and an import can be undone in one click.
const { test, expect } = require('@playwright/test');

test.beforeEach(async ({ page }) => {
    page.on('dialog', dialog => dialog.accept());
    page.failures = [];
    page.on('pageerror', error => page.failures.push(error.message));
});
test.afterEach(async ({ page }) => { expect(page.failures).toEqual([]); });

async function upload(page, name, body) {
    await page.goto('/upload-docs');
    await page.getByLabel('GreekBill CSV file').setInputFiles({ name, mimeType: 'application/octet-stream', buffer: Buffer.from(body, 'latin1') });
    await page.getByRole('button', { name: 'Upload & reconcile' }).click();
}
const memberCount = async page => {
    await page.goto('/');
    return page.locator('[data-roster-group="Member"][data-count]').first().getAttribute('data-count');
};

test('a PDF is refused and adds no members', async ({ page }) => {
    const before = await memberCount(page);
    await upload(page, 'greekbill.pdf', '%PDF-1.7\nx\x9c\x01,\x02,5,6,7\n\x80\x81,1,2,3\n');
    await expect(page.locator('.alert-warning')).toContainText("That's a PDF");
    await expect(page.locator('.alert-warning')).toContainText('Nothing was changed.');
    expect(await memberCount(page)).toBe(before);
});

test('an import can be undone, and a very long name keeps every column on screen', async ({ page }, info) => {
    const before = await memberCount(page);
    const long = `AAA ${info.project.name} ` + 'Wolfeschlegelsteinhausen'.repeat(12);
    await upload(page, 'roster.csv', `Name,Phone,Total Owed,Past Due\n${long},${'5'.repeat(200)},999999,999999\n`);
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
