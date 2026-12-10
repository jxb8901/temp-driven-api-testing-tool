const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { operations } = require('./stock-operations.cjs');

const [worktree, base, mode, state] = process.argv.slice(2);
const { chromium, request } = require(path.join(worktree, 'tools/ui-acceptance/node_modules/playwright'));
assert.match(base, /^http:\/\/127\.0\.0\.1:\d+$/);
const ui = base + '/tools/att/ui/index.html';
const api = base + '/tools/att/api/v1';
const password = 'FixtureLocalOnly123!';
const roles = ['phaseadmin', 'observer', 'payments', 'shared-editor'];
const candidate = process.env.ATT_466_ASSERT_CANDIDATE === '1';
const authoringPath = /\/(authoring-source|change-sets|source-history)(?:\/|$)|\/package-configuration\/(drafts|history)(?:\/|$)|\/(packages\/[^/]+|configuration)\/(editor-capabilities|source-capabilities)(?:\/|$)/;

async function provisionLocal() {
    const client = await request.newContext({ extraHTTPHeaders: { Origin: base } });
    try {
        const info = await client.get(api + '/auth/bootstrap/status');
        assert.equal(info.status(), 200);
        if (!(await info.json()).required) return;
        const token = fs.readFileSync(path.join(state, 'data/bootstrap-admin.token'), 'utf8').trim();
        const bootstrap = await client.post(api + '/auth/bootstrap', { data: { token, loginId: roles[0], displayName: 'Fixture Admin', password } });
        assert.equal(bootstrap.status(), 201);
        const login = await client.post(api + '/auth/login', { data: { loginId: roles[0], password } });
        assert.equal(login.status(), 200);
        const me = await client.get(api + '/auth/me');
        const csrf = (await me.json()).csrfToken;
        assert.ok(csrf);
        for (const loginId of roles.slice(1)) {
            const created = await client.post(api + '/auth/users', {
                headers: { 'X-ATT-CSRF': csrf }, data: { loginId, password, displayName: loginId, role: 'USER' }
            });
            assert.equal(created.status(), 201);
        }
    } finally {
        await client.dispose();
    }
}

