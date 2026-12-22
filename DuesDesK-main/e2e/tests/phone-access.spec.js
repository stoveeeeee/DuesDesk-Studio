// Phone access in Settings, against a stand-in for the sync service: linking, a change from the phone, a service that is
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
            const answer = (status, value) => response.writeHead(status, { 'Content-Type': 'application/json' }).end(JSON.stringify(value));
            if (state.down) return answer(503, { error: 'down' });
            if (!state.key && call !== 'PUT snapshot' || state.key && state.key !== request.headers.authorization) return answer(401, {});
            if (call === 'PUT snapshot') { state.key = request.headers.authorization; state.snapshot = JSON.parse(body); return answer(200, {}); }
            if (call === 'GET snapshot') return answer(200, { snapshot: state.snapshot, actions: state.actions });
            if (call === 'POST actions/ack') { state.actions = state.actions.filter(item => !JSON.parse(body).actionIds.includes(item.id)); return answer(200, {}); }
            if (call === 'POST pair/start') return answer(200, { code: '048291', expiresAt: new Date(Date.now() + state.codeLasts).toISOString() });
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
    state = { key: null, snapshot: null, actions: [], phones: 0, codeLasts: 600000, down: false };
    page.failures = [];
    page.on('pageerror', error => page.failures.push(error.message));
    await page.goto('/settings');
});
test.afterEach(async ({ page }) => {
    state.down = false;
    await page.request.post('/settings/mobile/off');
    expect(page.failures).toEqual([]);
});

const section = page => page.locator('#phoneAccess');
const button = (page, name) => section(page).getByRole('button', { name, exact: true });

test('link a phone, take its change, unlink it and turn it off', async ({ page }) => {
    await expect(section(page).locator('.badge-status')).toHaveText('Off');
    await expect(button(page, 'Turn Off')).toBeHidden();
    expect(state.key).toBeNull();

    await button(page, 'Link a Phone').click();
    await expect(page.locator('#phoneCode')).toHaveText('048 291');
    await expect(page.locator('#phoneQr svg')).toBeVisible();
    await expect(section(page).locator('.badge-status')).toHaveText('On');
    await expect(button(page, 'Turn Off')).toBeVisible();
    expect(state.snapshot.members.length).toBeGreaterThan(40);
    expect(JSON.stringify(state.snapshot)).not.toMatch(/phone|email/i);

    state.phones = 1;
    await expect(page.locator('#phoneCount')).toHaveText('1');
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

    await button(page, 'Unlink All Phones').click();
    await expect(page.getByText('1 phone is unlinked.')).toBeVisible();
    await expect(page.locator('#phoneCount')).toHaveText('0');
    await button(page, 'Turn Off').click();
    await expect(section(page).locator('.badge-status')).toHaveText('Off');
    expect(state.snapshot).toBeNull();
});

test('a service that is down says so and leaves phone access off', async ({ page }) => {
    state.down = true;
    await button(page, 'Link a Phone').click();
    await expect(page.getByText('The phone service is having trouble.')).toBeVisible();
    await expect(button(page, 'Link a Phone')).toBeEnabled();
    await page.reload();
    await expect(section(page).locator('.badge-status')).toHaveText('Off');
});

test('an expired code goes away', async ({ page }) => {
    state.codeLasts = 3000;
    await button(page, 'Link a Phone').click();
    await expect(page.locator('#phoneCode')).toHaveText('048 291');
    await expect(page.getByText('That code has expired.')).toBeVisible();
    await expect(page.locator('#phoneCode')).toBeEmpty();
});
