const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');

const [mode, base, stateArg, evidenceArg, m0CheckoutArg] = process.argv.slice(2);
if (!['before', 'after'].includes(mode) || !base || !stateArg || !evidenceArg || !m0CheckoutArg) {
    throw new Error('Usage: verify-m0-restart-control.cjs before|after BASE STATE EVIDENCE M0_CHECKOUT');
}
const state = path.resolve(stateArg);
const evidence = path.resolve(evidenceArg);
const m0Checkout = path.resolve(m0CheckoutArg);
const marker = JSON.parse(fs.readFileSync(path.join(state, '.att-466-disposable-fixture.json'), 'utf8'));
const pending = JSON.parse(fs.readFileSync(path.join(state, 'pending-record.json'), 'utf8'));
const sourceHistoryBefore = JSON.parse(fs.readFileSync(path.join(state, 'source-history-before.json'), 'utf8'));
const baseline = '780a422c1a2fa3399a790aa7f3de912312cb35c5';
const expectedPendingPath = 'tools/demo/att466-unpublished-draft.md';
const expectedHistoryPath = 'tools/demo/att466-publication-history.md';

assert.equal(marker.schema, 'att-466-disposable-fixture/v1');
assert.equal(marker.disposable, true);
assert.equal(marker.baselineCommit, baseline);
assert.equal(marker.authMode, 'container');
assert.equal(marker.legacyFlags, 'package-only');
assert.equal(pending.fixtureId, marker.fixtureId);
assert.equal(pending.operationPath, expectedPendingPath);
assert.equal(pending.state, 'draft');
assert.equal(pending.publishedHistoryRecord.changedResources.length, 1);
assert.equal(pending.publishedHistoryRecord.changedResources[0], expectedHistoryPath);
assert.ok(sourceHistoryBefore.items.some(item => item.transactionId === pending.publishedHistoryRecord.transactionId));

const packageRoot = path.join(state, 'packages', 'payments');
const pendingPath = path.resolve(packageRoot, expectedPendingPath);
const publishedPath = path.resolve(packageRoot, expectedHistoryPath);
assert.ok(pendingPath.startsWith(packageRoot + path.sep));
assert.ok(publishedPath.startsWith(packageRoot + path.sep));

function sha(file) {
    return crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex');
}

function walk(root, visit) {
    for (const entry of fs.readdirSync(root, { withFileTypes: true }).sort((left, right) => left.name.localeCompare(right.name))) {
        const item = path.join(root, entry.name);
        if (entry.isDirectory() && !entry.isSymbolicLink()) walk(item, visit);
        else if (entry.isFile()) visit(item);
    }
}

function diskSnapshot() {
    const sourceRevisionStoreFileSha256 = {};
    const databaseFileSha256 = {};
    const fixturePackageDemoFileSha256 = {};
    walk(state, file => {
        const relative = path.relative(state, file).split(path.sep).join('/');
        if (['active', 'identity'].includes(path.basename(file)) && relative.includes('att-source-revisions')) {
            sourceRevisionStoreFileSha256[relative] = sha(file);
        }
        if (relative.startsWith('data/') && file.endsWith('.mv.db')) databaseFileSha256[relative] = sha(file);
        if (relative.startsWith('packages/payments/tools/demo/')) fixturePackageDemoFileSha256[relative] = sha(file);
    });
    const deployedWar = path.join(state, 'tomcat', 'webapps', 'tools#att.war');
    return {
        deployedWarSha256: sha(deployedWar),
        pendingTargetExists: fs.existsSync(pendingPath),
        publishedResourceSha256: sha(publishedPath),
        sourceRevisionStoreFileSha256,
        databaseFileSha256,
        fixturePackageDemoFileSha256,
    };
}

if (mode === 'before') {
    assert.equal(marker.tomcat?.status, 'stopped', 'Capture the control before restart while M0 Tomcat is stopped.');
    assert.equal(fs.existsSync(pendingPath), false, 'A staged draft must not have published its target file.');
    const m0War = path.join(m0Checkout, 'att-server', 'target', 'att-server-4.6.2.war');
    assert.equal(sha(m0War), sha(path.join(state, 'tomcat', 'webapps', 'tools#att.war')),
        'The deployed M0 WAR must match the exact pinned checkout artifact.');
    const snapshot = diskSnapshot();
    assert.ok(Object.keys(snapshot.sourceRevisionStoreFileSha256).length >= 6,
        'Capture Package and Central active/identity files before restart.');
    const record = {
        schema: 'att-466-m0-restart-control-before/v1',
        fixtureId: marker.fixtureId,
        baselineCommit: marker.baselineCommit,
        authMode: marker.authMode,
        legacyFlags: marker.legacyFlags,
        tomcatWasStopped: true,
        pendingChangeSetId: pending.changeSetId,
        pendingState: pending.state,
        pendingOperationPath: pending.operationPath,
        pendingContentSha256: pending.contentSha256,
        publishedTransactionId: pending.publishedHistoryRecord.transactionId,
        historyTransactionIds: sourceHistoryBefore.items.map(item => item.transactionId),
        ...snapshot,
    };
    fs.writeFileSync(path.join(evidence, 'm0-restart-control-before.json'), JSON.stringify(record, null, 2) + '\n', { mode: 0o600, flag: 'wx' });
    console.log(JSON.stringify({ captured: 'before', fixtureId: marker.fixtureId, pendingChangeSetId: pending.changeSetId }));
    process.exit(0);
}

