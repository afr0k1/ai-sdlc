'use strict';

const assert = require('node:assert/strict');
const {chromium} = require('playwright');

const origin = new URL(process.env.DEVFLOW_UI_URL || 'http://127.0.0.1:18080');
const token = process.env.DEVFLOW_API_TOKEN;
const processName = process.env.DEVFLOW_RAG_UI_PROCESS;
assert(token && /^[A-Za-z0-9_-]{32,128}$/.test(token), 'Set the operator DEVFLOW_API_TOKEN');
assert(processName, 'Set DEVFLOW_RAG_UI_PROCESS to a published requirements-capable template');
assert(origin.protocol === 'http:' && ['127.0.0.1', 'localhost', '[::1]'].includes(origin.hostname)
    && !origin.username && !origin.password && !origin.search && !origin.hash && origin.pathname === '/',
'DEVFLOW_UI_URL must be an HTTP loopback origin');

const unsupported = 'SMOKE_UNSUPPORTED: Фильтр заказов';
const supported = "SMOKE_SUPPORTED UI_COVERAGE: Фильтр заказов\nOnly show the customer's own orders. Sort orders by ID.";
const omitted = 'Sort orders by ID.';

async function post(page, selector, path, status, expectedFields) {
    const [response] = await Promise.all([
        page.waitForResponse(item =>
            new URL(item.url()).pathname === path && item.request().method() === 'POST'),
        page.locator(selector).click(),
    ]);
    assert.equal(response.status(), status, `POST ${path}`);
    const sent = response.request().postDataJSON();
    for (const [key, expected] of Object.entries(expectedFields)) {
        assert.equal(sent[key], expected, `POST ${path} sent wrong ${key}`);
    }
    return response.json();
}

function approvalBlocked(page) {
    return page.waitForFunction(() => {
        const button = document.querySelector('#approve-requirements');
        return button && (button.disabled || button.hidden);
    });
}

async function safeMobileState(page) {
    await page.evaluate(() => document.fonts.ready.then(() => undefined));
    const metrics = await page.evaluate(() => ({
        viewport: window.innerWidth,
        scroll: Math.max(document.documentElement.scrollWidth, document.body.scrollWidth),
        local: localStorage.length,
        session: sessionStorage.length,
    }));
    assert.equal(metrics.viewport, 390);
    assert(metrics.scroll <= metrics.viewport, `Horizontal overflow at 390px: ${metrics.scroll}px`);
    assert.equal(metrics.local, 0, 'No operator token or private state in localStorage');
    assert.equal(metrics.session, 0, 'No operator token or private state in sessionStorage');
    assert(!page.url().includes(token), 'Operator token must not appear in the page URL');
    assert.equal(await page.locator('#token').inputValue(), '', 'Connected token input must be cleared');
}

