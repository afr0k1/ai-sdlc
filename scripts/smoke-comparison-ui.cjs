'use strict';

const assert = require('node:assert/strict');
const {chromium, request} = require('playwright');

const origin = new URL(process.env.DEVFLOW_UI_URL || 'http://127.0.0.1:18080');
const token = process.env.DEVFLOW_API_TOKEN;
const runId = process.env.DEVFLOW_COMPARISON_UI_RUN_ID;
assert(token && /^[A-Za-z0-9_-]{32,128}$/.test(token), 'Set the operator DEVFLOW_API_TOKEN');
assert(runId && /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(runId),
    'Set DEVFLOW_COMPARISON_UI_RUN_ID to the repaired fullstack run');
assert(origin.protocol === 'http:' && ['127.0.0.1', 'localhost', '[::1]'].includes(origin.hostname)
    && !origin.username && !origin.password && !origin.search && !origin.hash && origin.pathname === '/',
'DEVFLOW_UI_URL must be an HTTP loopback origin');

const runPath = `/api/runs/${runId}`;
const fixedIds = ['AC-3', 'AC-7', 'AC-8'];

async function read(api, path) {
    const response = await api.get(path);
    assert.equal(response.status(), 200, `GET ${path}`);
    return response.json();
}

async function main() {
    const api = await request.newContext({baseURL: origin.origin, extraHTTPHeaders: {Authorization: `Bearer ${token}`}});
    const browser = await chromium.launch({
        headless: true,
        ...(process.env.DEVFLOW_UI_CHROMIUM ? {executablePath: process.env.DEVFLOW_UI_CHROMIUM} : {}),
    });
    try {
        const original = await read(api, runPath);
        const evidence = await read(api, `${runPath}/evidence`);
        const comparison = await read(api, `${runPath}/repair-comparison?fromRevision=1`);
        assert.equal(original.id, runId);
        assert.equal(original.revision, 2);
        assert(['WAITING_REVIEW', 'SIMULATION_COMPLETE'].includes(original.status));
        assert.equal(evidence.contract.pilotCandidate.scope, 'FULLSTACK');
        assert.equal(evidence.contract.pilotCandidate.direction, 'ASC');
        assert.equal(evidence.contract.pilotCandidate.frontendRole, 'STATUS');
        assert.equal(evidence.report.passed, true);
        assert.equal(evidence.report.origin, 'CI_TOKEN');
        assert.equal(evidence.report.criteria.length, 9);
        assert(evidence.report.criteria.every(item => item.passed === true));
        assert.equal(comparison.runId, runId);
        assert.equal(comparison.scope, 'FULLSTACK');
        assert.equal(comparison.beforeRevision, 1);
        assert.equal(comparison.afterRevision, original.revision);
        assert.equal(comparison.beforePassedCount, 6);
        assert.equal(comparison.afterPassedCount, 9);
        assert.deepEqual(comparison.fixedCriterionIds.slice().sort(), fixedIds);
        assert.match(comparison.beforeCommit, /^(?:[a-f0-9]{40}|[a-f0-9]{64})$/);
        assert.notEqual(comparison.beforeCommit, comparison.afterCommit);
        assert.equal(comparison.afterCommit, evidence.contract.commit);
        assert.equal(comparison.afterCommit, evidence.report.commit);

        const page = await browser.newPage({baseURL: origin.origin, viewport: {width: 390, height: 844}});
        page.setDefaultTimeout(15_000);
        const writes = [];
        const errors = [];
        let tokenInUrl = false;
        page.on('request', event => {
            const url = new URL(event.url());
            if (event.url().includes(token)) tokenInUrl = true;
            if (url.pathname.startsWith('/api/') && !['GET', 'HEAD', 'OPTIONS'].includes(event.method())) {
                writes.push([event.method(), url.pathname]);
            }
        });
        page.on('pageerror', error => errors.push(error.message));
        await page.goto('/operator');
        await page.locator('#token').fill(token);
        await page.locator('#connect').click();
        await page.locator('#workspace').waitFor({state: 'visible'});
        await page.locator('#run-id').fill(runId);
        await page.locator('#open-run').click();
        await page.locator(`#run-status[data-status="${original.status}"]`).waitFor({state: 'visible'});

        const panel = page.locator('#comparison-panel');
        await panel.waitFor({state: 'visible'});
        assert.equal(await page.locator('#comparison-summary').innerText(), 'До: 6 из 9 · После: 9 из 9');
        const commits = page.locator('#comparison-commits li');
        assert.deepEqual(await commits.locator('strong').allTextContents(), ['Ревизия 1', 'Ревизия 2']);
        assert.deepEqual(await commits.locator('code').allTextContents(),
            [comparison.beforeCommit, comparison.afterCommit]);

        const links = page.locator('#comparison-criteria a');
        assert.deepEqual((await links.allTextContents()).sort(), fixedIds);
        for (const id of fixedIds) {
            const target = `evidence-criterion-${id}`;
            assert.equal(await links.filter({hasText: id}).getAttribute('href'), `#${target}`);
            const card = page.locator(`#evidence #${target}`);
            await card.waitFor({state: 'visible'});
            assert.match(await card.innerText(), /Пройден/);
            assert.doesNotMatch(await card.innerText(), /Не пройден/);
        }
        await Promise.all([
            page.waitForURL(url => url.hash === '#evidence-criterion-AC-3'),
            links.filter({hasText: 'AC-3'}).click(),
        ]);

        assert.match(await page.locator('#evidence').innerText(), /CI · критерии пройдены/);
        assert.equal(await panel.locator('button, form, input').count(), 0, 'Comparison must be read-only');

        await page.evaluate(() => document.fonts.ready.then(() => undefined));
        const layout = await page.evaluate(() => [
            window.innerWidth, document.documentElement.scrollWidth, document.body.scrollWidth,
            localStorage.length, sessionStorage.length,
        ]);
        assert.equal(layout[0], 390);
        assert(layout[1] <= 390 && layout[2] <= 390, `Horizontal overflow at 390px: ${layout}`);
        assert.deepEqual(layout.slice(3), [0, 0], 'Private state must not be stored in Web Storage');
        assert.equal(await page.locator('#token').inputValue(), '');
        assert(!tokenInUrl && !page.url().includes(token), 'Operator token must not appear in a URL');
        assert.deepEqual(writes, [], 'Opening repair comparison must not send mutating requests');
        assert.deepEqual(errors, [], 'Browser emitted no uncaught errors');
        assert.deepEqual(await read(api, runPath), original, 'The fixture run must remain unchanged');
        assert.deepEqual(await read(api, `${runPath}/evidence`), evidence, 'The current evidence must remain intact');
        console.log('Comparison UI smoke passed: 390px, read-only revision-to-revision evidence and three restored criteria.');
    } catch (error) {
        console.error(error);
        throw error;
    } finally {
        await browser.close();
        await api.dispose();
    }
}

main().catch(() => { process.exitCode = 1; });
