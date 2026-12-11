const assert = require('node:assert/strict');
const { setTimeout: delay } = require('node:timers/promises');

async function operations(page, api, mode, report) {
    const scheduleName = process.env.ATT_466_ASSERT_CANDIDATE === '1'
        ? 'ATT466 Upgrade Candidate Schedule' : 'Fixture Schedule';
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
                archiveStatus: body.archiveStatus, archiveItemsCount: body.archiveItemsCount,
                primaryReports: body.primaryReports?.map(({ path, name, size, report }) => ({ path, name, size, report })),
                loadReportV2State: body.loadReportV2?.state,
                draftId: body.draftId, jobId: body.jobId, scheduleId: body.id,
                reportStatus: body.job?.status,
                items: body.items?.map(({ jobId, id, resourceId, name, logicalId, path, category, size }) => ({ jobId, id, resourceId, name, logicalId, path, category, size })),
                jobIds: body.items?.map(item => item.jobId).filter(Boolean),
                scheduleIds: body.items?.map(item => item.id).filter(Boolean),
                executionJobIds: body.items?.map(item => item.jobId).filter(Boolean),
                diagnostics: body.diagnostics?.map(item => ({ code: item.code, summary: item.summary, requestId: item.requestId })),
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
                if (id === 'LOAD') {
                    let artifacts = await exchange(route + '/artifacts?limit=100');
                    const deadline = Date.now() + 30000;
                    while (artifacts.http === 200 && artifacts.archiveStatus
                        && !['READY', 'FAILED'].includes(artifacts.archiveStatus) && Date.now() < deadline) {
                        await delay(500);
                        artifacts = await exchange(route + '/artifacts?limit=100');
                    }
                    report({ id: 'LOAD-REPORT-ARTIFACTS', ...artifacts });
                    assert.equal(artifacts.http, 200, 'Short LOAD artifacts must remain readable');
                    assert.equal(artifacts.archiveStatus, 'READY', 'Short LOAD report/artifact archive must become ready');
                    assert.ok((artifacts.primaryReports || []).length > 0, 'Short LOAD must retain a primary report artifact');
                    const artifactStatus = await checked('LOAD-ARTIFACT-STATUS', route + '/artifacts/status', 200);
                    report({ id: 'LOAD-REPORT-V2-STATUS', state: artifactStatus.loadReportV2State });
                }
                return { jobId: result.jobId, status: detail.status };
            }
            await delay(500);
        }
        assert.fail(id + ' Job did not reach terminal state within 45 seconds');
    }

    const packageId = 'default';
    const environment = 'SIT';
    const target = { type: 'template', id: 'LOCAL_SMOKE' };
    const templates = await checked('VALIDATE-TARGET-CATALOG', '/packages/' + packageId + '/resources?type=template&limit=100', 200);
    const template = templates.items?.find(item => item.name === 'LOCAL_SMOKE');
    assert.ok(template?.resourceId, 'The ordinary role must read the fixture Template resource ID');
    await checked('HEALTH', '/health', 200);
    await checked('MONITORING-SAFE', '/monitoring', 200);
    await checked('VALIDATION-HISTORY', '/validations/summary', 200);
    const scheduleHistoryBefore = await checked('SCHEDULE-HISTORY-BEFORE', '/load-schedules', 200);
    const before = await checked('VALIDATE-JOBS-BEFORE', '/jobs?limit=10', 200);
    const requirePriorData = process.env.ATT_466_REQUIRE_PRIOR_DATA === '1';
    let priorJobId;
    let priorScheduleId;
    if (requirePriorData) {
        assert.ok(before.jobIds?.length >= 4, 'The upgraded H2 store must retain its prior Jobs');
        assert.ok(scheduleHistoryBefore.scheduleIds?.length >= 1, 'The upgraded H2 store must retain a prior Schedule');
        priorJobId = before.jobIds[0];
        priorScheduleId = scheduleHistoryBefore.scheduleIds[0];
        report({ id: 'PRIOR-DATA-PRESENT', priorJobIds: before.jobIds, priorScheduleIds: scheduleHistoryBefore.scheduleIds });
        const priorJob = await checked('PRIOR-JOB-DETAIL', '/jobs/' + encodeURIComponent(priorJobId), 200);
        assert.equal(priorJob.status, 'PASS');
        const priorResult = await checked('PRIOR-JOB-RESULT', '/jobs/' + encodeURIComponent(priorJobId) + '/result', 200);
        assert.equal(priorResult.reportStatus, 'PASS');
        await checked('PRIOR-JOB-ARTIFACT-STATUS', '/jobs/' + encodeURIComponent(priorJobId) + '/artifacts/status', 200);
        await checked('PRIOR-SCHEDULE-DETAIL', '/load-schedules/' + encodeURIComponent(priorScheduleId), 200);
        const priorScheduleRuns = await checked('PRIOR-SCHEDULE-HISTORY', '/load-schedules/' + encodeURIComponent(priorScheduleId) + '/executions?limit=10', 200);
        assert.ok(priorScheduleRuns.executionJobIds?.some(jobId => before.jobIds.includes(jobId)), 'The prior Schedule must retain its occurrence link');
    }
    const validation = await checked('VALIDATE-CFG', '/validation', 200, { command: 'validate', targetKind: 'config' });
    assert.equal(validation.schemaVersion, 'att-validation/v1');
    assert.equal(validation.overallStatus, 'PASS');
    const packageValidation = await checked('VALIDATE-PACKAGE', '/validation', 200, { command: 'validate', targetKind: 'package', packageId });
    assert.equal(packageValidation.overallStatus, 'PASS');
    const templateValidation = await checked('VALIDATE-TEMPLATE', '/validation', 200, {
        command: 'validate', targetKind: 'template', packageId, target: template.resourceId, environment,
    });
    assert.equal(templateValidation.overallStatus, 'PASS');
    const afterValidate = await checked('VALIDATE-JOBS-AFTER', '/jobs?limit=10', 200);
    assert.deepEqual(afterValidate.jobIds, before.jobIds, 'Standalone validation must leave the Jobs list unchanged');

    const completedJobs = {};
    for (const type of ['run', 'debug']) {
        const draftInput = type === 'run' ? {
            schemaVersion: 'att-execution/v1', executionType: 'run', packageId, environment, target, input: {}, options: { debug: false },
        } : { packageId, target, input: {} };
        const draft = await checked(type.toUpperCase() + '-VALIDATE', '/drafts/' + type, 201, draftInput);
        assert.ok(draft.draftId);
        const accepted = await checked(type.toUpperCase() + '-ADMISSION', '/jobs/' + type, 202, { packageId, draftId: draft.draftId });
        completedJobs[type] = await job(type.toUpperCase(), accepted);
    }

    const scenario = 'load/scenario.yaml';
    completedJobs.load = await job('LOAD', await checked('LOAD-ADMISSION', '/jobs/load', 202, { packageId, scenario, environment }));
    await checked('SCHEDULE-PREVIEW', '/load-schedules/preview', 200, { timezone: 'UTC', cron: '0 2 * * *' });
    const schedule = await checked('SCHEDULE-CREATE', '/load-schedules', 201, {
        name: scheduleName, packageId, scenario, environment, timezone: 'UTC', cron: '0 2 * * *', maxConcurrentRuns: 1, enabled: false,
    });
    assert.ok(schedule.scheduleId);
    completedJobs.schedule = await job('SCHEDULE', await checked('SCHEDULE-TRIGGER', '/load-schedules/' + encodeURIComponent(schedule.scheduleId) + '/trigger', 202, {}));
    const scheduleHistory = await checked('SCHEDULE-HISTORY-AFTER', '/load-schedules/' + encodeURIComponent(schedule.scheduleId) + '/executions?limit=10', 200);
    assert.ok(scheduleHistory.executionJobIds?.includes(completedJobs.schedule.jobId), 'The schedule occurrence must remain in safe history');
    const listedSchedules = await checked('SCHEDULE-LIST', '/load-schedules', 200);
    assert.ok(listedSchedules.scheduleIds?.includes(schedule.scheduleId), 'The created Schedule must remain readable');
    const jobsFinal = await checked('JOBS-HISTORY', '/jobs?limit=10', 200);
    for (const result of Object.values(completedJobs)) assert.ok(jobsFinal.jobIds?.includes(result.jobId), result.jobId + ' must remain in safe Jobs history');
    if (requirePriorData) {
        for (const jobId of before.jobIds) assert.ok(jobsFinal.jobIds?.includes(jobId), jobId + ' must survive the candidate code upgrade');
        for (const scheduleId of scheduleHistoryBefore.scheduleIds) assert.ok(listedSchedules.scheduleIds?.includes(scheduleId), scheduleId + ' must survive the candidate code upgrade');
        report({ id: 'PRIOR-DATA-PRESERVED', priorJobIds: before.jobIds, priorScheduleIds: scheduleHistoryBefore.scheduleIds });
    }
    return { runJobId: completedJobs.run.jobId, jobIds: Object.values(completedJobs).map(item => item.jobId), scheduleId: schedule.scheduleId, priorJobId };
}

module.exports = { operations };
