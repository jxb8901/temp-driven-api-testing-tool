const assert = require('node:assert/strict');
const path = require('node:path');
const [worktree, base] = process.argv.slice(2);
const { chromium } = require(path.join(worktree, 'tools/ui-acceptance/node_modules/playwright'));
const candidate = process.env.ATT_466_ASSERT_CANDIDATE === '1';
const api = base + '/tools/att/api/v1';
const ui = base + '/tools/att/ui/index.html';
const password = 'FixtureLocalOnly123!';

(async () => {
    const browser = await chromium.launch({ executablePath: process.env.ATT_UI_CHROME_PATH || undefined });
    try {
        const context = await browser.newContext({
            httpCredentials: { username: 'observer', password },
            locale: 'en-US',
        });
        await context.addInitScript(() => localStorage.setItem('att-ui-theme', 'dark'));
        const page = await context.newPage();
        const responses = [];
        const errors = [];
        let packageSpecificAttemptCount = 0;
        let packageSpecificRouteCount = 0;
        let packageSpecificAbortedCount = 0;
        page.on('pageerror', error => errors.push(error.name));
        page.on('request', request => {
            const url = new URL(request.url());
            if (url.origin === base && url.pathname.startsWith('/tools/att/api/v1/packages/payments')) packageSpecificAttemptCount++;
        });
        if (!candidate) {
            const escapedApi = api.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
            await page.route(new RegExp(`^${escapedApi}/packages/payments(?:/|\\?|$)`), async route => {
                packageSpecificRouteCount++;
                if (packageSpecificRouteCount > 20) {
                    packageSpecificAbortedCount++;
                    await route.abort();
                } else {
                    await route.continue();
                }
            });
        }
        page.on('response', async response => {
            const url = new URL(response.url());
            if (url.origin !== base || !url.pathname.includes('/api/v1/')) return;
            responses.push({ method: response.request().method(), path: url.pathname.split('/api/v1')[1], status: response.status() });
        });
        await page.goto(ui + '#/packages/payments/resources/template/stale-read-only-fixture?environment=UAT',
            { waitUntil: 'domcontentloaded' });
        await page.waitForResponse(response => response.url().startsWith(api + '/packages') && response.status() === 200, { timeout: 3500 }).catch(() => {});
        await page.getByRole('heading', { name: 'Package unavailable' }).waitFor({ timeout: candidate ? 3000 : 600 }).catch(() => {});
        await page.waitForTimeout(200);
        const packageList = await page.evaluate(async url => {
            const response = await fetch(url);
            const json = await response.json().catch(() => ({}));
            return { status: response.status, packageIds: (json.items || []).map(item => item.packageId) };
        }, api + '/packages');
        const mainText = await page.locator('main').innerText().catch(() => '');
        const unavailableStatusText = await page.locator('main [role="status"]').innerText().catch(() => '');
        const packageRequests = responses.filter(item => item.path.startsWith('/packages/payments'));
        const observed = {
            id: 'REGISTRY-REMOVED-STALE-ROUTE', packageList,
            heading: await page.locator('main h1').allTextContents(),
            unavailableStatusText,
            bodyContainsUnavailable: /Package payments is not registered or is no longer available\./.test(unavailableStatusText),
            routeStillNamesPayments: decodeURIComponent(new URL(page.url()).hash).includes('/packages/payments/'),
            environmentStillInRoute: new URL(page.url()).hash.includes('environment=UAT'),
            renderedSafeSource: await page.locator('.cm-content').count() > 0,
            fallbackContent: /Package default/.test(mainText),
            packageSpecificAttemptCount,
            packageSpecificRouteCount,
            packageSpecificAbortedCount,
            packageSpecificResponseCount: packageRequests.length,
            packageSpecificRouteStatusCounts: packageRequests.reduce((summary, item) => {
                const key = `${item.method} ${item.path} ${item.status}`;
                summary[key] = (summary[key] || 0) + 1;
                return summary;
            }, {}),
            authoringRequestCount: responses.filter(item => /\/(authoring-source|change-sets|source-history)(?:\/|$)/.test(item.path)).length,
            totalApiResponses: responses.length, browserErrors: errors,
        };
        console.log(JSON.stringify(observed));
        if (candidate) {
            assert.equal(packageList.status, 200, 'The remaining registered Package list must be readable');
            assert.ok(packageList.packageIds.includes('default'), 'The default Package must remain registered');
            assert.equal(packageList.packageIds.includes('payments'), false, 'The normal config restart must remove payments from the registry');
            assert.equal(observed.heading[0], 'Package unavailable', 'The stale route must identify an unavailable Package');
            assert.match(unavailableStatusText, /Package payments is not registered or is no longer available\./,
                'The stale route must identify the removed Package in status text');
            assert.ok(observed.routeStillNamesPayments, 'The route Package must remain explicit while it is unavailable');
            assert.ok(observed.environmentStillInRoute, 'The route Environment must remain independent of registry membership');
            assert.equal(observed.renderedSafeSource, false, 'The removed Package route must not fall back to safe source content');
            assert.equal(observed.fallbackContent, false, 'The removed Package route must not silently fall back to the default Package');
            assert.equal(observed.packageSpecificAttemptCount, 0, 'The removed Package route must not fetch content from another Package');
            assert.equal(observed.authoringRequestCount, 0, 'The stale route must not issue source-authoring requests');
            assert.deepEqual(observed.browserErrors, [], 'The removed Package context must not cause an uncaught browser error');
        }
        await context.close();
    } finally {
        await browser.close();
    }
})().catch(error => { console.error(error); process.exitCode = 1; });
