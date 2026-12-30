// End-to-end checks for the "New update available" bar: it appears on an open page, and nothing installs without a yes.
const { test, expect } = require('@playwright/test');

test('a new update pops up while a page is open and waits for a yes', async ({ page }) => {
    let installs = 0, closing = false;
    let status = { state: 'CURRENT', version: '', message: '', link: '' };
    await page.route('**/updates/status', route => route.fulfill({ json: status }));
    await page.route('**/updates/install', route => { installs++; return route.fulfill({ json: { closing } }); });
    await page.clock.install();
    await page.goto('/ihq');
    const bar = page.locator('[data-update-bar]'), header = page.locator('[data-update-open]');
    await page.clock.runFor(61000);
    await expect(bar).toBeHidden();
    await expect(header).toBeHidden();

    status = { state: 'READY', version: '1.3.0', message: 'Version 1.3.0 is ready to install.', link: '' };
    await page.clock.runFor(61000);
    await expect(bar).toBeVisible();
    await expect(bar).toContainText('New update available');
    await expect(bar).toContainText('Version 1.3.0');

    // Later hides it, also on the next check. The header button brings it back.
    await bar.locator('button', { hasText: 'Later' }).click();
    await expect(bar).toBeHidden();
    await page.clock.runFor(61000);
    await expect(bar).toBeHidden();
    await header.click();
    await expect(bar).toBeVisible();
    await expect(header).toBeHidden();
    expect(installs).toBe(0);

    await bar.locator('button', { hasText: 'Update Now' }).click();
    await expect(bar).toContainText("couldn't start");
    closing = true;
    await bar.locator('button', { hasText: 'Update Now' }).click();
    await expect(bar).toContainText('Updating');
    await expect(bar.locator('button', { hasText: 'Update Now' })).toBeDisabled();
    expect(installs).toBe(2);
});

test('a copy that cannot update itself offers the download', async ({ page }) => {
    await page.route('**/updates/status', route => route.fulfill({ json: { state: 'MANUAL', version: '1.3.0', message: 'Download the new version.', link: 'https://github.com/x' } }));
    await page.clock.install();
    await page.goto('/settings');
    await page.clock.runFor(61000);
    const bar = page.locator('[data-update-bar]');
    await expect(bar).toContainText('New update available');
    await expect(bar.locator('a', { hasText: 'Download' })).toHaveAttribute('href', 'https://github.com/x');
    await expect(bar.locator('button', { hasText: 'Update Now' })).toBeHidden();
});

test('Settings scans for updates, shows the download, then waits for Install', async ({ page }) => {
    let installs = 0;
    const now = new Date().toISOString(), base = { version: '', link: '', percent: 0, checked: now };
    const steps = [
        { ...base, state: 'CHECKING', message: 'Checking for updates…' },
        { ...base, state: 'DOWNLOADING', version: '1.3.0', message: 'Downloading version 1.3.0…', percent: 40 },
        { ...base, state: 'READY', version: '1.3.0', message: 'Version 1.3.0 is ready to install.', percent: 100 },
    ];
    let step = 0;
    await page.route('**/updates/check', route => route.fulfill({ json: steps[0] }));
    await page.route('**/updates/status', route => route.fulfill({ json: steps[step] }));
    await page.route('**/updates/install', route => { installs++; return route.fulfill({ json: { closing: true } }); });
    await page.goto('/settings');
    const box = page.locator('#updates'), check = page.locator('#updateCheck'), install = page.locator('#updateNow');
    await expect(install).toBeHidden();
    await check.click();
    await expect(box).toContainText('Checking for updates');
    await expect(check).toBeDisabled();
    step = 1;
    await expect(box).toContainText('Downloading, 40%');
    await expect(page.locator('#updateProgress')).toHaveAttribute('aria-valuenow', '40');
    await expect(install).toBeHidden();
    step = 2;
    await expect(install).toBeVisible();
    await expect(box).toContainText('New update available: version 1.3.0');
    await expect(page.locator('#updateProgress')).toBeHidden();
    await expect(page.locator('[data-update-bar]')).toBeVisible();
    expect(installs).toBe(0);
    await install.click();
    await expect(page.locator('[data-update-bar]')).toContainText('Updating');
    expect(installs).toBe(1);
});

test('Settings says so when there is nothing new', async ({ page }) => {
    await page.route('**/updates/check', route => route.fulfill({ json: { state: 'CURRENT', version: '', message: "You're up to date.", link: '', percent: 0, checked: new Date().toISOString() } }));
    await page.goto('/settings');
    await page.click('#updateCheck');
    await expect(page.locator('#updateTitle')).toHaveText("You're up to date.");
    await expect(page.locator('#updateDetail')).toContainText('Last checked today at');
    await expect(page.locator('#updateCheck')).toBeEnabled();
    await expect(page.locator('[data-update-bar]')).toBeHidden();
});
