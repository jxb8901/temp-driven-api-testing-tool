const assert = require('node:assert/strict');
const { launchBrowser, startFixture, stopFixture } = require('./browser-support.cjs');

const MANIFEST = 'schemaVersion: att-package/v1\ndefaultEnvironment: SIT\npassword: [REDACTED]\n';
const AUTHORING_PATH = /\/(?:authoring-source|change-sets|source-history|package-configuration\/(?:drafts|history)|package-configuration\/.*\/(?:validate|review|publish|discard))(?:\/|$)/;

function send(route, body, status = 200) {
  return route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(body) });
}

function manifestProjection(view, environment = 'SIT') {
  return {
    packageId: 'payments', present: true, canEdit: true, manifestDigest: 'a'.repeat(64),
    environment, environmentOrigin: 'package', available: true, redacted: true, text: MANIFEST,
    declared: { schemaVersion: 'att-package/v1', defaultEnvironment: 'SIT' },
    fields: { defaultEnvironment: { value: 'SIT', origin: 'package', authoredPath: 'package.yaml' } },
    globalFields: { defaultEnvironment: { value: 'DEV', origin: 'global', authoredPath: 'config/config.yaml' } },
    view,
  };
}

async function main() {
  const fixture = await startFixture();
  let browser;
  const requests = [];
  const pageErrors = [];
  try {
    browser = await launchBrowser();
    const context = await browser.newContext({ viewport: { width: 1440, height: 1000 } });
    const page = await context.newPage();
    page.on('pageerror', error => pageErrors.push(error.message));
    await context.addInitScript(() => localStorage.setItem('att-ui-language', 'en'));
    await page.route('**/api/v1/**', async route => {
      const request = route.request();
      const url = new URL(request.url());
      const path = url.pathname.slice(url.pathname.indexOf('/api/v1/') + '/api/v1/'.length);
      requests.push({ method: request.method(), path, query: url.search });
      if (request.method() !== 'GET') {
        return send(route, { error: { code: 'FIXTURE_METHOD_NOT_ALLOWED', summary: 'Package inspection must remain read only.' } }, 405);
      }
      if (path === 'version') return send(route, { apiVersion: '1', version: '4.7.0', authenticationRequired: false });
      if (path === 'auth/capabilities') return send(route, {
        capabilities: { operate: true, accountManage: false, systemSettingsWrite: false, configurationAdmin: false },
        configurationAdmin: false, inspectionCacheContext: 'package-read-only-fixture',
      });
      if (path === 'packages') return send(route, { items: [{ packageId: 'payments', name: 'payments', state: 'ready' }], total: 1 });
      const match = path.match(/^packages\/payments\/package-configuration\/(source|declared|effective|compare)$/);
      if (match) return send(route, manifestProjection(match[1], url.searchParams.get('environment') || 'SIT'));
      return send(route, { error: { code: 'FIXTURE_NOT_FOUND', summary: `No safe read fixture is defined for ${path}.` } }, 404);
    });

    await page.goto(`${fixture.origin}/att/ui/#/configuration/payments?view=package-manifest`);
    const workspace = page.getByRole('region', { name: 'Package Configuration', exact: true });
    await workspace.getByText('Resolved Environment:', { exact: false }).waitFor();
    await workspace.getByRole('button', { name: 'Compare with Global', exact: true }).click();
    await workspace.getByRole('columnheader', { name: 'Global value' }).waitFor();
    await workspace.getByRole('button', { name: 'Source', exact: true }).click();
    const source = workspace.locator('.att-code-editor');
    await source.locator('.cm-content').getByText('defaultEnvironment: SIT', { exact: false }).waitFor();
    await workspace.getByText('Some source values are masked.', { exact: true }).waitFor();
    assert.equal(await source.locator('.cm-content[contenteditable="true"]').count(), 0,
      'the redacted Package Manifest projection must never mount an editor');
    assert.equal(await source.locator('.cm-content[contenteditable="false"]').count(), 1,
      'the safe Package Manifest source remains available in a read-only viewer');
    const authoringControls = await workspace.locator('button').evaluateAll(buttons =>
      buttons.map(button => button.textContent.trim()).filter(label => /^(Edit|Create|Stage|Publish|Delete|Move|Rename|Restore)(?:\b|\s)/i.test(label)));
    assert.deepEqual(authoringControls, [], 'Package Configuration must not expose source authoring controls even when the legacy canEdit flag is true');
    assert.equal(requests.some(request => request.path.endsWith('/package-configuration/source')), true,
      'Package source inspection must use the safe Package Configuration read contract');
    assert.deepEqual(requests.filter(request => AUTHORING_PATH.test('/' + request.path)), [],
      'Package inspection must not request authoring source, history, draft, or publish routes');
    assert.deepEqual(requests.filter(request => request.method !== 'GET'), [],
      'Package Configuration navigation must not send privileged mutations');
    assert.deepEqual(pageErrors, [], 'read-only Package Configuration should not throw browser errors');
    console.log('Package Manifest browser acceptance passed: safe source, redaction, comparison, read-only controls, and no authoring requests.');
    await context.close();
  } finally {
    if (browser) await browser.close();
    await stopFixture(fixture);
  }
}

main().catch(error => { console.error(error); process.exitCode = 1; });
