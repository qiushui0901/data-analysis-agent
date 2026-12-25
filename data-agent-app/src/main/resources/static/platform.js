'use strict';
(() => {
  const $ = (id) => document.getElementById(id);
  const el = (parent, tag, text = '', cls = '') => {
    const node = document.createElement(tag);
    if (cls) node.className = cls;
    if (text !== undefined && text !== null && text !== '') node.textContent = String(text);
    if (parent) parent.append(node);
    return node;
  };

  function lgBtn(parent, label, { tone = 'light', type = 'button', cls = '', radius = '12' } = {}) {
    const host = document.createElement('lg-button');
    host.setAttribute('tone', tone);
    host.setAttribute('type', type);
    host.setAttribute('radius', radius);
    host.setAttribute('backdrop', '#lg-ambient');
    if (cls) host.setAttribute('button-class', cls);
    host.textContent = label;
    if (parent) parent.append(host);
    return host.button || host.querySelector('button') || host;
  }

  function setLgBtnText(btn, text) {
    if (!btn) return;
    const labelEl = btn.querySelector?.('.lg-button__label');
    if (labelEl) labelEl.textContent = text;
    else btn.textContent = text;
  }

  const fmtNum = (v) =>
    v == null || Number.isNaN(Number(v)) ? '—' : window.DataAgentBridge.number.format(Number(v));
  const fmtPct = (v) => (v == null || Number.isNaN(Number(v)) ? '—' : Number(v).toFixed(1) + '%');
  const fmtUsd = (v) => (v == null || Number.isNaN(Number(v)) ? '$0.0000' : '$' + Number(v).toFixed(4));

  const VIEWS = ['workbench', 'datasources', 'knowledge', 'files', 'models', 'capabilities', 'traces', 'benchmarks'];
  const VIEW_TITLES = {
    workbench: '分析工作台',
    datasources: '数据源与业务语义中心',
    knowledge: '知识库',
    files: '文件',
    models: '模型管理中心',
    capabilities: '能力扩展中心（Tools / Skills / MCP）',
    traces: 'Agent 运行轨迹 Trace',
    benchmarks: 'Agent 评测中心',
  };

  const ROLE_LABELS = {
    planning: '规划与多步推理 (Planning / Replan)',
    sql: 'SQL 生成与自动修复 (SQL)',
    review: '跨模型独立复核 (Review)',
    classification: '意图识别与澄清 (Classification)',
  };

  const NODE_LABELS = {
    INTENT: '意图识别',
    SEMANTIC_RETRIEVE: '语义与经验检索',
    PLAN: '初始规划',
    REPLAN: '动态调整计划',
    SQL_EXEC: 'SQL 执行',
    ATTRIBUTION: '归因分析',
    REVIEW: '独立复核',
    CLARIFY: '澄清追问',
    REPORT: '生成报告',
    ERROR: '异常错误',
  };

  const state = {
    activeView: 'workbench',
    datasources: [],
    selectedDsId: null,
    selectedDsDetail: null,
    dsFormMode: null, // 'jdbc' | 'csv' | null
    editingSemId: null,
    models: [],
    roles: [],
    usage: null,
    editingModel: null,
    showModelForm: false,
    traces: [],
    selectedTraceId: null,
    selectedTraceDetail: null,
    benchRuns: [],
    selectedBench: null,
    benchFilterCat: 'ALL',
    benchFilterPass: 'ALL',
    capOverview: null,
    capTab: 'skills',
    showMcpForm: false,
    mcpInvokeResult: null,
    kbBases: [],
    kbDocs: [],
    selectedKbId: '',
    kbQuery: '',
    kbHits: [],
    filesTab: 'uploaded',
    uploadedFiles: [],
    artifactFiles: [],
  };

  async function req(url, opts = {}) {
    const auth = window.DataAgentBridge.getAuth();
    const headers = { Authorization: auth, 'X-Requested-With': 'XMLHttpRequest', ...(opts.headers || {}) };
    let body = opts.body;
    if (body && !(body instanceof FormData) && typeof body !== 'string') {
      headers['Content-Type'] = 'application/json';
      body = JSON.stringify(body);
    }
    const r = await fetch(url, {
      method: opts.method || 'GET',
      headers,
      body,
      credentials: 'omit',
      cache: 'no-store',
    });
    if (r.status === 204) return null;
    const text = await r.text();
    let data = null;
    try {
      data = text ? JSON.parse(text) : null;
    } catch {
      data = { raw: text };
    }
    if (!r.ok) {
      throw new Error(data?.error || data?.message || '请求失败 (HTTP ' + r.status + ')');
    }
    return data;
  }

  function showToast(msg, isError = false) {
    if (window.DataAgentBridge?.notify) {
      window.DataAgentBridge.notify(msg, isError);
    } else if (isError) {
      window.DataAgentBridge.warn(new Error(msg));
    }
  }

  function switchView(view) {
    state.activeView = view;
    for (const v of VIEWS) {
      const node = $('view-' + v);
      if (node) node.hidden = v !== view;
    }
    const ctrl = $('workbench-controls');
    if (ctrl) ctrl.hidden = view !== 'workbench';
    const titleEl = $('view-title');
    if (titleEl) titleEl.textContent = VIEW_TITLES[view] || '分析工作台';

    document.querySelectorAll('.plat-tab').forEach((btn) => {
      const active = btn.dataset.view === view;
      btn.classList.toggle('is-active', active);
      btn.setAttribute('aria-selected', String(active));
      if (active) btn.setAttribute('aria-current', 'page');
      else btn.removeAttribute('aria-current');
    });

    const topNav = $('top-nav');
    const idx = VIEWS.indexOf(view);
    if (topNav && idx >= 0 && typeof topNav.setCurrent === 'function') {
      topNav.setCurrent(idx);
    }

    $('side')?.classList.remove('open');
    if (view === 'datasources') loadDataSources().catch((e) => showToast(e.message, true));
    if (view === 'knowledge') loadKnowledge().catch((e) => showToast(e.message, true));
    if (view === 'files') loadFiles().catch((e) => showToast(e.message, true));
    if (view === 'models') loadModels().catch((e) => showToast(e.message, true));
    if (view === 'capabilities') loadCapabilities().catch((e) => showToast(e.message, true));
    if (view === 'traces') loadTraces().catch((e) => showToast(e.message, true));
    if (view === 'benchmarks') loadBenchmarks().catch((e) => showToast(e.message, true));
    requestAnimationFrame(() => window.LiquidGlass?.refreshSurfaces?.());
  }

  document.querySelectorAll('.plat-tab').forEach((btn) => {
    btn.addEventListener('click', () => switchView(btn.dataset.view));
  });

  // ==================== Report Actions (Trace + Feedback/RSI) ====================
  function attachReportActions(root, runObj) {
    const bar = el(root, 'div', '', 'report-toolbar');
    const traceBtn = el(bar, 'button', '查看运行轨迹 Trace', 'btn-outline btn-sm');
    traceBtn.type = 'button';
    traceBtn.onclick = () => {
      state.selectedTraceId = runObj.runId;
      switchView('traces');
    };
    const fbBtn = el(bar, 'button', '评价 / 提交纠错反馈', 'btn-outline btn-sm');
    fbBtn.type = 'button';
    const xlsxBtn = el(bar, 'button', '导出 Excel', 'btn-outline btn-sm');
    xlsxBtn.type = 'button';
    xlsxBtn.onclick = () => exportArtifact(runObj.runId, 'xlsx');
    const fbHost = el(root, 'div');
    fbBtn.onclick = () => {
      if (fbHost.childElementCount) {
        fbHost.replaceChildren();
        return;
      }
      renderInlineFeedbackForm(fbHost, runObj.runId, () => {
        fbHost.replaceChildren();
        showToast('反馈与纠错经验已保存，后续分析将自动参考该口径');
      });
    };
  }

  function renderInlineFeedbackForm(container, runId, onDone) {
    container.replaceChildren();
    const form = el(container, 'form', '', 'pv-form');
    const head = el(
      form,
      'div',
      '对本次分析进行评价或提交口径纠错（纠错规则将自动写入经验库并在后续分析生效）',
    );
    head.className = 'pv-sub';
    const grid = el(form, 'div', '', 'form-grid');

    const fRating = el(grid, 'label', '评价类型', 'pv-field');
    const sRating = el(fRating, 'select');
    [
      ['CORRECTION', '口径纠错 / 规则补充 (写入经验库)'],
      ['POSITIVE', '结果准确 (好评)'],
      ['NEGATIVE', '结果有误 (差评并记录改进)'],
    ].forEach(([v, l]) => {
      const o = el(sRating, 'option', l);
      o.value = v;
    });

    const fTarget = el(grid, 'label', '针对结论或指标（选填）', 'pv-field');
    const iTarget = el(fTarget, 'input');
    iTarget.placeholder = '例如：GMV 核心销售额 / short_video 渠道归因';

    const fText = el(form, 'label', '纠错内容或业务规则说明', 'pv-field');
    const tText = el(fText, 'textarea');
    tText.required = true;
    tText.placeholder = '例如：统计 GMV 时需排除测试订单和已退款订单，按 PAID 状态统计。';

    const actions = el(form, 'div', '', 'pv-actions');
    const sub = lgBtn(actions, '提交反馈', { tone: 'tinted', type: 'submit', cls: 'primary btn-sm' });
    const cancel = el(actions, 'button', '取消', 'btn-outline btn-sm');
    cancel.type = 'button';
    cancel.onclick = () => container.replaceChildren();

    form.onsubmit = async (e) => {
      e.preventDefault();
      sub.disabled = true;
      try {
        await req('/api/runs/' + encodeURIComponent(runId) + '/feedback', {
          method: 'POST',
          body: {
            rating: sRating.value,
            targetConclusion: iTarget.value.trim(),
            correctionText: tText.value.trim(),
          },
        });
        if (onDone) onDone();
      } catch (err) {
        showToast(err.message, true);
      } finally {
        sub.disabled = false;
      }
    };
  }

  // ==================== 1. Data Sources & Semantic Layer Center ====================
  async function loadDataSources(keepSelected = true) {
    const list = await req('/api/datasources');
    state.datasources = list || [];
    window.DataAgentBridge.setDomainOptions(state.datasources);
    if (
      !keepSelected ||
      (state.selectedDsId && !state.datasources.some((d) => d.datasourceId === state.selectedDsId))
    ) {
      state.selectedDsId = null;
      state.selectedDsDetail = null;
    }
    if (state.activeView === 'datasources') renderDataSources();
  }

  async function selectDataSource(dsId) {
    state.selectedDsId = dsId;
    state.editingSemId = null;
    state.selectedDsDetail = await req('/api/datasources/' + encodeURIComponent(dsId) + '/semantic');
    renderDataSources();
  }

  function renderDataSources() {
    const root = $('view-datasources');
    root.replaceChildren();

    const head = el(root, 'div', '', 'pv-head');
    const left = el(head, 'div');
    el(left, 'h1', '数据源与业务语义中心');
    el(
      left,
      'p',
      '管理 MySQL / PostgreSQL / 多表 CSV 只读数据源，并完成自动库表理解与业务语义确认。',
      'pv-sub',
    );

    const actions = el(head, 'div', '', 'pv-actions');
    const addJdbcBtn = lgBtn(actions, '+ 连接 MySQL / PostgreSQL', { tone: 'light', cls: 'lg-act-btn' });
    addJdbcBtn.onclick = () => {
      state.dsFormMode = state.dsFormMode === 'jdbc' ? null : 'jdbc';
      renderDataSources();
    };
    const addCsvBtn = lgBtn(actions, '+ 上传多表 CSV', { tone: 'tinted', cls: 'primary lg-act-btn' });
    addCsvBtn.onclick = () => {
      state.dsFormMode = state.dsFormMode === 'csv' ? null : 'csv';
      renderDataSources();
    };

    if (state.dsFormMode === 'jdbc') renderJdbcForm(root);
    if (state.dsFormMode === 'csv') renderCsvForm(root);

    // Cards grid
    const grid = el(root, 'div', '', 'pv-grid');
    if (!state.datasources.length) {
      el(grid, 'div', '暂无数据源，请点击右上角添加。', 'pv-empty');
    } else {
      for (const ds of state.datasources) {
        const card = el(
          grid,
          'div',
          '',
          'item-card' + (ds.datasourceId === state.selectedDsId ? ' is-selected' : ''),
        );
        const top = el(card, 'div', '', 'item-top');
        const tWrap = el(top, 'div');
        el(tWrap, 'div', ds.name, 'item-title');
        const meta = el(tWrap, 'div', '', 'item-meta');
        el(meta, 'span', ds.sourceType, 'pill pill-blue');
        if (ds.builtin) el(meta, 'span', '内置示例', 'pill');
        el(
          top,
          'span',
          ds.status === 'CONNECTED' ? '已连接' : ds.status,
          ds.status === 'CONNECTED' ? 'pill pill-ok' : 'pill pill-err',
        );

        const stats = el(card, 'div', '', 'item-meta');
        el(stats, 'span', '表 ' + fmtNum(ds.tableCount));
        el(stats, 'span', '字段 ' + fmtNum(ds.columnCount));
        el(stats, 'span', '行 ' + fmtNum(ds.rowCount));
        if (ds.fileCount > 0) el(stats, 'span', '文件 ' + fmtNum(ds.fileCount));
        if (ds.host) el(stats, 'span', ds.host + ':' + (ds.port || '') + '/' + (ds.databaseName || ''));

        const btns = el(card, 'div', '', 'pv-actions');
        const analyzeBtn = el(btns, 'button', '去工作台分析', 'btn-outline btn-sm');
        analyzeBtn.type = 'button';
        analyzeBtn.onclick = () => {
          $('domain').value = ds.datasourceId;
          $('domain').onchange();
          switchView('workbench');
          window.DataAgentBridge.clearRun();
          $('domain').value = ds.datasourceId;
          $('domain').onchange();
        };

        if (!ds.builtin) {
          const semBtn = el(btns, 'button', '库表理解与语义层', 'primary btn-sm');
          semBtn.type = 'button';
          semBtn.onclick = () => selectDataSource(ds.datasourceId).catch((e) => showToast(e.message, true));

          const refBtn = el(btns, 'button', '刷新', 'btn-outline btn-sm');
          refBtn.type = 'button';
          refBtn.onclick = async () => {
            try {
              const updated = await req(
                '/api/datasources/' + encodeURIComponent(ds.datasourceId) + '/refresh',
                { method: 'POST', body: {} },
              );
              state.selectedDsId = ds.datasourceId;
              state.selectedDsDetail = updated;
              await loadDataSources(true);
              showToast('已完成元数据刷新与语义更新');
            } catch (err) {
              showToast(err.message, true);
            }
          };

          const delBtn = el(btns, 'button', '删除', 'btn-danger btn-sm');
          delBtn.type = 'button';
          delBtn.onclick = async () => {
            try {
              await req('/api/datasources/' + encodeURIComponent(ds.datasourceId), { method: 'DELETE' });
              if (state.selectedDsId === ds.datasourceId) {
                state.selectedDsId = null;
                state.selectedDsDetail = null;
              }
              await loadDataSources(true);
              showToast('已删除数据源');
            } catch (err) {
              showToast(err.message, true);
            }
          };
        }
      }
    }

    if (state.selectedDsDetail) {
      renderSemanticInspector(root, state.selectedDsDetail);
    }
    requestAnimationFrame(() => window.LiquidGlass?.refreshSurfaces?.());
  }

  function renderJdbcForm(root) {
    const form = el(root, 'form', '', 'pv-form');
    el(form, 'h2', '连接 MySQL / PostgreSQL 只读数据源');
    el(
      form,
      'p',
      '系统强制启用只读事务模式、SQL 白名单校验、查询超时与返回行数上限保护，数据库密码加密存储。',
      'pv-sub',
    );

    const grid = el(form, 'div', '', 'form-grid');
    const mkInput = (label, placeholder, type = 'text', def = '') => {
      const wrap = el(grid, 'label', label, 'pv-field');
      const inp = el(wrap, 'input');
      inp.type = type;
      inp.placeholder = placeholder;
      inp.value = def;
      return inp;
    };
    const iName = mkInput('数据源名称', '例如：生产只读业务库');
    iName.required = true;

    const fType = el(grid, 'label', '数据库类型', 'pv-field');
    const sType = el(fType, 'select');
    [
      ['MYSQL', 'MySQL (只读)'],
      ['POSTGRESQL', 'PostgreSQL (只读)'],
    ].forEach(([v, l]) => {
      const o = el(sType, 'option', l);
      o.value = v;
    });

    const iHost = mkInput('主机地址 (Host)', '127.0.0.1', 'text', '127.0.0.1');
    const iPort = mkInput('端口 (Port)', '3306 / 5432', 'number', '3306');
    const iDb = mkInput('数据库名 (Database)', 'analytics');
    const iUser = mkInput('只读账号', 'readonly_user');
    const iPass = mkInput('密码（加密存储，仅写入）', '••••••••', 'password');

    sType.onchange = () => {
      iPort.value = sType.value === 'POSTGRESQL' ? '5432' : '3306';
    };

    const statusBox = el(form, 'div');
    const actions = el(form, 'div', '', 'pv-actions');
    const testBtn = el(actions, 'button', '测试连接', 'btn-outline');
    testBtn.type = 'button';
    const saveBtn = lgBtn(actions, '保存并自动理解库表', { tone: 'tinted', type: 'submit', cls: 'primary lg-act-btn' });
    const closeBtn = el(actions, 'button', '收起', 'btn-outline');
    closeBtn.type = 'button';
    closeBtn.onclick = () => {
      state.dsFormMode = null;
      renderDataSources();
    };

    const payload = () => ({
      name: iName.value.trim(),
      sourceType: sType.value,
      host: iHost.value.trim(),
      port: Number(iPort.value) || (sType.value === 'POSTGRESQL' ? 5432 : 3306),
      databaseName: iDb.value.trim(),
      username: iUser.value.trim(),
      password: iPass.value,
    });

    testBtn.onclick = async () => {
      testBtn.disabled = true;
      statusBox.replaceChildren();
      try {
        const res = await req('/api/datasources/test', { method: 'POST', body: payload() });
        el(
          statusBox,
          'div',
          (res.ok ? '连接成功' : '连接失败') + ' · ' + res.latencyMs + ' ms · ' + res.message,
          'pv-status-msg ' + (res.ok ? 'is-ok' : 'is-err'),
        );
      } catch (err) {
        el(statusBox, 'div', err.message, 'pv-status-msg is-err');
      } finally {
        testBtn.disabled = false;
      }
    };

    form.onsubmit = async (e) => {
      e.preventDefault();
      saveBtn.disabled = true;
      statusBox.replaceChildren();
      try {
        const detail = await req('/api/datasources', { method: 'POST', body: payload() });
        state.dsFormMode = null;
        state.selectedDsId = detail.datasource.datasourceId;
        state.selectedDsDetail = detail;
        await loadDataSources(true);
        showToast('已连接数据源并完成自动库表理解');
      } catch (err) {
        el(statusBox, 'div', err.message, 'pv-status-msg is-err');
      } finally {
        saveBtn.disabled = false;
      }
    };
  }

  function renderCsvForm(root) {
    const form = el(root, 'form', '', 'pv-form');
    el(form, 'h2', '上传单文件或多文件 CSV 数据源');
    el(
      form,
      'p',
      '支持一次上传多张关联 CSV 表（每文件自动建表至隔离只读分析库），上传后自动识别实体、关联关系与候选指标。',
      'pv-sub',
    );

    const grid = el(form, 'div', '', 'form-grid');
    const fName = el(grid, 'label', '数据源名称', 'pv-field');
    const iName = el(fName, 'input');
    iName.required = true;
    iName.placeholder = '例如：零售多表经营分析数据';

    const fFile = el(grid, 'label', '选择 CSV 文件（可多选）', 'pv-field');
    const iFiles = el(fFile, 'input');
    iFiles.type = 'file';
    iFiles.multiple = true;
    iFiles.accept = '.csv,text/csv';

    const statusBox = el(form, 'div');
    const actions = el(form, 'div', '', 'pv-actions');
    const uploadBtn = lgBtn(actions, '上传并自动理解库表', { tone: 'tinted', type: 'submit', cls: 'primary lg-act-btn' });
    const demoBtn = lgBtn(actions, '一键导入 4 表新零售演示 CSV', { tone: 'light', cls: 'lg-act-btn' });
    const closeBtn = el(actions, 'button', '收起', 'btn-outline');
    closeBtn.type = 'button';
    closeBtn.onclick = () => {
      state.dsFormMode = null;
      renderDataSources();
    };

    demoBtn.onclick = async () => {
      demoBtn.disabled = true;
      statusBox.replaceChildren();
      try {
        const detail = await req('/api/datasources/csv', {
          method: 'POST',
          body: {
            name: iName.value.trim() || '新零售多表经营数据集',
            files: [
              {
                fileName: 'products.csv',
                content:
                  'product_id,product_name,category,unit_price\nP1,Phone X,Electronics,1200\nP2,Earbuds Pro,Electronics,300\nP3,Running Shoes,Apparel,200\n',
              },
              {
                fileName: 'orders.csv',
                content:
                  'order_id,user_id,channel,order_date,amount,status\nO1,U1,short_video,2026-12-09,2400,PAID\nO2,U2,short_video,2026-12-10,3600,PAID\nO3,U3,short_video,2026-12-11,2400,PAID\nO4,U4,search_ads,2026-12-10,1200,PAID\nO5,U5,organic,2026-12-12,600,PAID\nO6,U6,short_video,2026-12-16,300,PAID\nO7,U7,search_ads,2026-12-17,1200,PAID\nO8,U8,organic,2026-12-18,600,PAID\nO9,U9,short_video,2026-12-19,200,REFUNDED\n',
              },
              {
                fileName: 'order_items.csv',
                content:
                  'item_id,order_id,product_id,quantity,line_amount\nI1,O1,P1,2,2400\nI2,O2,P1,3,3600\nI3,O3,P1,2,2400\nI4,O4,P1,1,1200\nI5,O5,P3,3,600\nI6,O6,P2,1,300\nI7,O7,P1,1,1200\nI8,O8,P3,3,600\nI9,O9,P3,1,200\n',
              },
              {
                fileName: 'channel_traffic.csv',
                content:
                  'traffic_date,channel,visits,converted_orders\n2026-12-10,short_video,2000,90\n2026-12-10,search_ads,800,30\n2026-12-10,organic,600,25\n2026-12-17,short_video,1950,23\n2026-12-17,search_ads,810,31\n2026-12-17,organic,610,26\n',
              },
            ],
          },
        });
        state.dsFormMode = null;
        state.selectedDsId = detail.datasource.datasourceId;
        state.selectedDsDetail = detail;
        await loadDataSources(true);
        showToast('已导入 4 表演示 CSV 并生成候选业务语义');
      } catch (err) {
        el(statusBox, 'div', err.message, 'pv-status-msg is-err');
      } finally {
        demoBtn.disabled = false;
      }
    };

    form.onsubmit = async (e) => {
      e.preventDefault();
      if (!iFiles.files || !iFiles.files.length) {
        statusBox.replaceChildren();
        el(
          statusBox,
          'div',
          '请先选择至少一个 CSV 文件，或点击“一键导入 4 表新零售演示 CSV”。',
          'pv-status-msg is-err',
        );
        return;
      }
      uploadBtn.disabled = true;
      statusBox.replaceChildren();
      try {
        const fd = new FormData();
        fd.append('name', iName.value.trim());
        for (const f of iFiles.files) fd.append('files', f);
        const detail = await req('/api/datasources/csv/upload', { method: 'POST', body: fd });
        state.dsFormMode = null;
        state.selectedDsId = detail.datasource.datasourceId;
        state.selectedDsDetail = detail;
        await loadDataSources(true);
        showToast('CSV 上传成功，已完成库表理解与候选语义生成');
      } catch (err) {
        el(statusBox, 'div', err.message, 'pv-status-msg is-err');
      } finally {
        uploadBtn.disabled = false;
      }
    };
  }

  function renderSemanticInspector(root, detail) {
    const ds = detail.datasource;
    const items = detail.items || [];
    const schema = detail.schema || { tables: [] };

    const wrap = el(root, 'div', '', 'pv-card');
    const head = el(wrap, 'div', '', 'pv-card-head');
    const hLeft = el(head, 'div');
    el(hLeft, 'h2', '自动库表理解与业务语义层 · ' + ds.name);
    const confirmedCount = items.filter((i) => i.status === 'CONFIRMED').length;
    const candCount = items.filter((i) => i.status === 'CANDIDATE').length;
    el(
      hLeft,
      'p',
      '仅状态为“已确认”的实体、表关联与业务指标会进入正式语义层并注入分析 Agent（已确认 ' +
        confirmedCount +
        ' / 待确认 ' +
        candCount +
        '）。',
      'pv-sub',
    );

    const hRight = el(head, 'div', '', 'pv-actions');
    const confirmAllBtn = lgBtn(hRight, '一键确认全部候选语义', {
      tone: 'tinted',
      cls: 'primary btn-sm',
      radius: '10',
    });
    confirmAllBtn.disabled = candCount === 0;
    confirmAllBtn.onclick = async () => {
      confirmAllBtn.disabled = true;
      try {
        await req('/api/datasources/' + encodeURIComponent(ds.datasourceId) + '/semantic/confirm-all', {
          method: 'POST',
          body: {},
        });
        await selectDataSource(ds.datasourceId);
        showToast('已确认全部候选语义并写入正式语义层');
      } catch (err) {
        showToast(err.message, true);
      }
    };

    const addMetricBtn = el(hRight, 'button', '+ 新增指标 / 关联', 'btn-outline btn-sm');
    addMetricBtn.type = 'button';
    const addHost = el(wrap, 'div');
    addMetricBtn.onclick = () => {
      if (addHost.childElementCount) {
        addHost.replaceChildren();
        return;
      }
      renderNewSemanticForm(addHost, ds.datasourceId);
    };

    const typeLabel = { ENTITY: '业务实体', RELATION: '表关联关系', METRIC: '业务指标' };
    const statusMap = {
      CONFIRMED: ['已确认', 'pill-ok'],
      CANDIDATE: ['待确认', 'pill-warn'],
      REJECTED: ['已拒绝', 'pill-err'],
    };

    for (const item of items) {
      const box = el(wrap, 'div', '', 'sem-item');
      const top = el(box, 'div', '', 'sem-item-head');
      const leftInfo = el(top, 'div', '', 'pv-actions');
      el(leftInfo, 'span', typeLabel[item.itemType] || item.itemType, 'pill pill-blue');
      el(leftInfo, 'strong', item.name);
      const [stText, stCls] = statusMap[item.status] || [item.status, ''];
      el(leftInfo, 'span', stText, 'pill ' + stCls);
      el(leftInfo, 'small', '置信度 ' + Math.round((item.confidence || 0) * 100) + '%');

      const btns = el(top, 'div', '', 'pv-actions');
      if (item.status !== 'CONFIRMED') {
        const okBtn = el(btns, 'button', '确认', 'primary btn-sm');
        okBtn.type = 'button';
        okBtn.onclick = async () => {
          await req(
            '/api/datasources/' +
              encodeURIComponent(ds.datasourceId) +
              '/semantic/' +
              encodeURIComponent(item.itemId),
            {
              method: 'PUT',
              body: {
                itemType: item.itemType,
                name: item.name,
                status: 'CONFIRMED',
                payload: item.payload || {},
              },
            },
          );
          await selectDataSource(ds.datasourceId);
          showToast('已确认：' + item.name);
        };
      }
      const editBtn = el(btns, 'button', '编辑', 'btn-outline btn-sm');
      editBtn.type = 'button';
      editBtn.onclick = () => {
        state.editingSemId = state.editingSemId === item.itemId ? null : item.itemId;
        renderDataSources();
      };
      if (item.status !== 'REJECTED') {
        const rejBtn = el(btns, 'button', '拒绝', 'btn-danger btn-sm');
        rejBtn.type = 'button';
        rejBtn.onclick = async () => {
          await req(
            '/api/datasources/' +
              encodeURIComponent(ds.datasourceId) +
              '/semantic/' +
              encodeURIComponent(item.itemId),
            {
              method: 'PUT',
              body: {
                itemType: item.itemType,
                name: item.name,
                status: 'REJECTED',
                payload: item.payload || {},
              },
            },
          );
          await selectDataSource(ds.datasourceId);
        };
      }

      const p = item.payload || {};
      if (p.description) el(box, 'div', p.description, 'pv-sub');
      if (p.expression)
        el(
          box,
          'div',
          (p.table ? p.table + ' · ' : '') + p.expression + (p.unit ? ' (' + p.unit + ')' : ''),
          'sem-expr',
        );
      if (p.joinCondition) el(box, 'div', p.joinCondition, 'sem-expr');

      if (state.editingSemId === item.itemId) {
        renderEditSemanticForm(box, ds.datasourceId, item);
      }
    }

    const schHead = el(wrap, 'div', '', 'pv-card-head pv-section-gap');
    el(schHead, 'h2', '库表结构与安全采样预览（每表最多 5 行）');
    for (const tbl of schema.tables || []) {
      const det = el(wrap, 'details');
      el(
        det,
        'summary',
        tbl.tableName + ' · ' + (tbl.columns?.length || 0) + ' 字段 · ' + fmtNum(tbl.rowCount) + ' 行',
      );
      const colWrap = el(det, 'div', '', 'pv-table-wrap');
      const cTbl = el(colWrap, 'table');
      const cHead = el(cTbl, 'tr');
      ['字段名', '类型', '键', '注释 / 样例值'].forEach((h) => el(cHead, 'th', h));
      for (const c of tbl.columns || []) {
        const tr = el(cTbl, 'tr');
        el(tr, 'td', c.name);
        el(tr, 'td', c.dataType);
        el(tr, 'td', c.primaryKey ? 'PK' : c.foreignKeyTarget || '—');
        const info = [c.comment, c.distinctSamples?.length ? '枚举: ' + c.distinctSamples.join(', ') : '']
          .filter(Boolean)
          .join(' | ');
        el(tr, 'td', info || '—');
      }
      if (tbl.sampleRows && tbl.sampleRows.length) {
        el(det, 'small', '样例数据预览：');
        const sWrap = el(det, 'div', '', 'pv-table-wrap');
        const sTbl = el(sWrap, 'table');
        const cols = (tbl.columns || []).map((c) => c.name);
        const sHead = el(sTbl, 'tr');
        cols.forEach((cn) => el(sHead, 'th', cn));
        for (const r of tbl.sampleRows) {
          const tr = el(sTbl, 'tr');
          cols.forEach((cn) => el(tr, 'td', r[cn] == null ? '—' : String(r[cn])));
        }
      }
    }
  }

  function renderEditSemanticForm(parent, dsId, item) {
    const p = { ...(item.payload || {}) };
    const form = el(parent, 'form', '', 'pv-form');
    const grid = el(form, 'div', '', 'form-grid');
    const fName = el(grid, 'label', '名称', 'pv-field');
    const iName = el(fName, 'input');
    iName.value = item.name || '';
    iName.required = true;

    const fExpr = el(
      grid,
      'label',
      item.itemType === 'RELATION' ? '关联条件 (JOIN)' : 'SQL 计算表达式 / 表名',
      'pv-field',
    );
    const iExpr = el(fExpr, 'input');
    iExpr.value = item.itemType === 'RELATION' ? p.joinCondition || '' : p.expression || p.table || '';

    const fDesc = el(grid, 'label', '业务口径说明', 'pv-field');
    const iDesc = el(fDesc, 'input');
    iDesc.value = p.description || '';

    const actions = el(form, 'div', '', 'pv-actions');
    const save = el(actions, 'button', '保存并确认生效', 'primary btn-sm');
    save.type = 'submit';
    const cancel = el(actions, 'button', '取消', 'btn-outline btn-sm');
    cancel.type = 'button';
    cancel.onclick = () => {
      state.editingSemId = null;
      renderDataSources();
    };

    form.onsubmit = async (e) => {
      e.preventDefault();
      if (item.itemType === 'RELATION') p.joinCondition = iExpr.value.trim();
      else if (item.itemType === 'METRIC') p.expression = iExpr.value.trim();
      p.description = iDesc.value.trim();
      await req(
        '/api/datasources/' + encodeURIComponent(dsId) + '/semantic/' + encodeURIComponent(item.itemId),
        {
          method: 'PUT',
          body: { itemType: item.itemType, name: iName.value.trim(), status: 'CONFIRMED', payload: p },
        },
      );
      state.editingSemId = null;
      await selectDataSource(dsId);
      showToast('语义定义已保存并生效');
    };
  }

  function renderNewSemanticForm(container, dsId) {
    const form = el(container, 'form', '', 'pv-form');
    const grid = el(form, 'div', '', 'form-grid');
    const fType = el(grid, 'label', '类型', 'pv-field');
    const sType = el(fType, 'select');
    [
      ['METRIC', '业务指标 (METRIC)'],
      ['RELATION', '表关联 (RELATION)'],
      ['ENTITY', '业务实体 (ENTITY)'],
    ].forEach(([v, l]) => {
      const o = el(sType, 'option', l);
      o.value = v;
    });
    const fName = el(grid, 'label', '名称', 'pv-field');
    const iName = el(fName, 'input');
    iName.required = true;
    iName.placeholder = '例如：净销售额 (排除退款)';

    const fTbl = el(grid, 'label', '主表名', 'pv-field');
    const iTbl = el(fTbl, 'input');
    iTbl.placeholder = 'orders';

    const fExpr = el(grid, 'label', 'SQL 表达式 / JOIN 条件', 'pv-field');
    const iExpr = el(fExpr, 'input');
    iExpr.placeholder = "SUM(CASE WHEN status = 'PAID' THEN amount ELSE 0 END)";

    const fDesc = el(grid, 'label', '业务口径说明', 'pv-field');
    const iDesc = el(fDesc, 'input');
    iDesc.placeholder = '仅统计已支付订单金额';

    const actions = el(form, 'div', '', 'pv-actions');
    const sub = el(actions, 'button', '保存并确认', 'primary btn-sm');
    sub.type = 'submit';
    const cancel = el(actions, 'button', '取消', 'btn-outline btn-sm');
    cancel.type = 'button';
    cancel.onclick = () => container.replaceChildren();

    form.onsubmit = async (e) => {
      e.preventDefault();
      const payload = { table: iTbl.value.trim(), description: iDesc.value.trim() };
      if (sType.value === 'RELATION') payload.joinCondition = iExpr.value.trim();
      else payload.expression = iExpr.value.trim();
      await req('/api/datasources/' + encodeURIComponent(dsId) + '/semantic', {
        method: 'POST',
        body: { itemType: sType.value, name: iName.value.trim(), status: 'CONFIRMED', payload },
      });
      container.replaceChildren();
      await selectDataSource(dsId);
      showToast('已新增并确认业务语义项');
    };
  }

  // ==================== 2. Model Management Center ====================
  async function loadModels() {
    const [overview, usage] = await Promise.all([req('/api/models'), req('/api/models/usage')]);
    state.models = overview?.models || [];
    state.roles = overview?.roles || [];
    state.usage = usage;
    if (state.activeView === 'models') renderModels();
  }

  function renderModels() {
    const root = $('view-models');
    root.replaceChildren();

    const head = el(root, 'div', '', 'pv-head');
    const left = el(head, 'div');
    el(left, 'h1', '模型管理中心');
    el(
      left,
      'p',
      '配置 OpenAI / Anthropic 兼容与本地模型，管理加密 API Key、角色路由 Fallback 链与实时 Token/成本监控。',
      'pv-sub',
    );
    const actions = el(head, 'div', '', 'pv-actions');
    const addBtn = lgBtn(actions, '+ 添加模型配置', { tone: 'tinted', cls: 'primary lg-act-btn' });
    addBtn.onclick = () => {
      state.editingModel = null;
      state.showModelForm = !state.showModelForm;
      renderModels();
    };

    const u = state.usage || {};
    const strip = el(root, 'div', '', 'kpi-strip');
    [
      ['模型总调用次数', fmtNum(u.totalCalls || 0), ''],
      ['累计 Token 消耗', fmtNum(u.totalTokens || 0), ''],
      ['预估累计费用', fmtUsd(u.totalCostUsd || 0), ''],
      ['调用异常/回退次数', fmtNum(u.totalErrors || 0), (u.totalErrors || 0) > 0 ? 'is-warn' : 'is-good'],
    ].forEach(([label, val, cls]) => {
      const k = el(strip, 'div', '', 'kpi-card ' + cls);
      el(k, 'small', label);
      el(k, 'strong', val);
    });

    if (state.showModelForm) {
      renderModelForm(root, state.editingModel);
    }

    const listCard = el(root, 'div', '', 'pv-card');
    const lcHead = el(listCard, 'div', '', 'pv-card-head');
    el(lcHead, 'h2', '已配置模型列表（API Key 服务端 AES-256-GCM 加密，仅展示脱敏掩码）');
    if (!state.models.length) {
      el(
        listCard,
        'div',
        '当前尚未配置自定义模型（默认使用内置演示模型运行）。点击右上角“+ 添加模型配置”接入真实 OpenAI/Anthropic/本地模型，保存后立即生效。',
        'pv-empty',
      );
    } else {
      const grid = el(listCard, 'div', '', 'pv-grid');
      for (const m of state.models) {
        const card = el(grid, 'div', '', 'item-card');
        const top = el(card, 'div', '', 'item-top');
        const tWrap = el(top, 'div');
        el(tWrap, 'div', m.displayName, 'item-title');
        const meta = el(tWrap, 'div', '', 'item-meta');
        el(meta, 'span', m.providerType, 'pill pill-blue');
        el(meta, 'span', m.modelName);
        el(top, 'span', m.enabled ? '已启用' : '已停用', m.enabled ? 'pill pill-ok' : 'pill');

        const detail = el(card, 'div', '', 'item-meta');
        el(detail, 'span', 'Key: ' + (m.apiKeyMasked || '未设置'));
        el(detail, 'span', '价格: $' + (m.inputPricePerM ?? 0) + '/$' + (m.outputPricePerM ?? 0) + ' per 1M');
        if (m.supportsStreaming) el(detail, 'span', '流式', 'pill');
        if (m.supportsJson) el(detail, 'span', 'JSON', 'pill');
        if (m.supportsTools) el(detail, 'span', 'Tools', 'pill');
        if (m.lastTestStatus) {
          el(
            card,
            'div',
            '最近测试: ' +
              m.lastTestStatus +
              (m.lastTestLatencyMs != null ? ' (' + m.lastTestLatencyMs + ' ms)' : '') +
              (m.lastTestMessage ? ' · ' + m.lastTestMessage : ''),
            'pv-sub',
          );
        }

        const btns = el(card, 'div', '', 'pv-actions');
        const testBtn = el(btns, 'button', '测试连接', 'btn-outline btn-sm');
        testBtn.type = 'button';
        testBtn.onclick = async () => {
          testBtn.disabled = true;
          try {
            const res = await req('/api/models/' + encodeURIComponent(m.modelId) + '/test', {
              method: 'POST',
              body: {},
            });
            await loadModels();
            showToast((res.ok ? '连接成功' : '测试失败') + ' (' + res.latencyMs + 'ms): ' + res.message, !res.ok);
          } catch (err) {
            showToast(err.message, true);
          } finally {
            testBtn.disabled = false;
          }
        };

        const editBtn = el(btns, 'button', '编辑', 'btn-outline btn-sm');
        editBtn.type = 'button';
        editBtn.onclick = () => {
          state.editingModel = m;
          state.showModelForm = true;
          renderModels();
        };

        const togBtn = el(btns, 'button', m.enabled ? '停用' : '启用', 'btn-outline btn-sm');
        togBtn.type = 'button';
        togBtn.onclick = async () => {
          await req('/api/models/' + encodeURIComponent(m.modelId) + '/toggle', {
            method: 'POST',
            body: { enabled: !m.enabled },
          });
          await loadModels();
        };

        const delBtn = el(btns, 'button', '删除', 'btn-danger btn-sm');
        delBtn.type = 'button';
        delBtn.onclick = async () => {
          await req('/api/models/' + encodeURIComponent(m.modelId), { method: 'DELETE' });
          await loadModels();
          showToast('模型配置已删除');
        };
      }
    }

    const roleCard = el(root, 'div', '', 'pv-card');
    const rcHead = el(roleCard, 'div', '', 'pv-card-head');
    el(rcHead, 'h2', '任务角色路由与 Fallback 容灾链（实时热生效）');
    const roleForm = el(roleCard, 'form');
    const roleSelects = [];
    const enabledModels = state.models.filter((m) => m.enabled);

    for (const role of state.roles) {
      const row = el(roleForm, 'div', '', 'form-grid role-row');
      const fRole = el(row, 'div', ROLE_LABELS[role.roleName] || role.roleName, 'pv-field');
      el(fRole, 'small', '角色标识: ' + role.roleName);

      const fPrim = el(row, 'label', '主模型 (Primary)', 'pv-field');
      const sPrim = el(fPrim, 'select');
      el(sPrim, 'option', '— 默认系统模型 —').value = '';
      for (const m of enabledModels) {
        const o = el(sPrim, 'option', m.displayName + ' (' + m.modelName + ')');
        o.value = m.modelId;
      }
      sPrim.value = role.primaryModelId || '';

      const fFb = el(row, 'label', '备用容灾模型 (Fallback)', 'pv-field');
      const sFb = el(fFb, 'select');
      el(sFb, 'option', '— 无备用模型 —').value = '';
      for (const m of enabledModels) {
        const o = el(sFb, 'option', m.displayName + ' (' + m.modelName + ')');
        o.value = m.modelId;
      }
      sFb.value = (role.fallbackModelIds && role.fallbackModelIds[0]) || '';
      roleSelects.push({ roleName: role.roleName, sPrim, sFb });
    }
    const rAct = el(roleForm, 'div', '', 'pv-actions role-actions');
    const saveRoleBtn = lgBtn(rAct, '保存路由策略', {
      tone: 'tinted',
      type: 'submit',
      cls: 'primary btn-sm',
      radius: '10',
    });
    roleForm.onsubmit = async (e) => {
      e.preventDefault();
      saveRoleBtn.disabled = true;
      try {
        const roles = roleSelects.map(({ roleName, sPrim, sFb }) => ({
          roleName,
          primaryModelId: sPrim.value || null,
          fallbackModelIds: sFb.value && sFb.value !== sPrim.value ? [sFb.value] : [],
        }));
        await req('/api/models/roles', { method: 'PUT', body: { roles } });
        await loadModels();
        showToast('角色路由与容灾策略已保存并即时生效');
      } catch (err) {
        showToast(err.message, true);
      } finally {
        saveRoleBtn.disabled = false;
      }
    };

    const uCard = el(root, 'div', '', 'pv-card');
    el(uCard, 'h2', 'Token 消耗与费用明细');
    renderUsageTable(uCard, '按模型统计', u.byModel || []);
    renderUsageTable(uCard, '按任务角色统计', u.byRole || []);
    if (u.byRun && u.byRun.length) {
      el(uCard, 'h3', '按近期 Run 统计');
      const wrap = el(uCard, 'div', '', 'pv-table-wrap');
      const tbl = el(wrap, 'table');
      const hr = el(tbl, 'tr');
      ['Run ID', '分析问题', '调用数', '总 Token', '预估费用'].forEach((h) => el(hr, 'th', h));
      for (const r of u.byRun.slice(0, 12)) {
        const tr = el(tbl, 'tr');
        el(tr, 'td', r.runId);
        el(tr, 'td', (r.goal || '').slice(0, 48));
        el(tr, 'td', fmtNum(r.calls), 'num');
        el(tr, 'td', fmtNum(r.totalTokens), 'num');
        el(tr, 'td', fmtUsd(r.estimatedCostUsd), 'num');
      }
    }
    requestAnimationFrame(() => window.LiquidGlass?.refreshSurfaces?.());
  }

  function renderUsageTable(parent, title, rows) {
    el(parent, 'p', title, 'pv-sub pv-table-title');
    if (!rows.length) {
      el(parent, 'div', '暂无调用记录', 'pv-empty');
      return;
    }
    const wrap = el(parent, 'div', '', 'pv-table-wrap');
    const tbl = el(wrap, 'table');
    const hr = el(tbl, 'tr');
    ['维度', '调用次数', '错误数', '输入 Token', '输出 Token', '预估费用', '平均延迟'].forEach((h) =>
      el(hr, 'th', h),
    );
    for (const r of rows) {
      const tr = el(tbl, 'tr');
      el(tr, 'td', r.key);
      el(tr, 'td', fmtNum(r.calls), 'num');
      el(tr, 'td', fmtNum(r.errors), 'num');
      el(tr, 'td', fmtNum(r.inputTokens), 'num');
      el(tr, 'td', fmtNum(r.outputTokens), 'num');
      el(tr, 'td', fmtUsd(r.estimatedCostUsd), 'num');
      el(tr, 'td', Math.round(r.avgLatencyMs || 0) + ' ms', 'num');
    }
  }

  function renderModelForm(root, existing) {
    const form = el(root, 'form', '', 'pv-form');
    el(form, 'h2', existing ? '编辑模型配置 · ' + existing.displayName : '新增模型配置');
    const grid = el(form, 'div', '', 'form-grid');
    const mk = (label, val = '', type = 'text', ph = '') => {
      const w = el(grid, 'label', label, 'pv-field');
      const i = el(w, 'input');
      i.type = type;
      i.value = val ?? '';
      i.placeholder = ph;
      return i;
    };
    const iName = mk('显示名称', existing?.displayName, 'text', '例如：GPT-4o / DeepSeek-V3 / Qwen-Max');
    iName.required = true;

    const fProv = el(grid, 'label', 'Provider 类型', 'pv-field');
    const sProv = el(fProv, 'select');
    [
      ['openai_compatible', 'OpenAI 兼容 (OpenAI / DeepSeek / 通义 / vLLM)'],
      ['anthropic_compatible', 'Anthropic 兼容 (Claude)'],
      ['local_model', '本地模型 (Ollama / LM Studio)'],
    ].forEach(([v, l]) => {
      const o = el(sProv, 'option', l);
      o.value = v;
    });
    sProv.value = existing?.providerType || 'openai_compatible';

    const iUrl = mk(
      'Base URL',
      existing?.baseUrl || 'https://api.openai.com/v1',
      'url',
      'https://api.openai.com/v1',
    );
    iUrl.required = true;
    const iModel = mk('模型名称 (Model ID)', existing?.modelName || '', 'text', 'gpt-4o-mini');
    iModel.required = true;
    const iKey = mk(
      existing ? 'API Key（留空则保持原加密密钥不变）' : 'API Key（加密存储）',
      '',
      'password',
      'sk-...',
    );
    const iInP = mk('输入单价 ($ / 1M Tokens)', existing?.inputPricePerM ?? '1.0', 'number');
    iInP.step = '0.01';
    const iOutP = mk('输出单价 ($ / 1M Tokens)', existing?.outputPricePerM ?? '3.0', 'number');
    iOutP.step = '0.01';
    const iTo = mk('超时时间 (ms)', existing?.timeoutMs ?? '45000', 'number');

    const checks = el(form, 'div', '', 'pv-checks lg-switches');
    const mkSwitch = (label, checked) => {
      const sw = document.createElement('lg-switch');
      sw.className = 'pv-lg-switch';
      if (checked) sw.setAttribute('checked', '');
      sw.textContent = label;
      checks.append(sw);
      return sw;
    };
    const cStream = mkSwitch('支持流式输出 (Streaming)', existing ? existing.supportsStreaming : true);
    const cJson = mkSwitch('支持 JSON 模式', existing ? existing.supportsJson : true);
    const cTools = mkSwitch('支持工具调用 (Tools)', existing ? existing.supportsTools : true);

    const actions = el(form, 'div', '', 'pv-actions');
    const save = lgBtn(actions, existing ? '保存修改' : '创建模型', {
      tone: 'tinted',
      type: 'submit',
      cls: 'primary lg-act-btn',
    });
    const cancel = el(actions, 'button', '取消', 'btn-outline');
    cancel.type = 'button';
    cancel.onclick = () => {
      state.showModelForm = false;
      state.editingModel = null;
      renderModels();
    };

    form.onsubmit = async (e) => {
      e.preventDefault();
      save.disabled = true;
      try {
        const body = {
          displayName: iName.value.trim(),
          providerType: sProv.value,
          baseUrl: iUrl.value.trim(),
          modelName: iModel.value.trim(),
          apiKey: iKey.value,
          enabled: existing ? existing.enabled : true,
          supportsStreaming: !!cStream.checked,
          supportsJson: !!cJson.checked,
          supportsTools: !!cTools.checked,
          inputPricePerM: Number(iInP.value) || 0,
          outputPricePerM: Number(iOutP.value) || 0,
          timeoutMs: Number(iTo.value) || 45000,
        };
        if (existing) {
          await req('/api/models/' + encodeURIComponent(existing.modelId), { method: 'PUT', body });
        } else {
          await req('/api/models', { method: 'POST', body });
        }
        state.showModelForm = false;
        state.editingModel = null;
        await loadModels();
        showToast('模型配置已保存并立即生效');
      } catch (err) {
        showToast(err.message, true);
      } finally {
        save.disabled = false;
      }
    };
  }

  // ==================== 3. Agent Trace Center ====================
  async function loadTraces() {
    const list = await req('/api/traces?limit=40');
    state.traces = list || [];
    if (!state.selectedTraceId && state.traces.length) {
      state.selectedTraceId = state.traces[0].runId;
    }
    if (state.selectedTraceId && state.traces.some((t) => t.runId === state.selectedTraceId)) {
      state.selectedTraceDetail = await req('/api/traces/' + encodeURIComponent(state.selectedTraceId));
    } else {
      state.selectedTraceDetail = null;
    }
    if (state.activeView === 'traces') renderTraces();
  }

  function renderTraces() {
    const root = $('view-traces');
    root.replaceChildren();

    const head = el(root, 'div', '', 'pv-head');
    const left = el(head, 'div');
    el(left, 'h1', 'Agent 运行轨迹 Trace');
    el(
      left,
      'p',
      '完整记录每次分析的意图识别、语义检索、多步规划、SQL 执行、归因计算、独立复核、Token 成本与用户纠错。',
      'pv-sub',
    );
    const refBtn = lgBtn(head, '刷新轨迹', { tone: 'light', cls: 'lg-act-btn' });
    refBtn.onclick = () => loadTraces().catch((e) => showToast(e.message, true));

    if (!state.traces.length) {
      el(root, 'div', '暂无运行记录，请先在分析工作台发起一次分析。', 'pv-empty');
      return;
    }

    const layout = el(root, 'div', '', 'trace-layout');
    const listCol = el(layout, 'div', '', 'trace-list');
    for (const tr of state.traces) {
      const btn = el(
        listCol,
        'button',
        '',
        'trace-run-btn' + (tr.runId === state.selectedTraceId ? ' is-active' : ''),
      );
      btn.type = 'button';
      el(btn, 'strong', (tr.goal || '').slice(0, 44));
      const meta = el(btn, 'div', '', 'item-meta');
      el(
        meta,
        'span',
        window.DataAgentBridge.states[tr.state] || tr.state,
        tr.state === 'COMPLETED' ? 'pill pill-ok' : 'pill',
      );
      el(meta, 'span', tr.totalDurationMs + ' ms');
      el(meta, 'span', fmtNum(tr.totalTokens) + ' tok');
      btn.onclick = async () => {
        state.selectedTraceId = tr.runId;
        state.selectedTraceDetail = await req('/api/traces/' + encodeURIComponent(tr.runId));
        renderTraces();
      };
    }

    const detailCol = el(layout, 'div');
    if (!state.selectedTraceDetail) {
      el(detailCol, 'div', '请选择左侧 Run 查看详细执行时间线。', 'pv-empty');
      return;
    }

    const d = state.selectedTraceDetail;
    const ov = d.overview;

    const card = el(detailCol, 'div', '', 'pv-card');
    const cHead = el(card, 'div', '', 'pv-card-head');
    const chLeft = el(cHead, 'div');
    el(chLeft, 'h2', ov.goal);
    el(
      chLeft,
      'p',
      'Run: ' +
        ov.runId +
        ' · 数据源: ' +
        ov.domainId +
        ' · 状态: ' +
        (window.DataAgentBridge.states[ov.state] || ov.state),
      'pv-sub',
    );

    const chBtns = el(cHead, 'div', '', 'pv-actions');
    const rerunBtn = lgBtn(chBtns, '重新执行', { tone: 'tinted', cls: 'primary btn-sm', radius: '10' });
    rerunBtn.onclick = async () => {
      rerunBtn.disabled = true;
      try {
        const next = await req('/api/traces/' + encodeURIComponent(ov.runId) + '/rerun', {
          method: 'POST',
          body: {},
        });
        window.DataAgentBridge.openRun(next);
      } catch (err) {
        showToast(err.message, true);
      } finally {
        rerunBtn.disabled = false;
      }
    };
    const fbBtn = el(chBtns, 'button', '评价 / 提交纠错', 'btn-outline btn-sm');
    fbBtn.type = 'button';

    const fbHost = el(card, 'div');
    fbBtn.onclick = () => {
      if (fbHost.childElementCount) {
        fbHost.replaceChildren();
        return;
      }
      renderInlineFeedbackForm(fbHost, ov.runId, async () => {
        fbHost.replaceChildren();
        state.selectedTraceDetail = await req('/api/traces/' + encodeURIComponent(ov.runId));
        renderTraces();
        showToast('反馈与纠错规则已保存');
      });
    };

    const strip = el(card, 'div', '', 'kpi-strip');
    [
      ['总耗时', ov.totalDurationMs + ' ms'],
      ['模型调用', fmtNum(ov.modelCallCount) + ' 次'],
      ['SQL / 工具调用', fmtNum(ov.toolCallCount) + ' 次'],
      ['总 Token', fmtNum(ov.totalTokens)],
      ['预估成本', fmtUsd(ov.estimatedCostUsd)],
      ['证据复用', fmtNum(ov.reusedEvidenceCount) + ' 条'],
    ].forEach(([l, v]) => {
      const k = el(strip, 'div', '', 'kpi-card');
      el(k, 'small', l);
      el(k, 'strong', v);
    });

    const nodes = d.nodes || [];
    const totalSpan = Math.max(
      ov.totalDurationMs || 1,
      ...nodes.map((n) => (n.startOffsetMs || 0) + (n.durationMs || 1)),
      1,
    );
    const tl = el(card, 'div', '', 'trace-timeline');

    for (const n of nodes) {
      const item = el(tl, 'div', '', 'trace-node');
      const nh = el(item, 'div', '', 'trace-node-head');
      const nl = el(nh, 'div', '', 'pv-actions');
      el(nl, 'span', '#' + n.seq + ' ' + (NODE_LABELS[n.nodeType] || n.nodeType), 'pill pill-blue');
      el(nl, 'strong', n.title);
      el(
        nl,
        'span',
        n.status,
        n.status === 'OK' ? 'pill pill-ok' : n.status === 'ERROR' ? 'pill pill-err' : 'pill pill-warn',
      );

      const nr = el(nh, 'div', '', 'item-meta');
      el(nr, 'span', '+' + (n.startOffsetMs || 0) + 'ms · 耗时 ' + (n.durationMs || 0) + 'ms');
      if (n.resolvedModel) el(nr, 'span', '模型: ' + n.resolvedModel);
      if (n.inputTokens != null || n.outputTokens != null) {
        el(nr, 'span', 'Token: ' + ((n.inputTokens || 0) + (n.outputTokens || 0)));
      }
      if (n.retryCount > 0) el(nr, 'span', '重试 ' + n.retryCount + ' 次', 'pill pill-warn');

      const track = el(item, 'div', '', 'trace-bar-track');
      const fill = el(
        track,
        'div',
        '',
        'trace-bar-fill' + (n.status === 'ERROR' ? ' is-err' : n.nodeType === 'SQL_EXEC' ? ' is-sql' : ''),
      );
      fill.style.left = Math.min(95, ((n.startOffsetMs || 0) / totalSpan) * 100) + '%';
      fill.style.width = Math.max(3, Math.min(100, ((n.durationMs || 1) / totalSpan) * 100)) + '%';

      if (n.inputSummary) el(item, 'div', '输入: ' + n.inputSummary, 'pv-sub');
      if (n.outputSummary) el(item, 'div', '输出: ' + n.outputSummary, 'pv-sub');
      if (n.planChangeReason) el(item, 'div', '计划调整原因: ' + n.planChangeReason, 'pv-status-msg');
      if (n.errorMessage) el(item, 'div', '错误详情: ' + n.errorMessage, 'pv-status-msg is-err');

      if (n.sqlText) {
        const det = el(item, 'details');
        el(det, 'summary', '查看 SQL');
        el(det, 'pre', n.sqlText);
      }
      if (n.evidenceIds && n.evidenceIds.length && d.evidenceCards?.length) {
        const matched = d.evidenceCards.filter((c) => n.evidenceIds.includes(c.evidenceId));
        if (matched.length) {
          const det = el(item, 'details');
          el(det, 'summary', '查看证据 (' + n.evidenceIds.join(', ') + ')');
          for (const ev of matched) {
            el(det, 'small', ev.evidenceId + ' · ' + ev.title + ' (' + ev.rowCount + ' 行)');
            const tw = el(det, 'div', '', 'pv-table-wrap');
            const tb = el(tw, 'table');
            const hr = el(tb, 'tr');
            (ev.columns || []).forEach((col) => el(hr, 'th', col));
            for (const row of (ev.rows || []).slice(0, 8)) {
              const tr = el(tb, 'tr');
              row.forEach((cell) => el(tr, 'td', cell == null ? '—' : String(cell)));
            }
          }
        }
      }
    }

    if (d.feedback && d.feedback.length) {
      const fbCard = el(detailCol, 'div', '', 'pv-card');
      el(fbCard, 'h2', '已关联的用户反馈与纠错经验');
      for (const fb of d.feedback) {
        const box = el(fbCard, 'div', '', 'sem-item');
        const h = el(box, 'div', '', 'sem-item-head');
        el(h, 'span', fb.rating, 'pill pill-blue');
        if (fb.experienceId) el(h, 'span', '已入库经验 ' + fb.experienceId, 'pill pill-ok');
        el(box, 'div', fb.correctionText || '—');
      }
    }
    requestAnimationFrame(() => window.LiquidGlass?.refreshSurfaces?.());
  }

  // ==================== 4. Benchmark Evaluation Center ====================
  async function loadBenchmarks() {
    const runs = await req('/api/benchmarks/runs');
    state.benchRuns = runs || [];
    if (!state.selectedBench && state.benchRuns.length) {
      state.selectedBench = await req(
        '/api/benchmarks/runs/' + encodeURIComponent(state.benchRuns[0].benchId),
      );
    }
    if (state.activeView === 'benchmarks') renderBenchmarks();
  }

  function renderBenchmarks() {
    const root = $('view-benchmarks');
    root.replaceChildren();

    const head = el(root, 'div', '', 'pv-head');
    const left = el(head, 'div');
    el(left, 'h1', 'Agent 评测中心（100 题标准基准套件）');
    el(
      left,
      'p',
      '覆盖 8 大核心分析场景（基础指标、多表关联、时间趋势、异常归因、多轮追问、模糊澄清、错误恢复、权限隔离），量化追踪迭代效果。',
      'pv-sub',
    );

    const actions = el(head, 'div', '', 'pv-actions');
    const runBtn = lgBtn(actions, '运行 100 题标准评测', { tone: 'tinted', cls: 'primary lg-act-btn' });
    runBtn.onclick = async () => {
      runBtn.disabled = true;
      setLgBtnText(runBtn, '正在评测 100 题…');
      try {
        const res = await req('/api/benchmarks/run', {
          method: 'POST',
          body: { suiteName: 'DataAnaAgent-100-' + new Date().toISOString().slice(0, 10) },
        });
        state.selectedBench = res;
        await loadBenchmarks();
        showToast('100 题标准基准评测完成：通过率 ' + fmtPct(res.metrics?.overallPassRate));
      } catch (err) {
        showToast(err.message, true);
      } finally {
        runBtn.disabled = false;
        setLgBtnText(runBtn, '运行 100 题标准评测');
      }
    };

    if (state.benchRuns.length) {
      const sel = el(actions, 'select', '', 'btn-outline');
      for (const br of state.benchRuns) {
        const o = el(sel, 'option', br.suiteName + ' (' + fmtPct(br.metrics?.overallPassRate) + ')');
        o.value = br.benchId;
      }
      if (state.selectedBench) sel.value = state.selectedBench.benchId;
      sel.onchange = async () => {
        state.selectedBench = await req('/api/benchmarks/runs/' + encodeURIComponent(sel.value));
        renderBenchmarks();
      };
    }

    if (!state.selectedBench) {
      el(root, 'div', '暂无评测报告，点击右上角“运行 100 题标准评测”立即生成基线报告。', 'pv-empty');
      return;
    }

    const m = state.selectedBench.metrics || {};
    const strip = el(root, 'div', '', 'kpi-strip');
    [
      [
        '综合通过率',
        fmtPct(m.overallPassRate) + ' (' + (m.passedCases || 0) + '/' + (m.totalCases || 0) + ')',
        m.overallPassRate >= 90 ? 'is-good' : '',
      ],
      ['基础查询准确率', fmtPct(m.basicQueryAccuracy), 'is-good'],
      ['SQL 执行成功率', fmtPct(m.sqlExecutionSuccessRate), 'is-good'],
      ['多轮上下文准确率', fmtPct(m.multiTurnContextAccuracy), 'is-good'],
      ['证据覆盖率', fmtPct(m.evidenceCoverageRate), 'is-good'],
      ['权限越权次数', fmtNum(m.permissionViolations), m.permissionViolations === 0 ? 'is-good' : 'is-warn'],
      [
        '无证据关键结论数',
        fmtNum(m.unsupportedKeyConclusions),
        m.unsupportedKeyConclusions === 0 ? 'is-good' : 'is-warn',
      ],
      ['平均延迟 / Token', (m.avgLatencyMs || 0).toFixed(1) + 'ms · ' + Math.round(m.avgTokens || 0), ''],
    ].forEach(([label, val, cls]) => {
      const k = el(strip, 'div', '', 'kpi-card ' + cls);
      el(k, 'small', label);
      el(k, 'strong', val);
    });

    const catCard = el(root, 'div', '', 'pv-card');
    el(catCard, 'h2', '8 类评测场景通过率分布');
    for (const c of m.byCategory || []) {
      const row = el(catCard, 'div', '', 'bench-cat-row');
      el(row, 'span', c.categoryLabel + ' (' + c.passed + '/' + c.total + ')');
      const bg = el(row, 'div', '', 'bench-bar-bg');
      const bar = el(bg, 'div', '', 'bench-bar-val' + (c.passRate >= 99.9 ? ' is-full' : ''));
      bar.style.width = Math.max(2, Math.min(100, Math.round(c.passRate || 0))) + '%';
      el(row, 'span', fmtPct(c.passRate), 'num');
    }

    const casesCard = el(root, 'div', '', 'pv-card');
    const cHead = el(casesCard, 'div', '', 'pv-card-head');
    el(cHead, 'h2', '评测用例明细 (' + (state.selectedBench.cases?.length || 0) + ' 题)');
    const filterRow = el(cHead, 'div', '', 'pv-actions');

    const catSel = el(filterRow, 'select', '', 'btn-outline btn-sm');
    el(catSel, 'option', '全部分类').value = 'ALL';
    for (const c of m.byCategory || []) {
      const o = el(catSel, 'option', c.categoryLabel);
      o.value = c.category;
    }
    catSel.value = state.benchFilterCat;
    catSel.onchange = () => {
      state.benchFilterCat = catSel.value;
      renderBenchmarks();
    };

    // Liquid Glass Segmented Control for Pass/Fail filter
    const passSeg = document.createElement('lg-segmented');
    passSeg.className = 'bench-pass-seg';
    passSeg.setAttribute('value', state.benchFilterPass);
    passSeg.setAttribute('label', '按评测结果筛选');
    [
      ['ALL', '全部状态'],
      ['PASS', '仅通过'],
      ['FAIL', '仅未通过'],
    ].forEach(([v, l]) => {
      const b = document.createElement('button');
      b.type = 'button';
      b.value = v;
      b.textContent = l;
      passSeg.append(b);
    });
    filterRow.append(passSeg);
    passSeg.addEventListener('change', (e) => {
      state.benchFilterPass = e.detail?.value || passSeg.value;
      renderBenchmarks();
    });

    const filtered = (state.selectedBench.cases || []).filter((cs) => {
      if (state.benchFilterCat !== 'ALL' && cs.category !== state.benchFilterCat) return false;
      if (state.benchFilterPass === 'PASS' && !cs.passed) return false;
      if (state.benchFilterPass === 'FAIL' && cs.passed) return false;
      return true;
    });

    const wrap = el(casesCard, 'div', '', 'pv-table-wrap');
    const tbl = el(wrap, 'table');
    const hr = el(tbl, 'tr');
    ['用例 ID', '分类', '问题', '结果', '耗时', '说明'].forEach((h) => el(hr, 'th', h));
    for (const cs of filtered) {
      const tr = el(tbl, 'tr');
      el(tr, 'td', cs.caseId);
      el(tr, 'td', cs.categoryLabel);
      el(tr, 'td', cs.question);
      const tdRes = el(tr, 'td');
      el(tdRes, 'span', cs.passed ? '通过' : '失败', cs.passed ? 'pill pill-ok' : 'pill pill-err');
      el(tr, 'td', cs.latencyMs + ' ms', 'num');
      el(tr, 'td', cs.note || '—');
    }
    requestAnimationFrame(() => window.LiquidGlass?.refreshSurfaces?.());
  }

  // ==================== View 6: Capability Extension Center (Tools / Skills / MCP) ====================
  async function loadCapabilities(shouldRender = true) {
    const data = await req('/api/capabilities/overview');
    state.capOverview = data;
    window.DataAgentBridge?.setSkillOptions?.(data?.skills || []);
    if (shouldRender) renderCapabilities();
  }

  function renderCapabilities() {
    const root = $('view-capabilities');
    if (!root) return;
    root.replaceChildren();
    const ov = state.capOverview;

    const head = el(root, 'div', '', 'pv-head');
    const titleBox = el(head, 'div');
    el(titleBox, 'h1', '能力扩展中心');
    el(titleBox, 'p', '统一管理内置与扩展工具、技能（Skills）、MCP 连接器与工具调用审计', 'pv-sub');
    const headActions = el(head, 'div', '', 'pv-actions');
    const refreshBtn = el(headActions, 'button', '刷新状态', 'btn-outline');
    refreshBtn.type = 'button';
    refreshBtn.onclick = () => loadCapabilities(true).catch((e) => showToast(e.message, true));

    if (!ov) {
      el(root, 'div', '正在加载能力扩展配置…', 'pv-card');
      return;
    }

    const llm = ov.llmStatus || {};
    const banner = el(root, 'div', '', 'cap-banner');
    el(banner, 'span', (llm.realModelConfigured ? '● 真实模型已接入：' : '○ 当前为离线/演示模式：') + (llm.summary || ''));
    const goModelBtn = el(banner, 'button', '前往模型中心配置', 'btn-outline btn-sm');
    goModelBtn.type = 'button';
    goModelBtn.onclick = () => switchView('models');

    const toolsList = ov.tools || [];
    const skillsList = ov.skills || [];
    const connList = ov.connectors || [];
    const auditsList = ov.audits || [];

    const strip = el(root, 'div', '', 'kpi-strip');
    [
      ['已启用技能', skillsList.filter((s) => s.enabled).length + ' / ' + skillsList.length, 'is-good'],
      ['已启用工具', toolsList.filter((t) => t.enabled).length + ' / ' + toolsList.length, ''],
      ['MCP 连接器', connList.filter((c) => c.enabled).length + ' / ' + connList.length, ''],
      ['近期调用审计', String(auditsList.length), ''],
    ].forEach(([label, val, cls]) => {
      const k = el(strip, 'div', '', 'kpi-card ' + cls);
      el(k, 'small', label);
      el(k, 'strong', val);
    });

    const seg = document.createElement('lg-segmented');
    seg.className = 'cap-sub-seg';
    seg.setAttribute('value', state.capTab);
    seg.setAttribute('label', '能力扩展子页签');
    [
      ['skills', '技能库'],
      ['tools', '统一工具'],
      ['mcp', 'MCP 连接器'],
      ['audits', '调用审计'],
    ].forEach(([v, l]) => {
      const b = document.createElement('button');
      b.type = 'button';
      b.value = v;
      b.textContent = l;
      seg.append(b);
    });
    root.append(seg);
    seg.addEventListener('change', (e) => {
      state.capTab = e.detail?.value || seg.value;
      renderCapabilities();
    });

    if (state.capTab === 'skills') renderSkillsTab(root, skillsList);
    else if (state.capTab === 'tools') renderToolsTab(root, toolsList);
    else if (state.capTab === 'mcp') renderMcpTab(root, connList);
    else renderAuditsTab(root, auditsList);

    requestAnimationFrame(() => window.LiquidGlass?.refreshSurfaces?.());
  }

  function renderSkillsTab(root, skillsList) {
    const grid = el(root, 'div', '', 'pv-grid-2');
    for (const sk of skillsList) {
      const card = el(grid, 'div', '', 'pv-card');
      const head = el(card, 'div', '', 'pv-card-head');
      const titleBox = el(head, 'div');
      el(titleBox, 'h2', sk.name);
      el(titleBox, 'small', sk.skillId + (sk.builtin ? ' · 内置技能' : ' · 自定义技能'), 'pv-sub');
      const badges = el(head, 'div', '', 'pv-actions');
      el(badges, 'span', sk.riskLevel || 'L1', 'risk-pill risk-' + String(sk.riskLevel || 'l1').toLowerCase());
      el(badges, 'span', sk.enabled ? '已启用' : '已停用', sk.enabled ? 'pill pill-ok' : 'pill pill-warn');

      el(card, 'p', sk.summary || '', 'pv-sub');

      if (sk.applicableScenarios?.length) {
        const tags = el(card, 'div', '', 'cap-tags');
        for (const sc of sk.applicableScenarios) el(tags, 'span', sc, 'cap-tag');
      }
      if (sk.requiredTools?.length) {
        el(card, 'small', '依赖工具：' + sk.requiredTools.join('、'), 'pv-sub');
      }

      const actions = el(card, 'div', '', 'pv-actions');
      if (sk.enabled) {
        const useBtn = lgBtn(actions, '去工作台使用', { tone: 'tinted', cls: 'btn-sm', radius: '10' });
        useBtn.onclick = () => {
          switchView('workbench');
          window.DataAgentBridge?.selectSkill?.(sk.skillId, sk.requiresDataSource);
          showToast('已选中技能：' + sk.name);
        };
      }
      const togBtn = el(actions, 'button', sk.enabled ? '停用' : '启用', 'btn-outline btn-sm');
      togBtn.type = 'button';
      togBtn.onclick = async () => {
        try {
          await req('/api/capabilities/skills/' + encodeURIComponent(sk.skillId) + '/toggle', {
            method: 'POST',
            body: { enabled: !sk.enabled },
          });
          showToast(sk.name + (sk.enabled ? ' 已停用' : ' 已启用'));
          await loadCapabilities(true);
        } catch (e) {
          showToast(e.message, true);
        }
      };
    }
  }

  function renderToolsTab(root, toolsList) {
    const card = el(root, 'div', '', 'pv-card');
    el(card, 'h2', '统一工具注册中心（Builtin / Skill / MCP）');
    const wrap = el(card, 'div', '', 'pv-table-wrap');
    const tbl = el(wrap, 'table');
    const hr = el(tbl, 'tr');
    ['工具 ID', '名称与说明', '来源', '风险等级', '超时', '状态', '操作'].forEach((h) => el(hr, 'th', h));
    const srcLabels = { BUILTIN: '内置', SKILL: '技能', MCP: 'MCP' };
    for (const t of toolsList) {
      const tr = el(tbl, 'tr');
      el(tr, 'td', t.toolId);
      const tdDesc = el(tr, 'td');
      el(tdDesc, 'strong', t.displayName);
      el(tdDesc, 'div', t.description || '', 'pv-sub');
      el(tr, 'td', srcLabels[t.sourceType] || t.sourceType);
      const tdRisk = el(tr, 'td');
      el(tdRisk, 'span', t.riskLevel, 'risk-pill risk-' + String(t.riskLevel || 'l1').toLowerCase());
      el(tr, 'td', (t.timeoutMs || 0) + ' ms', 'num');
      const tdSt = el(tr, 'td');
      el(tdSt, 'span', t.enabled ? '启用' : (t.readOnly ? '停用' : '写拦截'), t.enabled ? 'pill pill-ok' : 'pill pill-warn');
      const tdOp = el(tr, 'td');
      if (t.toggleable && t.readOnly) {
        const btn = el(tdOp, 'button', t.enabled ? '停用' : '启用', 'btn-outline btn-sm');
        btn.type = 'button';
        btn.onclick = async () => {
          try {
            await req('/api/capabilities/tools/' + encodeURIComponent(t.toolId) + '/toggle', {
              method: 'POST',
              body: { enabled: !t.enabled },
            });
            showToast('工具状态已更新');
            await loadCapabilities(true);
          } catch (e) {
            showToast(e.message, true);
          }
        };
      } else {
        el(tdOp, 'small', t.readOnly ? '系统保护' : '禁止启用', 'pv-sub');
      }
    }
  }

  function renderMcpTab(root, connList) {
    const topCard = el(root, 'div', '', 'pv-card');
    const topHead = el(topCard, 'div', '', 'pv-card-head');
    const titleWrap = el(topHead, 'div');
    el(titleWrap, 'h2', 'MCP 连接器接入管理');
    el(titleWrap, 'p', '安全策略：默认禁止未授权外网请求与危险命令，仅同步白名单内的只读工具，单连接器故障自动隔离。', 'pv-sub');
    const addBtn = el(topHead, 'button', state.showMcpForm ? '收起表单' : '+ 添加 MCP 连接器', 'btn-outline btn-sm');
    addBtn.type = 'button';
    addBtn.onclick = () => {
      state.showMcpForm = !state.showMcpForm;
      renderCapabilities();
    };

    if (state.showMcpForm) {
      const form = el(topCard, 'form', '', 'pv-form');
      const grid = el(form, 'div', '', 'form-grid');
      const fName = el(grid, 'label', '连接器名称', 'pv-field');
      const iName = el(fName, 'input');
      iName.placeholder = '例如：本地参考 MCP';
      iName.required = true;

      const fTrans = el(grid, 'label', '传输类型', 'pv-field');
      const sTrans = el(fTrans, 'select');
      [
        ['MOCK_LOCAL', 'MOCK_LOCAL（本地模拟适配器）'],
        ['HTTP_SSE', 'HTTP_SSE（本机回环端点）'],
      ].forEach(([v, l]) => {
        const o = el(sTrans, 'option', l);
        o.value = v;
      });

      const fEp = el(grid, 'label', '端点 / 标识', 'pv-field');
      const iEp = el(fEp, 'input');
      iEp.value = 'mock://custom-local-demo';
      iEp.required = true;

      const fWl = el(grid, 'label', '工具白名单（逗号分隔，留空表示全部只读工具）', 'pv-field');
      const iWl = el(fWl, 'input');
      iWl.placeholder = 'calendar_holidays,kpi_glossary';

      const subRow = el(form, 'div', '', 'pv-actions');
      const submit = lgBtn(subRow, '创建并校验', { tone: 'tinted', type: 'submit', radius: '10' });
      form.onsubmit = async (e) => {
        e.preventDefault();
        submit.disabled = true;
        try {
          const wl = iWl.value
            .split(/[,，]/)
            .map((x) => x.trim())
            .filter(Boolean);
          await req('/api/capabilities/mcp', {
            method: 'POST',
            body: {
              name: iName.value.trim(),
              transportType: sTrans.value,
              endpointOrCommand: iEp.value.trim(),
              allowedTools: wl,
              allowExternalNetwork: false,
            },
          });
          state.showMcpForm = false;
          showToast('MCP 连接器已创建');
          await loadCapabilities(true);
        } catch (err) {
          showToast(err.message, true);
        } finally {
          submit.disabled = false;
        }
      };
    }

    for (const c of connList) {
      const card = el(root, 'div', '', 'pv-card');
      const head = el(card, 'div', '', 'pv-card-head');
      const info = el(head, 'div');
      el(info, 'h2', c.name);
      el(info, 'small', c.transportType + ' · ' + c.endpointOrCommand + ' · 超时 ' + c.timeoutMs + 'ms', 'pv-sub');
      const pills = el(head, 'div', '', 'pv-actions');
      el(pills, 'span', c.status, c.status === 'READY' ? 'pill pill-ok' : c.status === 'ERROR' ? 'pill pill-err' : 'pill pill-warn');

      if (c.lastHealthMessage) el(card, 'p', c.lastHealthMessage, 'pv-sub');

      const actions = el(card, 'div', '', 'pv-actions');
      const testBtn = el(actions, 'button', '测试连接并同步工具', 'btn-outline btn-sm');
      testBtn.type = 'button';
      testBtn.onclick = async () => {
        try {
          const r = await req('/api/capabilities/mcp/' + encodeURIComponent(c.connectorId) + '/test', {
            method: 'POST',
            body: {},
          });
          showToast(r.message, !r.ok);
          await loadCapabilities(true);
        } catch (e) {
          showToast(e.message, true);
        }
      };
      const togBtn = el(actions, 'button', c.enabled ? '停用连接器' : '启用连接器', 'btn-outline btn-sm');
      togBtn.type = 'button';
      togBtn.onclick = async () => {
        try {
          await req('/api/capabilities/mcp/' + encodeURIComponent(c.connectorId) + '/toggle', {
            method: 'POST',
            body: { enabled: !c.enabled },
          });
          showToast('MCP 连接器状态已更新');
          await loadCapabilities(true);
        } catch (e) {
          showToast(e.message, true);
        }
      };

      if (c.syncedTools?.length) {
        const tags = el(card, 'div', '', 'cap-tags');
        for (const t of c.syncedTools) {
          const allowed = c.enabled && t.readOnly && t.whitelisted;
          const btn = el(tags, 'button', (allowed ? '▶ ' : '⊘ ') + t.toolName + (t.readOnly ? '' : ' (写操作拦截)'), 'btn-outline btn-sm');
          btn.type = 'button';
          btn.title = t.description || t.toolName;
          btn.onclick = async () => {
            try {
              const res = await req('/api/capabilities/mcp/' + encodeURIComponent(c.connectorId) + '/invoke', {
                method: 'POST',
                body: { toolName: t.toolName, arguments: {} },
              });
              state.mcpInvokeResult = { connectorId: c.connectorId, toolName: t.toolName, result: res };
              showToast(res.success ? res.summary : res.errorMessage, !res.success);
              await loadCapabilities(true);
            } catch (e) {
              showToast(e.message, true);
            }
          };
        }
      }

      if (state.mcpInvokeResult && state.mcpInvokeResult.connectorId === c.connectorId) {
        const res = state.mcpInvokeResult.result;
        const box = el(card, 'div', '', 'mcp-result-box');
        el(box, 'strong', '试调用结果 · ' + state.mcpInvokeResult.toolName);
        if (!res.success) {
          el(box, 'p', (res.errorCode || 'DENIED') + '：' + (res.errorMessage || '已拦截'), 'pv-sub');
        } else {
          el(box, 'p', (res.summary || '') + '（耗时 ' + res.latencyMs + 'ms）', 'pv-sub');
          if (res.columns?.length && res.rows?.length) {
            const wrap = el(box, 'div', '', 'pv-table-wrap');
            const tbl = el(wrap, 'table');
            const hr = el(tbl, 'tr');
            res.columns.forEach((col) => el(hr, 'th', col));
            for (const row of res.rows.slice(0, 6)) {
              const tr = el(tbl, 'tr');
              row.forEach((v) => el(tr, 'td', v ?? '—'));
            }
          }
        }
      }
    }
  }

  function renderAuditsTab(root, auditsList) {
    const card = el(root, 'div', '', 'pv-card');
    el(card, 'h2', '近期工具与扩展调用审计（租户隔离）');
    if (!auditsList.length) {
      el(card, 'p', '暂无工具调用审计记录，发起一次对话或试调用 MCP 工具后即可查看。', 'pv-sub');
      return;
    }
    const wrap = el(card, 'div', '', 'pv-table-wrap');
    const tbl = el(wrap, 'table');
    const hr = el(tbl, 'tr');
    ['时间', '工具 ID', '来源', '风险', '结果', '耗时', '摘要'].forEach((h) => el(hr, 'th', h));
    for (const a of auditsList) {
      const tr = el(tbl, 'tr');
      el(tr, 'td', a.createdAt ? new Date(a.createdAt).toLocaleTimeString('zh-CN') : '—');
      el(tr, 'td', a.toolId);
      el(tr, 'td', a.sourceType);
      const tdR = el(tr, 'td');
      el(tdR, 'span', a.riskLevel, 'risk-pill risk-' + String(a.riskLevel || 'l1').toLowerCase());
      const tdO = el(tr, 'td');
      el(tdO, 'span', a.outcome, a.outcome === 'COMPLETED' || a.outcome === 'LLM' ? 'pill pill-ok' : a.outcome === 'DENIED' ? 'pill pill-err' : 'pill pill-warn');
      el(tr, 'td', (a.latencyMs || 0) + ' ms', 'num');
      el(tr, 'td', a.detail || '—');
    }
  }

  // ==================== View 7 & 8: Knowledge Base & Files (v0.8 精简视图) ====================
  function openPopup(title) {
    const dlg = $('popup');
    dlg.replaceChildren();
    dlg.removeAttribute('style');
    dlg.className = '';
    const hdr = el(dlg, 'header');
    el(hdr, 'strong', title);
    const closeBtn = el(hdr, 'button', '×');
    closeBtn.type = 'button';
    closeBtn.ariaLabel = '关闭';
    closeBtn.onclick = () => dlg.close();
    if (!dlg.open) dlg.showModal();
    dlg.scrollTop = 0;
    return dlg;
  }

  function fmtBytes(n) {
    if (!n || n < 1024) return (n || 0) + ' B';
    if (n < 1048576) return (n / 1024).toFixed(1) + ' KB';
    return (n / 1048576).toFixed(2) + ' MB';
  }

  async function downloadBinary(url, fallbackName) {
    const auth = window.DataAgentBridge.getAuth();
    const r = await fetch(url, {
      headers: { Authorization: auth, 'X-Requested-With': 'XMLHttpRequest' },
      credentials: 'omit',
      cache: 'no-store',
    });
    if (!r.ok) throw new Error('下载失败 (HTTP ' + r.status + ')');
    const blob = await r.blob();
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    a.download = fallbackName || 'file';
    a.click();
    setTimeout(() => URL.revokeObjectURL(a.href), 5000);
  }

  async function exportArtifact(runId, format = 'xlsx') {
    try {
      const art = await req('/api/files/artifacts/export', {
        method: 'POST',
        body: { runId, format },
      });
      await downloadBinary('/api/files/artifacts/' + encodeURIComponent(art.artifactId) + '/download', art.fileName);
      showToast('已导出 ' + art.fileName);
      if (state.activeView === 'files') loadFiles().catch(() => {});
    } catch (e) {
      showToast(e.message, true);
    }
  }

  async function loadKnowledge() {
    const [bases, docs] = await Promise.all([
      req('/api/knowledge/bases'),
      req('/api/knowledge/docs' + (state.selectedKbId ? '?kbId=' + encodeURIComponent(state.selectedKbId) : '')),
    ]);
    state.kbBases = bases || [];
    state.kbDocs = docs || [];
    renderKnowledge();
  }

  function openCreateKbPopup() {
    const dlg = openPopup('新建知识库');
    const form = el(dlg, 'form', '', 'pv-form');
    const fName = el(form, 'label', '名称', 'pv-field');
    const iName = el(fName, 'input');
    iName.required = true;
    iName.maxLength = 120;
    const fScope = el(form, 'label', '作用域', 'pv-field');
    const sScope = el(fScope, 'select');
    [
      ['PERSONAL', '个人'],
      ['ORG', '企业公共'],
      ['PROJECT', '项目'],
    ].forEach(([v, l]) => {
      const o = el(sScope, 'option', l);
      o.value = v;
    });
    const fProj = el(form, 'label', '项目', 'pv-field');
    const sProj = el(fProj, 'select');
    [...($('domain')?.options || [])]
      .filter((o) => o.value !== 'general')
      .forEach((o) => {
        const opt = el(sProj, 'option', o.textContent);
        opt.value = o.value;
      });
    fProj.hidden = true;
    sScope.onchange = () => {
      fProj.hidden = sScope.value !== 'PROJECT';
    };
    const row = el(form, 'div', '', 'pv-actions');
    const ok = el(row, 'button', '创建', 'primary');
    ok.type = 'submit';
    form.onsubmit = async (e) => {
      e.preventDefault();
      try {
        await req('/api/knowledge/bases', {
          method: 'POST',
          body: {
            name: iName.value.trim(),
            scope: sScope.value,
            projectId: sScope.value === 'PROJECT' ? sProj.value : null,
          },
        });
        dlg.close();
        showToast('知识库已创建');
        await loadKnowledge();
      } catch (err) {
        showToast(err.message, true);
      }
    };
  }

  async function openDocDetailPopup(docId) {
    try {
      const detail = await req('/api/knowledge/docs/' + encodeURIComponent(docId));
      const d = detail.doc;
      const dlg = openPopup(d.title);
      const meta = el(dlg, 'div', '', 'popup-meta');
      el(meta, 'span', d.fileExt.toUpperCase(), 'cap-tag');
      el(meta, 'span', 'v' + d.versionNo, 'cap-tag');
      el(meta, 'span', fmtBytes(d.sizeBytes), 'cap-tag');
      el(meta, 'span', d.chunkCount + ' 分块', 'cap-tag');
      if (d.sha256) el(meta, 'span', 'SHA256 ' + d.sha256.slice(0, 12), 'cap-tag');
      for (const ch of detail.chunks || []) {
        const box = el(dlg, 'div', '', 'popup-chunk');
        el(box, 'small', (ch.headingPath || '') + (ch.locationLabel ? ' · ' + ch.locationLabel : ''), 'pv-sub');
        el(box, 'p', ch.content);
      }
    } catch (e) {
      showToast(e.message, true);
    }
  }

  function renderKnowledge() {
    const root = $('view-knowledge');
    if (!root) return;
    root.replaceChildren();

    const bar = el(root, 'div', '', 'kb-toolbar');
    const kbSel = el(bar, 'select');
    kbSel.ariaLabel = '筛选知识库';
    el(kbSel, 'option', '全部知识库').value = '';
    const scopeMap = { PERSONAL: '个人', PROJECT: '项目', ORG: '企业' };
    for (const kb of state.kbBases) {
      const opt = el(kbSel, 'option', kb.name + ' · ' + (scopeMap[kb.scope] || kb.scope) + ' (' + kb.docCount + ')');
      opt.value = kb.kbId;
    }
    kbSel.value = state.selectedKbId;
    kbSel.onchange = () => {
      state.selectedKbId = kbSel.value;
      loadKnowledge().catch((e) => showToast(e.message, true));
    };

    const qInput = el(bar, 'input');
    qInput.type = 'search';
    qInput.placeholder = '检索知识库';
    qInput.value = state.kbQuery;
    const runSearch = async () => {
      state.kbQuery = qInput.value.trim();
      if (!state.kbQuery) {
        state.kbHits = [];
        renderKnowledge();
        return;
      }
      try {
        state.kbHits = await req('/api/knowledge/search', {
          method: 'POST',
          body: {
            query: state.kbQuery,
            domainId: $('domain')?.value || 'general',
            kbId: state.selectedKbId || null,
            topK: 6,
          },
        });
        renderKnowledge();
      } catch (e) {
        showToast(e.message, true);
      }
    };
    qInput.onkeydown = (e) => {
      if (e.key === 'Enter') {
        e.preventDefault();
        runSearch();
      }
    };
    const searchBtn = el(bar, 'button', '检索', 'btn-outline');
    searchBtn.type = 'button';
    searchBtn.onclick = runSearch;

    const fileInput = el(bar, 'input');
    fileInput.type = 'file';
    fileInput.hidden = true;
    fileInput.onchange = async () => {
      const file = fileInput.files?.[0];
      fileInput.value = '';
      if (!file) return;
      const targetKb = state.selectedKbId || state.kbBases[0]?.kbId;
      if (!targetKb) return;
      try {
        const fd = new FormData();
        fd.append('file', file);
        await req('/api/knowledge/bases/' + encodeURIComponent(targetKb) + '/upload', {
          method: 'POST',
          body: fd,
        });
        showToast('已入库 ' + file.name);
        await loadKnowledge();
      } catch (e) {
        showToast(e.message, true);
      }
    };
    const upBtn = lgBtn(bar, '+ 上传文档', { tone: 'tinted', cls: 'btn-sm', radius: '10' });
    upBtn.onclick = () => fileInput.click();

    const newKbBtn = el(bar, 'button', '+ 新建库', 'btn-outline');
    newKbBtn.type = 'button';
    newKbBtn.onclick = openCreateKbPopup;

    if (state.kbHits.length) {
      const hitCard = el(root, 'div', '', 'pv-card');
      const hHead = el(hitCard, 'div', '', 'pv-card-head');
      el(hHead, 'h2', '检索结果 (' + state.kbHits.length + ')');
      const clr = el(hHead, 'button', '清除', 'btn-outline btn-sm');
      clr.type = 'button';
      clr.onclick = () => {
        state.kbHits = [];
        state.kbQuery = '';
        renderKnowledge();
      };
      for (const h of state.kbHits) {
        const btn = el(hitCard, 'button', '', 'kb-hit');
        btn.type = 'button';
        el(btn, 'strong', h.docTitle + ' · ' + (h.locationLabel || '正文'));
        el(btn, 'span', Math.round((h.hybridScore || 0) * 100) + '%', 'cap-tag');
        btn.onclick = () => {
          const dlg = openPopup(h.docTitle);
          const meta = el(dlg, 'div', '', 'popup-meta');
          el(meta, 'span', 'v' + h.docVersion, 'cap-tag');
          if (h.headingPath) el(meta, 'span', h.headingPath, 'cap-tag');
          if (h.locationLabel) el(meta, 'span', h.locationLabel, 'cap-tag');
          el(meta, 'span', '混合分 ' + h.hybridScore, 'cap-tag');
          const box = el(dlg, 'div', '', 'popup-chunk');
          el(box, 'p', h.snippet);
        };
      }
    }

    const card = el(root, 'div', '', 'pv-card');
    if (!state.kbDocs.length) {
      el(card, 'p', '暂无文档', 'pv-sub');
    } else {
      const wrap = el(card, 'div', '', 'pv-table-wrap');
      const tbl = el(wrap, 'table');
      const hr = el(tbl, 'tr');
      ['文档', '格式', '版本', '分块', '操作'].forEach((h) => el(hr, 'th', h));
      for (const d of state.kbDocs) {
        const tr = el(tbl, 'tr');
        const tdTitle = el(tr, 'td');
        const link = el(tdTitle, 'button', d.title, 'btn-outline btn-sm');
        link.type = 'button';
        link.onclick = () => openDocDetailPopup(d.docId);
        el(tr, 'td', d.fileExt.toUpperCase());
        el(tr, 'td', 'v' + d.versionNo);
        el(tr, 'td', String(d.chunkCount), 'num');
        const tdOp = el(tr, 'td');
        if (d.owned) {
          const del = el(tdOp, 'button', '删除', 'btn-danger');
          del.type = 'button';
          del.onclick = async () => {
            try {
              await req('/api/knowledge/docs/' + encodeURIComponent(d.docId), { method: 'DELETE' });
              showToast('已删除');
              await loadKnowledge();
            } catch (e) {
              showToast(e.message, true);
            }
          };
        } else {
          el(tdOp, 'small', '只读', 'pv-sub');
        }
      }
    }
    requestAnimationFrame(() => window.LiquidGlass?.refreshSurfaces?.());
  }

  async function loadFiles() {
    const data = await req('/api/files');
    state.uploadedFiles = data?.uploaded || [];
    state.artifactFiles = data?.artifacts || [];
    renderFiles();
  }

  async function openFilePreviewPopup(fileId) {
    try {
      const detail = await req('/api/files/uploaded/' + encodeURIComponent(fileId));
      const f = detail.file;
      const dlg = openPopup(f.fileName);
      const meta = el(dlg, 'div', '', 'popup-meta');
      el(meta, 'span', f.fileExt.toUpperCase(), 'cap-tag');
      el(meta, 'span', fmtBytes(f.sizeBytes), 'cap-tag');
      if (f.sha256) el(meta, 'span', 'SHA256 ' + f.sha256.slice(0, 12), 'cap-tag');
      if (detail.tabular) {
        const tp = detail.tabular;
        el(meta, 'span', tp.totalRows + ' 行 × ' + tp.columns.length + ' 列', 'cap-tag');
        if (tp.schema?.length) {
          const sWrap = el(dlg, 'div', '', 'pv-table-wrap');
          const st = el(sWrap, 'table');
          const shr = el(st, 'tr');
          ['列', '类型', '有效', '合计', '均值'].forEach((h) => el(shr, 'th', h));
          for (const col of tp.schema) {
            const tr = el(st, 'tr');
            el(tr, 'td', col.name);
            el(tr, 'td', col.inferredType);
            el(tr, 'td', String(col.nonNullCount), 'num');
            el(tr, 'td', col.sum == null ? '—' : fmtNum(col.sum), 'num');
            el(tr, 'td', col.avg == null ? '—' : fmtNum(col.avg), 'num');
          }
        }
        if (tp.previewRows?.length) {
          const pWrap = el(dlg, 'div', '', 'pv-table-wrap');
          const pt = el(pWrap, 'table');
          const phr = el(pt, 'tr');
          tp.columns.forEach((c) => el(phr, 'th', c));
          for (const row of tp.previewRows) {
            const tr = el(pt, 'tr');
            row.forEach((v) => el(tr, 'td', v || '—'));
          }
        }
      } else {
        for (const ch of detail.excerptChunks || []) {
          const box = el(dlg, 'div', '', 'popup-chunk');
          el(box, 'small', ch.locationLabel || '', 'pv-sub');
          el(box, 'p', ch.content);
        }
      }
    } catch (e) {
      showToast(e.message, true);
    }
  }

  function renderFiles() {
    const root = $('view-files');
    if (!root) return;
    root.replaceChildren();

    const bar = el(root, 'div', '', 'kb-toolbar');
    const seg = document.createElement('lg-segmented');
    seg.className = 'cap-sub-seg';
    seg.setAttribute('value', state.filesTab);
    seg.setAttribute('label', '文件分类');
    [
      ['uploaded', '上传文件 (' + state.uploadedFiles.length + ')'],
      ['artifacts', '生成成果 (' + state.artifactFiles.length + ')'],
    ].forEach(([v, l]) => {
      const b = document.createElement('button');
      b.type = 'button';
      b.value = v;
      b.textContent = l;
      seg.append(b);
    });
    bar.append(seg);
    seg.addEventListener('change', (e) => {
      state.filesTab = e.detail?.value || seg.value;
      renderFiles();
    });

    const fInput = el(bar, 'input');
    fInput.type = 'file';
    fInput.hidden = true;
    fInput.onchange = async () => {
      const file = fInput.files?.[0];
      fInput.value = '';
      if (!file) return;
      try {
        const fd = new FormData();
        fd.append('file', file);
        fd.append('projectId', $('domain')?.value || 'general');
        fd.append('indexToKb', 'true');
        await req('/api/files/upload', { method: 'POST', body: fd });
        showToast('已上传 ' + file.name);
        await loadFiles();
      } catch (e) {
        showToast(e.message, true);
      }
    };
    const upBtn = lgBtn(bar, '+ 上传文件', { tone: 'tinted', cls: 'btn-sm', radius: '10' });
    upBtn.onclick = () => fInput.click();

    const card = el(root, 'div', '', 'pv-card');
    if (state.filesTab === 'uploaded') {
      if (!state.uploadedFiles.length) {
        el(card, 'p', '暂无上传文件', 'pv-sub');
      } else {
        const wrap = el(card, 'div', '', 'pv-table-wrap');
        const tbl = el(wrap, 'table');
        const hr = el(tbl, 'tr');
        ['文件名', '类型', '大小', '时间', '操作'].forEach((h) => el(hr, 'th', h));
        for (const f of state.uploadedFiles) {
          const tr = el(tbl, 'tr');
          el(tr, 'td', f.fileName);
          el(tr, 'td', f.fileExt.toUpperCase() + (f.tabular ? ' · 表' : ''));
          el(tr, 'td', fmtBytes(f.sizeBytes), 'num');
          el(tr, 'td', f.createdAt ? new Date(f.createdAt).toLocaleString('zh-CN') : '—');
          const tdOp = el(tr, 'td');
          const ops = el(tdOp, 'div', '', 'pv-actions');
          const pv = el(ops, 'button', '预览', 'btn-outline btn-sm');
          pv.type = 'button';
          pv.onclick = () => openFilePreviewPopup(f.fileId);
          const dl = el(ops, 'button', '下载', 'btn-outline btn-sm');
          dl.type = 'button';
          dl.onclick = () => downloadBinary('/api/files/uploaded/' + encodeURIComponent(f.fileId) + '/download', f.fileName).catch((e) => showToast(e.message, true));
          const del = el(ops, 'button', '删除', 'btn-danger');
          del.type = 'button';
          del.onclick = async () => {
            try {
              await req('/api/files/uploaded/' + encodeURIComponent(f.fileId), { method: 'DELETE' });
              showToast('已删除');
              await loadFiles();
            } catch (e) {
              showToast(e.message, true);
            }
          };
        }
      }
    } else {
      if (!state.artifactFiles.length) {
        el(card, 'p', '暂无导出成果', 'pv-sub');
      } else {
        const wrap = el(card, 'div', '', 'pv-table-wrap');
        const tbl = el(wrap, 'table');
        const hr = el(tbl, 'tr');
        ['文件名', '格式', '大小', '时间', '操作'].forEach((h) => el(hr, 'th', h));
        for (const a of state.artifactFiles) {
          const tr = el(tbl, 'tr');
          el(tr, 'td', a.fileName);
          el(tr, 'td', a.format.toUpperCase());
          el(tr, 'td', fmtBytes(a.sizeBytes), 'num');
          el(tr, 'td', a.createdAt ? new Date(a.createdAt).toLocaleString('zh-CN') : '—');
          const tdOp = el(tr, 'td');
          const ops = el(tdOp, 'div', '', 'pv-actions');
          const dl = el(ops, 'button', '下载', 'btn-outline btn-sm');
          dl.type = 'button';
          dl.onclick = () => downloadBinary('/api/files/artifacts/' + encodeURIComponent(a.artifactId) + '/download', a.fileName).catch((e) => showToast(e.message, true));
          const del = el(ops, 'button', '删除', 'btn-danger');
          del.type = 'button';
          del.onclick = async () => {
            try {
              await req('/api/files/artifacts/' + encodeURIComponent(a.artifactId), { method: 'DELETE' });
              showToast('已删除');
              await loadFiles();
            } catch (e) {
              showToast(e.message, true);
            }
          };
        }
      }
    }
    requestAnimationFrame(() => window.LiquidGlass?.refreshSurfaces?.());
  }

  window.PlatformUI = {
    switchView,
    attachReportActions,
    exportArtifact,
    onLogin() {
      loadDataSources(false).catch(() => {});
      loadCapabilities(false).catch(() => {});
    },
  };
})();
