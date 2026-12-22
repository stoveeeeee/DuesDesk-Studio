// The conversation with one person: what was sent, whether they answered, and what they said.
const { test, expect } = require('@playwright/test');

test('a reply is noted in the queue and shows on the profile and the roster', async ({ page }, info) => {
    const failures = [];
    page.on('pageerror', error => failures.push(error.message));
    await page.goto('/');
    const row = page.locator('.member-row:not([data-roster-out])').nth(info.project.name === 'dark' ? 3 : 1);
    const name = (await row.locator('.row-title').first().innerText()).trim();
    const id = await row.locator('[data-texted-for]').getAttribute('data-texted-for');
    const open = async () => {
        await page.evaluate(person => window.duesDeskTextQueue.open({ memberIds: [person], message: 'Dues are late, can you pay Friday?' }), id);
        await expect(page.locator('#textQueue')).toBeVisible();
    };
    await open();
    const history = page.locator('#tqTexts');
    await expect(history).toContainText('Not texted yet');
    await page.getByRole('button', { name: 'Mark Sent' }).click();
    await expect(page.locator('#tqStatus')).toContainText('All done');
    await page.locator('#tqClose').click();
    await expect(row.locator('[data-texted-for]')).toHaveText(/^Texted /);

    await open();
    await expect(history).toContainText('No reply yet');
    await expect(history.locator('li')).toContainText('Dues are late, can you pay Friday?');
    await history.getByLabel('What they answered').fill('Yes <b>Friday</b>');
    await history.getByRole('button', { name: 'Mark replied' }).click();
    await expect(history).toContainText('Replied ');
    await expect(history.locator('li.is-reply')).toContainText('Yes <b>Friday</b>');
    await page.locator('#tqClose').click();
    await expect(row.locator('[data-texted-for]')).toContainText('replied');

    // Still there after a reload, on the member's profile.
    await page.reload();
    await expect(page.locator(`[data-texted-for="${id}"]`)).toContainText('replied');
    await page.evaluate(person => window.bootstrap.Modal.getOrCreateInstance(document.getElementById('paymentHistory-' + person)).show(), id);
    const profile = page.locator(`[data-texts-person="${id}"]`);
    await expect(profile.locator('li')).toHaveCount(2);
    // A text that was never really sent can be taken out, with a second click to be sure.
    const remove = profile.locator('li').last().getByRole('button');
    await remove.click();
    await expect(remove).toHaveText('Click again to remove');
    await remove.click();
    await expect(profile.locator('li')).toHaveCount(1);
    await expect(profile).toContainText('No reply yet');
    expect(name.length).toBeGreaterThan(0);
    expect(failures).toEqual([]);
});
