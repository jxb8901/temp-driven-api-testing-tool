const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');

const [base, state] = process.argv.slice(2);
const api = new URL('/tools/att/api/v1', base).toString().replace(/\/$/, '');
const principal = 'shared-editor';
const password = 'FixtureLocalOnly123!';
const authorization = 'Basic ' + Buffer.from(`${principal}:${password}`).toString('base64');
const historyFile = 'tools/demo/att466-publication-history.md';
const pendingFile = 'tools/demo/att466-unpublished-draft.md';
const historyBytes = Buffer.from('# ATT466 synthetic published history marker\n', 'utf8');
const pendingBytes = Buffer.from('# ATT466 synthetic pending draft marker\n', 'utf8');

async function request(route, method = 'GET', body) {
    const response = await fetch(api + route, {
        method,
        headers: {
            Authorization: authorization,
            Accept: 'application/json',
            ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
        },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    });
    const text = await response.text();
    let value;
    try { value = JSON.parse(text); } catch { value = { rawText: text.slice(0, 300) }; }
    if (!response.ok) {
        throw new Error(`${method} ${route} returned HTTP ${response.status} (${value?.error?.code || 'unclassified'})`);
    }
    return { status: response.status, value };
}

async function currentRevisions() {
    const result = await request('/packages/payments/authoring-source?type=manifest');
    assert.match(result.value.baseSourceRevision, /^[a-f0-9]{64}$/);
    assert.match(result.value.registryRevision, /^[a-f0-9]{64}$/);
    return result.value;
}

async function createChangeSet(revisions, filename, bytes) {
    const result = await request('/packages/payments/change-sets', 'POST', {
        baseSourceRevision: revisions.baseSourceRevision,
        registryRevision: revisions.registryRevision,
        operations: [{ operation: 'create', path: filename, contentBase64: bytes.toString('base64') }],
    });
    assert.equal(result.status, 201);
    assert.match(result.value.changeSetId, /^C[A-F0-9]{32}$/);
    return result.value;
}

(async () => {
    const published = await createChangeSet(await currentRevisions(), historyFile, historyBytes);
    await request(`/packages/payments/change-sets/${published.changeSetId}/validate`, 'POST', {});
    await request(`/packages/payments/change-sets/${published.changeSetId}/review`, 'POST', {});
    await request(`/packages/payments/change-sets/${published.changeSetId}/publish`, 'POST', {});
    const history = await request('/packages/payments/source-history?offset=0&limit=100');
    assert.ok(history.value.items.some(item => item.changedResources?.includes(historyFile)),
        'Published synthetic fixture record must appear in supported source history.');
    const retained = history.value.items.find(item => item.changedResources?.includes(historyFile));
    const pending = await createChangeSet(await currentRevisions(), pendingFile, pendingBytes);
    assert.equal(fs.existsSync(path.join(state, 'packages/payments', pendingFile)), false,
        'A staged draft must remain unpublished in the synthetic fixture.');
    const pendingRecord = {
        schema: 'att-466-pending-source-record/v1',
        fixtureId: JSON.parse(fs.readFileSync(path.join(state, '.att-466-disposable-fixture.json'), 'utf8')).fixtureId,
        changeSetId: pending.changeSetId,
        state: pending.state,
        scopeId: pending.scopeId,
        operationPath: pendingFile,
        contentSha256: crypto.createHash('sha256').update(pendingBytes).digest('hex'),
        baseSourceRevision: pending.baseSourceRevision,
        registryRevision: pending.registryRevision,
        publishedHistoryRecord: {
            transactionId: retained.transactionId,
            action: retained.action,
            outcome: retained.outcome,
            beforeRevision: retained.beforeRevision,
            afterRevision: retained.afterRevision,
            beforeSnapshotId: retained.beforeSnapshotId,
            afterSnapshotId: retained.afterSnapshotId,
            changedResources: retained.changedResources,
        },
        history: history.value.items.map(item => ({
            transactionId: item.transactionId,
            action: item.action,
            outcome: item.outcome,
            beforeRevision: item.beforeRevision,
            afterRevision: item.afterRevision,
            beforeSnapshotId: item.beforeSnapshotId,
            afterSnapshotId: item.afterSnapshotId,
            changedResources: item.changedResources,
        })),
    };
    fs.writeFileSync(path.join(state, 'pending-record.json'), JSON.stringify(pendingRecord, null, 2) + '\n', { mode: 0o600 });
    fs.writeFileSync(path.join(state, 'source-history-before.json'), JSON.stringify(history.value, null, 2) + '\n', { mode: 0o600 });
    console.log(JSON.stringify({
        fixtureSeeded: true,
        pendingChangeSetId: pending.changeSetId,
        pendingContentSha256: pendingRecord.contentSha256,
        publishedTransactionId: retained.transactionId,
        publishedHistoryCount: history.value.items.length,
        pendingFilePresent: false,
    }));
})().catch(error => {
    console.error(error.message);
    process.exitCode = 1;
});
