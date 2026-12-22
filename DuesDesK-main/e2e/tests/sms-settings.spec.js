// End-to-end checks for sending texts: the free hand-off is the default, scheduled reminders are a dry run until a
// provider is connected, and the optional Telnyx connection works. Telnyx is a stand-in server on this computer.
const { test, expect } = require('@playwright/test');
const http = require('node:http');

const KEY = 'KEY0123456789_e2e', FROM = '+15550108888';
let server, requests, refuse;

test.beforeAll(async ({}, info) => {
    server = http.createServer((request, response) => {
        let body = '';
        request.on('data', part => { body += part; });
        request.on('end', () => {
            requests.push({ method: request.method, authorization: request.headers.authorization, body: body && JSON.parse(body) });
            const reply = request.method === 'GET' ? { data: [{ phone_number: FROM, messaging_profile_id: 'p1' }] }
                : refuse ? { errors: [{ code: '40010', title: 'Not 10DLC registered' }] } : { data: { to: [{ status: 'queued' }], errors: [] } };
            response.writeHead(refuse && request.method === 'POST' ? 400 : 200, { 'Content-Type': 'application/json' }).end(JSON.stringify(reply));
        });
    });
    const port = Number(new URL(info.project.use.baseURL).port) + 1000;
    await new Promise((resolve, reject) => server.on('error', reject).listen(port, '127.0.0.1', resolve));
});
test.afterAll(async () => { await new Promise(resolve => server.close(resolve)); });
test.beforeEach(async ({ page }) => {
    requests = [];
    refuse = false;
    page.failures = [];
    page.on('pageerror', error => page.failures.push(error.message));
    await page.request.post('/settings/sms/disconnect');
});
test.afterEach(async ({ page }) => {
    await page.request.post('/settings/sms/disconnect');
    expect(page.failures).toEqual([]);
});

const openQueue = async page => {
    await page.goto('/');
    await page.locator('.member-row:not([data-roster-out]) [data-text-select]').first().check();
    await page.click('#textSelected');
    await expect(page.locator('#textQueue')).toBeVisible();
};

test('texting works with nothing set up, and scheduled reminders are a dry run', async ({ page }) => {
    await page.goto('/settings');
    await expect(page.locator('#messaging .badge-status')).toHaveText('Not set up');
    await openQueue(page);
    await expect(page.locator('#tqOpen')).toHaveAttribute('href', /^sms:/);
    await expect(page.locator('#tqAuto')).toBeHidden();
    await expect(page.locator('#tqAutoAll')).toBeHidden();

    await page.request.post('/reminders/run');
    await page.goto('/settings');
    expect(requests).toEqual([]);
    await expect(page.locator('.log-item .badge-status', { hasText: 'LIVE' })).toHaveCount(0);
    await expect(page.locator('.log-item .badge-status', { hasText: 'SIMULATED' }).first()).toBeVisible();
});

test('the Telnyx connection saves, tests, sends and is removed, and its key is never shown', async ({ page }) => {
    const card = page.locator('#messaging'), toast = page.locator('.alert-success');
    await page.goto('/settings');
    await page.fill('#smsApiKey', KEY);
    await page.fill('#smsFromNumber', '555');
    await card.locator('button', { hasText: 'Save connection' }).click();
    await expect(toast).toContainText('Enter the sender number');

    await page.fill('#smsApiKey', KEY);
    await page.fill('#smsFromNumber', '(555) 010-8888');
    await expect(page.locator('#smsEnabled')).not.toBeChecked();
    await card.locator('button', { hasText: 'Save connection' }).click();
    await expect(card.locator('.badge-status')).toHaveText('Off');
    await page.check('#smsEnabled');
    await card.locator('button', { hasText: 'Save connection' }).click();
    await expect(card.locator('.badge-status')).toHaveText('On');
    await expect(page.locator('#smsFromNumber')).toHaveValue(FROM);
    expect(await page.content()).not.toContain(KEY);
    await card.locator('button', { hasText: 'Test connection' }).click();
    await expect(toast).toContainText('Connected to Telnyx with ' + FROM);
    expect(requests.map(request => request.method)).toEqual(['GET']);

    // The hand-off stays the main button. Sending automatically is the extra one.
    await openQueue(page);
    await expect(page.locator('#tqOpen')).toBeVisible();
    refuse = true;
    await page.click('#tqAuto');
    await expect(page.locator('#tqStatus')).toHaveText('Telnyx: Not 10DLC registered (code 40010)');
    refuse = false;
    const text = await page.locator('#tqMessage').inputValue();
    await page.click('#tqAuto');
    await expect(page.locator('#tqStatus')).toContainText('Everyone in this queue has been texted');
    const sent = requests.at(-1);
    expect(sent.authorization).toBe('Bearer ' + KEY);
    expect(sent.body).toMatchObject({ from: FROM, text });
    expect(sent.body.to).toMatch(/^\+1\d{10}$/);

    await page.goto('/settings');
    await expect(page.locator('.log-item .badge-status', { hasText: 'TELNYX LIVE' }).first()).toBeVisible();
    page.on('dialog', dialog => dialog.accept());
    await card.locator('button', { hasText: 'Remove connection' }).click();
    await expect(card.locator('.badge-status')).toHaveText('Not set up');
});
