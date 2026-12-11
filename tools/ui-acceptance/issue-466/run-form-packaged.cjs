const assert = require('node:assert/strict');
const path = require('node:path');
const [worktree, base] = process.argv.slice(2);
assert.match(base, /^http:\/\/127\.0\.0\.1:\d+$/);
const api = base + '/tools/att/api/v1';
const ui = base + '/tools/att/ui/index.html';
const { chromium, launchBrowser } = require(path.join(worktree, 'tools/ui-acceptance/browser-support.cjs'));

async function main() {
  const browser = await launchBrowser(chromium);
  const context = await browser.newContext({ locale: 'en-US' });
  const writes = [];
  try {
    await context.addInitScript(() => localStorage.setItem('att-ui-theme', 'dark'));
    const login = await context.request.post(api + '/auth/login', { headers: { Origin: base }, data: { loginId: 'observer', password: 'FixtureLocalOnly123!' } });
    assert.equal(login.status(), 200, 'The ordinary USER fixture must establish its normal session.');
    const page = await context.newPage();
    page.on('request', request => {
      const url = new URL(request.url());
      if (url.origin !== base || !url.pathname.includes('/api/v1/')) return;
      const method = request.method();
      if (method !== 'GET' && method !== 'HEAD' && method !== 'OPTIONS') {
        writes.push({ method, path: url.pathname.split('/api/v1/')[1], body: request.postDataJSON() });
      }
    });
    await page.goto(ui + '#/run', { waitUntil: 'domcontentloaded' });
    await page.getByRole('heading', { name: 'Run', exact: true }).waitFor();
    const form = page.locator('.att-run-definition');
    await form.waitFor();
    const labels = (await form.locator('label').allTextContents()).map(value => value.replace(/\s+/g, ' ').trim());
    const labeledControl = (prefix, tag) => form.locator('label').filter({ hasText: new RegExp('^' + prefix) }).locator(tag);
    const packageInput = labeledControl('Package ID', 'input');
    const targetType = labeledControl('Target type', 'select');
    const targetInput = labeledControl('Target ID', 'input');
    const environmentSelect = labeledControl('Environment', 'select');
    assert.ok(labels.some(value => value.startsWith('Package ID'))
      && labels.some(value => value.startsWith('Target type'))
      && labels.some(value => value.startsWith('Target ID')),
      `The packaged Run form must expose editable Package and target controls; labels=${JSON.stringify(labels)}`);
    for (const [name, locator] of [['Package ID', packageInput], ['Target type', targetType], ['Target ID', targetInput], ['Environment', environmentSelect]]) {
      assert.equal(await locator.count(), 1, `The packaged Run form must expose one ${name} control.`);
    }
    await packageInput.fill('default');
    await targetType.selectOption('template');
    await targetInput.fill('LOCAL_SMOKE');
    await page.waitForFunction(() => {
      const environment = document.querySelector('.att-run-definition select');
      return environment && !environment.disabled
        && Array.from(environment.options).some(option => option.value === 'SIT');
    }, undefined, { timeout: 10000 });
    await environmentSelect.selectOption('SIT');
    await page.waitForFunction(() => {
      const text = document.querySelector('.att-run-definition')?.innerText || '';
      return text.includes('Typed fields use the selected target\'s safe Debug defaults.')
        || text.includes('Safe defaults are unavailable. Enter the target input as JSON below.');
    }, undefined, { timeout: 15000 });
    const draftResponse = page.waitForResponse(response => response.request().method() === 'POST'
      && response.url().endsWith('/drafts/run'));
    await form.getByRole('button', { name: 'Validate', exact: true }).click();
    assert.equal((await draftResponse).status(), 201, 'The ordinary Run form must validate an edited supported target.');
    await page.getByRole('heading', { name: 'Review', exact: true }).waitFor();
    assert.equal(await page.getByRole('button', { name: 'Run Now', exact: true }).count(), 1, 'The validated Run definition must remain editable and reviewable.');
    assert.deepEqual(writes, [{ method: 'POST', path: 'drafts/run', body: {
      schemaVersion: 'att-execution/v1', executionType: 'run', packageId: 'default', environment: 'SIT',
      target: { type: 'template', id: 'LOCAL_SMOKE' }, input: {}, options: { debug: false },
    } }], 'Only normal draft validation may be posted; the test must not submit a Run.');
    console.log(JSON.stringify({ id: 'PACKAGED-WAR-RUN-FORM', ordinaryRole: 'USER', targetType: 'template', targetId: 'LOCAL_SMOKE',
      environment: 'SIT', draftValidated: true, runSubmitted: false }));
  } finally {
    await context.close();
    await browser.close();
  }
}
main().catch(error => { console.error(error); process.exitCode = 1; });
