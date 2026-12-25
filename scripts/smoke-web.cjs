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
      await p.selectOption('#domain','ecommerce');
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
      await click('#pages button:text-is("数据")');
      await click('#detail th button');
      await p.locator('#detail input').first().fill('EU');
      if ((await p.locator('#detail table').first().locator('tr').count()) !== 2)
        throw Error('filter');
      const csv = p.waitForEvent('download');
      await click('#detail button:text-is("导出 CSV")');
      await csv;
      await click('#pages button:text-is("SQL")');
      await p.waitForSelector('#detail pre');
      await p.context().grantPermissions(['clipboard-read', 'clipboard-write']);
      await click('#detail button:text-is("复制 SQL")');
      await p.waitForFunction(
        async () =>
          (await navigator.clipboard.readText()) ===
          document.querySelector('#detail pre').textContent,
      );
      await click('#pages button:text-is("执行过程")');
      await p.waitForSelector('#detail li');
      if (width > 940) {
        const grip = await p.locator('#resize').boundingBox();
        const before = await p.locator('#results').boundingBox();
        await p.mouse.move(grip.x + 6, grip.y + 120);
        await p.mouse.down();
        await p.mouse.move(grip.x - 35, grip.y + 120);
        await p.mouse.up();
        if ((await p.locator('#results').boundingBox()).width <= before.width)
          throw Error('resize');
        await click('#expand');
        await p.waitForSelector('#results.full');
        await click('#expand');
      }
      await click('#dismiss');
      let runs = 0;
      p.on('request', (r) => {
        if (r.method() === 'POST' && r.url().endsWith('/api/runs')) runs++;
      });
      await p.fill('#goal', '换成折线图');
      await click('#submit');
      await p.waitForSelector('#answer .artifact:nth-of-type(2)');
      if (runs || (await p.isVisible('#results'))) throw Error('requery or reopened');
      await p.locator('#answer .artifact').last().click();
      await p.waitForSelector('#detail canvas');
      const png = p.waitForEvent('download');
      await click('#detail button:text-is("下载 PNG")');
      await png;
      await p.selectOption('#version', '0');
      await p.waitForSelector('#card0');
      await click('#dismiss');
      await p.fill('#goal', '<img src=x onerror=alert(1)> 统计 GMV');
      await click('#submit');
      await p.waitForFunction(
        () =>
          document.querySelector('#title').textContent.startsWith('<img') &&
          document.querySelector('#answer .artifact'),
      );
      await click('#answer .artifact');
      await p.waitForSelector('#card0');
      await p.waitForSelector('#past .artifact:nth-of-type(2)');
      if (width < 500) await click('#dismiss');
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
      await p
        .locator('#history .entry button:first-child')
        .filter({ hasText: '<img' })
        .first()
        .click();
      await p.waitForSelector('#answer .artifact');
      if (!(await p.isVisible('#results'))) await click('#answer .artifact');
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
      await click('#dismiss');
      if (width < 500) await click('#menu');
      else {
        await click('#fold');
        if ((await p.locator('#side').boundingBox()).width !== 56) throw Error('fold');
        await click('#fold');
      }
      await click('#identity');
      await click('#popup button:text-is("外观")');
      await p.selectOption('#popup select', 'dark');
      await p.waitForSelector('html[data-theme=dark]');
      await click('#popup button:text-is("分析偏好")');
      await p.locator('#popup select').first().selectOption('quick');
      await p.keyboard.press('Escape');
      await p.keyboard.press('Control+k');
      await p.fill('#popup input', 'GMV');
      await p.waitForSelector('#popup .entry');
      await p.keyboard.press('Escape');
      if (width < 500 && !(await p.isVisible('#side'))) await click('#menu');
      await p.locator('#history .entry button.active').click({ button: 'right' });
      await click('#popup button:text-is("重命名")');
      await p.fill('#popup input', '测试任务' + width);
      await click('#popup button:text-is("保存")');
      await p.waitForSelector('#history span:text-is("测试任务' + width + '")');
      await click('#history .entry button.active + button');
      await click('#popup button:text-is("置顶")');
      await p.waitForSelector('#history small:text-is("置顶")');
      await p.waitForSelector('#history .entry button.active + button');
      await p.screenshot({ path: 'target/sidebar' + width + '.png' });
      console.log('sidebar and preferences OK', width);
      await click('#fresh');
      await p.selectOption('#domain', 'general');
      await p.fill('#goal', '帮我写春节公告');
      await click('#submit');
      await p.waitForSelector('#answer p:text-matches("草稿")');
      if(await p.isVisible('#results')) throw Error('unexpected result panel');
      await p.fill('#goal','12*25');
      await click('#submit');
      await p.waitForSelector('#answer p:text-matches("300")');
      await p.waitForSelector('#past p:text-matches("草稿")');
      await shot('assistant');
      console.log('General drafting and computation OK',width);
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
