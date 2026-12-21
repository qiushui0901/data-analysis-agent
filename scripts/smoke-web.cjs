const { chromium } = require('playwright-core'),
  { spawn } = require('node:child_process');
const password = crypto.randomUUID();
const server = spawn('bash', ['scripts/run-boot.sh', '--server.port=0'], {
  env: {
    ...process.env,
    SPRING_APPLICATION_JSON: JSON.stringify({
      agent: {
        model: 'mock',
        accounts: [{ name: 'demo', tenant: 'test', password }],
      },
      spring: { datasource: { url: 'jdbc:h2:mem:web;DB_CLOSE_ON_EXIT=FALSE' } },
    }),
  },
});
const timeout = setTimeout(() => {
  server.kill();
  process.exitCode = 1;
}, 30000);
server.once('exit', () => {
  if (!ready) {
    clearTimeout(timeout);
    process.exitCode = 1;
  }
});
let ready = false;
server.stdout.on('data', (d) => {
  const m = /Tomcat started on port (\d+)/.exec(String(d));
  if (m) {
    ready = true;
    clearTimeout(timeout);
    test(m[1]);
  }
});
server.stderr.pipe(process.stderr);
async function test(port) {
  let browser;
  try {
    browser = await chromium.launch({ channel: 'chrome', headless: true });
    for (const width of [1366, 390]) {
      const p = await browser.newPage({
        viewport: { width, height: 850 },
        hasTouch: width < 500,
        reducedMotion: width < 500 ? 'reduce' : 'no-preference',
      });
      p.setDefaultTimeout(9500);
      p.on('pageerror', (e) => console.error(e.message));
      // Hold EOF after the first two real events for the running-state screenshot.
      await p.addInitScript(() => {
        const original = window.fetch;
        let hold = true;
        window.fetch = async (...args) => {
          const response = await original(...args);
          if (hold && String(args[0]).endsWith('/events')) {
            hold = false;
            return new Response(
              response.body.pipeThrough(
                new TransformStream({
                  flush() {
                    return new Promise((resolve) => (window.releaseEvents = resolve));
                  },
                }),
              ),
              { headers: response.headers },
            );
          }
          return response;
        };
      });
      await p.goto('http://127.0.0.1:' + port);
      const click = (s) => p.locator(s).first().click(),
        shot = (s) => p.screenshot({ path: 'target/' + s + width + '.png' });
      await shot('login');
      await p.fill('#user', 'demo');
      await p.fill('#password', password);
      await click('#login button');
      let cut = false,
        resumed = false;
      await p.route('**/events', async (route) => {
        if (!cut) {
          cut = true;
          const response = await route.fetch();
          const body =
            (await response.text())
              .split(/\r?\n\r?\n/)
              .slice(0, 2)
              .join('\n\n') + '\n\n';
          await route.fulfill({ response, body });
          return;
        }
        if (route.request().headers()['last-event-id'] === '2') resumed = true;
        return route.continue();
      });
      await p.waitForSelector('#example');
      await shot('empty');
      await click('#example');
      await click('#submit');
      await p.mouse.move(2, 2);
      await p.waitForFunction(
        () => window.releaseEvents && document.querySelectorAll('#phases div').length === 2,
      );
      await p.waitForTimeout(300);
      await shot('running');
      await p.evaluate(() => window.releaseEvents());
      await p.waitForSelector('#card0');
      await p.waitForSelector('nav button.active', { state: 'attached' });
      if (
        (await p.innerText('#report .total b')) !== '$1,640' ||
        (await p.innerText('#report .total span')) !== '-30.21%'
      )
        throw Error('metric');
      await shot('result');
      await p.screenshot({
        path: 'target/full' + width + '.png',
        fullPage: true,
      });
      if (!resumed) throw Error('cursor missing');
      console.log('SSE resumed from 2');
      console.log(width, (await p.innerText('article')).slice(0, 520));
      if (await p.evaluate(() => document.documentElement.scrollWidth > innerWidth))
        throw Error('overflow');

      if (width < 500) await p.locator('#report .pair').first().tap();
      else await p.locator('#report .pair').first().press('Enter');
      await p.waitForSelector('#report .delta:visible');
      await p.locator('#report .pair').first().press('Escape');
      for (const pair of await p.locator('#report .pair').all()) {
        if (width < 500) await pair.tap();
        else await pair.hover();
        if (
          await pair.evaluate((el) => {
            const tip = el.querySelector('.delta').getBoundingClientRect();
            if (!tip.width) throw Error('missing tooltip');
            return [...el.querySelectorAll('b')].some((b) => {
              const rect = b.getBoundingClientRect();
              return rect.bottom > tip.top && rect.top < tip.bottom;
            });
          })
        )
          throw Error('label overlap');
      }
      await p.waitForTimeout(240);
      await shot('evidence');
      await click('.ref');
      await click('#card0 summary');
      await shot('drill');
      await p.fill('#goal', '<img src=x onerror=alert(1)>');
      await click('#submit');
      await p.waitForFunction(
        () =>
          document.querySelector('#title').textContent.startsWith('<img') &&
          document.querySelector('#card0'),
      );
      if (await p.locator('img').count()) throw Error('html');
      await click(width < 500 ? '#reset' : '#fresh');
      await p.selectOption('#domain', 'saas');
      await p.fill('#goal', '[clarify] MRR');
      await click('#submit');
      await p.waitForFunction(() => document.querySelector('#submit').textContent === '提交补充');
      if (width < 500) {
        await click('#cancel');
        await p.waitForFunction(() => document.querySelector('#state').textContent === '已取消');
      } else {
        await p.fill('#goal', '十一月与十二月');
        await click('#submit');
        await p.waitForSelector('#card0');
        await p.mouse.move(2, 2);
        await p.waitForFunction(() =>
          document.querySelector('nav button.active time')?.textContent.includes('已完成'),
        );
        await shot('saas');
      }
      if (width < 500) await click('#menu');
      await p.locator('nav button').last().click();
      await p.waitForSelector('#card0');
      console.log(
        'history restored',
        width,
        await p.evaluate(() => [
          document.fonts.check('16px "PingFang SC"'),
          localStorage.length,
          sessionStorage.length,
        ]),
      );
      await p.close();
    }
  } catch (e) {
    console.error(e);
    process.exitCode = 1;
  } finally {
    server.kill();
    await browser?.close();
  }
}
