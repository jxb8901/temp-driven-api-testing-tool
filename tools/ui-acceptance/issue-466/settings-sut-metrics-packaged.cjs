const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const [worktree, base, stateDir] = process.argv.slice(2);
assert.match(base, /^http:\/\/127\.0\.0\.1:\d+$/);
const api = base + '/tools/att/api/v1';
const ui = base + '/tools/att/ui/index.html';
const password = 'FixtureLocalOnly123!';
const token = 'ATT466_TEST_ONLY_PROM_TOKEN';
const { chromium, launchBrowser } = require(path.join(worktree, 'tools/ui-acceptance/browser-support.cjs'));
const delay = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds));

async function main() {
  const browser = await launchBrowser(chromium);
  const context = await browser.newContext({ locale: 'en-US' });
  const requests = [];
  const errors = [];
  try {
    await context.addInitScript(() => localStorage.setItem('att-ui-theme', 'dark'));
    const login = await context.request.post(api + '/auth/login', { headers: { Origin: base }, data: { loginId: 'phaseadmin', password } });
    assert.equal(login.status(), 200, 'The fixture ADMIN must establish its ordinary local-auth session.');
    const page = await context.newPage();
    page.on('pageerror', error => errors.push(error.name));
    page.on('request', request => {
      const url = new URL(request.url());
      if (url.origin === base && url.pathname.includes('/api/v1/')) {
        requests.push({ method: request.method(), path: url.pathname.split('/api/v1/')[1] });
      }
    });
    await page.goto(ui + '#/settings', { waitUntil: 'domcontentloaded' });
    await page.getByRole('heading', { name: 'Settings', exact: true }).waitFor();
    await page.getByRole('heading', { name: 'SUT Metrics connections', exact: true }).waitFor();
    await page.getByText('Managed by central Runtime Config · read-only', { exact: true }).waitFor();
    const sourceRow = page.locator('.att-sut-catalog-list li').filter({ hasText: 'prom-main' });
    await sourceRow.getByRole('button', { name: 'View JSON', exact: true }).click();
    const sourceJson = page.locator('.att-sut-metrics-admin label').filter({ hasText: 'Data Source JSON' }).locator('textarea');
    const sourceText = await sourceJson.inputValue();
    assert.equal(await sourceJson.evaluate(element => element.readOnly), true, 'The config-backed source projection must remain read-only.');
    assert.ok(sourceText.includes('prom-main'), 'The safe catalog projection must identify its source.');
    assert.ok(sourceText.includes('secretConfigured') || sourceText.includes('ATT466_SYNTHETIC_PROM_TOKEN'), 'The source projection must describe configured credentials without returning them.');
    assert.equal(sourceText.includes(token), false, 'The synthetic credential must never appear in the safe source projection.');
    assert.equal(await page.getByRole('button', { name: 'Edit JSON', exact: true }).count(), 0, 'Config-backed source editing must stay unavailable.');

    const beforeTest = JSON.parse(fs.readFileSync(path.join(stateDir, 'prometheus-observed.json'), 'utf8'));
    assert.equal(beforeTest.requestCount, 0, 'Opening the catalog and safe source projection must not query Prometheus.');
    const testResponse = page.waitForResponse(response => response.url().endsWith('/admin/sut-metrics/sources/prom-main/test'));
    await sourceRow.getByRole('button', { name: 'Test', exact: true }).click();
    assert.equal((await testResponse).status(), 200, 'The retained ADMIN connection Test route must succeed.');
    const deadline = Date.now() + 5000;
    let afterTest = beforeTest;
    while (afterTest.requestCount < 1 && Date.now() < deadline) {
      await delay(50);
      afterTest = JSON.parse(fs.readFileSync(path.join(stateDir, 'prometheus-observed.json'), 'utf8'));
    }
    assert.equal(afterTest.requestCount, 1, 'Connection Test must make one query to the loopback fixture.');
    assert.equal(afterTest.authorizedCount, 1, 'The loopback fixture must receive only the synthetic configured credential.');
    assert.equal(afterTest.validQueryCount, 1, 'Connection Test must use the supported Prometheus query_range request.');
    assert.equal(afterTest.unexpectedCount, 0, 'The test must not reach any non-fixture endpoint.');

    const binding = {
      schemaVersion: 'att-load-observability/v1',
      collections: [{ profile: 'synthetic-profile', source: 'prom-main', targets: [{ id: 'sut-1', type: 'application', parameters: { instance: 'fixture-app' } }] }],
      collection: { mode: 'post-run', before: '5m', after: '2m', step: '30s' },
      livePreview: { enabled: true, refreshInterval: '30s', defaultRange: '15m' },
    };
    const bindingEditor = page.locator('.att-sut-metrics-admin label').filter({ hasText: 'Observability JSON' }).locator('textarea');
    assert.equal(await bindingEditor.evaluate(element => element.readOnly), false, 'The operational binding editor must remain editable.');
    await bindingEditor.fill(JSON.stringify(binding, null, 2));
    const beforePreview = JSON.parse(fs.readFileSync(path.join(stateDir, 'prometheus-observed.json'), 'utf8'));
    const previewResponse = page.waitForResponse(response => response.url().endsWith('/admin/sut-metrics/profiles/preview'));
    await page.getByRole('button', { name: 'Validate binding', exact: true }).click();
    assert.equal((await previewResponse).status(), 200, 'The retained profile/binding preview route must succeed.');
    await page.locator('[aria-label="Redacted SUT Metrics preview"]').waitFor();
    const afterPreview = JSON.parse(fs.readFileSync(path.join(stateDir, 'prometheus-observed.json'), 'utf8'));
    assert.equal(afterPreview.requestCount, beforePreview.requestCount, 'Profile preview must not query Prometheus.');
    assert.deepEqual(afterPreview, beforePreview, 'Profile preview must not send a request to the loopback Prometheus fixture.');
    const sutWrites = requests.filter(request => request.method !== 'GET' && request.path.includes('sut-metrics/'));
    assert.deepEqual(sutWrites, [
      { method: 'POST', path: 'admin/sut-metrics/sources/prom-main/test' },
      { method: 'POST', path: 'admin/sut-metrics/profiles/preview' },
    ], 'Only the retained Test and preview routes may mutate/request SUT Metrics operations.');
    assert.deepEqual(requests.filter(request => /authoring-source|change-sets|source-history|sut-metrics\/resource|package-configuration\/(?:drafts|history)/.test(request.path)), [],
      'Settings must not request retired authoring routes.');
    const visibleSettingsButtons = await page.locator('.att-sut-metrics-admin button').allTextContents();
    for (const retired of ['Edit JSON', 'Save Data Source', 'Delete', 'Save Metric Source', 'Save Metric Group', 'Save Metrics Profile']) {
      assert.equal(visibleSettingsButtons.some(label => label.trim() === retired), false, `Retired control ${retired} must remain absent.`);
    }

    await page.goto(ui + '#/configuration?file=config%2Fconfig.yaml&tab=source', { waitUntil: 'domcontentloaded' });
    await page.locator('.att-config-source-view .cm-content').waitFor();
    await page.getByText('Runtime Config revision status', { exact: true }).click();
    const statusCopy = 'The inspector shows the Server’s legacy revision-backed projection, not the current external Runtime Config directory. The response does not identify the revision inspected, so this view cannot establish which Runtime Config revision the running process successfully activated.';
    await page.getByText(statusCopy, { exact: true }).waitFor();
    assert.equal(await page.locator('.cm-content[contenteditable="true"]').count(), 0, 'Shared Config source must remain read-only.');
    assert.deepEqual(errors, [], 'The packaged browser flow must not raise uncaught errors.');
    console.log(JSON.stringify({ id: 'PACKAGED-WAR-SETTINGS-SUT-METRICS', sourceProjectionReadOnly: true,
      sourceCredentialAbsent: true, testRequests: afterTest.requestCount, previewRequests: afterPreview.requestCount - beforePreview.requestCount,
      sutWrites, retiredRequests: 0, bindingEditable: true, sharedConfigLabelVerified: true,
      sharedConfigReadOnly: true, browserErrors: errors.length }));
  } finally {
    await context.close();
    await browser.close();
  }
}
main().catch(error => { console.error(error); process.exitCode = 1; });
