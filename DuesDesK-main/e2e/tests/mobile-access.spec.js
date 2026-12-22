// Mobile Access in Settings, against a stand-in for the sync service: pairing, a change from the phone, a service that is
// down, and turning it off. web/test has the tests of the real service and the phone page.
const { test, expect } = require('@playwright/test');
const http = require('node:http');

let server, state;

test.beforeAll(async ({}, info) => {
    const port = Number(new URL(info.project.use.baseURL).port) + 3000;
    server = http.createServer((request, response) => {
        let body = '';
        request.on('data', part => { body += part; });
        request.on('end', () => {
            const call = request.method + ' ' + request.url.replace('/api/sync/', '');
            const answer = (status, value) => response.writeHead(status, { 'Content-Type': 'application/json', Date: new Date(Date.now() + state.clock).toUTCString() }).end(JSON.stringify(value));
            if (state.down) return answer(503, { error: 'down' });
            if (!state.key && call !== 'PUT snapshot' || state.key && state.key !== request.headers.authorization) return answer(401, {});
            if (call === 'PUT snapshot') { state.key = request.headers.authorization; state.snapshot = JSON.parse(body); return answer(200, {}); }
            if (call === 'GET actions') return answer(200, { actions: state.actions });
            if (call === 'POST actions/ack') { state.actions = state.actions.filter(item => !JSON.parse(body).actionIds.includes(item.id)); return answer(200, {}); }
            if (call === 'POST pair/start') return answer(200, { code: '048291', expiresAt: new Date(Date.now() + state.clock + state.codeLasts).toISOString() });
            if (call === 'GET pair/status') return answer(200, { phones: state.phones });
            if (call === 'POST pair/revoke') { const revoked = state.phones; state.phones = 0; return answer(200, { revoked }); }
            if (call === 'DELETE snapshot') { state.key = state.snapshot = null; return answer(200, {}); }
            answer(404, {});
        });
    });
    await new Promise((resolve, reject) => server.on('error', reject).listen(port, '127.0.0.1', resolve));
});
test.afterAll(async () => { await new Promise(resolve => server.close(resolve)); });
test.beforeEach(async ({ page }) => {
    state = { key: null, snapshot: null, actions: [], phones: 0, codeLasts: 600000, down: false,
        clock: -25 * 60000 }; // The laptop's clock is 25 minutes fast. The countdown has to be right all the same.
    page.failures = [];
    page.on('pageerror', error => page.failures.push(error.message));
    await page.goto('/settings');
});
test.afterEach(async ({ page }) => {
    state.down = false;
    await page.request.post('/settings/mobile/off');
    expect(page.failures).toEqual([]);
});

const section = page => page.locator('#mobileAccess');
const button = (page, name) => section(page).getByRole('button', { name, exact: true });

test('enable, pair a phone, take its change, revoke it and turn it off', async ({ page }) => {
    await expect(section(page).locator('.badge-status')).toHaveText('Off');
    await expect(button(page, 'Pair Phone')).toHaveCount(0);
    expect(state.key).toBeNull();

    await button(page, 'Enable Mobile Access').click();
    await expect(section(page).locator('.badge-status').last()).toHaveText('On');
    await expect(page.locator('#mobileSynced')).toHaveText(/^Last synced \d+:\d\d [AP]M$/);
    expect(state.key).toMatch(/^Bearer [0-9a-f]{64}$/);
    await button(page, 'Pair Phone').click();
    await expect(page.locator('#phoneCode')).toHaveText('048 291');
    await expect(page.locator('#phoneQr svg')).toBeVisible();
    await expect(page.locator('#phoneTimer')).toHaveText(/^(10:00|9:5\d)$/);
    expect(state.snapshot.members.length).toBeGreaterThan(40);
    expect(JSON.stringify(state.snapshot)).not.toMatch(/phone|email/i);

    state.phones = 1;
    await expect(page.locator('#phoneCount')).toHaveText('1 phone paired.');
    await expect(page.locator('#phoneLink')).toBeHidden();

    const plan = state.snapshot.paymentPlans[0], member = state.snapshot.members.find(item => item.id === plan.memberId);
    const installment = plan.installments.find(item => item.paidCents < item.amountCents), due = installment.amountCents - installment.paidCents;
    const cash = state.snapshot.summary.cashOnHandCents;
    state.actions = [{ id: 'a1a1a1a1-0000-4000-8000-000000000001', type: 'MARK_PAYMENT_PAID', createdAt: new Date().toISOString(),
        payload: { memberId: member.id, installmentId: installment.id, paidOn: new Date().toISOString().slice(0, 10) } }];
    await button(page, 'Sync Now').click();
    await expect(section(page).locator('.phone-change')).toContainText(member.name);
    expect(state.actions).toEqual([]);
    expect(state.snapshot.members.find(item => item.id === member.id).balanceCents).toBe(member.balanceCents - due);
    expect(state.snapshot.summary.cashOnHandCents).toBe(cash + due);

    await button(page, 'Revoke Mobile Access').click();
    await expect(page.getByText('1 phone is unlinked.', { exact: false })).toBeVisible();
    await expect(page.locator('#phoneCount')).toHaveText('0 phones paired.');
    await button(page, 'Turn Off').click();
    await expect(section(page).locator('.badge-status')).toHaveText('Off');
    expect(state.snapshot).toBeNull();
});

test('a service that is down says so and leaves it off', async ({ page }) => {
    state.down = true;
    await button(page, 'Enable Mobile Access').click();
    await expect(page.getByText('The phone service is having trouble.')).toBeVisible();
    await expect(section(page).locator('.badge-status')).toHaveText('Off');
});

test('a change made here is sent by itself, and an expired code goes away', async ({ page }) => {
    await button(page, 'Enable Mobile Access').click();
    await expect(section(page).locator('.badge-status').last()).toHaveText('On');
    const member = state.snapshot.members.find(item => item.status === 'Member');
    const changed = Date.now();
    await page.request.post(`/members/${member.id}/status`, { form: { status: 'Alumni', confirmed: 'true' } });
    await expect.poll(() => state.snapshot.members.find(item => item.id === member.id).status, { timeout: 9000, intervals: [100] }).toBe('Alumni');
    expect(Date.now() - changed).toBeGreaterThan(1500); // Not at once: an import saves many times.
    await page.request.post(`/members/${member.id}/status`, { form: { status: 'Member', confirmed: 'true' } });

    state.codeLasts = 3000;
    await button(page, 'Pair Phone').click();
    await expect(page.locator('#phoneCode')).toHaveText('048 291');
    await expect(page.getByText('That code has expired.')).toBeVisible();
    await expect(page.locator('#phoneCode')).toBeEmpty();
    await expect(page.locator('#phoneTimer')).toBeHidden();
});
