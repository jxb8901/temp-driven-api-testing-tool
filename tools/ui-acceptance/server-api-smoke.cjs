const assert = require('node:assert/strict');
const { launchBrowser } = require('./browser-support.cjs');
const { readSourceReferenceSnapshot } = require('./source-reference-snapshot.cjs');

async function inspectEditor(locator, tokenSelector) {
  return locator.evaluate((element, selector) => {
    const content = element.querySelector('.cm-content');
    const token = content?.querySelector(selector);
    return {
      text: Array.from(content?.querySelectorAll('.cm-line') || []).map(line => line.textContent || '').join('\n'),
      height: element.getBoundingClientRect().height,
      tokenText: token?.textContent || '',
      tokenColor: token ? getComputedStyle(token).color : '',
      editorColor: content ? getComputedStyle(content).color : '',
      backgroundColor: getComputedStyle(element).backgroundColor,
    };
  }, tokenSelector);
}

function contrastRatio(foreground, background) {
  const luminance = color => {
    const channels = color.match(/[\d.]+/g)?.slice(0, 3).map(Number);
    if (!channels || channels.length !== 3) return 0;
    const linear = channels.map(channel => {
      const normalized = channel / 255;
      return normalized <= 0.04045 ? normalized / 12.92 : ((normalized + 0.055) / 1.055) ** 2.4;
    });
    return 0.2126 * linear[0] + 0.7152 * linear[1] + 0.0722 * linear[2];
  };
  const first = luminance(foreground), second = luminance(background);
  return (Math.max(first, second) + 0.05) / (Math.min(first, second) + 0.05);
}

