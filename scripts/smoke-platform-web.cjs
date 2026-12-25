const { chromium } = require('playwright-core'),
  { spawn } = require('node:child_process');
const crypto = require('node:crypto');

const password = crypto.randomUUID();
const server = spawn('bash', ['scripts/run-boot.sh', '--server.port=0'], {
  env: {
    ...process.env,
    SPRING_APPLICATION_JSON: JSON.stringify({
      agent: {
        model: 'mock',
        accounts: [{ name: 'demo', tenant: 'test', password }],
      },
      spring: { datasource: { url: 'jdbc:h2:mem:platweb;DB_CLOSE_ON_EXIT=FALSE' } },
    }),
  },
});

const timeout = setTimeout(() => {
  server.kill();
  process.exitCode = 1;
}, 45000);

let ready = false;
server.once('exit', () => {
  if (!ready) {
    clearTimeout(timeout);
    process.exitCode = 1;
  }
});

server.stdout.on('data', (d) => {
  const m = /Tomcat started on port (\d+)/.exec(String(d));
  if (m) {
    ready = true;
    clearTimeout(timeout);
    run(m[1]);
  }
});
server.stderr.pipe(process.stderr);

async function checkNoOverflow(page, label) {
  const info = await page.evaluate(() => ({
    sw: document.documentElement.scrollWidth,
    iw: window.innerWidth,
  }));
  if (info.sw > info.iw + 1) {
    throw new Error(`Horizontal overflow on ${label}: scrollWidth=${info.sw} > innerWidth=${info.iw}`);
  }
}

async function openTab(page, view, width) {
  if (width < 940) {
    await page.locator('#menu').click();
    await page.waitForSelector('#side.open');
    await page.locator(`#side .plat-tab[data-view="${view}"]`).click();
  } else {
    await page.locator(`#top-nav .plat-tab[data-view="${view}"]`).click();
  }
  await page.waitForSelector(`#view-${view}:not([hidden])`);
  await page.waitForTimeout(250);
  await checkNoOverflow(page, `${view}@${width}`);
}

