const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const [base, state] = process.argv.slice(2);
const api = new URL('/tools/att/api/v1', base).toString().replace(/\/$/, '');
const authorization = 'Basic ' + Buffer.from('shared-editor:FixtureLocalOnly123!').toString('base64');
const statePath = path.resolve(state);
const pending = JSON.parse(fs.readFileSync(path.join(statePath, 'pending-record.json'), 'utf8'));

async function request(route, method = 'GET', body) {
    const response = await fetch(api + route, {
        method,
        headers: {
            Authorization: authorization,
            Origin: base,
            Accept: 'application/json',
            ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
        },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    });
    const text = await response.text();
    let value;
    try { value = JSON.parse(text); } catch { value = {}; }
    return { status: response.status, value };
}

function containsPendingFile(root) {
    if (!fs.existsSync(root)) return false;
    for (const entry of fs.readdirSync(root, { withFileTypes: true })) {
        const item = path.join(root, entry.name);
        if (entry.isDirectory()) {
            if (containsPendingFile(item)) return true;
        } else if (entry.isFile() && entry.name === path.basename(pending.operationPath)) {
            return true;
        }
    }
    return false;
}

(async () => {
    assert.equal(pending.schema, 'att-466-pending-source-record/v1');
    assert.match(pending.publishedHistoryRecord.transactionId, /^T[A-Za-z0-9]{32}$/);
    const history = await request('/packages/payments/source-history?offset=0&limit=100');
    assert.equal(history.status, 410, 'The legacy source-history route must be retired at the candidate routing boundary.');
    assert.equal(history.value.error?.code, 'ATT-SOURCE-AUTHORING-RETIRED');

    const retired = await request(`/packages/payments/change-sets/${encodeURIComponent(pending.changeSetId)}/discard`, 'POST', {});
    assert.equal(retired.status, 410, 'The old discard route must remain retired after the candidate upgrade.');
    assert.equal(retired.value.error?.code, 'ATT-SOURCE-AUTHORING-RETIRED');
    const historyAfterRetiredRequest = await request('/packages/payments/source-history?offset=0&limit=100');
    assert.equal(historyAfterRetiredRequest.status, 410, 'Retired history reads must not be represented as supported API reads.');
    assert.equal(historyAfterRetiredRequest.value.error?.code, 'ATT-SOURCE-AUTHORING-RETIRED');

    const pendingFoundInAnyPackageRevision = containsPendingFile(path.join(statePath, 'packages/payments'));
    assert.equal(pendingFoundInAnyPackageRevision, false,
        'The staged unpublished bytes must not have become a published Package file.');
    const observation = {
        schema: 'att-466-upgrade-observation/v1',
        pendingChangeSetId: pending.changeSetId,
        pendingContentSha256: pending.contentSha256,
        publishedTransactionId: pending.publishedHistoryRecord.transactionId,
        candidateHistoryRouteStatus: history.status,
        candidateHistoryRouteCode: history.value.error.code,
        retiredMutationStatus: retired.status,
        retiredMutationCode: retired.value.error.code,
        noUnintendedPublish: true,
        noPendingFileInPublishedPackageRevisions: true,
    };
    fs.writeFileSync(path.join(statePath, 'upgrade-observation.json'), JSON.stringify(observation, null, 2) + '\n', { mode: 0o600 });
    console.log(JSON.stringify(observation));
})().catch(error => {
    console.error(error.message);
    process.exitCode = 1;
});
