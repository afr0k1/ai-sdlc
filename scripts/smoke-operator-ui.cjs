'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const {randomUUID} = require('node:crypto');
const {setTimeout: delay} = require('node:timers/promises');
const {chromium, request} = require('playwright');

const origin = new URL(process.env.DEVFLOW_UI_URL || 'http://127.0.0.1:18080');
const token = process.env.DEVFLOW_API_TOKEN;
const uuid = /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i;

assert(token && /^[A-Za-z0-9_-]{32,128}$/.test(token), 'Set the operator DEVFLOW_API_TOKEN');
assert(origin.protocol === 'http:' && ['127.0.0.1', 'localhost', '[::1]'].includes(origin.hostname)
    && !origin.username && !origin.password && !origin.search && !origin.hash && origin.pathname === '/',
'DEVFLOW_UI_URL must be an HTTP loopback origin');
const baseURL = origin.origin;

async function json(response, expected, description) {
    assert.equal(response.status(), expected, description);
    return response.json();
}

async function action(page, selector, description, expected = 200) {
    const [response] = await Promise.all([
        page.waitForResponse(item =>
            /\/api\//.test(new URL(item.url()).pathname) && item.request().method() === 'POST'),
        page.locator(selector).click(),
    ]);
    return json(response, expected, description);
}

function status(page, code) {
    return page.locator(`#run-status[data-status="${code}"]`).waitFor({state: 'visible'});
}

async function storageAndUrlAreSafe(page) {
    const storage = await page.evaluate(() => [localStorage.length, sessionStorage.length]);
    assert.deepEqual(storage, [0, 0], 'Session token or private state must not be stored in Web Storage');
    assert(!page.url().includes(token), 'Operator token must not appear in the page URL');
}

async function fieldsCleared(page) {
    for (const id of ['token', 'request', 'run-id', 'revise-request']) {
        assert((await page.locator(`#${id}`).inputValue()) === '', `#${id} must be empty after session ends`);
    }
    assert(!(await page.locator('#run-status').getAttribute('data-status')), 'Run status must be cleared');
}

async function connect(page) {
    await page.locator('#token').fill(token);
    await page.locator('#connect').click();
    await page.locator('#workspace').waitFor({state: 'visible'});
    assert((await page.locator('#token').inputValue()) === '', 'Connected token input must be cleared');
    await storageAndUrlAreSafe(page);
}

async function verifyAutonomousProgress(page, api) {
    const folder = process.env.DEVFLOW_UI_PROGRESS_DIR;
    if (!folder) return;
    const endpoint = '/api/autonomous-runs';
    const unauthenticated = await request.newContext({baseURL});
    try {
        assert.equal((await unauthenticated.get(endpoint)).status(), 401);
    } finally {
        await unauthenticated.dispose();
    }
    await page.locator('#autonomous-notice').filter({hasText: 'Пока нет запусков.'}).waitFor({state: 'visible'});
    await fs.mkdir(folder, {recursive: true});
    const id = randomUUID();
    const file = path.join(folder, id + '.json');
    const base = {id, baseCommit: 'a'.repeat(40), target: 'examples/order-filter/src/OrderFilter.java',
        updatedAt: new Date().toISOString(), status: 'checking_baseline', baseline: '',
        currentAttempt: 0, maxAttempts: 3, attempts: [], privateField: 'do-not-serve-raw-fields'};
    async function record(state) {
        const temporary = file + '.tmp';
        await fs.writeFile(temporary, JSON.stringify(state));
        await fs.rename(temporary, file);
    }
    try {
        await record(base);
        const row = page.locator('#autonomous-runs > li').filter({hasText: id.slice(0, 8)});
        await row.getByText('Проверяем исходный код', {exact: true}).waitFor({state: 'visible'});
        const response = await api.get(endpoint);
        assert.equal(response.status(), 200);
        assert.equal(response.headers()['cache-control'], 'no-store');
        assert.equal((await response.json())[0].privateField, undefined);
        const generating = {...base, status: 'generating', baseline: 'test_failed', currentAttempt: 2,
            attempts: [{number: 1, status: 'compile_failed'}], updatedAt: new Date().toISOString()};
        await record(generating);
        await row.getByText('Модель пишет код', {exact: true}).waitFor({state: 'visible'});
        await row.getByText('Ошибка компиляции', {exact: true}).waitFor({state: 'visible'});
        await row.getByText('Попытка 2 из 3', {exact: false}).waitFor({state: 'visible'});
        await record({...generating, status: 'ready_for_review',
            attempts: [...generating.attempts, {number: 2, status: 'passed'}]});
        await row.getByText('Патч готов к ревью', {exact: true}).waitFor({state: 'visible'});
        await row.getByText('Код не публиковался автоматически.', {exact: false}).waitFor({state: 'visible'});
        const desktop = page.viewportSize();
        await page.setViewportSize({width: 390, height: 850});
        await noHorizontalOverflow(page);
        if (process.env.DEVFLOW_AUTONOMOUS_SCREENSHOT) {
            await page.locator('#autonomous-panel').screenshot({path: process.env.DEVFLOW_AUTONOMOUS_SCREENSHOT});
        }
        await page.setViewportSize(desktop);
    } finally {
        await fs.rm(file, {force: true});
    }
}

async function waitForJob(api, id, revision) {
    for (let attempt = 0; attempt < 30; attempt++) {
        const job = await json(await api.get(`/api/runs/${id}/jobs`), 200, 'Review job should be queued');
        assert.equal(job.revision, revision, 'Review job must belong to the current revision');
        if (job.status === 'SUCCEEDED') return;
        assert.notEqual(job.status, 'FAILED', 'Review preparation must not fail');
        await delay(500);
    }
    assert.fail('Review preparation did not finish in time');
}

async function noHorizontalOverflow(page) {
    const metrics = await page.evaluate(async () => {
        await document.fonts.ready;
        return [window.innerWidth, document.documentElement.scrollWidth, document.body.scrollWidth];
    });
    const [viewport, documentWidth, bodyWidth] = metrics;
    assert.equal(viewport, 390, 'The mobile check must run at 390 CSS pixels');
    assert(documentWidth <= viewport && bodyWidth <= viewport,
        `Horizontal overflow at 390px (document ${documentWidth}, body ${bodyWidth})`);
}

async function templateRequest(page, selector, versionsPath, method, expected, description) {
    const [response] = await Promise.all([
        page.waitForResponse(item =>
            new URL(item.url()).pathname === versionsPath && item.request().method() === method),
        page.locator(selector).click(),
    ]);
    if (expected >= 400) {
        // The application intentionally discards error response bodies. Chromium may never
        // finish a network-body read for a response the page has already discarded.
        assert.equal(response.status(), expected, description);
        return;
    }
    return json(response, expected, description);
}

function templateVersionText(page, selector, version) {
    return page.waitForFunction(({selector, version}) =>
        document.querySelector(selector)?.textContent.trim() === `v${version}`, {selector, version});
}

async function verifyTemplateEditor(page, api, processName, originalId, steps) {
    const versionsPath = `/api/templates/${processName}/versions`;
    const initial = await templateRequest(page, '#open-template-editor', versionsPath, 'GET', 200,
        'Open the editor and load template history');
    assert.deepEqual(initial.map(entry => entry.version), [1]);
    await page.locator('#template-editor').waitFor({state: 'visible'});
    await templateVersionText(page, '#template-base-version', 1);
    await templateVersionText(page, '#template-proposed-version', 2);
    const uxCheck = page.locator('#template-ux-check');
    assert.equal(await uxCheck.isChecked(), false);
    await uxCheck.check();
    await page.locator('#template-step-preview [data-step="UX_CHECK"]').waitFor({state: 'visible'});

    const published = await templateRequest(page, '#publish-template', versionsPath, 'POST', 201,
        'Publish the named Feature template v2 with UX check');
    assert.equal(published.process, processName);
    assert.equal(published.version, 2);
    assert.deepEqual(published.steps, ['REQUIREMENTS_APPROVAL', 'PLAN', 'IMPLEMENT', 'UX_CHECK', 'CI', 'REVIEW']);
    await templateVersionText(page, '#template-current-version', 2);

    const pinned = await json(await api.get(`/api/runs/${originalId}`), 200, 'Existing run keeps its pinned template');
    assert.equal(pinned.version, 1);
    assert.equal(pinned.status, 'WAITING_REQUIREMENTS');
    await page.locator('#process').selectOption(processName);
    await page.locator('#request').fill('Review the interface for the current customer orders');
    const startedOnV2 = await action(page, '#start-run', 'New browser run uses published v2', 201);
    assert.notEqual(startedOnV2.id, originalId);
    assert.equal(startedOnV2.version, 2);
    await page.waitForFunction(id => document.querySelector('#run-id').value === id, startedOnV2.id);
    await status(page, 'WAITING_REQUIREMENTS');
    const reviewedV2 = await action(page, '#approve-requirements', 'Execute the new v2 UX step after requirements approval');
    assert.equal(reviewedV2.id, startedOnV2.id);
    assert.equal(reviewedV2.version, 2);
    assert(reviewedV2.executed.includes('UX_CHECK'), 'V2 must execute the newly published UX step');
    await status(page, 'WAITING_REVIEW');

    const v2History = await templateRequest(page, '#reload-template-editor', versionsPath, 'GET', 200,
        'Reload the editor to prepare a draft based on v2');
    assert.deepEqual(v2History.map(entry => entry.version), [2, 1]);
    await templateVersionText(page, '#template-base-version', 2);
    assert.equal(await uxCheck.isChecked(), true);
    await uxCheck.uncheck();
    await page.locator('#template-step-preview [data-step="UX_CHECK"]').waitFor({state: 'hidden'});

    const publishedByOtherClient = await json(await api.post(versionsPath, {data: {baseVersion: 2, steps}}), 201,
        'A separate client publishes v3 after the editor loaded v2');
    assert.equal(publishedByOtherClient.version, 3);
    await templateRequest(page, '#publish-template', versionsPath, 'POST', 409,
        'A stale UI draft must receive a version conflict rather than publish v4');
    const warning = page.locator('#template-editor-notice');
    await warning.waitFor({state: 'visible'});
    assert((await warning.innerText()).trim(), 'The conflict warning must remain visible until reload');
    assert(await page.locator('#publish-template').isDisabled(), 'The stale publish button must be disabled');
    assert.equal(await uxCheck.isChecked(), false, 'A conflict must preserve the stale draft');
    await templateVersionText(page, '#template-base-version', 2);
    const latest = await json(await api.get(versionsPath), 200, 'Check published versions after the conflict');
    assert.deepEqual(latest.map(entry => entry.version), [3, 2, 1], 'The stale submission must not create v4');

    await templateRequest(page, '#reload-template-editor', versionsPath, 'GET', 200,
        'Refresh after a conflict only when the operator asks');
    await templateVersionText(page, '#template-base-version', 3);
    await page.locator('#run-id').fill(originalId);
    await page.locator('#open-run').click();
    await status(page, 'WAITING_REQUIREMENTS');
}

async function main() {
    const api = await request.newContext({baseURL, extraHTTPHeaders: {Authorization: `Bearer ${token}`}});
    const anonymous = await request.newContext({baseURL});
    const browser = await chromium.launch({
        headless: true,
        ...(process.env.DEVFLOW_UI_CHROMIUM ? {executablePath: process.env.DEVFLOW_UI_CHROMIUM} : {}),
    });
    try {
        const processName = `feature-ui-${randomUUID()}`;
        const steps = ['REQUIREMENTS_APPROVAL', 'PLAN', 'IMPLEMENT', 'CI', 'REVIEW'];
        await json(await api.post('/api/templates', {data: {process: processName, version: 1, steps}}), 201,
            'Seed a separate Feature template for the browser test');
        const page = await browser.newPage({baseURL, viewport: {width: 1200, height: 900}});
        page.setDefaultTimeout(15_000);
        const pageErrors = [];
        let leakedToRequestUrl = false;
        page.on('pageerror', error => pageErrors.push(error.message.split(token).join('[redacted]')));
        page.on('request', item => { if (item.url().includes(token)) leakedToRequestUrl = true; });

        console.log('Operator smoke: open the console');
        const screen = await page.goto('/operator');
        assert.equal(screen.status(), 200, 'The sign-in shell should be public');
        const policy = screen.headers()['content-security-policy'] || '';
        assert(policy.includes("frame-ancestors 'none'") && !policy.includes('unsafe-inline'),
            'The operator shell requires an anti-framing, no-inline CSP');
        assert.equal((await anonymous.get('/api/runs')).status(), 401,
            'The public sign-in shell must not make the run list public');
        await page.locator('#workspace').waitFor({state: 'hidden'});
        await page.locator('#token').fill(`not-authorized-${randomUUID()}`);
        await page.locator('#connect').click();
        await page.locator('#notice').waitFor({state: 'visible'});
        await page.locator('#workspace').waitFor({state: 'hidden'});
        assert((await page.locator('#token').inputValue()) === '', 'Rejected token input must be cleared');
        await page.waitForFunction(() => document.querySelector('#notice').textContent.includes('не подтверждена сервером'));
        await connect(page);
        await verifyAutonomousProgress(page, api);
        console.log('Operator smoke: create a v1 run');
        await page.locator('#process').selectOption(processName);
        await page.locator('#request').fill('Display only the current customer orders');
        const started = await action(page, '#start-run', 'Create the run from the browser', 201);
        const id = started.id;
        assert(typeof id === 'string' && uuid.test(id), 'Create must return a real run ID');
        assert.equal(started.revision, 1);
        assert.equal(started.evidenceRequired, false, 'Run the browser smoke against the simulation-only pilot');
        assert.equal((await anonymous.get(`/api/runs/${id}`)).status(), 401,
            'The public sign-in shell must not make private run data public');
        await status(page, 'WAITING_REQUIREMENTS');
        assert.equal(await page.locator('#run-id').inputValue(), id, 'Opening a newly created run should fill its ID');

        console.log('Operator smoke: publish v2 and reject a stale second draft');
        await verifyTemplateEditor(page, api, processName, id, steps);
        console.log('Operator smoke: approve and revise the pinned v1 run');

        const approved = await action(page, '#approve-requirements', 'Approve revision one');
        assert.equal(approved.id, id, 'Continue the original run after publishing new templates');
        assert.equal(approved.version, 1);
        assert(!approved.executed.includes('UX_CHECK'), 'V1 must not execute a step introduced in v2');
        assert.equal(approved.requirementsApprovedRevision, 1);
        await status(page, 'WAITING_REVIEW');

        const revisedText = 'Display current customer orders with totals';
        await page.locator('#revision-panel > summary').click();
        await page.locator('#revise-request').fill(revisedText);
        const revised = await action(page, '#save-revision', 'Save the revised requirements');
        assert.equal(revised.revision, 2);
        assert.equal(revised.request, revisedText);
        assert.equal(revised.requirementsApprovedRevision, null, 'Editing must clear the old approval');
        await status(page, 'WAITING_REQUIREMENTS');
        await storageAndUrlAreSafe(page);

        console.log('Operator smoke: reload the session and finish the pinned run');
        await page.reload();
        await page.locator('#workspace').waitFor({state: 'hidden'});
        await fieldsCleared(page);
        await storageAndUrlAreSafe(page);
        await connect(page);
        await page.locator('#run-id').fill(id);
        await page.locator('#open-run').click();
        await status(page, 'WAITING_REQUIREMENTS');
        assert.equal(await page.locator('#revise-request').inputValue(), revisedText,
            'The actual server must persist the revised request across a page reload');

        const approvedAgain = await action(page, '#approve-requirements', 'Approve revision two');
        assert.equal(approvedAgain.requirementsApprovedRevision, 2);
        await status(page, 'WAITING_REVIEW');
        await waitForJob(api, id, 2);
        await page.locator('#reload').click();
        const reviewed = await action(page, '#approve-review', 'Approve the completed simulation');
        assert.equal(reviewed.reviewApprovedRevision, 2);
        await status(page, 'SIMULATION_COMPLETE');

        await page.setViewportSize({width: 390, height: 844});
        console.log('Operator smoke: confirm, inspect and disable a project rule');
        await page.locator('#memory-load').click();
        await page.locator('#memory-content').waitFor({state: 'visible'});
        const ruleText = 'Use the Gradle wrapper <example> ' + randomUUID();
        await page.locator('#memory-guidance').fill(ruleText);
        await page.locator('#memory-source').fill('Browser operator decision');
        const rule = await action(page, '#memory-save', 'Confirm a project rule from the browser', 201);
        const row = page.locator('#memory-list li').filter({hasText: ruleText});
        await row.waitFor({state: 'visible'});
        assert.equal(await row.locator('example').count(), 0, 'Rule markup must be displayed as plain text');
        await row.getByRole('button', {name: 'Изменить'}).click();
        await page.locator('#memory-enabled').uncheck();
        const disabled = await action(page, '#memory-save', 'Disable the rule through the browser');
        assert.equal(disabled.id, rule.id);
        assert.equal(disabled.version, 2);
        assert.equal(disabled.enabled, false);
        await row.getByText('Выключено', {exact: false}).waitFor({state: 'visible'});
        await row.getByRole('button', {name: 'История'}).click();
        await page.locator('#memory-history li').filter({hasText: 'v1 · активно'}).waitFor({state: 'visible'});
        await page.locator('#memory-history li').filter({hasText: 'v2 · выключено'}).waitFor({state: 'visible'});
        await noHorizontalOverflow(page);
        await page.locator('#disconnect').click();
        await page.locator('#workspace').waitFor({state: 'hidden'});
        await fieldsCleared(page);
        await storageAndUrlAreSafe(page);
        await noHorizontalOverflow(page);
        assert(!leakedToRequestUrl, 'Operator token must never appear in a browser request URL');
        assert.deepEqual(pageErrors, [], 'Browser emitted an uncaught page error');
        process.stdout.write('Operator UI smoke passed: versioned template editor, stale publication, pinned runs, review, project memory, logout, and 390px layout.\n');
    } finally {
        await browser.close();
        await api.dispose();
        await anonymous.dispose();
    }
}

main().catch(error => {
    console.error(String(error.stack || error).split(token).join('[redacted]'));
    process.exitCode = 1;
});
