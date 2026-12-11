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
const delay = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds));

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
                statusValue: body.status,
                reportStatus: body.job?.status,
                activeRevision: body.activeRevision?.revision, publishedRevision: body.publishedRevision?.revision,
                failureCode: body.failureCode,
                archiveStatus: body.archiveStatus,
                primaryReportsCount: Array.isArray(body.primaryReports) ? body.primaryReports.length : undefined,
                archiveItemsCount: body.archiveItemsCount,
                reportState: body.loadReportV2?.state,
                capabilities: body.capabilities,
                ...(url.endsWith('/auth/capabilities') ? { sourceEditing: body.capabilities?.sourceEditing } : {}),
                ...(url.includes('/resources?') ? { items: body.items?.map(({ resourceId, name, logicalId, type }) => ({ resourceId, name, logicalId, type })) } : {}),
                ...(url.includes('/artifacts') ? { items: body.items?.map(({ path, name, category, size }) => ({ path, name, category, size })) } : {}),
                ...(url.includes('/configuration/files') ? { items: body.items?.map(({ path, name, kind }) => ({ path, name, kind })) } : {}),
                ...(url.includes('/configuration/source') ? {
                    available: body.available, logicalPath: body.logicalPath, redacted: body.redacted,
                    projectionKind: body.projectionKind,
                    fileReferences: body.fileReferences?.map(({ logicalPath, available, referenceId }) => ({
                        logicalPath, available, hasReferenceId: Boolean(referenceId),
                    })),
                    syntheticSecretCanaryPresent: String(body.text || '').includes('ATT466_SYNTHETIC_SECRET_CANARY_ONLY'),
                    redactionMarkerPresent: /REDACTED/i.test(String(body.text || '')),
                } : {}),
                ...(url.includes('/resources/template/') && url.endsWith('/source') ? {
                    available: body.available, logicalPath: body.logicalPath, redacted: body.redacted,
                    projectionKind: body.projectionKind,
                    fileReferences: body.fileReferences?.map(({ logicalPath, available, referenceId }) => ({
                        logicalPath, available, hasReferenceId: Boolean(referenceId),
                    })),
                    expressionPresent: String(body.text || '').includes('&{./payload.xml}'),
                } : {}),
                ...(url.includes('/load-schedules/') && !url.includes('/executions') ? { description: body.description } : {}),
            };
        }, api + route);
    }
    async function clickSafeFile(id, selector, expectedPath, expectedPayload, expectedSecret) {
        records.length = 0;
        const link = page.locator(selector).first();
        const links = await page.locator(selector).count();
        if (links) {
            await link.click();
            await page.waitForFunction(({ expectedPath, expectedPayload }) => {
                const body = document.body.innerText || '';
                const source = [...document.querySelectorAll('.cm-content')].map(element => element.textContent || '').join('\n');
                return body.includes(expectedPath) && source.includes(expectedPayload);
            }, { expectedPath, expectedPayload }, { timeout: 10000 }).catch(() => {});
            await page.waitForLoadState('networkidle', { timeout: 6500 }).catch(() => {});
        }
        const contents = await page.locator('.cm-content').allTextContents();
        const text = contents.join('\n');
        const rawHash = new URL(page.url()).hash;
        const safeHash = rawHash.replace(/(sourceReferenceId|configurationReferenceId)=[^&]+/g, '$1=[redacted]');
        const observed = {
            id, linkCount: links, hash: safeHash,
            expectedPathVisible: decodeURIComponent(safeHash).includes(expectedPath),
            expectedPayloadVisible: text.includes(expectedPayload),
            expectedSecretCanaryPresent: Boolean(expectedSecret && text.includes(expectedSecret)),
            redactionMarkerPresent: /REDACTED/i.test(text),
            editorCount: contents.length,
            editableEditorCount: await page.locator('.cm-content[contenteditable="true"]').count(),
            requests: [...records], authoringRequests: records.filter(item => authoringPath.test(item.path)), browserErrors: [...errors],
        };
        console.log(JSON.stringify({ mode, loginId, ...observed }));
        if (candidate) {
            assert.equal(links, 1, id + ' must offer exactly one supported safe-file link');
            assert.ok(observed.expectedPathVisible, id + ' must retain the requested safe file path');
            assert.ok(observed.expectedPayloadVisible, id + ' must show the synthetic safe file content');
            assert.equal(observed.editableEditorCount, 0, id + ' must keep all safe-source editors read-only');
            assert.deepEqual(observed.authoringRequests, [], id + ' must not request online source authoring');
            assert.deepEqual(observed.browserErrors, [], id + ' must not raise an uncaught browser error');
            if (expectedSecret) {
                assert.equal(observed.expectedSecretCanaryPresent, false, id + ' must not expose the synthetic secret canary');
                assert.equal(observed.redactionMarkerPresent, true, id + ' must display the fixture redaction marker');
            }
        }
        return observed;
    }
    async function inspectTemplateFileLinks(packageId) {
        const catalog = await read('/packages/' + packageId + '/resources?type=template&limit=100');
        const target = catalog.items?.find(item => item.logicalId === 'READ_ONLY_LINKS');
        console.log(JSON.stringify({ mode, loginId, id: 'READ-ONLY-LINKS-TEMPLATE', packageId, catalogStatus: catalog.status, found: Boolean(target) }));
        if (candidate) assert.ok(target, packageId + ' must list the synthetic File Expression Template');
        if (!target) return;
        const root = '#/packages/' + packageId + '/resources/template/' + encodeURIComponent(target.resourceId);
        const visual = await view('TEMPLATE-VISUAL', root, '[aria-label="Visual action inspector"]');
        const visualTabs = page.locator('[role="tab"][data-tab="definition"]');
        const visualTabSelected = await visualTabs.getAttribute('aria-selected').catch(() => null);
        const visualFileLinks = await page.locator('.att-action-file-links button').count();
        console.log(JSON.stringify({ mode, loginId, id: 'TEMPLATE-VISUAL-CONTROLS', selected: visualTabSelected, fileLinks: visualFileLinks }));
        if (candidate) {
            assert.equal(visualTabSelected, 'true', 'Template Visual must be the selected read-only detail view');
            assert.equal(visualFileLinks, 1, 'Visual must expose its safe File Expression reference');
            assert.equal(await page.locator('.cm-content[contenteditable="true"]').count(), 0, 'Visual must not expose an editable CodeMirror source');
        }
        if (visualFileLinks) await clickSafeFile('VISUAL-FILE-EXPRESSION', '.att-action-file-links button',
            'templates/READ_ONLY_LINKS/payload.xml', 'ATT466_SAFE_PACKAGE_PAYLOAD');

        const relation = await view('TEMPLATE-DEPENDENCIES', root + '?detail=relations', '#att-explorer-panel-relations');
        const relationsTabSelected = await page.locator('[role="tab"][data-tab="relations"]').getAttribute('aria-selected').catch(() => null);
        const dependencyFileLinks = await page.locator('#att-explorer-panel-relations button').filter({ hasText: 'templates/READ_ONLY_LINKS/payload.xml' }).count();
        const dependencyText = await page.locator('#att-explorer-panel-relations').innerText().catch(() => '');
        console.log(JSON.stringify({ mode, loginId, id: 'TEMPLATE-DEPENDENCIES-CONTROLS', selected: relationsTabSelected, fileLinks: dependencyFileLinks, fileListed: dependencyText.includes('templates/READ_ONLY_LINKS/payload.xml') }));
        if (candidate) {
            assert.equal(relationsTabSelected, 'true', 'Dependencies must be the selected read-only detail view');
            assert.equal(dependencyFileLinks, 1, 'Dependencies must expose its safe File Expression reference');
            assert.ok(dependencyText.includes('templates/READ_ONLY_LINKS/payload.xml'), 'Dependencies must list the canonical referenced file');
        }
        if (dependencyFileLinks) await clickSafeFile('DEPENDENCIES-FILE-EXPRESSION', '#att-explorer-panel-relations button',
            'templates/READ_ONLY_LINKS/payload.xml', 'ATT466_SAFE_PACKAGE_PAYLOAD');

        const source = await view('TEMPLATE-SOURCE', root + '?detail=source', '.att-source-path code');
        const sourceProjection = await read('/packages/' + packageId + '/resources/template/' + encodeURIComponent(target.resourceId) + '/source');
        const sourceTabSelected = await page.locator('[role="tab"][data-tab="source"]').getAttribute('aria-selected').catch(() => null);
        const sourceLinks = await page.locator('[data-att-file][aria-label="Open package file ./payload.xml"]').count();
        console.log(JSON.stringify({ mode, loginId, id: 'TEMPLATE-SOURCE-CONTROLS', selected: sourceTabSelected, sourcePath: source.sourcePath, fileLinks: sourceLinks, sourceReadOnly: source.sourceReadOnly, sourceProjection }));
        if (candidate) {
            assert.equal(sourceTabSelected, 'true', 'Source must be the selected read-only detail view');
            assert.ok(source.sourcePath.includes('templates/READ_ONLY_LINKS/template.yaml'), 'Source must show the authored Template path');
            assert.ok(source.sourceText.includes('&{./payload.xml}'), 'Source must retain the synthetic File Expression');
            assert.equal(source.sourceReadOnly, true, 'Template Source must be read-only');
            if ((sourceProjection.fileReferences || []).some(item => item.logicalPath === 'templates/READ_ONLY_LINKS/payload.xml' && item.available)) {
                assert.equal(sourceLinks, 1, 'Source must expose the Server-authorized File Expression link');
            }
        }
        if (sourceLinks) await clickSafeFile('SOURCE-FILE-EXPRESSION', '[data-att-file][aria-label="Open package file ./payload.xml"]',
            'templates/READ_ONLY_LINKS/payload.xml', 'ATT466_SAFE_PACKAGE_PAYLOAD');
    }
    async function inspectSharedConfigurationFileReference() {
        const origin = await view('SHARED-CONFIG-REFERENCE-ORIGIN', '#/configuration?file=config%2Fsource-references.yaml&tab=source', '.att-config-source-view .cm-content');
        const sourceApi = await read('/configuration/source?path=config%2Fsource-references.yaml');
        const link = '[data-att-file][aria-label="Open package file config/tools/att-helper.sh"]';
        const linkCount = await page.locator(link).count();
        console.log(JSON.stringify({ mode, loginId, id: 'SHARED-CONFIG-REFERENCE', sourceText: origin.sourceText,
            sourceApi, linkCount, sourceReadOnly: origin.sourceReadOnly, canaryInOrigin: origin.sourceText.includes('ATT466_SYNTHETIC_SECRET_CANARY_ONLY') }));
        if (candidate) {
            assert.ok(origin.sourceText.includes('&{config/tools/att-helper.sh}'), 'Shared Config must show its safe File Expression');
            assert.equal(origin.sourceReadOnly, true, 'Shared Config source must remain read-only');
            assert.equal(linkCount, 1, 'Shared Config must expose the authorized safe-file link');
            assert.equal(origin.sourceText.includes('ATT466_SYNTHETIC_SECRET_CANARY_ONLY'), false, 'The origin must not contain the separate synthetic secret canary');
        }
        if (linkCount) await clickSafeFile('SHARED-CONFIG-REDACTED-FILE', link,
            'config/tools/att-helper.sh', 'synthetic safe-source fixture', 'ATT466_SYNTHETIC_SECRET_CANARY_ONLY');
    }
    async function inspectQuickLoadAndScheduleEdit(scheduleId) {
        const catalog = await read('/packages/default/resources?type=template&limit=100');
        const template = catalog.items?.find(item => item.name === 'LOCAL_SMOKE');
        if (candidate) assert.ok(template?.resourceId, 'Quick LOAD must use the disposable log-only Template fixture');
        if (!template) return;

        const route = '#/quick-load/default/template/' + encodeURIComponent(template.resourceId)
            + '?id=' + encodeURIComponent('LOCAL_SMOKE') + '&environment=SIT';
        const quick = await view('QUICK-LOAD-ENTRY', route, '.att-quick-load-page');
        if (candidate) {
            assert.ok(quick.headings.includes('Quick Load'), 'The packaged UI must retain the Quick LOAD entry point');
            assert.ok(quick.requests.some(item => item.path.includes('/quick-load-form') || item.path.includes('/load-policy')),
                'Quick LOAD must load its ordinary target and policy projections');
        }
        await page.locator('input[placeholder="e.g. 30s or 5m"]').fill('1s');
        records.length = 0;
        await page.getByRole('button', { name: 'Validate', exact: true }).click();
        await page.getByText('The Server accepted this draft for review.', { exact: true }).waitFor({ timeout: 20000 });
        const validationRequests = [...records];
        const runButton = page.getByRole('button', { name: 'Run Now', exact: true });
        if (candidate) assert.equal(await runButton.isEnabled(), true, 'The reviewed Quick LOAD draft must be runnable');
        records.length = 0;
        page.once('dialog', dialog => dialog.accept());
        await runButton.click();
        await page.waitForFunction(() => /^#\/jobs\/[^/?]+/.test(window.location.hash), undefined, { timeout: 15000 });
        const jobId = decodeURIComponent(new URL(page.url()).hash.split('/')[2].split('?')[0]);
        let job = await read('/jobs/' + encodeURIComponent(jobId));
        const jobDeadline = Date.now() + 45000;
        while (['QUEUED', 'RUNNING'].includes(job.statusValue) && Date.now() < jobDeadline) {
            await delay(500);
            job = await read('/jobs/' + encodeURIComponent(jobId));
        }
        const result = await read('/jobs/' + encodeURIComponent(jobId) + '/result');
        const quickObservation = {
            id: 'QUICK-LOAD-RESULT', jobId, status: job.status, workerStatus: job.statusValue,
            resultStatus: result.status, resultJobStatus: result.reportStatus,
            validationRequests, submitRequests: [...records], browserErrors: [...errors],
        };
        console.log(JSON.stringify({ mode, loginId, ...quickObservation }));
        if (candidate) {
            assert.equal(job.status, 200, 'The Quick LOAD Job detail must be readable');
            assert.equal(job.statusValue, 'PASS', 'The Quick LOAD Worker must complete the disposable workload');
            assert.equal(result.status, 200, 'The Quick LOAD report/result must be readable');
            assert.equal(result.reportStatus, 'PASS', 'The Quick LOAD result must retain its PASS report');
            assert.deepEqual(quickObservation.browserErrors, [], 'Quick LOAD must not raise an uncaught browser error');
        }
        let artifactIndex = await read('/jobs/' + encodeURIComponent(jobId) + '/artifacts?limit=100');
        const artifactDeadline = Date.now() + 30000;
        while (artifactIndex.archiveStatus && !['READY', 'FAILED'].includes(artifactIndex.archiveStatus) && Date.now() < artifactDeadline) {
            await delay(500);
            artifactIndex = await read('/jobs/' + encodeURIComponent(jobId) + '/artifacts?limit=100');
        }
        const artifactStatus = await read('/jobs/' + encodeURIComponent(jobId) + '/artifacts/status');
        console.log(JSON.stringify({ mode, loginId, id: 'QUICK-LOAD-REPORT-ARTIFACT', jobId,
            indexHttp: artifactIndex.status, archiveStatus: artifactIndex.archiveStatus,
            archiveItemsCount: artifactIndex.archiveItemsCount, primaryReportsCount: artifactIndex.primaryReportsCount,
            reportState: artifactStatus.reportState, statusHttp: artifactStatus.status }));
        if (candidate) {
            assert.equal(artifactIndex.status, 200, 'Quick LOAD artifact index must remain readable');
            assert.equal(artifactIndex.archiveStatus, 'READY', 'The completed Quick LOAD report/artifact archive must become available');
            assert.ok((artifactIndex.primaryReportsCount || 0) > 0, 'The short Quick LOAD archive must retain a primary report artifact');
            assert.equal(artifactStatus.status, 200, 'Quick LOAD artifact and report status must remain readable');
        }

        records.length = 0;
        await page.goto(ui + '#/schedules', { waitUntil: 'domcontentloaded' });
        await page.locator('h1#schedules-title').waitFor({ timeout: 10000 });
        const listScope = page.locator('select[aria-label="Schedule list scope"]');
        if (candidate) assert.equal(await listScope.count(), 1, 'The Schedule page must expose its ordinary list-scope control');
        if (await listScope.count()) await listScope.selectOption('all');
        const scheduleName = process.env.ATT_466_ASSERT_CANDIDATE === '1'
            ? 'ATT466 Upgrade Candidate Schedule' : 'Fixture Schedule';
        const edit = page.getByRole('button', { name: 'Edit ' + scheduleName, exact: true });
        await edit.waitFor({ state: 'visible', timeout: 10000 }).catch(() => {});
        if (candidate) assert.equal(await edit.count(), 1, 'The ordinary operator must be able to find the disposable Schedule after selecting All');
        if (!(await edit.count())) return;
        await edit.click();
        await page.locator('#schedule-editor-heading').waitFor({ timeout: 8000 });
        await page.locator('#schedule-description').fill('ATT466 disposable Schedule edit');
        const save = page.getByRole('button', { name: 'Save changes', exact: true });
        await page.waitForFunction(() => {
            const button = [...document.querySelectorAll('button')].find(item => item.textContent?.trim() === 'Save changes');
            return button && !button.disabled;
        }, undefined, { timeout: 15000 });
        await save.click();
        await page.locator('#schedule-editor-heading').waitFor({ state: 'hidden', timeout: 15000 });
        await page.locator('h1#schedules-title').waitFor({ timeout: 10000 });
        const returnScope = page.locator('select[aria-label="Schedule list scope"]');
        if (await returnScope.count()) await returnScope.selectOption('all');
        const savedSchedule = await read('/load-schedules/' + encodeURIComponent(scheduleId));
        let editedDescriptionVisible = await page.getByText('ATT466 disposable Schedule edit', { exact: true }).count() > 0;
        if (!editedDescriptionVisible) {
            const refresh = page.getByRole('button', { name: 'Refresh schedules', exact: true });
            const refreshed = page.waitForResponse(response => response.request().method() === 'GET'
                && new URL(response.url()).pathname.endsWith('/load-schedules') && response.status() === 200,
            { timeout: 10000 }).catch(() => null);
            if (await refresh.count()) await refresh.click();
            await refreshed;
            editedDescriptionVisible = await page.getByText('ATT466 disposable Schedule edit', { exact: true }).count() > 0;
        }
        const observed = {
            id: 'SCHEDULE-EDIT', scheduleId, routeAfterSave: new URL(page.url()).hash, editedDescriptionVisible,
            detailHttp: savedSchedule.status, savedDescriptionMatches: savedSchedule.description === 'ATT466 disposable Schedule edit',
            mutationRequests: records.filter(item => item.method === 'PATCH' && /^\/(?:load-)?schedules\/[^/]+$/.test(item.path)),
            browserErrors: [...errors],
        };
        console.log(JSON.stringify({ mode, loginId, ...observed }));
        if (candidate) {
            assert.equal(observed.mutationRequests.length, 1, 'The UI must save the supported Schedule edit through its normal update route');
            assert.equal(observed.mutationRequests[0].status, 200, 'The Schedule edit must be accepted by the Server');
            assert.equal(observed.detailHttp, 200, 'The updated Schedule detail must remain readable');
            assert.equal(observed.savedDescriptionMatches, true, 'The safe Schedule detail must persist the edited description');
            assert.equal(observed.editedDescriptionVisible, true, 'The Schedule list must show the edited description after refresh');
            assert.deepEqual(observed.browserErrors, [], 'Schedule editing must not raise an uncaught browser error');
        }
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
                await inspectSharedConfigurationFileReference();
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
            await inspectSharedConfigurationFileReference();
            const metrics = await read('/packages/' + pkg + '/sut-metrics/catalog');
            const loadCatalog = await read('/packages/' + pkg + '/load-catalog');
            console.log(JSON.stringify({ mode, loginId, id: 'SAFE-RESOURCE-CATALOGS', metrics, loadCatalog }));
            if (candidate) {
                assert.ok(testdata.headings.some(heading => heading === 'Testdata'), 'The ordinary role must browse fixture Testdata');
                assert.ok(manifest.headings.some(heading => heading.startsWith('Package Configuration')), 'The ordinary role must read its Package manifest');
                assert.equal(metrics.status, 200, 'The ordinary role must retain safe SUT Metrics catalog reads');
                assert.equal(loadCatalog.status, 200, 'The ordinary role must retain safe LOAD catalog reads');
            }
            await inspectTemplateFileLinks(pkg);
            if (process.env.ATT_466_OPERATIONAL_SMOKE === '1') {
                const result = await operations(page, api, mode, observation => console.log(JSON.stringify({ mode, loginId, ...observation })));
                const jobPage = await view('JOB-DETAIL', '#/jobs/' + encodeURIComponent(result.runJobId), 'main h1');
                if (candidate) assert.ok(jobPage.headings.some(heading => heading.includes(result.runJobId)), 'The completed RUN must remain in safe Job history');
                if (candidate && result.priorJobId) {
                    const priorJobPage = await view('PRIOR-JOB-DETAIL-PAGE', '#/jobs/' + encodeURIComponent(result.priorJobId), 'main h1');
                    assert.ok(priorJobPage.headings.some(heading => heading.includes(result.priorJobId)), 'The M0 Job detail page must remain available after the upgrade');
                }
                await inspectQuickLoadAndScheduleEdit(result.scheduleId);
            }
        }
        if (loginId !== 'observer' && loginId !== 'phaseadmin') await inspectTemplateFileLinks(pkg);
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
