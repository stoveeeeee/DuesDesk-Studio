// End-to-end checks for sending texts: the free hand-off is the default, scheduled reminders are a dry run until a
// provider is connected, and the optional Textbelt connection works. Textbelt is a stand-in server on this computer.
const { test, expect } = require('@playwright/test');
const http = require('node:http');

const KEY = 'e2e0123456789key';
let server, requests, credits, refuse, noLinks;
const LINKS_REFUSED = 'Sorry, ability to send URLs via text is limited to verified accounts. Please go to https://textbelt.com/whitelist?key=' + KEY;

test.beforeAll(async ({}, info) => {
    server = http.createServer((request, response) => {
        let body = '';
        request.on('data', part => { body += part; });
        request.on('end', () => {
            const sent = body && JSON.parse(body);
            requests.push({ line: request.method + ' ' + request.url, body: sent });
            let reply;
            if (request.method === 'GET') reply = { success: true, quotaRemaining: credits };
            else if (refuse) reply = { success: false, error: refuse, quotaRemaining: credits };
            else if (noLinks && /https?:|\.com\b/.test(sent.message)) reply = { success: false, error: LINKS_REFUSED, quotaRemaining: credits };
            else if (credits <= 0) reply = { success: false, error: 'Out of quota', quotaRemaining: 0 };
            else reply = { success: true, textId: '1', quotaRemaining: sent.key.endsWith('_test') ? credits : --credits };
            response.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify(reply));
        });
    });
    const port = Number(new URL(info.project.use.baseURL).port) + 1000;
    await new Promise((resolve, reject) => server.on('error', reject).listen(port, '127.0.0.1', resolve));
});
test.afterAll(async () => { await new Promise(resolve => server.close(resolve)); });
test.beforeEach(async ({ page }) => {
    requests = [];
    credits = 38;
    refuse = '';
    noLinks = false;
    page.failures = [];
    page.on('pageerror', error => page.failures.push(error.message));
    await page.request.post('/settings/sms/disconnect');
});
test.afterEach(async ({ page }) => {
    await page.request.post('/settings/sms/disconnect');
    expect(page.failures).toEqual([]);
});

const openQueue = async (page, people = 1) => {
    await page.goto('/');
    const boxes = page.locator('.member-row[data-status="Delinquent"]:not([data-roster-out]) [data-text-select]');
    for (let i = 0; i < people; i++) await boxes.nth(i).check();
    const ids = await page.locator('[data-text-select]:checked').evaluateAll(list => list.map(box => box.value));
    await page.click('#textSelected');
    await expect(page.locator('#textQueue')).toBeVisible();
    return ids;
};

test('texting works with nothing set up, and scheduled reminders are a dry run', async ({ page }) => {
    await page.goto('/settings');
    await expect(page.locator('#messaging .badge-status')).toHaveText('Not set up');
    await openQueue(page);
    await expect(page.locator('#tqOpen')).toHaveAttribute('href', /^sms:/);
    await expect(page.locator('#tqQrToggle')).toBeVisible();
    await expect(page.locator('#tqAuto')).toBeHidden();
    await expect(page.locator('#tqAutoAll')).toBeHidden();

    await page.request.post('/reminders/run');
    await page.goto('/settings');
    expect(requests).toEqual([]);
    await expect(page.locator('.log-item .badge-status', { hasText: 'LIVE' })).toHaveCount(0);
    await expect(page.locator('.log-item .badge-status', { hasText: 'SIMULATED' }).first()).toBeVisible();
});

test('a Textbelt key saves, shows its credits, tests, sends and is removed, and is never shown', async ({ page }) => {
    const card = page.locator('#messaging'), pill = page.locator('#smsQuota'), toast = page.locator('.alert-success');
    const state = card.locator('.card-head .badge-status'), click = name => card.locator('button', { hasText: name }).click();
    await page.goto('/settings');
    await expect(page.locator('#smsEnabled')).not.toBeChecked();
    await expect(page.locator('#smsApiKey')).toHaveAttribute('type', 'password');
    await page.fill('#smsApiKey', KEY);
    await click('Save');
    await expect(state).toHaveText('Off');
    await page.check('#smsEnabled');
    await click('Save');
    await expect(state).toHaveText('On');
    expect(await page.content()).not.toContain(KEY);
    await expect(pill).toHaveCount(0);

    await click('Check Quota');
    await expect(pill).toHaveText('38 credits left');
    await click('Test Connection');
    await expect(toast).toContainText('No text was sent and no credits were used');
    await expect(pill).toHaveText('38 credits left');
    expect(requests.map(request => request.line)).toEqual(['GET /quota/' + KEY, 'POST /text']);
    expect(requests[1].body.key).toBe(KEY + '_test');

    // The hand-off stays the main button. Sending automatically is the extra one.
    const [id] = await openQueue(page);
    await expect(page.locator('#tqOpen')).toBeVisible();
    refuse = 'Message refused for ' + KEY;
    await page.click('#tqAuto');
    await expect(page.locator('#tqStatus')).toHaveText('Textbelt: Message refused for [your key]');
    refuse = '';
    const text = await page.locator('#tqMessage').inputValue();
    await page.click('#tqAuto');
    await expect(page.locator('#tqStatus')).toHaveText('All done. Everyone in this queue has been texted. 37 Textbelt credits left.');
    expect(requests.at(-1).body).toEqual({ phone: expect.stringMatching(/^[2-9]\d{9}$/), message: text, key: KEY });
    const shown = page.locator(`[data-texted-for="${id}"]`).first();
    await expect(shown).toHaveText(/^Texted /);
    const label = await shown.textContent();
    await page.reload();
    await expect(page.locator(`[data-texted-for="${id}"]`).first()).toHaveText(label);

    await page.goto('/settings');
    await expect(pill).toHaveText('37 credits left');
    await expect(page.locator('.log-item .badge-status', { hasText: 'TEXTBELT LIVE' }).first()).toBeVisible();
    page.on('dialog', dialog => dialog.accept());
    await click('Remove key');
    await expect(state).toHaveText('Not set up');
});

