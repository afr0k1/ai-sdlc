'use strict';

const assert = require('node:assert/strict');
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
        const pageErrors = [];
        let leakedToRequestUrl = false;
        page.on('pageerror', error => pageErrors.push(error.message.split(token).join('[redacted]')));
        page.on('request', item => { if (item.url().includes(token)) leakedToRequestUrl = true; });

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
        await connect(page);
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

        const approved = await action(page, '#approve-requirements', 'Approve revision one');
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
        await noHorizontalOverflow(page);
        await page.locator('#disconnect').click();
        await page.locator('#workspace').waitFor({state: 'hidden'});
        await fieldsCleared(page);
        await storageAndUrlAreSafe(page);
        await noHorizontalOverflow(page);
        assert(!leakedToRequestUrl, 'Operator token must never appear in a browser request URL');
        assert.deepEqual(pageErrors, [], 'Browser emitted an uncaught page error');
        process.stdout.write('Operator UI smoke passed: real create, revision, review, reload, logout, and 390px layout.\n');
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
