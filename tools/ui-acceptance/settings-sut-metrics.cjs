const assert = require('node:assert/strict');
const { launchBrowser, selectFixture, startFixture, stopFixture } = require('./browser-support.cjs');

async function main() {
  const fixture = await startFixture();
  const browser = await launchBrowser();
  const context = await browser.newContext({ viewport: { width: 1280, height: 900 } });
  const requests = [];
  const unexpectedWrites = [];
  const retiredCatalogReads = [];
  const allowedSutMetricsPosts = new Set([
    'POST admin/sut-metrics/sources/prom-main/test',
    'POST admin/sut-metrics/profiles/preview',
  ]);
  const binding = {
    schemaVersion: 'att-load-observability/v1',
    collections: [{ profile: 'runtime-profile', source: 'prom-main', targets: [{ id: 'sut-1', type: 'application', parameters: { instance: 'app-1:8080' } }] }],
    collection: { mode: 'post-run', before: '5m', after: '2m', step: '30s' },
    livePreview: { enabled: true, refreshInterval: '30s', defaultRange: '15m' },
  };
  try {
    await selectFixture(context, fixture.origin, 'auth-admin');
    await context.route('**/api/v1/**', async route => {
      const request = route.request();
      const url = new URL(request.url());
      const marker = '/api/v1/';
      const path = decodeURIComponent(url.pathname.slice(url.pathname.indexOf(marker) + marker.length));
      const method = request.method();
      requests.push({ method, path, body: method === 'POST' ? request.postDataJSON() : undefined });
      const json = (body, status = 200) => route.fulfill({ status, json: body });

      if (method === 'GET' && path === 'metrics') return json({ jobStorage: null });
      if (method === 'GET' && path === 'sut-metrics/sources') return json({
        configuration: { origin: 'server.runtimeConfigPath', state: 'ACTIVE', configured: true, revision: 'a'.repeat(64) },
        items: [{ id: 'prom-main', name: 'Main Prometheus', revision: 'b'.repeat(64), provider: 'PROMETHEUS',
          url: 'https://prometheus.example.internal', apiPath: '/api/v1/query_range', tls: { verify: true },
          auth: { mode: 'bearer', secretRef: 'prom-secret', token: 'never-render-this-secret' },
          readers: ['qa-user'], readRoles: ['USER'], limits: { maxQueriesPerJob: 16 } }],
      });
      if (method === 'POST' && path === 'admin/sut-metrics/sources/prom-main/test') return json({ state: 'connected', requestId: 'connection-test-fixture' });
      if (method === 'POST' && path === 'admin/sut-metrics/profiles/preview') return json({
        valid: true, queries: [{ profile: 'runtime-profile', source: 'prom-main', query: 'up{instance="[REDACTED]"}' }], diagnostics: [],
      });

      if (path.startsWith('sut-metrics/') && method === 'GET'
        && /^(?:sut-metrics\/)?(?:metric-sources|groups|profiles)$/.test(path)) retiredCatalogReads.push(`${method} ${path}`);
      if (path.includes('sut-metrics') && method !== 'GET' && !allowedSutMetricsPosts.has(`${method} ${path}`)) {
        unexpectedWrites.push(`${method} ${path}`);
      }
      if (/authoring-source|change-sets|source-history|sut-metrics\/resource|native-testcase-preview/.test(path)) {
        unexpectedWrites.push(`${method} ${path}`);
      }
      return route.fallback();
    });

    const page = await context.newPage();
    const pageErrors = [];
    page.on('pageerror', error => pageErrors.push(error.message));
    await page.goto(`${fixture.origin}/att/ui/#/settings`);
    await page.getByRole('heading', { name: 'Settings', exact: true }).waitFor();
    await page.getByRole('heading', { name: 'SUT Metrics connections', exact: true }).waitFor();
    await page.getByRole('heading', { name: 'Validate a LOAD observability binding', exact: true }).waitFor();
    await page.getByText('Managed by central Runtime Config · read-only', { exact: true }).waitFor();

    const sourceRow = page.locator('.att-sut-catalog-list li').filter({ hasText: 'prom-main' });
    await sourceRow.getByRole('button', { name: 'View JSON', exact: true }).click();
    const sourceJson = page.locator('.att-sut-metrics-admin label').filter({ hasText: 'Data Source JSON' }).locator('textarea');
    assert.equal(await sourceJson.evaluate(element => element.readOnly), true);
    assert.equal((await sourceJson.inputValue()).includes('never-render-this-secret'), false, 'config-backed source JSON must not reveal credentials');

    const connectionResponse = page.waitForResponse(response => response.url().endsWith('/admin/sut-metrics/sources/prom-main/test'));
    await sourceRow.getByRole('button', { name: 'Test', exact: true }).click();
    assert.equal((await connectionResponse).status(), 200, 'the retained connection Test route must succeed');

    const bindingEditor = page.locator('.att-sut-metrics-admin label').filter({ hasText: 'Observability JSON' }).locator('textarea');
    assert.equal(await bindingEditor.evaluate(element => element.readOnly), false, 'the operational binding form remains editable');
    await bindingEditor.fill(JSON.stringify(binding, null, 2));
    const previewResponse = page.waitForResponse(response => response.url().endsWith('/admin/sut-metrics/profiles/preview'));
    await page.getByRole('button', { name: 'Validate binding', exact: true }).click();
    assert.equal((await previewResponse).status(), 200, 'the retained config-backed binding preview route must succeed');
    await page.locator('[aria-label="Redacted SUT Metrics preview"]').getByText('[REDACTED]', { exact: false }).waitFor();
    assert.deepEqual(requests.find(item => item.path === 'admin/sut-metrics/profiles/preview')?.body, { observability: binding });

    const buttonTexts = await page.locator('.att-sut-metrics-admin button').allTextContents();
    for (const control of ['Edit JSON', 'Save Data Source', 'Delete', 'Save Metric Source', 'Save Metric Group',
      'Save Metrics Profile', 'Save Business Metrics Profile', 'Save Flat Profile']) {
      assert.equal(buttonTexts.some(text => text.trim() === control), false, `retired source authoring control ${control} is absent`);
    }
    assert.deepEqual(retiredCatalogReads, [], 'Studio must not probe retired authoring catalogs');
    assert.deepEqual(unexpectedWrites, [], 'no retired source authoring or mutation request is sent');
    assert.deepEqual(pageErrors, []);
    console.log('Settings SUT Metrics browser acceptance passed: config-backed source is redacted/read-only, connection Test and binding preview work, and operational binding editing remains available without retired authoring requests.');
  } finally {
    await context.close();
    await browser.close();
    await stopFixture(fixture);
  }
}

main().catch(error => { console.error(error); process.exitCode = 1; });