test('credits are shown where texts are sent, with a warning when they run low', async ({ page }) => {
    await page.goto('/');
    await expect(page.locator('[data-sms-credits], #sequenceCredits')).toHaveCount(0);
    await page.request.post('/settings/sms', { form: { apiKey: KEY, enabled: 'true', lowCredits: '40' } });
    await page.request.post('/settings/sms/quota');
    await openQueue(page, 2);
    await expect(page.locator('[data-sms-credits]')).toHaveText('Only 38 Textbelt credits left');
    const note = page.locator('#tqCredits');
    await page.fill('#tqMessage', 'a'.repeat(160));
    await expect(note).toHaveText(/^Sending automatically uses about 1 credit, \d+ for all 2\. 38 left\.$/);
    await page.fill('#tqMessage', 'a'.repeat(161));
    await expect(note).toContainText('about 2 credits');
    await page.fill('#tqMessage', 'a'.repeat(70) + '\u2019');
    await expect(note).toContainText('about 2 credits');
    await page.click('#tqAuto');
    await expect(page.locator('#tqCount')).toHaveText('2 of 2');
    await expect(note).toContainText('37 left.');
    await page.click('#tqClose');
    await page.goto('/settings');
    await expect(page.locator('#smsLowCredits')).toHaveValue('40');
    await expect(page.locator('body')).toContainText('Automatic reminders stop when they run out');
    await page.request.post('/settings/sms', { form: { enabled: 'true', lowCredits: '20' } });
    await page.goto('/');
    await expect(page.locator('[data-sms-credits]')).toHaveText('37 Textbelt credits left');
});

test('sending a list stops at the last credit and says who is left', async ({ page }) => {
    await page.request.post('/settings/sms', { form: { apiKey: KEY, enabled: 'true' } });
    credits = 2;
    await openQueue(page, 3);
    await page.click('#tqAutoAll');
    await expect(page.locator('#tqStatus')).toHaveText('2 sent, then it stopped: that used the last Textbelt credit. 1 still to text.');
    await expect(page.locator('#tqCount')).toHaveText('3 of 3');
    expect(requests.length).toBe(2);
    await page.goto('/settings');
    await expect(page.locator('#smsQuota')).toHaveText('0 credits left');
});

test('a text Textbelt refuses for its link can be sent without it', async ({ page }) => {
    await page.request.post('/settings/sms', { form: { apiKey: KEY, enabled: 'true' } });
    noLinks = true;
    await openQueue(page);
    const box = page.locator('#tqNoLink'), without = page.locator('#tqNoLinkText'), text = page.locator('#tqMessage');
    await expect(box).toBeHidden();
    for (const [written, left] of [
        ['Hi Jo, you owe $250.00.\nPay here: https://venmo.com/?txn=pay&recipients=Chapter&amount=250.00&note=Jo%20Lee%20-%20Dues', 'Hi Jo, you owe $250.00.'],
        ['Reply to set up a plan. It takes a minute: Venmo: https://venmo.com/?txn=pay\nCash App: https://cash.app/$Chapter/250.00\nZelle: pay@my-chapter.com\nThanks!',
            'Reply to set up a plan. It takes a minute.\nZelle: pay@my-chapter.com\nThanks!'],
        ['You owe $5. See venmo.com/u/chapter, or call me (www.example.com/a?b=1).', 'You owe $5. See, or call me.'],
    ]) {
        // The stand-in server also refuses the email address, as a stricter service might.
        await text.fill(written);
        await expect(box).toBeHidden();
        await page.click('#tqAuto');
        await expect(without).toHaveText(left, { useInnerText: true });
    }
    await expect(page.locator('#tqStatus')).toContainText("Textbelt won't send links until it approves your key");

    // With nothing left to say, there is nothing to offer.
    await text.fill('https://venmo.com/u/chapter');
    await page.click('#tqAuto');
    await expect(page.locator('#tqStatus')).toContainText("won't send links");
    await expect(box).toBeHidden();

    await text.fill('You owe $5.\nPay here: https://venmo.com/u/chapter');
    await page.click('#tqAuto');
    await page.click('#tqNoLinkSend');
    await expect(page.locator('#tqStatus')).toHaveText('All done. Everyone in this queue has been texted. 37 Textbelt credits left.');
    await expect(box).toBeHidden();
    expect(requests.at(-1).body.message).toBe('You owe $5.');
});

test('a list refused for its links goes on without them, and only when asked', async ({ page }) => {
    await page.request.post('/settings/sms', { form: { apiKey: KEY, enabled: 'true' } });
    noLinks = true;
    await openQueue(page, 3);
    await page.locator('#tqTemplate summary').click();
    await page.fill('#tqTemplateText', 'Hi {firstName}, you owe {amountDue}.\nPay here: https://venmo.com/u/chapter');
    await page.click('#tqAutoAll');
    await expect(page.locator('#tqStatus')).toContainText('0 sent, then it stopped: Textbelt won');
    await expect(page.locator('#tqNoLinkSend')).toHaveText('Send all 3 without links');
    expect(requests.length).toBe(1);
    await page.click('#tqNoLinkSend');
    await expect(page.locator('#tqStatus')).toHaveText('All done. Everyone in this queue has been texted. 35 Textbelt credits left.');
    expect(requests.length).toBe(4);
    for (const request of requests.slice(1)) expect(request.body.message).toMatch(/^Hi \S+, you owe \$[\d,.]+\.$/);
});
