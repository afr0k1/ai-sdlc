'use strict';

const assert = require('node:assert/strict');
const {chromium} = require('playwright');

const url = new URL(process.env.DEVFLOW_UI_URL);
assert(url.protocol === 'http:' && url.hostname === '127.0.0.1' && url.port && url.pathname === '/'
    && !url.search && !url.hash && !url.username && !url.password);

async function main() {
    const browser = await chromium.launch({
        headless: true,
        ...(process.env.DEVFLOW_UI_CHROMIUM ? {executablePath: process.env.DEVFLOW_UI_CHROMIUM} : {}),
    });
    try {
        const page = await browser.newPage({viewport: {width: 390, height: 850}});
        const sent = page.waitForRequest(item => new URL(item.url()).pathname === '/api/templates');
        await page.goto(new URL('/operator', url).href);
        const headers = await (await sent).allHeaders();
        assert.equal(headers.authorization, undefined);
        assert.equal(headers['x-devflow-local'], '1');
        await page.locator('#workspace').waitFor({state: 'visible', timeout: 15000});
        assert.equal(await page.locator('#login').isVisible(), false);
        assert.equal(await page.locator('#session-state').textContent(), 'Локальный режим');
        await page.locator('#process').selectOption('local-db-smoke');
        assert.equal(await page.locator('#require-rag-draft').isDisabled(), true);
        assert.match(await page.locator('#require-rag-hint').textContent(), /RAG не настроен/);
        await page.locator('#request').fill('Локальный тест работы без токена и без RAG');
        const result = page.waitForResponse(item =>
            new URL(item.url()).pathname === '/api/runs' && item.request().method() === 'POST');
        await page.locator('#start-run').click();
        const started = await result;
        assert.equal(started.status(), 201);
        assert.equal((await started.json()).status, 'WAITING_REQUIREMENTS');
        const sizes = await page.evaluate(() => [document.documentElement.scrollWidth, window.innerWidth]);
        assert(sizes[0] <= sizes[1], 'No horizontal overflow in local mode');
        console.log('Local browser smoke passed: automatic panel connection and write without a bearer token.');
        if (process.env.DEVFLOW_AUTH_SCREENSHOT) {
            await page.locator('#workspace[aria-busy="false"]').waitFor({state: 'visible'});
            await page.evaluate(() => window.scrollTo(0, 0));
            await page.screenshot({path: process.env.DEVFLOW_AUTH_SCREENSHOT});
        }
        await page.locator('#workspace[aria-busy="false"]').waitFor({state: 'visible'});
        await page.route('**/api/runs', route => route.fulfill({status: 400}), {times: 1});
        await page.locator('#request').fill('Проверка сообщения об ошибке запуска');
        await page.locator('#start-run').click();
        await page.locator('#start-notice[data-kind="error"]').waitFor({state: 'visible'});
    } finally {
        await browser.close();
    }
}

main().catch(error => { console.error(error); process.exitCode = 1; });