async function main() {
    const browser = await chromium.launch({
        headless: true,
        ...(process.env.DEVFLOW_UI_CHROMIUM ? {executablePath: process.env.DEVFLOW_UI_CHROMIUM} : {}),
    });
    try {
        const page = await browser.newPage({baseURL: origin.origin, viewport: {width: 390, height: 844}});
        page.setDefaultTimeout(15_000);
        const errors = [];
        page.on('pageerror', error => errors.push(error.message));
        await page.goto('/operator');
        await page.locator('#token').fill(token);
        await page.locator('#connect').click();
        await page.locator('#workspace').waitFor({state: 'visible'});
        await page.locator('#process').selectOption(processName);
        await page.locator('#request').fill(unsupported);
        await page.locator('#require-rag-draft').check();
        console.log('RAG UI smoke: create a gated run and reject the unsupported draft');
        const started = await post(page, '#start-run', '/api/runs', 201,
            {process: processName, request: unsupported, requirementsDraftRequired: true});
        assert.equal(started.status, 'WAITING_REQUIREMENTS');
        assert.equal(started.revision, 1);
        assert.equal(started.requirementsDraftRequired, true);
        assert(started.id, 'A run ID must be returned');
        await page.waitForFunction(id => document.querySelector('#run-id').value === id, started.id);
        const runPath = `/api/runs/${started.id}`;
        const draftPath = `${runPath}/requirements-draft`;
        const panel = page.locator('#requirements-panel');
        await panel.waitFor({state: 'visible'});
        await approvalBlocked(page);
        const unresolved = await post(page, '#prepare-requirements', draftPath, 200, {revision: 1});
        assert.equal(unresolved.revision, 1);
        assert.deepEqual(unresolved.spec.criteria, []);
        assert(unresolved.spec.questions.length > 0);
        const firstQuestion = unresolved.spec.questions[0];
        await page.locator('#requirements-questions').getByText(firstQuestion, {exact: false}).first()
            .waitFor({state: 'visible'});
        await approvalBlocked(page);
        await safeMobileState(page);

        console.log('RAG UI smoke: revise, generate supported criteria, and approve revision 2');
        const revisionSummary = page.locator('#revision-panel > summary');
        if (!(await page.locator('#revision-panel').evaluate(element => element.open))) {
            await revisionSummary.click();
        }
        await page.locator('#revise-request').fill(supported);
        const revised = await post(page, '#save-revision', `${runPath}/revisions`, 200,
            {revision: 1, request: supported});
        assert.equal(revised.revision, 2);
        assert.equal(revised.status, 'WAITING_REQUIREMENTS');
        await page.locator('#requirements-questions').getByText(firstQuestion, {exact: false}).first()
            .waitFor({state: 'hidden'});
        await approvalBlocked(page);
        const ready = await post(page, '#prepare-requirements', draftPath, 200, {revision: 2});
        assert.equal(ready.revision, 2);
        assert.deepEqual(ready.spec.questions, []);
        assert(ready.spec.criteria.some(item =>
            item.id === 'AC-1' && item.sourceIds.includes('orders/api') && item.sourceIds.includes('request')));
        await page.locator('#requirements-goal').filter({hasText: ready.spec.goal}).waitFor({state: 'visible'});
        const criteria = page.locator('#requirements-criteria');
        for (const text of ['AC-1', ready.spec.criteria[0].text, 'orders/api', 'request']) {
            await criteria.getByText(text, {exact: false}).first().waitFor({state: 'visible'});
        }
        const fragments = page.locator('#requirements-coverage li');
        const covered = fragments.filter({hasText: "Only show the customer's own orders."});
        await covered.getByText('Точное совпадение: AC-1', {exact: true}).waitFor({state: 'visible'});
        const uncovered = fragments.filter({hasText: omitted});
        await uncovered.getByText('Нет точного совпадения. Проверьте критерии.', {exact: true})
            .waitFor({state: 'visible'});
        const docsOnly = criteria.locator('li').filter({hasText: 'Profile language preference'});
        await docsOnly.getByText('Только из документов.', {exact: false}).waitFor({state: 'visible'});
        assert.equal(await criteria.locator('li').filter({hasText: 'Только из документов.'}).count(), 1);
        await safeMobileState(page);
        const approved = await post(page, '#approve-requirements', `${runPath}/decisions`, 200,
            {revision: 2, decision: 'APPROVE_REQUIREMENTS'});
        assert.equal(approved.id, started.id);
        assert.equal(approved.requirementsApprovedRevision, 2);
        assert.equal(approved.status, 'WAITING_REVIEW');
        await page.locator('#run-status[data-status="WAITING_REVIEW"]').waitFor({state: 'visible'});
        assert.deepEqual(errors, [], 'Browser emitted no uncaught errors');
        console.log('RAG UI smoke passed: revision-bound approval, citation rendering and safe 390px layout.');
    } catch (error) {
        console.error(error);
        throw error;
    } finally {
        await browser.close();
    }
}

main().catch(() => { process.exitCode = 1; });
