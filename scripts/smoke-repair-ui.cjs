'use strict';

const assert = require('node:assert/strict');
const {chromium, request} = require('playwright');

const origin = new URL(process.env.DEVFLOW_UI_URL || 'http://127.0.0.1:18080');
const token = process.env.DEVFLOW_API_TOKEN;
const runId = process.env.DEVFLOW_REPAIR_UI_RUN_ID;
assert(token && /^[A-Za-z0-9_-]{32,128}$/.test(token), 'Set the operator DEVFLOW_API_TOKEN');
assert(runId && /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(runId),
    'Set DEVFLOW_REPAIR_UI_RUN_ID to the failed fullstack run');
assert(origin.protocol === 'http:' && ['127.0.0.1', 'localhost', '[::1]'].includes(origin.hostname)
    && !origin.username && !origin.password && !origin.search && !origin.hash && origin.pathname === '/',
'DEVFLOW_UI_URL must be an HTTP loopback origin');

const runPath = `/api/runs/${runId}`;
const failedIds = ['AC-3', 'AC-7', 'AC-8'];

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
        assert.equal(original.id, runId);
        assert.equal(original.revision, 1);
        assert.equal(original.status, 'WAITING_REVIEW');
        assert.equal(evidence.contract.pilotCandidate.scope, 'FULLSTACK');
        assert.equal(evidence.contract.pilotCandidate.direction, 'DESC');
        assert.equal(evidence.contract.pilotCandidate.frontendRole, 'ALERT');
        assert.equal(evidence.report.passed, false);
        assert.deepEqual(evidence.report.criteria.filter(item => !item.passed).map(item => item.id).sort(), failedIds);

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
        await page.locator('#run-status[data-status="WAITING_REVIEW"]').waitFor({state: 'visible'});

        const panel = page.locator('#repair-panel');
        await panel.waitFor({state: 'visible'});
        const context = page.locator('#repair-context');
        assert.match(await context.innerText(), /Ревизия 1\b/);
        assert.equal(await context.locator('code').innerText(), evidence.contract.commit);
        const choices = page.locator('#repair-changes li');
        assert.deepEqual(await choices.locator('strong').allTextContents(),
            ['Сортировка заказов', 'Роль пустого состояния']);
        assert.deepEqual(await choices.locator('code').allTextContents(), ['DESC → ASC', 'ALERT → STATUS']);

        const links = page.locator('#repair-criteria a');
        assert.deepEqual(await links.allTextContents(), failedIds);
        for (const [index, id] of failedIds.entries()) {
            const target = `evidence-criterion-${id}`;
            assert.equal(await links.nth(index).getAttribute('href'), `#${target}`);
            const card = page.locator(`#evidence #${target}`);
            await card.waitFor({state: 'visible'});
            assert.match(await card.innerText(), /Не пройден/);
        }
        await links.first().click();
        assert.equal(new URL(page.url()).hash, '#evidence-criterion-AC-3');

        assert.match(await page.locator('#evidence').innerText(), /CI · критерии не пройдены/);
        assert(await page.locator('#approve-review').isDisabled(), 'Failed evidence must block review approval');
        assert.equal(await panel.locator('button, form, input').count(), 0, 'Repair suggestion must be read-only');
        assert.match(await panel.innerText(), /Изменения не применены/);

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
        assert.deepEqual(writes, [], 'Opening repair guidance must not send mutating requests');
        assert.deepEqual(errors, [], 'Browser emitted no uncaught errors');
        assert.deepEqual(await read(api, runPath), original, 'The fixture run must remain unchanged');
        assert.deepEqual(await read(api, `${runPath}/evidence`), evidence, 'The failed evidence must remain intact');
        console.log('Repair UI smoke passed: 390px, read-only ASC/STATUS guidance linked to three failed criteria.');
    } catch (error) {
        console.error(error);
        throw error;
    } finally {
        await browser.close();
        await api.dispose();
    }
}

main().catch(() => { process.exitCode = 1; });
