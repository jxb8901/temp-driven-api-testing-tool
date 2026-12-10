const assert = require('node:assert/strict');
const { setTimeout: delay } = require('node:timers/promises');

async function operations(page, api, mode, report) {
    const identity = await page.evaluate(async url => {
        const response = await fetch(url);
        const body = await response.json();
        return { status: response.status, csrf: response.headers.get('X-ATT-CSRF') || body.csrfToken };
    }, api + '/auth/capabilities');
    assert.equal(identity.status, 200);
    if (mode === 'local') assert.ok(identity.csrf, 'The local Studio session must expose its mutation CSRF token');

    async function exchange(route, data) {
        return page.evaluate(async ({ url, input, csrf }) => {
            const options = input === undefined ? {} : {
                method: 'POST',
                headers: { 'Content-Type': 'application/json', ...(csrf ? { 'X-ATT-CSRF': csrf } : {}) },
                body: JSON.stringify(input),
            };
            const response = await fetch(url, options);
            const body = await response.json().catch(() => ({}));
            return {
                http: response.status, code: body.error?.code || body.code,
                requestId: body.requestId || body.error?.requestId || response.headers.get('X-Request-ID'),
                status: body.status, overallStatus: body.overallStatus, schemaVersion: body.schemaVersion,
                draftId: body.draftId, jobId: body.jobId, scheduleId: body.id,
                reportStatus: body.job?.status, jobIds: body.items?.map(item => item.jobId).filter(Boolean),
            };
        }, { url: api + route, input: data, csrf: identity.csrf });
    }

    async function checked(id, route, expected, data) {
        const result = await exchange(route, data);
        report({ id, ...result });
        assert.equal(result.http, expected, id + ' HTTP response');
        return result;
    }

    async function job(id, result) {
        assert.ok(result.jobId, id + ' admission must return a Job ID');
        const route = '/jobs/' + encodeURIComponent(result.jobId);
        const deadline = Date.now() + 45000;
        while (Date.now() < deadline) {
            const detail = await exchange(route);
            assert.equal(detail.http, 200, id + ' accepted Job lookup');
            if (!['QUEUED', 'RUNNING'].includes(detail.status)) {
                report({ id: id + '-JOB', ...detail });
                assert.equal(detail.status, 'PASS', id + ' Worker result');
                const payload = await checked(id + '-RESULT', route + '/result', 200);
                assert.equal(payload.reportStatus, 'PASS');
                return;
            }
            await delay(500);
        }
        assert.fail(id + ' Job did not reach terminal state within 45 seconds');
    }

    const packageId = 'default';
    const environment = 'SIT';
    const target = { type: 'template', id: 'LOCAL_SMOKE' };
    const before = await checked('VALIDATE-JOBS-BEFORE', '/jobs?limit=10', 200);
    const validation = await checked('VALIDATE-CFG', '/validation', 200, { command: 'validate', targetKind: 'config' });
    assert.equal(validation.schemaVersion, 'att-validation/v1');
    assert.equal(validation.overallStatus, 'PASS');
    const after = await checked('VALIDATE-JOBS-AFTER', '/jobs?limit=10', 200);
    assert.deepEqual(after.jobIds, before.jobIds, 'Standalone validation must leave the Jobs list unchanged');

    for (const type of ['run', 'debug']) {
        const draftInput = type === 'run' ? {
            schemaVersion: 'att-execution/v1', executionType: 'run', packageId, environment, target, input: {}, options: { debug: false },
        } : { packageId, target, input: {} };
        const draft = await checked(type.toUpperCase() + '-VALIDATE', '/drafts/' + type, 201, draftInput);
        assert.ok(draft.draftId);
        const accepted = await checked(type.toUpperCase() + '-ADMISSION', '/jobs/' + type, 202, { packageId, draftId: draft.draftId });
        await job(type.toUpperCase(), accepted);
    }

    const scenario = 'load/scenario.yaml';
    await job('LOAD', await checked('LOAD-ADMISSION', '/jobs/load', 202, { packageId, scenario, environment }));
    await checked('SCHEDULE-PREVIEW', '/load-schedules/preview', 200, { timezone: 'UTC', cron: '0 2 * * *' });
    const schedule = await checked('SCHEDULE-CREATE', '/load-schedules', 201, {
        name: 'Fixture Schedule', packageId, scenario, environment, timezone: 'UTC', cron: '0 2 * * *', maxConcurrentRuns: 1, enabled: false,
    });
    assert.ok(schedule.scheduleId);
    await job('SCHEDULE', await checked('SCHEDULE-TRIGGER', '/load-schedules/' + encodeURIComponent(schedule.scheduleId) + '/trigger', 202, {}));
}

module.exports = { operations };