async function main() {
  const origin = process.env.ATT_UI_SERVER_ORIGIN;
  const username = process.env.ATT_UI_SERVER_USERNAME;
  const password = process.env.ATT_UI_SERVER_PASSWORD;
  assert.ok(origin, 'ATT_UI_SERVER_ORIGIN is required');
  assert.ok(username && password, 'Tomcat test credentials are required');

  const browser = await launchBrowser();
  const context = await browser.newContext({
    httpCredentials: { username, password, send: 'always' },
    viewport: { width: 1440, height: 1000 },
  });
  await context.grantPermissions(['clipboard-read', 'clipboard-write'], { origin });
  const page = await context.newPage();
  const pageErrors = [];
  const consoleErrors = [];
  const navigationEvents = [];
  const inspectionRequests = [];
  const packageResourceRequests = [];
  const sourceAuthoringRequests = [];
  page.on('request', request => {
    const path = new URL(request.url()).pathname;
    if (/\/(?:authoring-source|change-sets|source-history|package-configuration\/(?:drafts|history))(?:\/|$)/.test(path)) {
      sourceAuthoringRequests.push(`${request.method()} ${path}`);
    }
  });
  page.on('response', response => {
    if (/\/(load-catalog|configuration|load-templates)(?:[/?]|$)/.test(response.url())) inspectionRequests.push(`${response.status()} ${new URL(response.url()).pathname}`);
    if (/\/packages\/payments\/resources\//.test(response.url())) packageResourceRequests.push(`${response.request().method()} ${response.status()} ${new URL(response.url()).pathname}${new URL(response.url()).search}`);
  });
  page.on('requestfailed', request => {
    if (/\/(load-catalog|configuration|load-templates)(?:[/?]|$)/.test(request.url())) inspectionRequests.push(`${request.failure()?.errorText} ${new URL(request.url()).pathname}`);
    if (/\/packages\/payments\/resources\//.test(request.url())) packageResourceRequests.push(`${request.failure()?.errorText} ${request.method()} ${new URL(request.url()).pathname}${new URL(request.url()).search}`);
  });
  page.on('pageerror', error => pageErrors.push(error.message));
  page.on('console', message => { if (message.type() === 'error') consoleErrors.push(message.text()); });
  page.on('framenavigated', frame => { if (frame === page.mainFrame()) navigationEvents.push(frame.url()); });
  await page.addInitScript(() => {
    localStorage.setItem('att-ui-theme', 'light');
    window.__attCspViolations = [];
    document.addEventListener('securitypolicyviolation', event => {
      window.__attCspViolations.push(`${event.violatedDirective}: ${event.blockedURI}`);
    });
  });

  try {
    const entryResponse = await page.goto(`${origin}/tools/att/ui/index.html#/packages/payments`);
    assert.ok(entryResponse, 'Studio entry response should be available');
    const entryHeaders = entryResponse.headers();
    const entryHtml = await entryResponse.text();
    const csp = entryHeaders['content-security-policy'] || '';
    const pageNonce = entryHtml.match(/<script[^>]+nonce="([^"]+)"/)?.[1];
    assert.ok(pageNonce && pageNonce !== '__ATT_CSP_NONCE__', 'the packaged entry must receive a runtime CSP nonce');
    assert.ok(csp.includes(`style-src 'self' 'nonce-${pageNonce}'`), 'the page nonce must match the CSP style nonce');
    assert.ok(csp.includes("style-src-attr 'unsafe-inline'"), 'CodeMirror geometry styles must be permitted for the Studio document');
    assert.ok(!csp.includes("script-src 'self' 'unsafe-inline'"), 'Studio scripts must not receive an unsafe-inline exception');
    await page.getByRole('heading', { name: 'Package Explorer' }).waitFor();
    assert.equal(await page.locator('.att-query-filter-panel[aria-label="Resource filters"]').count(), 1,
      'Explorer must use the shared query filter panel');
    assert.equal(await page.locator('.att-query-results-panel[aria-label="Resource results"] .att-data-table').count(), 1,
      'Explorer must use the shared results and data-table contract');
    await page.getByRole('button', { name: 'Clear filters' }).click();
    await page.getByRole('button', { name: 'Refresh resources' }).click();
    await page.getByRole('button', { name: 'Reference Flow' }).waitFor();
    await page.getByLabel('Package Explorer views')
      .getByRole('button', { name: 'Supporting sources', exact: true }).click();
    await page.getByRole('group', { name: 'Package source destinations' })
      .getByRole('button', { name: 'Testdata', exact: true }).click();
    await page.getByRole('heading', { name: 'Testdata', level: 1 }).waitFor();
    await page.getByRole('button', { name: 'Back to resources', exact: true }).click();
    await page.getByRole('button', { name: 'Reference Flow' }).waitFor();
    await page.getByRole('button', { name: 'Reference Flow' }).click();
    await page.getByRole('heading', { name: 'Reference Flow' }).waitFor();

    await page.getByRole('tab', { name: 'Visual' }).waitFor();
    const actionNodes = page.locator('.att-action-list li > button');
    await actionNodes.first().waitFor();
    assert.deepEqual(await page.locator('.att-action-list .att-action-name').allTextContents(), ['inspectPayload', 'policyBlockedPayload', 'inspectAgain'],
      'Flow action nodes should preserve their authored order');
    const inspectVisualNode = async () => actionNodes.first().evaluate(element => {
      const rect = element.getBoundingClientRect();
      return { text: element.innerText, width: rect.width, height: rect.height,
        color: getComputedStyle(element.querySelector('.att-action-name')).color,
        background: getComputedStyle(element.closest('.att-action-list')).backgroundColor };
    });
    const visualLight = await inspectVisualNode();
    assert.ok(visualLight.text.includes('Log · Request &{../../SCHEDULED/payload/request.xml}'),
      `the Flow Visual node should show its type-specific summary: ${JSON.stringify(visualLight)}`);
    assert.ok(visualLight.width > 0 && visualLight.height > 0 && visualLight.color !== visualLight.background,
      `Flow Visual nodes must be visible under the production CSP in the light theme: ${JSON.stringify(visualLight)}`);
    assert.ok((await page.locator('.att-action-properties').innerText()).includes('&{../../SCHEDULED/payload/request.xml}'),
      'the selected Flow action should show its authored property value');
    const visualFileLinks = page.getByRole('region', { name: 'Referenced files for action inspectPayload' });
    await visualFileLinks.getByRole('button', { name: 'View file', exact: true }).waitFor();
    assert.ok((await visualFileLinks.innerText()).includes('templates/SCHEDULED/payload/request.xml'),
      'Visual should show the server-canonical file dependency for the selected Action');
    const visualFileResponsePromise = page.waitForResponse(response =>
      response.request().method() === 'GET' && new URL(response.url()).pathname.endsWith('/source-file'));
    await visualFileLinks.getByRole('button', { name: 'View file', exact: true }).click();
    await page.locator('.att-source-path code').getByText('templates/SCHEDULED/payload/request.xml', { exact: true }).waitFor();
    const visualFileResponse = await visualFileResponsePromise;
    assert.equal(visualFileResponse.status(), 200, 'the Action file link must use the authorized Package viewer');
    assert.equal(new URL(visualFileResponse.url()).searchParams.get('origin'), 'templates/flows/reference/flow.yaml');
    const authorizedFileProjection = await visualFileResponse.json();
    assert.equal(authorizedFileProjection.available, true,
      'the first Action file lookup must resolve via the authorized Server endpoint');
    assert.equal(authorizedFileProjection.logicalPath, 'templates/SCHEDULED/payload/request.xml');
    await page.goBack();
    await page.getByRole('heading', { name: 'Reference Flow' }).waitFor();

    // Select a non-first Action and prove its identity survives both browser
    // history directions and safe source-file navigation (issue #340).
    await actionNodes.nth(2).click();
    await page.waitForFunction(() => location.hash.includes('action=inspectAgain'));
    assert.equal(await actionNodes.nth(2).getAttribute('aria-pressed'), 'true');
    await page.getByRole('region', { name: 'Referenced files for action inspectAgain' })
      .getByRole('button', { name: 'View file' }).click();
    await page.locator('.att-source-path code').getByText('templates/SCHEDULED/payload/request.xml', { exact: true }).waitFor();
    assert.ok(page.url().includes('sourceAction=inspectAgain'), 'the safe file URL should carry the selected Action');
    await page.goBack();
    await page.getByRole('heading', { name: 'Reference Flow' }).waitFor();
    await page.waitForFunction(() => document.querySelector('.att-action-list [aria-pressed="true"] .att-action-name')?.textContent === 'inspectAgain');
    assert.ok(page.url().includes('action=inspectAgain'), 'Back should restore the originating Action in the URL');
    await page.goForward();
    await page.locator('.att-source-path code').getByText('templates/SCHEDULED/payload/request.xml', { exact: true }).waitFor();
    await page.goBack();
    await page.getByRole('heading', { name: 'Reference Flow' }).waitFor();
    assert.equal(await actionNodes.nth(2).getAttribute('aria-pressed'), 'true');

    // A grouped Package Tool's manifest must reuse the Server-issued source
    // reference and survive a deep link, reload, and browser history.
    const groupedToolsResponse = await page.request.get(`${origin}/tools/att/api/v1/packages/payments/resources?type=tool&limit=100`);
    assert.equal(groupedToolsResponse.status(), 200, 'the authenticated Tool catalog must be available');
    const groupedTools = await groupedToolsResponse.json();
    const groupedTool = groupedTools.items.find(resource => resource.logicalId === 'fpp.inspectFiles');
    assert.ok(groupedTool?.resourceId, 'the fixture must expose the grouped FPP Tool through its opaque resource ID');
    const groupedToolRoute = `${origin}/tools/att/ui/index.html#/packages/payments/resources/tool/${encodeURIComponent(groupedTool.resourceId)}?tab=source`;
    await page.goto(groupedToolRoute);
    await page.getByRole('heading', { name: 'Inspect files' }).waitFor();
    await page.getByRole('tab', { name: 'Source' }).waitFor();
    await page.locator('.att-source-path code').getByText('tools/fpp/inspectFiles.yaml', { exact: true }).waitFor();
    await page.locator('.att-code-editor .cm-content').getByText('id: inspectFiles', { exact: false }).waitFor();
    assert.equal(await page.locator('.att-code-editor .cm-content[contenteditable="true"]').count(), 0,
      'Tool source remains a safe read-only inspection projection');
    const groupedToolSourceResponse = await page.request.get(`${origin}/tools/att/api/v1/packages/payments/resources/tool/${encodeURIComponent(groupedTool.resourceId)}/source`);
    assert.equal(groupedToolSourceResponse.status(), 200, 'the authenticated Tool source projection endpoint must be available');
    const groupedToolProjection = await groupedToolSourceResponse.json();
    assert.equal(groupedToolProjection.logicalPath, 'tools/fpp/inspectFiles.yaml');
    const manifestReference = groupedToolProjection.fileReferences.find(reference =>
      reference.logicalPath === 'tools/fpp/tool-group.yaml' && reference.available !== false);
    assert.ok(manifestReference?.referenceId, 'the Tool source should receive a Server-issued manifest reference');
    const manifestSourceUrl = new URL(`${origin}/tools/att/api/v1/packages/payments/resources/tool/${encodeURIComponent(groupedTool.resourceId)}/source-file`);
    manifestSourceUrl.searchParams.set('referenceId', manifestReference.referenceId);
    manifestSourceUrl.searchParams.set('origin', 'tools/fpp/inspectFiles.yaml');
    const manifestResponse = await page.request.get(manifestSourceUrl.toString());
    assert.equal(manifestResponse.status(), 200, 'the Server-issued manifest reference must authorize its source projection');
    const manifestProjection = await manifestResponse.json();
    assert.equal(manifestProjection.logicalPath, 'tools/fpp/tool-group.yaml');
    assert.match(manifestProjection.text, /id: fpp/);
    const manifestRoute = new URL(`${origin}/tools/att/ui/index.html`);
    const manifestRouteParams = new URLSearchParams({
      file: 'tools/fpp/tool-group.yaml',
      origin: 'tools/fpp/inspectFiles.yaml',
      sourceType: 'tool',
      sourceResourceId: groupedTool.resourceId,
      sourceReferenceId: manifestReference.referenceId,
      sourceReturnTab: 'source',
    });
    manifestRoute.hash = `#/packages/payments/source-file?${manifestRouteParams.toString()}`;
    await page.goto(manifestRoute.toString());
    assert.match(page.url(), /sourceType=tool/);
    assert.ok(page.url().includes('sourceReferenceId=' + manifestReference.referenceId),
      'the deep link must preserve the reference across reload');
    await page.locator('.att-source-path code').getByText('tools/fpp/tool-group.yaml', { exact: true }).waitFor();
    await page.locator('.att-code-editor .cm-content').getByText('id: fpp', { exact: false }).waitFor();
    assert.equal(await page.locator('.att-code-editor .cm-content[contenteditable="true"]').count(), 0,
      'referenced Tool manifests remain read only');
    await page.reload();
    await page.locator('.att-source-path code').getByText('tools/fpp/tool-group.yaml', { exact: true }).waitFor();
    await page.goBack();
    await page.getByRole('heading', { name: 'Inspect files' }).waitFor();
    await page.locator('.att-source-path code').getByText('tools/fpp/inspectFiles.yaml', { exact: true }).waitFor();
    await page.goForward();
    await page.locator('.att-source-path code').getByText('tools/fpp/tool-group.yaml', { exact: true }).waitFor();
    const flowCatalogResponse = await page.request.get(`${origin}/tools/att/api/v1/packages/payments/resources?type=flow&limit=100`);
    assert.equal(flowCatalogResponse.status(), 200, 'the authenticated Flow catalog must be available');
    const flowCatalog = await flowCatalogResponse.json();
    const referenceFlow = flowCatalog.items.find(resource => resource.logicalId === 'reference.flow.v1');
    assert.ok(referenceFlow?.resourceId, 'the fixture Flow must expose its opaque resource ID');
    await page.goto(`${origin}/tools/att/ui/index.html#/packages/payments/resources/flow/${encodeURIComponent(referenceFlow.resourceId)}?action=inspectAgain`);
    await page.getByRole('heading', { name: 'Reference Flow' }).waitFor();
    await page.waitForFunction(() => document.querySelector('.att-action-list [aria-pressed="true"] .att-action-name')?.textContent === 'inspectAgain');

    await page.getByRole('tab', { name: 'Dependencies' }).click();
    await page.getByRole('button', { name: 'templates/SCHEDULED/payload/request.xml', exact: true }).waitFor();
    assert.ok((await page.locator('.att-relation-columns').innerText()).includes('Actions: inspectPayload'),
      'Dependencies should retain the Action call site for each canonical file');
    assert.ok((await page.locator('.att-relation-columns').innerText()).includes('Blocked or unavailable (forbidden)'),
      'policy-blocked file dependencies should remain visible with a reason');
    // The same revision-bound reference was fetched above. Reopening it from
    // Dependencies may be served by the authorized inspection cache, with no HTTP
    // response event. Assert the safe viewer content rather than a second request.
    await page.getByRole('button', { name: 'templates/SCHEDULED/payload/request.xml', exact: true }).click();
    await page.locator('.att-source-path code').getByText('templates/SCHEDULED/payload/request.xml', { exact: true }).waitFor();
    await page.locator('.att-package-source-file .att-code-editor .cm-content')
      .getByText('safe payload', { exact: false }).waitFor();
    assert.equal(await page.locator('.att-package-source-file .cm-content[contenteditable="true"]').count(), 0,
      'referenced Package files remain read-only projections');
    assert.ok((await page.locator('.att-package-source-file').innerText()).includes('safe payload'),
      'Dependencies must reopen the server-authorized safe file, including when the response is cached');
    await page.goBack();
    await page.getByRole('heading', { name: 'Reference Flow' }).waitFor();
    // The Dependencies link restores its owning tab. The Visual inspector still
    // exists in the DOM but is hidden, so select Visual before measuring geometry.
    await page.getByRole('tab', { name: 'Visual' }).click();
    await actionNodes.first().waitFor({ state: 'visible' });

    await page.getByRole('button', { name: 'Switch to dark theme' }).click();
    await page.waitForFunction(() => document.documentElement.dataset.theme === 'dark');
    const visualDark = await inspectVisualNode();
    assert.ok(visualDark.text.includes('inspectPayload') && visualDark.width > 0 && visualDark.height > 0
      && visualDark.color !== visualDark.background,
    `Flow Visual nodes must remain visible under the production CSP in the dark theme: ${JSON.stringify(visualDark)}`);
    await page.getByRole('button', { name: 'Switch to light theme' }).click();
    await page.waitForFunction(() => document.documentElement.dataset.theme === 'light');

    const flowSourceResponsePromise = page.waitForResponse(response =>
      response.request().method() === 'GET'
      && /\/packages\/payments\/resources\/[^/]+\/[^/]+\/source$/.test(new URL(response.url()).pathname));
    await page.getByRole('tab', { name: 'Source' }).click();
    const flowSourceResponse = await flowSourceResponsePromise;
    assert.equal(flowSourceResponse.status(), 200, 'the Flow Source tab must use the authorized source endpoint');
    const flowSourceProjection = await flowSourceResponse.json();
    assert.equal(flowSourceProjection.projectionKind, 'original', 'the fixture Flow should show original source');
    assert.ok(flowSourceProjection.text.includes('\r\n'),
      'the Flow fixture uses CRLF and must retain authored line endings');
    await page.getByRole('tabpanel', { name: 'Source' }).getByText('Code viewer ready.').waitFor();
    const editor = page.locator('.att-explorer-source .cm-editor');
    await editor.waitFor();
    assert.equal(await editor.locator('.cm-content[contenteditable="true"]').count(), 0,
      'the original Flow source is inspectable but cannot be edited in Studio');
    const activePageNonce = await page.locator('script[nonce]').evaluate(script => script.nonce);
    const editorState = await editor.evaluate(element => {
      const content = element.querySelector('.cm-content');
      const keyToken = content?.querySelector('.att-token-property');
      return {
        text: Array.from(content?.querySelectorAll('.cm-line') || []).map(line => line.textContent || '').join('\n'),
        height: element.getBoundingClientRect().height,
        generatedStyles: Array.from(document.querySelectorAll('style[nonce]')).map(style => style.nonce),
        keyText: keyToken?.textContent || '',
        keyColor: keyToken ? getComputedStyle(keyToken).color : '',
        editorColor: content ? getComputedStyle(content).color : '',
      };
    });
    assert.ok(editorState.text.includes('&{../../SCHEDULED/payload/request.xml}'), 'CodeMirror must preserve the Flow-authored relative reference');
    assert.equal(editorState.text, flowSourceProjection.text.replace(/\r\n?/g, '\n'),
      'CodeMirror may render normalized line separators while retaining every displayed YAML line');
    assert.ok(editorState.height > 0, 'CodeMirror must have visible layout under the production CSP');
    assert.ok(editorState.generatedStyles.length > 0 && editorState.generatedStyles.every(nonce => nonce === activePageNonce), 'generated editor styles must carry the current document nonce');
    assert.ok(editorState.keyText && editorState.keyColor !== editorState.editorColor,
      `YAML keys must have visible syntax color in the light theme: ${JSON.stringify(editorState)}`);
    await editor.locator('xpath=ancestor::section[contains(@class,"att-code-editor")]').getByRole('button', { name: 'Copy' }).click();
    await page.getByText('Copied displayed code.').waitFor();
    assert.equal(await page.evaluate(() => navigator.clipboard.readText()), flowSourceProjection.text,
      'Copy must reproduce the complete authorized Source text, including authored CRLF separators');
    await page.getByRole('button', { name: 'Switch to dark theme' }).click();
    await page.waitForFunction(() => document.documentElement.dataset.theme === 'dark');
    // Wait for the active Source panel and its editor box to be laid out before
    // sampling computed colors. Keep the content, geometry, and contrast checks
    // below so a persistently hidden or unreadable editor still fails this test.
    await page.locator('#att-explorer-panel-source').waitFor({ state: 'visible' });
    await editor.waitFor({ state: 'visible' });
    await page.waitForFunction(() => {
      const panel = document.querySelector('#att-explorer-panel-source');
      const editor = panel?.querySelector('.att-explorer-source .cm-editor');
      const content = editor?.querySelector('.cm-content');
      const token = content?.querySelector('.att-token-property');
      const bounds = editor?.getBoundingClientRect();
      return Boolean(panel && !panel.hidden && editor && content && token
        && bounds && bounds.width > 0 && bounds.height > 0
        && content.getClientRects().length > 0 && token.textContent?.trim());
    }, null, { timeout: 10000 });
    const yamlDark = await inspectEditor(editor, '.att-token-property');
    assert.ok(yamlDark.text.includes('&{../../SCHEDULED/payload/request.xml}') && yamlDark.height > 0,
      `YAML Source text and layout must remain visible in the dark theme: ${JSON.stringify(yamlDark)}`);
    assert.ok(yamlDark.tokenText && contrastRatio(yamlDark.tokenColor, yamlDark.backgroundColor) >= 4.5
      && contrastRatio(yamlDark.editorColor, yamlDark.backgroundColor) >= 4.5,
    `YAML source text and keys must meet normal-text contrast in the dark theme: ${JSON.stringify(yamlDark)}`);
    await page.getByText(/Some file references could not be verified/).waitFor();
    await page.getByRole('button', { name: 'Switch to light theme' }).click();
    await page.waitForFunction(() => document.documentElement.dataset.theme === 'light');
    // The source projection warning is rendered before CodeMirror finishes
    // applying its safe-reference decorations. Wait for the actual authored
    // Source DOM state that the assertions below depend on.
    const canonicalFileReferences = (flowSourceProjection.fileReferences || []).filter(reference =>
      reference?.available === true
      && reference.logicalPath === 'templates/SCHEDULED/payload/request.xml'
      && /^[0-9a-f]{64}$/.test(reference.referenceId || ''));
    assert.equal(canonicalFileReferences.length, 1,
      'the authorized Source response must identify exactly one canonical safe file reference');
    const canonicalReferenceId = canonicalFileReferences[0].referenceId;
    const sourceFileLinks = page.locator('.att-explorer-source [data-att-reference]');
    let referenceSnapshot;
    try {
      const referenceSnapshotHandle = await page.waitForFunction(readSourceReferenceSnapshot, {
        referenceId: canonicalReferenceId,
        authoredPath: '../../SCHEDULED/payload/request.xml',
      }, { timeout: 15000 });
      referenceSnapshot = await referenceSnapshotHandle.jsonValue();
    } catch (error) {
      if (error instanceof Error) {
        const metadata = await page.evaluate(() => {
          const panel = document.querySelector('#att-explorer-panel-source');
          const content = panel?.querySelector('.att-explorer-source .cm-content');
          return {
            route: location.hash,
            sourcePanelMounted: Boolean(panel),
            sourcePanelVisible: Boolean(panel && !panel.hidden),
            renderedLineCount: content?.querySelectorAll('.cm-line').length ?? 0,
            renderedReferenceCount: content?.querySelectorAll('[data-att-reference]').length ?? 0,
          };
        }).catch(() => ({ route: '', sourcePanelMounted: false, sourcePanelVisible: false,
          renderedLineCount: 0, renderedReferenceCount: 0 }));
        const diagnostic = `Source reference metadata: ${JSON.stringify({
          ...metadata, projectedReferenceCount: flowSourceProjection.fileReferences?.length ?? 0,
        })}`;
        error.message += `\n${diagnostic}`;
        error.stack = `${error.stack || error}\n${diagnostic}`;
      }
      throw error;
    }
    assert.equal(referenceSnapshot.references.length, 2, 'Both referring Actions remain linked in one Source DOM observation');
    assert.ok(referenceSnapshot.references.every(reference => reference.referenceId === canonicalReferenceId),
      'Repeated authored file references resolve to the one Server-issued canonical safe file');
    assert.ok(referenceSnapshot.references.every(reference => reference.authoredPath === '../../SCHEDULED/payload/request.xml'
      && reference.role === 'link' && reference.tabIndex === 0 && reference.connected && reference.line > 0),
    'Both links must retain the intended authored path and safe keyboard-accessible link semantics');
    const fileLink = sourceFileLinks.first();
    const referenceLine = referenceSnapshot.references[0].line;
    const goToLine = page.locator('.att-explorer-source .att-code-goto input');
    await goToLine.fill(String(referenceLine));
    await page.locator('.att-explorer-source .att-code-editor').getByRole('button', { name: 'Go' }).click();
    // Opening an already verified file from Source can reuse the same safe cache
    // entry; do not require a second network response to show authorized content.
    await fileLink.click();
    try {
      await page.locator('.att-source-path code').getByText('templates/SCHEDULED/payload/request.xml', { exact: true }).waitFor({ timeout: 10000 });
    } catch (error) {
      const headings = await page.locator('h1').allTextContents();
      const body = (await page.locator('body').innerText()).slice(0, 1200);
      const dialogs = await page.locator('dialog').evaluateAll(elements => elements.map(element => ({ open: element.open, text: element.innerText })));
      const link = await fileLink.evaluate(element => element.outerHTML);
      throw new Error(`${error.stack || error}\nCurrent URL: ${page.url()}\nHeadings: ${headings.join(' | ')}\nNavigations: ${navigationEvents.join(' -> ')}\nPage errors: ${pageErrors.join(' | ')}\nDialogs: ${JSON.stringify(dialogs)}\nLink: ${link}\nPage: ${body}`);
    }
    assert.equal(authorizedFileProjection.available, true,
      'the Source link must reuse the previously verified Package file reference');
    const payloadSource = page.locator('.att-package-source-file .att-code-editor .cm-content');
    try {
      await payloadSource.waitFor();
    } catch (error) {
      const view = (await page.locator('.att-package-source-file').allTextContents()).join(' | ');
      throw new Error(`${error.stack || error}\nPackage safe source view: ${view}\nPage errors: ${pageErrors.join(' | ')}`);
    }
    const payloadSourceText = await payloadSource.evaluate(element => element.textContent || '');
    assert.ok(payloadSourceText.includes('<request>safe payload</request>'),
      `the safe package source should remain visible through CodeMirror: ${payloadSourceText}`);
    assert.equal(await page.locator('.att-package-source-file .cm-content[contenteditable="true"]').count(), 0,
      'Package file contents remain visible only through the safe read-only viewer');
    assert.equal(await page.locator('.att-code-language').last().textContent(), 'XML');
    assert.equal(await page.getByText('template-secret').count(), 0, 'classified source values must remain redacted');

    await page.goBack();
    await page.getByRole('heading', { name: 'Reference Flow' }).waitFor();
    if (process.env.ATT_UI_EXPLORER_ONLY === '1') {
      assert.deepEqual(sourceAuthoringRequests, [], 'Tool and Package inspection must not request source authoring routes');
      assert.deepEqual(pageErrors, [], 'the packaged Explorer source flow must not throw browser errors');
      assert.deepEqual(consoleErrors.filter(message => /content security policy|refused to apply inline style/i.test(message)), [],
        'the packaged Explorer source flow must not violate CSP');
      process.stdout.write('Packaged-WAR Explorer source and dependency browser checks passed under /tools/att.\n');
      return;
    }
    for (const packageId of ['', 'default', 'jeffreyjiang']) {
      await page.goto(`${origin}/tools/att/ui/index.html#/configuration${packageId ? '/' + packageId : ''}?tab=source`);
      await page.getByRole('heading', { name: 'Configuration', level: 1 }).waitFor();
      assert.equal(await page.getByRole('combobox', { name: 'Package', exact: true }).count(), 0);
      assert.equal(await page.getByRole('tab', { name: 'Testdata', exact: true }).count(), 0,
        'Shared Runtime Configuration must not own the Package Testdata catalog');
      assert.equal(await page.getByRole('combobox', { name: 'Testdata package', exact: true }).count(), 0,
        'Shared Runtime Configuration must not offer a Testdata Package selector');
      await page.getByRole('treeitem', { name: /config/ }).waitFor();
    }
    await page.locator('a[data-nav="configuration"]').click();
    await page.getByRole('heading', { name: 'Configuration', level: 1 }).waitFor();
    await page.getByRole('tab', { name: 'Source' }).click();
    await page.getByRole('treeitem', { name: /config/ }).click();
    await page.getByRole('treeitem', { name: /tools/ }).click();
    await page.getByRole('treeitem', { name: /att-helper\.sh/ }).click();
    await page.getByText('# Safe configuration helper source').waitFor();

    await page.getByRole('treeitem', { name: /config\.yaml/ }).click();
    const configSource = page.locator('.att-config-source-view .att-code-editor .cm-content');
    await configSource.getByText('testcase:', { exact: false }).waitFor();
    assert.equal(await page.locator('.att-config-source-view .cm-content[contenteditable="true"]').count(), 0,
      'Runtime Config source remains a safe read-only projection');
    await page.getByText(/Safe read-only source/).waitFor();

    await page.goto(`${origin}/tools/att/ui/index.html#/packages/payments/testdata?environment=SIT&descriptor=generatedAccounts`);
    await page.getByRole('heading', { name: 'Testdata', level: 1 }).waitFor();
    assert.match(page.url(), /#\/packages\/payments\/testdata\?environment=SIT&descriptor=generatedAccounts$/,
      'Testdata should support a Package, Environment, and descriptor deep link');
    await page.getByRole('button', { name: /generatedAccounts/ }).click();
    await page.getByRole('button', { name: 'Preview first 50 generated records' }).click();
    assert.equal(await page.locator('.att-testdata-workspace').getByRole('button', { name: 'Edit', exact: true }).count(), 0,
      'Package Testdata inspection does not expose a source editing affordance');
    await page.getByRole('table').getByText('A-001000', { exact: true }).waitFor();
    await page.getByRole('button', { name: 'Package Configuration', exact: true }).click();
    await page.getByRole('region', { name: 'Package Configuration', exact: true }).waitFor();
    assert.match(page.url(), /#\/configuration\/payments\?environment=SIT&view=package-manifest$/,
      'the Package Testdata view should link to its Manifest owner');

    await page.setViewportSize({ width: 1440, height: 1000 });
    await page.goto(`${origin}/tools/att/ui/index.html#/packages/payments`);
    await page.getByRole('heading', { name: 'Package Explorer' }).waitFor();
    await page.getByRole('button', { name: 'Reference Flow' }).click();
    await page.locator('.att-explorer-detail-actions').getByRole('button', { name: 'Run', exact: true }).click();
    await page.getByRole('heading', { name: 'Run', level: 1, exact: true }).waitFor();
    const runGrid = async () => page.evaluate(() => {
      const chrome = document.querySelector('.page-chrome');
      const content = document.querySelector('#main-content .page-content');
      const heading = content?.querySelector('h1');
      if (!chrome || !content || !heading) return null;
      const chromeLeft = chrome.getBoundingClientRect().left + parseFloat(getComputedStyle(chrome).paddingLeft);
      const contentLeft = content.getBoundingClientRect().left + parseFloat(getComputedStyle(content).paddingLeft);
      return { chromeLeft, contentLeft, headingLeft: heading.getBoundingClientRect().left,
        gutter: parseFloat(getComputedStyle(content).paddingLeft), overflow: document.documentElement.scrollWidth > window.innerWidth };
    });
    const assertRunGrid = async (expectedGutter) => {
      const geometry = await runGrid();
      assert.ok(geometry, 'RUN page and shared page chrome should be present');
      assert.ok(Math.abs(geometry.chromeLeft - geometry.contentLeft) <= 2, `RUN content must align with page chrome: ${JSON.stringify(geometry)}`);
      assert.ok(Math.abs(geometry.headingLeft - geometry.contentLeft) <= 2, `RUN heading must align with its content gutter: ${JSON.stringify(geometry)}`);
      assert.equal(geometry.gutter, expectedGutter, `the shared gutter should be ${expectedGutter}px: ${JSON.stringify(geometry)}`);
      assert.equal(geometry.overflow, false, 'RUN must not overflow the viewport');
    };
    await assertRunGrid(32);
    await page.getByRole('button', { name: 'Collapse navigation' }).click();
    await assertRunGrid(32);
    await page.getByRole('button', { name: 'Expand navigation' }).click();
    for (const [width, gutter] of [[1920, 32], [1440, 32], [1024, 24], [768, 24], [390, 16], [320, 16]]) {
      await page.setViewportSize({ width, height: 1000 });
      await assertRunGrid(gutter);
      if (width <= 820) {
        await page.getByRole('button', { name: 'Open navigation' }).click();
        await assertRunGrid(gutter);
        await page.keyboard.press('Escape');
        await page.getByRole('button', { name: 'Open navigation' }).waitFor();
        await assertRunGrid(gutter);
      }
    }
    await page.getByRole('button', { name: 'Back to Explorer' }).click();
    await page.getByRole('heading', { name: 'Resource details' }).waitFor();
    await page.getByRole('button', { name: 'Back to resources', exact: true }).click();
    await page.getByRole('heading', { name: 'Package Explorer' }).waitFor();

    await page.setViewportSize({ width: 768, height: 1024 });
    await page.getByRole('button', { name: 'Reference Flow' }).click();
    await page.locator('.att-explorer-detail-actions').getByRole('button', { name: 'Quick LOAD' }).click();
    await page.getByRole('heading', { name: 'Quick Load' }).waitFor();
    const quickLoadTarget = page.locator('.att-quick-load-page .att-section-heading strong');
    await quickLoadTarget.waitFor();
    const quickLoadEnvironment = page.locator('.att-quick-load-page .att-load-grid > label').filter({ hasText: /^Environment/ }).locator('select');
    const quickLoadLabels = await page.locator('.att-quick-load-page .att-load-grid > label').allTextContents();
    assert.equal(await quickLoadEnvironment.count(), 1, `Quick Load must expose an Environment selector: ${JSON.stringify(quickLoadLabels)}`);
    await quickLoadEnvironment.selectOption('UAT');
    await page.waitForFunction(() => document.querySelector('.att-quick-load-page .att-section-heading strong')?.textContent === 'flow · reference.flow.v1');
    const targetDefaultsReady = page.getByText('Target defaults are ready.', { exact: true });
    await targetDefaultsReady.waitFor({ timeout: 15000 });
    assert.equal(await targetDefaultsReady.count(), 1,
      'Quick Load should resolve the ready Flow and its safe defaults without validating the Load scenario');
    await page.waitForFunction(() => {
      const button = Array.from(document.querySelectorAll('button')).find(item => item.textContent?.trim() === 'Validate');
      return button && !button.disabled;
    });
    await page.getByRole('button', { name: 'Validate' }).click();
    await page.waitForFunction(() => {
      const state = document.querySelector('.att-quick-load-page .att-validation-state');
      const message = state?.textContent || '';
      return state?.getAttribute('aria-busy') === 'false'
        && !message.includes('Validating the single-target scenario on the Server…')
        && message !== 'Validate this single target before running.';
    });
    const quickLoadValidation = await page.locator('.att-quick-load-page .att-validation-state').innerText();
    assert.ok(quickLoadValidation.includes('The Server accepted this draft for review.'),
      `Quick Load should validate a ready Flow under UAT: ${quickLoadValidation}`);
    assert.equal(await page.getByRole('button', { name: 'Run Now' }).isDisabled(), false,
      'a ready Flow should validate as a Quick Load target under UAT');
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
    assert.equal(overflow, false, 'the live Configuration and Quick Load UI must fit a tablet viewport');

    await page.goto(`${origin}/tools/att/ui/index.html#/advanced-load`);
    await page.getByRole('heading', { name: 'Load testing', level: 1, exact: true }).waitFor();
    await page.getByLabel('Workspace Package').selectOption('payments');
    await page.locator('.att-template-presets article').nth(5).waitFor();
    assert.equal(await page.locator('.att-template-presets article').count(), 6);
    const catalogResponse = page.waitForResponse(response =>
      new URL(response.url()).pathname.endsWith('/packages/payments/load-catalog'));
    await page.getByRole('button', { name: '☷ Scenarios', exact: true }).click();
    const catalogResult = await catalogResponse;
    assert.equal(catalogResult.status(), 200,
      `Payments catalog discovery failed: ${catalogResult.status()} ${await catalogResult.text()}`);
    await page.getByRole('heading', { name: 'Scenarios', level: 1, exact: true }).waitFor();
    assert.equal(await page.locator('.att-query-filter-panel[aria-label="LOAD Catalog filters"]').count(), 1,
      'LOAD Catalog filters must use the shared query contract');
    assert.equal(await page.locator('.att-query-results-panel[aria-label="Available LOAD YAML resources"]').count(), 1);
    assert.equal(await page.locator('.att-query-results-panel[aria-label="Recent LOAD job results"]').count(), 0,
      'Scenarios must not duplicate Jobs and results');
    await page.getByRole('button', { name: 'Clear filters' }).click();
    const scenarioCard = page.locator('.att-load-catalog-card').filter({ hasText: 'load/scenario.yaml' });
    await scenarioCard.waitFor();
    const catalogEnvironment = page.getByLabel(/Catalog Environment for payments/);
    await catalogEnvironment.selectOption('UAT');
    await page.locator('.att-load-environment-context').filter({ hasText: 'Environment: UAT' }).waitFor();
    await scenarioCard.getByRole('button', { name: 'Validate load/scenario.yaml · UAT' }).click();
    await page.getByText(/load\/scenario\.yaml validation refreshed for UAT: PASS \/ CURRENT/).waitFor();
    assert.equal(await scenarioCard.getByRole('button', { name: 'Schedule' }).isDisabled(), false,
      'a current UAT validation should create an authorized Schedule draft');
    await scenarioCard.getByRole('button', { name: 'View', exact: true }).click();
    await page.getByRole('heading', { name: 'load/scenario.yaml', level: 1 }).waitFor();
    assert.equal(await page.locator('.att-code-editor').count(), 0, 'structured details must load before optional source');
    await page.getByRole('button', { name: 'Show YAML Source' }).click();
    await page.getByRole('region', { name: 'Load YAML Source', exact: true }).waitFor();
    assert.equal(await page.locator('[aria-label="Load YAML Source"] .cm-content[contenteditable="true"]').count(), 0,
      'the selected Environment LOAD source is available only in a read-only viewer');
    assert.equal(await page.locator('[aria-label="Load YAML Source"] .cm-content[contenteditable="false"]').count(), 1,
      'the selected Environment YAML remains visible in a non-editable code surface');
    await page.getByRole('button', { name: 'Back to LOAD Catalog' }).click();
    await page.getByRole('heading', { name: 'Scenarios', level: 1, exact: true }).waitFor();
    await page.locator('.att-load-environment-context').filter({ hasText: 'Environment: UAT' }).waitFor();
    const restoredScenarioCard = page.locator('.att-load-catalog-card').filter({ hasText: 'load/scenario.yaml' });
    const restoredSchedule = restoredScenarioCard.getByRole('button', { name: 'Schedule' });
    assert.equal(await restoredSchedule.isDisabled(), true, 'returning from details requires fresh validation before scheduling');
    await restoredScenarioCard.getByRole('button', { name: 'Validate load/scenario.yaml · UAT' }).click();
    await page.getByText(/load\/scenario\.yaml validation refreshed for UAT: PASS \/ CURRENT/).waitFor();
    await restoredSchedule.click();
    await page.getByRole('heading', { name: 'New Schedule', level: 2 }).waitFor();
    await page.getByText('This schedule uses the immutable LOAD scenario snapshot from your validated draft.').waitFor();
    const snapshotSource = page.locator('#schedule-scenario');
    assert.equal(await snapshotSource.count(), 1);
    assert.equal(await snapshotSource.isDisabled(), true, 'a server-backed Load snapshot cannot be changed into a package path');
    assert.equal(await snapshotSource.inputValue(), 'Validated Load snapshot');
    assert.equal(await page.locator('#schedule-name').inputValue(), 'Validated LOAD snapshot');
    await page.getByRole('button', { name: 'Cancel', exact: true }).click();
    await page.getByRole('heading', { name: 'Scenarios', level: 1, exact: true }).waitFor();

    await page.goto(`${origin}/tools/att/ui/index.html#/jobs`);
    await page.getByRole('heading', { name: 'Jobs', level: 1, exact: true }).waitFor();
    const jobResults = page.locator('.att-query-results-panel[aria-label="Job results"]');
    await jobResults.waitFor();
    await page.waitForFunction(() => document.querySelector(
      '.att-query-results-panel[aria-label="Job results"] .att-jobs-toolbar [role="status"]'
    )?.textContent?.startsWith('Showing '));
    assert.equal(await page.locator('.att-query-filter-panel[aria-label="Job filters"]').count(), 1,
      'Jobs must use the shared query filter panel');
    assert.equal(await jobResults.getByRole('alert').count(), 0, 'The Jobs results request must succeed');
    const jobTableCount = await jobResults.locator('.att-data-table').count();
    const jobEmptyStateCount = await jobResults.locator('.att-empty-state').count();
    assert.equal(jobTableCount + jobEmptyStateCount, 1,
      'Jobs results must render a shared data table for rows or an explicit empty state for zero rows');
    await page.getByRole('button', { name: 'Clear filters' }).click();
    await page.getByRole('button', { name: 'Refresh jobs' }).click();

    await page.goto(`${origin}/tools/att/ui/index.html#/schedules`);
    await page.getByRole('heading', { name: 'Schedules', level: 1, exact: true }).waitFor();
    await page.getByLabel('Schedule list scope').selectOption('all');
    await page.getByText('1 of 1 schedules shown.', { exact: true }).waitFor();
    assert.equal(await page.locator('.att-query-filter-panel[aria-label="Schedule filters"]').count(), 1,
      'Schedules must use the shared query filter panel');
    assert.equal(await page.locator('.att-query-results-panel[aria-label="Schedule results"] .att-data-table').count(), 1,
      'Schedules must use the shared results and data-table contract');
    assert.equal(await page.locator('#schedule-name').count(), 0, 'the packaged Schedules landing must not render an editor');
    await page.setViewportSize({ width: 1440, height: 1000 });
    const desktopScheduleAction = page.locator('.att-schedule-table .att-schedule-actions button').first();
    const desktopActionHeight = await desktopScheduleAction.evaluate(element => element.getBoundingClientRect().height);
    assert.ok(desktopActionHeight >= 30 && desktopActionHeight <= 34,
      `schedule list actions should be compact at 30–34px: ${desktopActionHeight}px`);
    await page.getByRole('button', { name: 'History Packaged UI schedule' }).click();
    await page.getByRole('heading', { name: /Execution history/ }).waitFor();
    const desktopHistoryAction = page.locator('.att-schedule-history .att-schedule-actions button').first();
    const desktopHistoryHeight = await desktopHistoryAction.evaluate(element => element.getBoundingClientRect().height);
    assert.ok(desktopHistoryHeight >= 30 && desktopHistoryHeight <= 34,
      `history actions should match the compact list size at 30–34px: ${desktopHistoryHeight}px`);
    await page.getByRole('button', { name: 'Close history' }).click();
    await page.getByRole('heading', { name: 'Schedules', level: 1, exact: true }).waitFor();
    await page.getByRole('button', { name: 'New Schedule', exact: true }).click();
    await page.locator('#schedule-name').waitFor();
    await page.locator('#schedule-name').fill('Unsaved packaged check');
    await page.getByRole('button', { name: 'Cancel', exact: true }).click();
    await page.getByRole('button', { name: 'Discard changes', exact: true }).click();
    await page.getByRole('heading', { name: 'Schedules', level: 1, exact: true }).waitFor();
    await page.setViewportSize({ width: 390, height: 844 });
    await page.locator('.att-schedule-cards').waitFor({ state: 'visible' });
    assert.equal(await page.locator('.att-schedule-cards').isVisible(), true);
    const mobileScheduleAction = page.locator('.att-schedule-card .att-schedule-actions button').first();
    const mobileActionHeight = await mobileScheduleAction.evaluate(element => element.getBoundingClientRect().height);
    assert.ok(mobileActionHeight >= 40 && mobileActionHeight <= 44,
      `schedule actions should have 40–44px mobile touch targets: ${mobileActionHeight}px`);
    const mobileScheduleGeometry = await page.evaluate(() => ({
      viewport: window.innerWidth,
      documentWidth: document.documentElement.scrollWidth,
      overflow: [...document.querySelectorAll('body *')].map(element => {
        const rect = element.getBoundingClientRect();
        return { tag: element.tagName.toLowerCase(), id: element.id, className: typeof element.className === 'string' ? element.className : '',
          left: Math.round(rect.left), right: Math.round(rect.right), width: Math.round(rect.width), scrollWidth: element.scrollWidth,
          text: (element.innerText || '').slice(0, 100) };
      }).filter(element => element.right > window.innerWidth + 1).slice(0, 8),
    }));
    assert.equal(mobileScheduleGeometry.documentWidth, mobileScheduleGeometry.viewport,
      `Schedules must fit a phone viewport: ${JSON.stringify(mobileScheduleGeometry)}`);
    await page.getByRole('button', { name: 'Open navigation' }).click();
    await page.locator('a[data-nav="scheduled-load"]').click();
    await page.getByRole('heading', { name: 'Schedules', level: 1, exact: true }).waitFor();
    assert.match(page.url(), /#\/schedules$/, 'the packaged Schedules navigation must use the canonical route');
    const cspViolations = await page.evaluate(() => window.__attCspViolations);
    assert.deepEqual(cspViolations, [], `the live Studio must not violate its CSP: ${JSON.stringify(cspViolations)}`);
    assert.deepEqual(pageErrors, [], 'the live ATT Studio UI must not throw browser errors');
    assert.deepEqual(consoleErrors.filter(message => /content security policy|refused to apply inline style/i.test(message)), [], 'the live Studio must not produce CSP console errors');
    assert.deepEqual(sourceAuthoringRequests, [], 'safe Tool, Package, Runtime Config, and Environment inspection must never call source authoring routes');
    process.stdout.write('Packaged-WAR Playwright API smoke passed under /tools/att; source references, Configuration, Testdata, and Quick Load used the real Server API.\n');
  } catch (error) {
    throw error;
  } finally {
    await context.close();
    await browser.close();
  }
}

main().catch(error => {
  process.stderr.write(`${error.stack || error}\n`);
  process.exitCode = 1;
});