async function request(route, method = 'GET', body) {
    const origin = base.replace(/\/+$/, '');
    const api = new URL('/tools/att/api/v1', origin).toString().replace(/\/$/, '');
    const response = await fetch(api + route, {
        method,
        headers: {
            Authorization: 'Basic ' + Buffer.from('shared-editor:FixtureLocalOnly123!').toString('base64'),
            Origin: origin,
            Accept: 'application/json',
            ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
        },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    });
    let value = {};
    try { value = await response.json(); } catch { /* Keep status evidence for a non-JSON response. */ }
    return { status: response.status, value };
}

(async () => {
    assert.equal(marker.tomcat?.status, 'running', 'The fixture marker must identify this exact M0 Tomcat run.');
    const before = JSON.parse(fs.readFileSync(path.join(evidence, 'm0-restart-control-before.json'), 'utf8'));
    const health = await request('/health');
    const version = await request('/version');
    const history = await request('/packages/payments/source-history?offset=0&limit=100');
    const historyItem = history.value.items?.find(item => item.transactionId === pending.publishedHistoryRecord.transactionId);
    const recordFields = item => item && ({
        transactionId: item.transactionId,
        action: item.action,
        outcome: item.outcome,
        beforeRevision: item.beforeRevision,
        afterRevision: item.afterRevision,
        beforeSnapshotId: item.beforeSnapshotId,
        afterSnapshotId: item.afterSnapshotId,
        changedResources: item.changedResources,
    });
    const expectedHistory = recordFields(pending.publishedHistoryRecord);
    const preservedHistory = history.status === 200 && JSON.stringify(recordFields(historyItem)) === JSON.stringify(expectedHistory);

    // Validate is the supported lookup for a ChangeSet ID. It cannot publish or discard
    // the draft. If it unexpectedly remains available, leave it pending and record that.
    const draftProbe = await request('/packages/payments/change-sets/' + encodeURIComponent(pending.changeSetId) + '/validate', 'POST', {});
    const disk = diskSnapshot();
    const priorHistoryIds = before.historyTransactionIds;
    const afterHistoryIds = history.value.items?.map(item => item.transactionId) || [];
    const result = {
        schema: 'att-466-m0-restart-control-after/v1',
        fixtureId: marker.fixtureId,
        baselineCommit: marker.baselineCommit,
        authMode: marker.authMode,
        legacyFlags: marker.legacyFlags,
        tomcatWasRunning: marker.tomcat.status === 'running',
        appHealthStatus: health.status,
        appVersionStatus: version.status,
        appVersionCommit: version.value.gitCommit || null,
        publishedTransactionId: pending.publishedHistoryRecord.transactionId,
        historyReadStatus: history.status,
        historyRequestId: history.value.requestId || null,
        historyRecordPreserved: preservedHistory,
        historyTransactionIdsBefore: priorHistoryIds,
        historyTransactionIdsAfter: afterHistoryIds,
        historyListUnchanged: JSON.stringify(priorHistoryIds) === JSON.stringify(afterHistoryIds),
        pendingChangeSetId: pending.changeSetId,
        pendingDraftProbeStatus: draftProbe.status,
        pendingDraftProbeCode: draftProbe.value.error?.code || null,
        pendingDraftProbeRequestId: draftProbe.value.requestId || null,
        pendingDraftStillAddressable: draftProbe.status === 200,
        pendingTargetExists: disk.pendingTargetExists,
        publishedResourceSha256Before: before.publishedResourceSha256,
        publishedResourceSha256After: disk.publishedResourceSha256,
        publishedResourceBytesPreserved: before.publishedResourceSha256 === disk.publishedResourceSha256,
        sourceRevisionStoreFileSha256Before: before.sourceRevisionStoreFileSha256,
        sourceRevisionStoreFileSha256After: disk.sourceRevisionStoreFileSha256,
        activePointersAndIdentitiesPreserved: JSON.stringify(before.sourceRevisionStoreFileSha256) === JSON.stringify(disk.sourceRevisionStoreFileSha256),
        databaseFileSha256Before: before.databaseFileSha256,
        databaseFileSha256After: disk.databaseFileSha256,
        deployedWarSha256: disk.deployedWarSha256,
    };
    result.classification = health.status === 200 && version.status === 200 && preservedHistory
        && result.historyListUnchanged && result.publishedResourceBytesPreserved
        && result.activePointersAndIdentitiesPreserved && !result.pendingTargetExists
        && draftProbe.status === 404 && draftProbe.value.error?.code === 'ATT-SERVER-NOT-FOUND'
        ? 'EXPECTED_M0_PROCESS_LOCAL_DRAFT_LOSS'
        : 'UNRESOLVED';
    fs.writeFileSync(path.join(evidence, 'm0-restart-control-after.json'), JSON.stringify(result, null, 2) + '\n', { mode: 0o600, flag: 'wx' });
    console.log(JSON.stringify({
        classification: result.classification,
        healthStatus: result.appHealthStatus,
        versionStatus: result.appVersionStatus,
        draftProbeStatus: result.pendingDraftProbeStatus,
        draftProbeCode: result.pendingDraftProbeCode,
        historyRecordPreserved: result.historyRecordPreserved,
        historyListUnchanged: result.historyListUnchanged,
        publishedResourceBytesPreserved: result.publishedResourceBytesPreserved,
        activePointersAndIdentitiesPreserved: result.activePointersAndIdentitiesPreserved,
        pendingTargetExists: result.pendingTargetExists,
    }));
    assert.equal(result.classification, 'EXPECTED_M0_PROCESS_LOCAL_DRAFT_LOSS',
        'A different draft, history, pointer, or published-file outcome is unresolved; do not discard or publish.');
})().catch(error => {
    console.error(error.message);
    process.exitCode = 1;
});
