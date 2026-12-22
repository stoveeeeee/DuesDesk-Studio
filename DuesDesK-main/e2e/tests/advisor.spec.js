// The financial advisor: it answers by itself, and with an AI connected it talks, without names and without made-up
// figures. The AI is a stand-in server on this computer.
const { test, expect } = require('@playwright/test');
const http = require('node:http');

let server, port, requests, say;

test.beforeAll(async ({}, info) => {
    port = Number(new URL(info.project.use.baseURL).port) + 2000;
    server = http.createServer((request, response) => {
        let body = '';
        request.on('data', part => { body += part; });
        request.on('end', () => {
            requests.push({ key: request.headers.authorization, url: request.url, body });
            const sent = JSON.parse(body), system = sent.messages[0].content;
            const snapshot = system.includes('SNAPSHOT\n') ? JSON.parse(system.slice(system.lastIndexOf('SNAPSHOT\n') + 9)) : null;
            const content = JSON.stringify(snapshot ? say(snapshot, sent.messages) : { reply: 'Connected', followUps: [] });
            response.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify({ choices: [{ message: { content } }] }));
        });
    });
    await new Promise((resolve, reject) => server.on('error', reject).listen(port, '127.0.0.1', resolve));
});
test.afterAll(async () => { await new Promise(resolve => server.close(resolve)); });
test.beforeEach(async ({ page }) => {
    requests = [];
    page.failures = [];
    page.on('pageerror', error => page.failures.push(error.message));
    await page.request.post('/settings/advisor/disconnect');
});
test.afterEach(async ({ page }) => {
    await page.request.post('/settings/advisor/disconnect');
    expect(page.failures).toEqual([]);
});

const dollars = value => '$' + value.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
const lastReply = page => page.locator('.advisor-reply').last();

async function check(page, amount, purpose) {
    await page.goto('/numbers');
    await page.getByLabel('Amount ($)').fill(amount);
    await page.getByLabel('What is it for?').fill(purpose);
    await page.getByRole('button', { name: 'Ask the advisor' }).click();
}

test('it answers without an AI, and the figures match the page', async ({ page }) => {
    await check(page, '1,250', 'rush shirts');
    await expect(lastReply(page)).toContainText('$1,250 for rush shirts');
    const spendable = Number((await page.locator('.cash-card .metric-value').nth(1).innerText()).replace(/[^0-9.-]/g, ''));
    await expect(page.locator('.advisor-stat dd').nth(2)).toHaveText(dollars(spendable - 1250));
    await page.getByRole('button', { name: 'What if we split this with another group?' }).click();
    await expect(lastReply(page)).toContainText('your share is $625');
    await page.getByLabel('Ask a follow-up question').fill('what about $9,999,999?');
    await page.keyboard.press('Enter');
    await expect(lastReply(page)).toContainText("$9,999,999 doesn't fit");

    // The conversation is still there after looking at another page, until it is cleared.
    await page.goto('/');
    await page.goto('/numbers');
    await expect(page.locator('.advisor-turn')).toHaveCount(3);
    await page.getByRole('button', { name: 'Start over' }).click();
    await expect(page.locator('.advisor-turn')).toHaveCount(0);
    await page.reload();
    await expect(page.locator('.advisor-turn')).toHaveCount(0);

    await check(page, '0', 'rush shirts');
    await expect(page.locator('#advisorError')).toContainText('greater than zero');
    await check(page, '50', '');
    await expect(page.locator('#advisorError')).toContainText('Describe the purchase');
    expect(requests).toEqual([]);
});

test('an old link to the calculator still gets its answer', async ({ page }) => {
    await page.goto('/numbers?expense=500&purpose=plumbing+repair&urgency=soon');
    await expect(lastReply(page)).toContainText('$500 for plumbing repair');
});

test('with an AI it is a conversation, without names or made-up figures', async ({ page }) => {
    await page.goto('/');
    const name = (await page.locator('.member-row .row-title').first().innerText()).trim();
    await page.goto('/settings#advisor');
    await page.locator('#advisorService').selectOption('other', { force: true });
    await page.locator('#advisorEndpoint').fill(`http://127.0.0.1:${port}/v1`);
    await page.locator('#advisorModel').fill('stand-in');
    await page.locator('#advisorKey').fill('e2e-advisor-key');
    await page.locator('#advisorForm').getByRole('button', { name: 'Save' }).click();
    await expect(page.locator('#advisor .badge-status')).toHaveText('On');
    await page.locator('#advisor').getByRole('button', { name: 'Test Connection' }).click();
    await expect(page.getByText('Connected. The advisor will use stand-in.')).toBeVisible();
    expect(requests[0].body).not.toContain('cashOnHand');
    expect(await page.content()).not.toContain('e2e-advisor-key');

    requests = [];
    say = snapshot => ({ reply: `Yeah, you can swing it.\n\nThat leaves you ${dollars(snapshot.proposedPurchase.availableAfterPurchase)}. <img src=x onerror=alert(1)>`, followUps: ['Can Social cover half?'] });
    await check(page, '850', `shirts for ${name}`);
    await expect(lastReply(page)).toContainText('Yeah, you can swing it.');
    await expect(lastReply(page).locator('p')).toHaveCount(2);
    await expect(lastReply(page).locator('img')).toHaveCount(0);
    expect(requests[0].key).toBe('Bearer e2e-advisor-key');
    expect(requests[0].url).toBe('/v1/chat/completions');
    for (const part of name.split(' ')) expect(requests[0].body.toLowerCase()).not.toContain(part.toLowerCase());

    // The follow-up carries the conversation.
    say = (snapshot, messages) => ({ reply: `Half is ${dollars(snapshot.scenarios.halfEach)}. That's message ${messages.length - 1}.`, followUps: [] });
    await page.getByRole('button', { name: 'Can Social cover half?' }).click();
    await expect(lastReply(page)).toContainText("Half is $425.00. That's message 3.");

    // A figure that isn't in the books: one chance to fix it, then DuesDesk answers.
    requests = [];
    say = () => ({ reply: 'You have $123,456,789 to play with.', followUps: [] });
    await page.getByLabel('Ask a follow-up question').fill('how much cash do we have');
    await page.keyboard.press('Enter');
    await expect(page.locator('.advisor-source')).toContainText('got a figure wrong');
    await expect(page.locator('#advisorThread')).not.toContainText('$123,456,789');
    expect(requests.length).toBe(2);
});
