const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { execFileSync } = require('node:child_process');

const [candidate, state] = process.argv.slice(2).map(value => path.resolve(value));
const statePath = path.resolve(state);
const pending = JSON.parse(fs.readFileSync(path.join(statePath, 'pending-record.json'), 'utf8'));
const baseline = JSON.parse(fs.readFileSync(path.join(statePath, 'source-history-before.json'), 'utf8'));
const observation = JSON.parse(fs.readFileSync(path.join(statePath, 'upgrade-observation.json'), 'utf8'));
const transactionId = pending.publishedHistoryRecord.transactionId;
assert.match(transactionId, /^T[A-Za-z0-9]{32}$/);
assert.equal(observation.publishedTransactionId, transactionId);
const before = baseline.items.find(item => item.transactionId === transactionId);
assert.ok(before, 'The M0 API snapshot must include the synthetic historical publication.');

const runtimeJar = path.join(candidate, 'att-server/target/att-server-4.6.2/WEB-INF/lib/h2-2.2.224.jar');
const javaHome = process.env.JAVA_HOME;
assert.ok(javaHome, 'Set JAVA_HOME to Java 17 for the offline read-only H2 verification.');
assert.ok(fs.statSync(runtimeJar).isFile(), 'The packaged candidate must contain its version-matched H2 driver.');
const temp = fs.mkdtempSync(path.join(os.tmpdir(), 'att466-h2-readonly-'));
try {
    const source = path.join(__dirname, 'Att466H2ReadOnlyAuditProbe.java');
    const classes = path.join(temp, 'classes');
    fs.mkdirSync(classes);
    execFileSync(path.join(javaHome, 'bin/javac'), ['-d', classes, source], { stdio: 'pipe' });
    const row = JSON.parse(execFileSync(path.join(javaHome, 'bin/java'), [
        '-cp', classes + path.delimiter + runtimeJar,
        'Att466H2ReadOnlyAuditProbe',
        path.join(statePath, 'data/db/att-server'), transactionId,
    ], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }));
    const after = {
        transactionId: row.transactionId,
        action: row.action,
        outcome: row.outcome,
        beforeRevision: row.beforeRevision,
        afterRevision: row.afterRevision,
        beforeSnapshotId: row.beforeSnapshotId,
        afterSnapshotId: row.afterSnapshotId,
        changedResources: JSON.parse(row.resourcesJson),
    };
    const expected = {
        transactionId: before.transactionId,
        action: before.action,
        outcome: before.outcome,
        beforeRevision: before.beforeRevision,
        afterRevision: before.afterRevision,
        beforeSnapshotId: before.beforeSnapshotId,
        afterSnapshotId: before.afterSnapshotId,
        changedResources: before.changedResources,
    };
    assert.deepEqual(after, expected, 'The published source-history row must survive the candidate upgrade byte-for-byte at the record fields.');
    const output = {
        schema: 'att-466-upgrade-preservation/v1',
        historicalPublicationPreserved: true,
        historicalRecordIdentity: transactionId,
        historicalRecordFieldsStable: true,
        candidateHistoryRouteStatus: observation.candidateHistoryRouteStatus,
        candidateHistoryRouteCode: observation.candidateHistoryRouteCode,
        retiredMutationStatus: observation.retiredMutationStatus,
        retiredMutationCode: observation.retiredMutationCode,
        noUnintendedPublish: observation.noUnintendedPublish,
        pendingChangeSetId: pending.changeSetId,
        pendingContentSha256: pending.contentSha256,
        pendingDraftRetainedAcrossProcessUpgrade: false,
        pendingDraftRetentionReason: 'The M0 ChangeSetPublisher stores draft records in a process-local map; the candidate restart retires the draft API and has no persisted draft representation to retain.',
        noPendingFileInPublishedPackageRevisions: observation.noPendingFileInPublishedPackageRevisions,
    };
    assert.equal(output.candidateHistoryRouteStatus, 410);
    assert.equal(output.retiredMutationStatus, 410);
    fs.writeFileSync(path.join(statePath, 'upgrade-preservation.json'), JSON.stringify(output, null, 2) + '\n', { mode: 0o600 });
    console.log(JSON.stringify(output));
} finally {
    fs.rmSync(temp, { recursive: true, force: true });
}