async function run(port) {
  let browser;
  const pageErrors = [];
  const consoleErrors = [];
  const serverErrors = [];
  try {
    browser = await chromium.launch({ channel: 'chrome', headless: true });

    // ==================== 1366px Desktop Full Workflow ====================
    const page = await browser.newPage({ viewport: { width: 1366, height: 900 } });
    page.setDefaultTimeout(15000);
    page.on('pageerror', (e) => pageErrors.push('1366:' + e.message));
    page.on('console', (m) => {
      if (m.type() === 'error') consoleErrors.push('1366:' + m.text());
    });
    page.on('response', (r) => {
      if (r.status() >= 400) serverErrors.push(`1366:${r.status()} ${r.url()}`);
    });

    await page.goto('http://127.0.0.1:' + port);
    await page.fill('#user', 'demo');
    await page.fill('#password', password);
    await page.click('#login button');
    await page.waitForSelector('#example');
    await checkNoOverflow(page, 'workbench-empty@1366');

    // 1. Data Sources & Semantic Center
    await openTab(page, 'datasources', 1366);
    await page.getByRole('button', { name: '+ 上传多表 CSV' }).click();
    await page.getByRole('button', { name: '一键导入 4 表新零售演示 CSV' }).click();
    await page.waitForSelector('.sem-item');
    await page.waitForTimeout(200);
    const dsText = await page.innerText('#view-datasources');
    if (!dsText.includes('表 4') || !dsText.includes('业务指标') || !dsText.includes('表关联关系')) {
      throw new Error('Auto DB understanding content missing');
    }
    await page.getByRole('button', { name: '一键确认全部候选语义' }).click();
    await page.waitForFunction(() => document.querySelector('#view-datasources').innerText.includes('待确认 0'));
    await page.screenshot({ path: 'target/platform-ds-1366.png', fullPage: false });
    console.log('1366 Data Sources & Semantic Center OK');

    // Analyze newly uploaded CSV datasource on Workbench
    await page.locator('#view-datasources .item-card.is-selected button', { hasText: '去工作台分析' }).click();
    await page.waitForSelector('#view-workbench:not([hidden])');
    await page.fill('#goal', '统计当前数据集各维度销售额与记录数');
    await page.click('#submit');
    await page.getByText("确认只读查询", {exact:true}).click();
    await page.waitForSelector('#card0');
    await checkNoOverflow(page, 'workbench-csv-result@1366');
    console.log('1366 Workbench analysis on dynamic CSV datasource OK');

    await page.click('#dismiss');
    // 2. Model Management Center
    await openTab(page, 'models', 1366);
    await page.getByRole('button', { name: '+ 添加模型配置' }).click();
    const secretKey = 'sk-browser-test-secret-1234567890';
    await page.locator('#view-models input[placeholder*="GPT-4o"]').fill('测试模型 UI-GPT');
    await page.locator('#view-models input[placeholder="gpt-4o-mini"]').fill('gpt-4o-mini');
    await page.locator('#view-models input[type="password"]').fill(secretKey);
    await page.getByRole('button', { name: '创建模型' }).click();
    await page.waitForFunction(() => document.querySelector('#view-models').innerText.includes('测试模型 UI-GPT'));
    const modelsText = await page.innerText('#view-models');
    if (modelsText.includes(secretKey)) throw new Error('Plaintext API key leaked to DOM!');
    if (!modelsText.includes('****')) throw new Error('Masked API key missing');
    await page.screenshot({ path: 'target/platform-models-1366.png', fullPage: false });
    console.log('1366 Model Management Center OK');

    // 3. Agent Trace & Feedback Center
    await openTab(page, 'traces', 1366);
    await page.waitForSelector('.trace-node');
    const traceText = await page.innerText('#view-traces');
    if (!traceText.includes('意图识别') || !traceText.includes('SQL 执行')) {
      throw new Error('Trace timeline nodes missing');
    }
    await page.getByRole('button', { name: '评价 / 提交纠错' }).click();
    await page.locator('#view-traces textarea').fill('口径纠偏：所有渠道统计统一过滤已退款订单');
    await page.getByRole('button', { name: '提交反馈' }).click();
    await page.waitForFunction(() => document.querySelector('#view-traces').innerText.includes('已关联的用户反馈与纠错经验'));
    await page.screenshot({ path: 'target/platform-trace-1366.png', fullPage: false });
    console.log('1366 Agent Trace & Feedback Center OK');

    // 4. Benchmark Evaluation Center
    await openTab(page, 'benchmarks', 1366);
    await page.getByRole('button', { name: '运行 100 题标准评测' }).click();
    await page.waitForFunction(() => document.querySelector('#view-benchmarks').innerText.includes('100/100'));
    const benchText = await page.innerText('#view-benchmarks');
    if (!benchText.includes('8 类评测场景通过率分布') || !benchText.includes('基础指标查询')) {
      throw new Error('Benchmark breakdown missing');
    }
    await page.screenshot({ path: 'target/platform-bench-1366.png', fullPage: false });
    console.log('1366 Benchmark Center OK');
    await page.close();

    // ==================== 390px Mobile All 5 Views Layout Check ====================
    const mobile = await browser.newPage({ viewport: { width: 390, height: 844 }, hasTouch: true });
    mobile.setDefaultTimeout(15000);
    mobile.on('pageerror', (e) => pageErrors.push('390:' + e.message));
    mobile.on('console', (m) => {
      if (m.type() === 'error') consoleErrors.push('390:' + m.text());
    });
    mobile.on('response', (r) => {
      if (r.status() >= 400) serverErrors.push(`390:${r.status()} ${r.url()}`);
    });

    await mobile.goto('http://127.0.0.1:' + port);
    await mobile.fill('#user', 'demo');
    await mobile.fill('#password', password);
    await mobile.click('#login button');
    await mobile.waitForSelector('#example');
    await checkNoOverflow(mobile, 'workbench@390');

    for (const v of ['datasources', 'models', 'traces', 'benchmarks']) {
      await openTab(mobile, v, 390);
      await mobile.screenshot({ path: `target/platform-${v}-390.png`, fullPage: false });
    }
    console.log('390px Mobile All 5 Views Overflow-Free OK');
    await mobile.close();

    if (pageErrors.length || consoleErrors.length || serverErrors.length) {
      throw new Error(
        `Errors detected: pageErrors=${JSON.stringify(pageErrors)} consoleErrors=${JSON.stringify(consoleErrors)} serverErrors=${JSON.stringify(serverErrors)}`,
      );
    }
    console.log('ALL PLATFORM WEB E2E CHECKS PASSED (1366px + 390px, 0 errors, 0 overflow)');
  } catch (e) {
    console.error(e);
    process.exitCode = 1;
  } finally {
    server.kill();
    await browser?.close();
  }
}