async function check(browser, loginId) {
    const auth = mode === 'container' ? { httpCredentials: { username: loginId, password } } : {};
    const context = await browser.newContext({ ...auth, locale: 'en-US' });
    await context.addInitScript(() => localStorage.setItem('att-ui-theme', 'dark'));
    if (mode === 'local') {
        const login = await context.request.post(api + '/auth/login', { headers: { Origin: base }, data: { loginId, password } });
        assert.equal(login.status(), 200);
    }
    const page = await context.newPage();
    const records = [];
    const errors = [];
    page.on('pageerror', e => errors.push(e.name));
    page.on('response', async response => {
        const url = new URL(response.url());
        if (url.origin !== base || !url.pathname.includes('/api/v1/')) return;
        const headers = await response.allHeaders().catch(() => ({}));
        records.push({
            method: response.request().method(), path: url.pathname.split('/api/v1')[1],
            status: response.status(), requestId: headers['x-request-id'],
        });
    });
    async function view(id, hash, selector, reload = false) {
        records.length = 0;
        const nav = await (reload ? page.reload({ waitUntil: 'domcontentloaded' }) : page.goto(ui + hash, { waitUntil: 'domcontentloaded' }));
        if (selector) await page.locator(selector).first().waitFor({ timeout: 4500 }).catch(() => {});
        await page.waitForLoadState('networkidle', { timeout: 6500 }).catch(() => {});
        const headings = await page.locator('main h1, main h2').allTextContents();
        const body = await page.locator('main').innerText({ timeout: 1500 }).catch(() => '');
        const pageText = await page.locator('body').innerText({ timeout: 1500 }).catch(() => '');
        const observed = {
            id, http: nav?.status(), hash: new URL(page.url()).hash, headings: headings.slice(0, 8),
            configNav: await page.locator('a[data-nav="configuration"]').count(),
            theme: await page.locator('html').getAttribute('data-theme'),
            workspaceNoSelection: /no (?:workspace )?package (?:is )?selected|select a package/i.test(body),
            workspaceNotice: pageText.match(/Browsing Package [^;]+; Workspace is [^.]+\./)?.[0] || null,
            sourcePath: await page.locator('.att-source-path code').allTextContents(),
            sourceText: (await page.locator('.cm-content').allTextContents()).join('\n'),
            sourceReadOnly: (await page.locator('.cm-content').first().getAttribute('contenteditable').catch(() => null)) === 'false',
            sourceEditorLabels: (await page.locator('button,[role="menuitem"],a').allTextContents()).map(x => x.trim()).filter(x => /^(Edit source|Stage|Publish|History|Restore|Create draft|Discard draft|Edit|Save|Commit|Rollback|Delete draft|New draft)$/i.test(x)),
            existsSelector: selector ? await page.locator(selector).count() : undefined,
            requests: [...records], authoringRequests: records.filter(item => authoringPath.test(item.path)), browserErrors: [...errors],
        };
        console.log(JSON.stringify({ mode, loginId, ...observed }));
        if (candidate) {
            assert.equal(observed.theme, 'dark', id + ' must retain dark theme');
            assert.deepEqual(observed.authoringRequests, [], id + ' sent an authoring request');
            assert.deepEqual(observed.sourceEditorLabels, [], id + ' exposed an authoring control');
            assert.deepEqual(observed.browserErrors, [], id + ' raised an uncaught page error');
        }
        return observed;
    }
    async function read(route) {
        // Browser fetch uses the ordinary established session for Basic and cookie modes.
        return page.evaluate(async url => {
            const r = await fetch(url);
            const body = await r.json().catch(() => ({}));
            return {
                status: r.status, code: body.code || body.errorCode || body.error?.code,
                requestId: body.requestId || body.error?.requestId || r.headers.get('X-Request-ID'), state: body.state,
                activeRevision: body.activeRevision?.revision, publishedRevision: body.publishedRevision?.revision,
                failureCode: body.failureCode,
                capabilities: body.capabilities,
                ...(url.endsWith('/auth/capabilities') ? { sourceEditing: body.capabilities?.sourceEditing } : {}),
                ...(url.includes('/resources?') ? { items: body.items?.map(({ resourceId, name }) => ({ resourceId, name })) } : {}),
                ...(url.includes('/configuration/files') ? { items: body.items?.map(({ path, name, kind }) => ({ path, name, kind })) } : {}),
            };
        }, api + route);
    }
    try {
        const configuration = await view('CFG-ADMIN-OR-USER', '#/configuration?tab=source', '.att-config-source-view, main h1');
        assert.equal(configuration.http, 200, 'Studio must serve its packaged entry point');
        if (candidate) {
            assert.match(configuration.hash, /^#\/configuration(?:\?|$)/);
            assert.equal(configuration.configNav, 1);
            assert.ok(configuration.headings.some(heading => /^Configuration$/.test(heading.trim())));
        }
        const shared = await read('/configuration/declared');
        const jobs = await read('/jobs?limit=1');
        const me = await read('/auth/capabilities');
        const activation = loginId === 'phaseadmin' ? await read('/configuration/activation-status') : undefined;
        console.log(JSON.stringify({ mode, loginId, id: 'ROLE-READ', shared, jobs, activation, me }));
        assert.equal(me.status, 200, 'The fixture role must have an authenticated session');
        if (candidate) assert.equal(me.sourceEditing, false, 'No ordinary role may receive source authoring capability');
        if (loginId === 'phaseadmin') {
            assert.equal(jobs.status, 403, 'An ADMIN-only account must lack operational Jobs access');
            if (candidate) {
                assert.equal(shared.status, 200, 'ADMIN-only safe Shared Configuration must be readable');
                assert.equal(activation.status, 200, 'ADMIN-only activation status must be readable');
                assert.equal(me.sourceEditing, false, 'The advertised authoring capability must remain retired');
                const yaml = await view('CFG-YAML-DARK', '#/configuration?file=config%2Fconfig.yaml&tab=source', '.att-config-source-view .cm-content');
                assert.equal(yaml.theme, 'dark', 'The direct Shared Config source route must render in dark theme');
                assert.ok(yaml.sourceText.includes('environment: SIT'), 'The safe Shared Config YAML must be readable');
                assert.equal(yaml.sourceReadOnly, true, 'The Shared Config CodeMirror source must be read-only');
                const files = await read('/configuration/files?path=config');
                console.log(JSON.stringify({ mode, loginId, id: 'CFG-FILES', files }));
                assert.equal(files.status, 200, 'The ADMIN-only configuration file catalog must be readable');
                assert.ok(files.items?.some(item => item.path === 'config/config.yaml'), 'The YAML must appear in the safe file catalog');
            }
            return;
        }
        const pkg = loginId === 'observer' ? 'default' : 'payments';
        const tools = await read('/packages/' + pkg + '/resources?type=tool&limit=100');
        console.log(JSON.stringify({ mode, loginId, id: 'TOOL-CATALOG', pkg, tools }));
        const tool = tools.items?.find(item => item.name === 'Fixture Tool') || tools.items?.[0];
        if (!tool) {
            if (candidate) assert.fail('The ordinary read-only Tool catalog must return the fixture Tool');
            return;
        }
        const pageHash = '#/packages/' + pkg + '/resources/tool/' + encodeURIComponent(tool.resourceId) + '?tab=source';
        const toolViews = [
            await view('TOOL-DEEP', pageHash, '.att-source-path code'),
            await view('TOOL-ENV-UAT', pageHash + '&environment=UAT', '.att-source-path code'),
            await view('TOOL-REFRESH', null, '.att-source-path code', true),
        ];
        if (candidate) {
            for (const toolView of toolViews) {
                assert.ok(toolView.sourcePath.includes('tools/demo/inspect.yaml'), toolView.id + ' must keep the safe Tool source');
                assert.equal(toolView.workspaceNoSelection, false, toolView.id + ' lost Workspace Package context');
                assert.equal(toolView.sourceReadOnly, true, toolView.id + ' must render Tool source read-only');
                assert.equal(toolView.theme, 'dark', toolView.id + ' must retain dark theme');
            }
        }
        if (loginId === 'observer') {
            const workspace = page.locator('select[aria-label="Workspace Package"]');
            const paymentOption = await workspace.locator('option[value="payments"]').count();
            console.log(JSON.stringify({ mode, loginId, id: 'WORKSPACE-SWITCH-AVAILABLE', paymentsOptionCount: paymentOption }));
            if (candidate) assert.equal(paymentOption, 1, 'The ordinary role must retain the second fixture Package in its Workspace list');
            if (paymentOption === 1) {
                await workspace.selectOption('payments');
                const switched = await view('TOOL-WORKSPACE-CHANGE', pageHash, '.att-source-path code');
                if (candidate) {
                    assert.ok(switched.sourcePath.includes('tools/demo/inspect.yaml'), 'Changing Workspace must retain the directly browsed Package Tool');
                    assert.match(switched.workspaceNotice || '', /^Browsing Package default; Workspace is payments\.$/, 'The UI must disclose route/workspace context without losing the read-only source');
                }
            }
        }
        if (loginId === 'observer') {
            const testdata = await view('TESTDATA', '#/packages/' + pkg + '/testdata?environment=SIT&descriptor=generatedAccounts', 'main h1');
            const manifest = await view('MANIFEST', '#/configuration/' + pkg + '?environment=SIT&view=package-manifest', 'main h1');
            const metrics = await read('/packages/' + pkg + '/sut-metrics/catalog');
            const loadCatalog = await read('/packages/' + pkg + '/load-catalog');
            console.log(JSON.stringify({ mode, loginId, id: 'SAFE-RESOURCE-CATALOGS', metrics, loadCatalog }));
            if (candidate) {
                assert.ok(testdata.headings.some(heading => heading === 'Testdata'), 'The ordinary role must browse fixture Testdata');
                assert.ok(manifest.headings.some(heading => heading.startsWith('Package Configuration')), 'The ordinary role must read its Package manifest');
                assert.equal(metrics.status, 200, 'The ordinary role must retain safe SUT Metrics catalog reads');
                assert.equal(loadCatalog.status, 200, 'The ordinary role must retain safe LOAD catalog reads');
            }
            if (process.env.ATT_466_OPERATIONAL_SMOKE === '1') {
                const result = await operations(page, api, mode, observation => console.log(JSON.stringify({ mode, loginId, ...observation })));
                const jobPage = await view('JOB-DETAIL', '#/jobs/' + encodeURIComponent(result.runJobId), 'main h1');
                if (candidate) assert.ok(jobPage.headings.some(heading => heading.includes(result.runJobId)), 'The completed RUN must remain in safe Job history');
                if (candidate && result.priorJobId) {
                    const priorJobPage = await view('PRIOR-JOB-DETAIL-PAGE', '#/jobs/' + encodeURIComponent(result.priorJobId), 'main h1');
                    assert.ok(priorJobPage.headings.some(heading => heading.includes(result.priorJobId)), 'The M0 Job detail page must remain available after the upgrade');
                }
            }
        }
    } finally {
        await context.close();
    }
}

(async () => {
    if (mode === 'local') await provisionLocal();
    const browser = await chromium.launch({ executablePath: process.env.ATT_UI_CHROME_PATH || undefined });
    try {
        const failures = [];
        for (const role of roles) {
            try {
                await check(browser, role);
            } catch (error) {
                failures.push(error);
                console.error(role, error.message);
            }
        }
        assert.equal(failures.length, 0, 'One or more role checks failed');
    } finally {
        await browser.close();
    }
})().catch(error => {
    console.error(error);
    process.exitCode = 1;
});
