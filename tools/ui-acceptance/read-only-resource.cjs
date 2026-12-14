const assert = require('node:assert/strict');
const { chromium, firefox, webkit, launchBrowser, startFixture, stopFixture } = require('./browser-support.cjs');

const SOURCE = 'schemaVersion: att-template/v1\nid: checkout\nrequest: &{./payloads/request.xml}\n';
const AUTHORING_PATH = /\/(?:authoring-source|change-sets|source-history|package-configuration\/drafts)(?:\/|$)/;

function send(route, body, status = 200) {
  return route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(body) });
}

async function installApi(page, requests) {
  await page.route('**/api/v1/**', async route => {
    const request = route.request();
    const url = new URL(request.url());
    const path = url.pathname.slice(url.pathname.indexOf('/api/v1/') + '/api/v1/'.length);
    requests.push({ method: request.method(), path });
    if (request.method() !== 'GET') {
      return send(route, { error: { code: 'FIXTURE_METHOD_NOT_ALLOWED', summary: 'Read-only Studio smoke rejects writes.' } }, 405);
    }
    if (path === 'version') return send(route, { apiVersion: '1', version: '4.7.0', authenticationRequired: false });
    if (path === 'auth/capabilities') return send(route, {
      capabilities: { operate: true, accountManage: false, systemSettingsWrite: false, configurationAdmin: false },
      configurationAdmin: false, inspectionCacheContext: 'read-only-fixture',
    });
    if (path === 'packages') return send(route, { items: [{ packageId: 'payments', name: 'payments', state: 'ready' }], total: 1 });
    if (path === 'packages/payments/resources') return send(route, {
      items: [{ type: 'template', resourceId: 'checkout', logicalId: 'checkout', name: 'checkout', state: 'ready',
        sourceAvailable: true, canEdit: true, sourceEditable: true }], total: 1, nextCursor: null, diagnostics: [],
    });
    if (path === 'packages/payments/resources/template/checkout') return send(route, {
      resource: { type: 'template', resourceId: 'checkout', logicalId: 'checkout', name: 'checkout', state: 'ready',
        sourceAvailable: true, canEdit: true, sourceEditable: true, sourcePath: 'templates/checkout/template.yaml',
        references: [], referencedBy: [] },
      definition: { template: 'checkout', actions: { prepare: { type: 'assign', expression: '&{./payloads/request.xml}' } } },
      actionOrder: ['prepare'],
    });
    if (path === 'packages/payments/resources/template/checkout/source') return send(route, {
      available: true, logicalPath: 'templates/checkout/template.yaml', format: 'yaml', text: SOURCE,
      projectionKind: 'original', canEdit: true, sourceEditable: true, fileReferences: [],
    });
    return send(route, { error: { code: 'FIXTURE_NOT_FOUND', summary: `No safe read fixture is defined for ${path}.` } }, 404);
  });
}

async function runBrowser(browserType, origin) {
  const browser = await launchBrowser(browserType);
  const context = await browser.newContext({ viewport: { width: 1440, height: 1000 } });
  const requests = [];
  const page = await context.newPage();
  const pageErrors = [];
  page.on('pageerror', error => pageErrors.push(error.message));
  await context.addInitScript(() => localStorage.setItem('att-ui-language', 'en'));
  await installApi(page, requests);
  try {
    await page.goto(`${origin}/att/ui/#/packages/payments/resources/template/checkout`);
    await page.getByRole('heading', { name: 'checkout', exact: true }).waitFor();
    await page.getByRole('tab', { name: 'Source', exact: true }).click();
    const source = page.getByRole('tabpanel', { name: 'Source' });
    await source.locator('.cm-content').getByText('schemaVersion: att-template/v1', { exact: false }).waitFor();
    await source.getByText('Code viewer ready.', { exact: true }).waitFor();
    assert.equal(await source.locator('.cm-content[contenteditable="true"]').count(), 0,
      'the source projection must never mount an editable CodeMirror surface');
    assert.equal(await source.locator('.cm-content[contenteditable="false"]').count(), 1,
      'the published YAML remains available in a read-only viewer');
    assert.equal(await page.locator('.att-explorer-detail').getByRole('button', { name: 'Run', exact: true }).count(), 1,
      'removing source authoring must preserve the ordinary execution action');

    const authoringControls = await page.locator('.att-explorer-detail button').evaluateAll(buttons =>
      buttons.map(button => button.textContent.trim()).filter(label => /^(Edit|Create|Stage|Publish|Delete|Move|Rename|Restore)(?:\b|\s)/i.test(label)));
    assert.deepEqual(authoringControls, [], 'resource inspection must not expose source authoring controls');
    assert.deepEqual(requests.filter(request => AUTHORING_PATH.test('/' + request.path)), [],
      'resource inspection must not request a privileged source authoring projection');
    assert.deepEqual(requests.filter(request => request.method !== 'GET'), [],
      'read-only Studio navigation must not send source authoring or other mutation requests');
    assert.deepEqual(pageErrors, [], `read-only resource inspection should not throw in ${browserType.name()}`);
    console.log(`Read-only resource browser acceptance passed (${browserType.name()}): YAML inspection, disabled editing, ordinary Run access, and no authoring requests.`);
  } finally {
    await context.close();
    await browser.close();
  }
}

async function main() {
  const fixture = await startFixture();
  const browserTypes = process.env.FULL_BROWSER_SUITE === 'true' ? [chromium, firefox, webkit] : [chromium];
  try {
    for (const browserType of browserTypes) await runBrowser(browserType, fixture.origin);
  } finally {
    await stopFixture(fixture);
  }
}

main().catch(error => { console.error(error); process.exitCode = 1; });
