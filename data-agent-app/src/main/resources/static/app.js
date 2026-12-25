"use strict";
const $ = (id) => document.getElementById(id);
const add = (parent, tag, text, cls = "") => {
  const el = document.createElement(tag);
  el.className = cls;
  el.textContent = text ?? "";
  parent.append(el);
  return el;
};

window.addEventListener("pageshow", (e) => {
  if (e.persisted) location.reload();
});

const number = new Intl.NumberFormat("zh-CN", { maximumFractionDigits: 10 });
const THEME_KEY = "dataana.theme";
let currentTheme = "light";

function applyTheme(theme, persist = false) {
  const next = theme === "dark" ? "dark" : "light";
  currentTheme = next;
  document.documentElement.dataset.theme = next;
  if (persist) {
    try {
      localStorage.setItem(THEME_KEY, next);
    } catch {
      // Ignore storage quota / privacy mode failures.
    }
  }
  for (const id of ["theme-toggle", "gate-theme-toggle"]) {
    const seg = $(id);
    if (seg && seg.value !== next) seg.value = next;
  }
  requestAnimationFrame(() => {
    window.LiquidGlass?.refreshBackdrops?.();
    $("top-nav")?.moveTo?.($("top-nav").current ?? 0, true);
  });
}

(function initTheme() {
  let saved = null;
  try {
    saved = localStorage.getItem(THEME_KEY);
  } catch {
    saved = null;
  }
  applyTheme(saved === "dark" ? "dark" : "light", false);
  for (const id of ["theme-toggle", "gate-theme-toggle"]) {
    const seg = $(id);
    seg?.addEventListener("change", (e) => {
      const val = e.detail?.value || seg.value;
      applyTheme(val, true);
    });
  }
})();

const paths = {
  brand: "M5 17v-6M12 17V4M19 17V8",
  fresh: "M12 5v14M5 12h14",
  reset: "M12 5v14M5 12h14",
  menu: "M3 6h18M3 12h18M3 18h18",
  closeMenu: "M5 5l14 14M5 19L19 5",
  logout: "M10 4H4v16h6M9 12h12m-5-5 5 5-5 5",
  example: "M9 18h6M10 21h4M8 15C-2 1 26 1 16 15",
  submit: "M12 20V4M5 11l7-7 7 7",
  picker: "M3 6h7l2 2h9v12H3z",
  down: "M6 9l6 6 6-6",
  cancel: "M6 6h12v12H6z",
};

function icon(name) {
  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  svg.setAttribute("viewBox", "0 0 24 24");
  svg.setAttribute("aria-hidden", "true");
  const path = document.createElementNS(svg.namespaceURI, "path");
  path.setAttribute("d", paths[name]);
  svg.append(path);
  return svg;
}

function getButtonLabelHost(el) {
  return el?.querySelector?.(".lg-button__label") || el;
}

function setButtonText(el, text) {
  if (!el) return;
  const host = getButtonLabelHost(el);
  const textSpan = host.querySelector?.(".btn-text");
  if (textSpan) {
    textSpan.textContent = text;
    return;
  }
  const svgs = [...host.querySelectorAll(":scope > svg")];
  host.replaceChildren();
  const span = add(host, "span", text, "btn-text");
  for (const s of svgs) host.append(s);
  return span;
}

for (const name of Object.keys(paths)) {
  if (["down", "submit"].includes(name)) continue;
  document.querySelectorAll("#" + name + ",." + name).forEach((el) => {
    const host = getButtonLabelHost(el);
    host.prepend(icon(name));
  });
}
document.querySelector(".picker")?.append(icon("down"));

// Luminous Liquid Glass Orb Logo on empty workbench hero
(function buildAgentOrb() {
  const mark = $("mark");
  if (!mark) return;
  const orb = add(mark, "div", "", "agent-orb");
  const core = add(orb, "div", "", "agent-orb-core");
  core.append(icon("brand"));
  if (window.LiquidGlass?.createGlass) {
    window.LiquidGlass.createGlass(core, {
      fit: true,
      radius: 34,
      refraction: 14,
      bezel: 0.72,
      curvature: 3,
      chroma: 0.16,
      specular: 0.75,
      specularWidth: 2,
    });
  }
})();

// Enhance #submit with inline arrow icon while keeping exact textContent
(function enhanceSubmitButton() {
  const btn = $("submit");
  if (!btn) return;
  const host = getButtonLabelHost(btn);
  const label = host.textContent.trim() || "发送";
  host.replaceChildren();
  add(host, "span", label, "btn-text");
  host.append(icon("submit"));
})();

// Animated execution dot matrix
for (let i = 0; i < 121; i++) {
  const dot = add($("matrix"), "i");
  const r = Math.hypot((i % 11) - 5, Math.floor(i / 11) - 5);
  dot.style.opacity = String(0.08 + 0.85 * Math.exp(-((r - 3) ** 2)));
  dot.style.animationDelay = -r * 0.25 + "s";
}

function stage(type, payload) {
  const label = {
    status: payload.message ? finding(payload.message) : states[payload.state],
    plan: "制定分析计划",
    tool_started: "查询数据",
    tool_finished: "检查查询结果",
    result: "整理报告",
    clarify: "等待补充",
    done: "读取分析结果",
  }[type];
  if (!label) return;
  const phases = $("phases");
  if (phases.lastElementChild?.textContent !== label) {
    $("matrix").style.transform =
      "rotate(" + $("steps").childElementCount * 45 + "deg)";
    const line = add(phases, "div", label);
    line.prepend(add(line, "i"));
    if (phases.children.length > 4) phases.firstChild.remove();
  }
  $("state").textContent = $("goal").placeholder = label;
}

function chart(parent, rows, metric, title, partial = false) {
  const fig = add(parent, "div", "", "figure");
  const [now, prev] = [1, 2].map((i) => rows.reduce((sum, r) => sum + r[i], 0));
  const dates = title.match(/\d{4}-\d\d-\d\d/g);
  const info = add(fig, "div", "", "info");
  add(info, "small", metric + " · 美元" + (partial ? " · 已展示行合计" : ""));
  const total = add(info, "div", "", "total");
  add(total, "b", "$" + number.format(now));
  const diff = now - prev;
  add(
    total,
    "span",
    prev === 0
      ? "基期为零"
      : (diff > 0 ? "+" : "") + ((100 * diff) / prev).toFixed(2) + "%",
    diff > 0 ? "is-up" : diff < 0 ? "is-down" : "",
  );
  add(
    info,
    "small",
    "基期 $" +
      number.format(prev) +
      "　" +
      (diff < 0 ? "减少" : diff > 0 ? "增加" : "持平") +
      (diff ? " $" + number.format(Math.abs(diff)) : ""),
  );
  const legend = add(fig, "div", "", "legend");
  ["基期", "本期"].forEach((name, i) =>
    add(legend, "span", name + (dates?.length === 2 ? " " + dates[1 - i] : "")),
  );
  const max = Math.max(...rows.flatMap((r) => r.slice(1))) || 1;
  const unit = 10 ** Math.floor(Math.log10(max / 4));
  const step = Math.ceil(max / 4 / unit) * unit;
  const grid = add(fig, "div", "", "grid");
  for (let i = 4; i >= 0; i--)
    add(grid, "div", number.format(step * i), "tick");
  const plot = add(grid, "div", "", "plot");
  for (const [name, current, base] of rows) {
    const pair = add(plot, "button", "", "pair");
    pair.type = "button";
    pair.setAttribute(
      "aria-label",
      name +
        "，基期 " +
        base +
        "，本期 " +
        current +
        "，差额 " +
        number.format(current - base) +
        " 美元",
    );
    for (const v of [base, current]) {
      const bar = add(pair, "span", "", "bar");
      bar.style.height = (v / (step * 4)) * 100 + "%";
      add(bar, "b", number.format(v));
    }
    add(pair, "span", name, "category");
    const tip = add(
      pair,
      "span",
      name +
        " · " +
        (current === base
          ? "持平"
          : (current > base ? "增加" : "减少") +
            " $" +
            number.format(Math.abs(current - base))),
      "delta",
    );
    function show(on) {
      tip.hidden = !on;
      if (on) {
        const box = pair.getBoundingClientRect();
        const labels = [...pair.querySelectorAll("b")].map((b) =>
          b.getBoundingClientRect(),
        );
        const height = tip.offsetHeight;
        for (let y = box.height - height - 6; y >= -26; y -= 4) {
          if (
            labels.every(
              (r) =>
                r.bottom + 3 <= box.top + y ||
                r.top - 3 >= box.top + y + height,
            )
          ) {
            tip.style.bottom = box.height - y - height + "px";
            break;
          }
        }
      }
      pair.setAttribute("aria-expanded", String(on));
    }
    show(false);
    pair.onpointerenter = (e) => {
      if (e.pointerType === "mouse") show(true);
    };
    pair.onpointerleave = () => show(pair.classList.contains("selected"));
    pair.onclick = () => show(pair.classList.toggle("selected"));
    pair.onblur = () => {
      pair.classList.remove("selected");
      show(false);
    };
    pair.onkeydown = (e) => {
      if (e.key === "Escape") {
        e.stopPropagation();
        pair.classList.remove("selected");
        show(false);
      }
    };
  }
  return fig;
}

chart(
  $("sample"),
  [
    ["亚太", 685, 700],
    ["欧洲", 220, 950],
    ["北美", 735, 700],
  ],
  "GMV",
  "2026-12-20 vs 2026-12-19",
);

const states = {
  CONFIRM: "等待授权",
  QUEUED: "排队中",
  RUNNING: "分析中",
  WAITING_TOOL: "等待查询",
  WAITING_USER: "待补充",
  COMPLETED: "已完成",
  CANCELLED: "已取消",
  FAILED: "失败",
  TIMED_OUT: "已超时",
  PARTIAL: "部分完成",
};

const examples = {
  general: "帮我写一份春节活动公告",
  ecommerce: "12 月 20 日的 GMV 比前一天少了多少？哪个地区变化最大？",
  saas: "对比 11 月末和 12 月 20 日，哪些套餐影响了 MRR？",
};

let capabilities = [];
let attachedFiles = [];
let auth = "",
  session,
  run,
  controller,
  timer,
  generation = 0,
  listing = 0;

function notify(message, isError = false) {
  if (window.LiquidGlass?.toast) {
    window.LiquidGlass.toast(message, {
      icon: isError ? "alert" : "check",
      duration: isError ? 4600 : 3200,
      tone: currentTheme === "dark" ? "dark" : "light",
      backdrop: "#lg-ambient",
    });
    return;
  }
  $("error").hidden = false;
  $("error").textContent = message;
  clearTimeout(timer);
  timer = setTimeout(() => ($("error").hidden = true), isError ? 5000 : 3400);
}

function warn(e) {
  if (e.name === "AbortError") return;
  const msg = e instanceof TypeError ? "网络连接失败，请重试。" : e.message;
  notify(msg, true);
}

async function api(path = "", body, signal, cursor) {
  const headers = { Authorization: auth, "X-Requested-With": "XMLHttpRequest" };
  if (body) headers["Content-Type"] = "application/json";
  if (cursor != null) headers["Last-Event-ID"] = String(cursor);
  const r = await fetch("/api/runs" + path, {
    headers,
    signal,
    credentials: "omit",
    cache: "no-store",
    method: body ? "POST" : "GET",
    body: JSON.stringify(body),
  });
  if (!r.ok)
    throw Error(
      {
        401: "账号或密码错误，请重新登录。",
        404: "未找到分析。",
        409: "任务状态已变更，请从历史重新打开。",
      }[r.status] || "请求失败，请检查输入或重试。",
    );
  return cursor == null ? r.json() : r;
}

async function historyPage() {
  const ticket = ++listing;
  const items = [];
  do {
    const page = await api("?offset=" + items.length);
    if (ticket !== listing) return;
    items.push(...page);
    if (page.length < 50) break;
  } while (true);
  workspace.history(items);
}

function clearRun() {
  generation++;
  workspace.reset();
  document.body.className = "empty";
  $("live").hidden = true;
  $("phases").replaceChildren();
  $("goal").readOnly = false;
  $("goal").rows = 2;
  controller?.abort();
  run = null;
  $("side").classList.remove("open");
  for (const b of $("history").children) b.classList.remove("active");
  $("steps").replaceChildren();
  $("report").replaceChildren();
  $("goal").value = "";
  attachedFiles = [];
  renderAttachedFiles();
  $("state").textContent = "";
  $("cancel").hidden = $("progress").hidden = $("error").hidden = true;
  $("progress").open = false;
  $("domain").disabled = $("ask").hidden = $("example").hidden = false;
  $("title").textContent = "今天想完成什么？";
  $("prompt").textContent = "提问、写作或分析";
  setButtonText($("submit"), "发送");
  $("domain").onchange();
  window.scrollTo(0, 0);
  requestAnimationFrame(() => window.LiquidGlass?.refreshSurfaces?.());
}

$("domain").onchange = () => {
  $("goal").placeholder =
    examples[$("domain").value] ||
    "例如：分析最近7天销售额下降的原因，并拆解核心渠道与品类";
  session = crypto.randomUUID();
};

$("fresh").onclick = $("reset").onclick = () => {
  window.PlatformUI?.switchView("workbench");
  clearRun();
};

$("example").onclick = () => {
  $("goal").value = $("goal").placeholder;
  $("goal").focus();
};

function renderAttachedFiles() {
  const host = $("attached-files");
  if (!host) return;
  host.replaceChildren();
  host.hidden = !attachedFiles.length;
  for (const f of attachedFiles) {
    const chip = add(host, "span", "", "attached-chip");
    add(chip, "span", f.fileName);
    const del = add(chip, "button", "×", "attached-del");
    del.type = "button";
    del.ariaLabel = "移除附件";
    del.onclick = () => {
      attachedFiles = attachedFiles.filter((x) => x.fileId !== f.fileId);
      renderAttachedFiles();
    };
  }
}

$("attach-file")?.addEventListener("click", () => $("attach-input")?.click());
$("attach-input")?.addEventListener("change", async (e) => {
  const file = e.target.files?.[0];
  e.target.value = "";
  if (!file) return;
  try {
    const fd = new FormData();
    fd.append("file", file);
    fd.append("projectId", $("domain").value || "general");
    fd.append("indexToKb", "true");
    const r = await fetch("/api/files/upload", {
      method: "POST",
      headers: { Authorization: auth, "X-Requested-With": "XMLHttpRequest" },
      body: fd,
      credentials: "omit",
    });
    const data = await r.json();
    if (!r.ok) throw Error(data?.error || "附件上传失败");
    if (data?.file?.fileId) {
      attachedFiles.push({ fileId: data.file.fileId, fileName: data.file.fileName });
      renderAttachedFiles();
      notify("已附加 " + data.file.fileName);
    }
  } catch (err) {
    warn(err);
  }
});

// Quick prompt chips on empty workbench
document.querySelectorAll(".quick-chip").forEach((chip) => {
  chip.addEventListener("click", () => {
    const dom = chip.dataset.domain;
    if (dom && [...$("domain").options].some((o) => o.value === dom)) {
      $("domain").value = dom;
      $("domain").onchange();
    }
    $("goal").value = chip.dataset.prompt || "";
    $("goal").focus();
  });
});

// Liquid Glass scenario dropdown menu
$("scenario-menu")?.addEventListener("select", (e) => {
  const val = e.detail?.value;
  if (val === "ecommerce:gmv") {
    $("domain").value = "ecommerce";
    $("domain").onchange();
    $("goal").value = examples.ecommerce;
  } else if (val === "saas:mrr") {
    $("domain").value = "saas";
    $("domain").onchange();
    $("goal").value = examples.saas;
  } else {
    $("goal").value =
      "分析当前数据源核心指标趋势与主要异常驱动因素，并给出可执行优化建议";
  }
  $("goal").focus();
});

$("menu").onclick = () => {
  $("side").classList.add("open");
  requestAnimationFrame(() => window.LiquidGlass?.refreshSurfaces?.());
  $("closeMenu").focus();
};

document.addEventListener("keydown", (e) => {
  if (
    e.key === "Escape" &&
    !$("popup").open &&
    $("side").classList.contains("open")
  ) {
    $("closeMenu").click();
    $("menu").focus();
  }
});

document.addEventListener("pointerdown", (e) => {
  if (!$("popup").open && !$("side").contains(e.target))
    $("side").classList.remove("open");
});

$("closeMenu").onclick = () => $("side").classList.remove("open");
$("logout").onclick = () => location.reload();

$("login").onsubmit = async (e) => {
  e.preventDefault();
  const button = e.submitter || $("login-submit");
  if (button) button.disabled = true;
  try {
    const bytes = new TextEncoder().encode(
      $("user").value + ":" + $("password").value,
    );
    $("password").value = "";
    auth = "Basic " + btoa(String.fromCharCode(...bytes));
    capabilities = await api("/assistant/capabilities");
    if (!capabilities.includes("REPLY")) {
      document.querySelector('.quick-chip[data-domain="general"]').hidden =
        true;
    }
    if (!capabilities.includes("ANALYSIS")) {
      $("domain").value = "general";
      $("quick-prompts").hidden = true;
      $("scenario-menu").hidden = true;
      $("domain").closest("label").hidden = true;
    }
    await historyPage();
    $("identity").textContent = $("user").value;
    $("identity").dataset.initial = $("user").value[0].toUpperCase();
    $("gate").hidden = true;
    $("desk").hidden = false;
    clearRun();
    window.PlatformUI?.onLogin();
    requestAnimationFrame(() => {
      window.LiquidGlass?.refreshSurfaces?.();
      $("top-nav")?.moveTo?.($("top-nav").current ?? 0, true);
    });
  } catch (e) {
    auth = "";
    warn(e);
  } finally {
    if (button) button.disabled = false;
  }
};

// Localize only known deterministic report templates. Preserve arbitrary model output.
function finding(text) {
  return text
    .replace(/^\[E\d+\] /, "")
    .replace(
      /^Total changed from (\S+) to (\S+) \(delta (\S+), (\S+)\)\.$/,
      "总额从 $1 变为 $2，变化 $3（$4）。",
    )
    .replace(
      /^Primary driver: (.+) \(delta (\S+), contribution share (\S+)\)\.$/,
      "主要影响来自 $1，变化 $2，占净变化的 $3。",
    )
    .replace(
      /^attempts across (\d+) groups: total=(\d+), max=(\d+) \((.+)\), min=(\d+) \((.+)\)\.$/,
      "共 $2 次支付尝试，分为 $1 组。最多为 $4（$3 次），最少为 $6（$5 次）。",
    )
    .replace(
      /^Top segment '(.+)' accounts for (\S+) of attempts\.$/,
      "$1 占支付尝试的 $2。",
    )
    .replace(
      /^Turn (\d+): planning next analytical action$/,
      "第 $1 轮，正在规划分析步骤",
    )
    .replace(
      /^All quantitative values are grounded in server-verified read-only queries. Correlation does not imply causation.$/,
      "数值源自服务端校验的只读查询。相关性不代表因果关系。",
    );
}

function report(data, source = run) {
  const root = $("report"),
    cards = data.evidenceCards || [];
  root.replaceChildren();

  let renderedCompChart = false;
  cards.forEach((c) => {
    const cols = c.columns.map((x) => x.toLowerCase());
    if (
      ["current_gmv", "current_mrr"].includes(cols[1]) &&
      cols[2] === "baseline_" + cols[1].slice(8) &&
      c.rows.length &&
      c.rows.length <= 12 &&
      c.rows.every(
        (r) =>
          r.length === 3 &&
          r.slice(1).every((v) => Number.isFinite(v) && v >= 0),
      )
    ) {
      chart(root, c.rows, cols[1].slice(8).toUpperCase(), c.title, c.truncated);
      renderedCompChart = true;
    }
  });
  if (
    !renderedCompChart &&
    Array.isArray(data.chartSpecs) &&
    data.chartSpecs.length
  ) {
    for (const spec of data.chartSpecs.slice(0, 2)) {
      const pts = Array.isArray(spec.series)
        ? spec.series.filter((p) => Number.isFinite(Number(p.y)))
        : [];
      if (!pts.length) continue;
      const box = add(root, "div", "", "generic-chart");
      add(box, "h3", spec.title || "数据可视化");
      const maxVal = Math.max(...pts.map((p) => Math.abs(Number(p.y))), 1);
      for (const pt of pts.slice(0, 10)) {
        const row = add(box, "div", "", "gc-row");
        add(row, "span", String(pt.x ?? ""));
        const track = add(row, "div", "", "gc-track");
        const fill = add(track, "div", "", "gc-fill");
        fill.style.width =
          Math.max(4, Math.min(100, (Math.abs(Number(pt.y)) / maxVal) * 100)) +
          "%";
        add(row, "span", number.format(Number(pt.y)), "num");
      }
    }
  }

  const bodyCard = add(root, "div", "", "report-solid-card");
  const groups = new Map();

  add(
    bodyCard,
    "p",
    data.executiveSummary || data.rawFallbackText,
    "report-summary",
  );
  for (const c of data.conclusions || []) {
    const key = (c.evidenceIds || []).join(",");
    const first = !groups.has(key);
    if (first) groups.set(key, add(bodyCard, "div", "", "group"));
    const group = groups.get(key);
    const refs = first ? add(group, "div", "", "refs") : null;
    const p = add(
      group,
      "p",
      c.statement === data.executiveSummary ? "" : finding(c.statement),
    );
    if (!c.verified) add(p, "small", "待核实");
    if (first)
      for (const id of c.evidenceIds || []) {
        const i = cards.findIndex((x) => x.evidenceId === id);
        if (i >= 0)
          add(refs, "button", "证据 " + (i + 1), "ref").onclick = () => {
            const target = $("card" + i);
            target.focus();
            target.scrollIntoView({ block: "start" });
          };
      }
  }
  for (const [i, c] of cards.entries()) {
    const part = add(bodyCard, "section");
    part.id = "card" + i;
    part.tabIndex = -1;
    add(part, "h2", "证据 " + (i + 1) + "　" + c.title);

    const table = add(add(part, "div", "", "scroll"), "table");
    const head = add(table, "tr");
    for (const col of c.columns) add(head, "th", col);
    for (const row of c.rows) {
      const tr = add(table, "tr");
      for (const v of row)
        add(
          tr,
          "td",
          typeof v === "number" ? number.format(v) : (v ?? "—"),
          typeof v === "number" ? "num" : "",
        );
    }
    add(
      part,
      "small",
      c.rowCount + " 行" + (c.truncated ? "（仅展示部分）" : ""),
    );
    if (c.sql) {
      const d = add(part, "details");
      add(d, "summary", "查看 SQL");
      add(d, "pre", c.sql);
    }
  }
  if (Array.isArray(data.recommendations) && data.recommendations.length) {
    const recBox = add(bodyCard, "div", "", "report-recs");
    add(recBox, "h3", "优化建议");
    const ul = add(recBox, "ul");
    for (const r of data.recommendations) add(ul, "li", r);
  }
  if (run?.runId && window.PlatformUI) {
    window.PlatformUI.attachReportActions(bodyCard, source);
  }
  for (const item of [
    ...(data.assumptions || []),
    ...(data.dataGaps || []),
    data.disclaimer,
  ].filter(Boolean))
    add(bodyCard, "p", finding(item), "report-footnote");
  if (data.stopReason)
    add(
      bodyCard,
      "small",
      "结束原因　" +
        ({
          INVALID_DECISION: "模型未返回有效分析指令，请检查模型配置",
          BUDGET_EXHAUSTED: "已达到分析预算",
          MODEL_NO_ELIGIBLE_CANDIDATE: "没有可用的模型，请稍后重试",
          MODEL_FINISH: "模型已完成分析",
        }[data.stopReason] || data.stopReason),
    );
}

function openRun(item) {
  window.PlatformUI?.switchView("workbench");
  clearRun();
  controller = new AbortController();
  session = item.sessionId;
  run = item;
  workspace.start(item);
  $("cancel").hidden = [
    "FAILED",
    "PARTIAL",
    "TIMED_OUT",
    "COMPLETED",
    "CANCELLED",
  ].includes(run.state);
  $("state").textContent = states[run.state];
  $("title").textContent = item.goal;
  $("domain").value = item.domainId;
  $("domain").disabled = $("ask").hidden = $("example").hidden = true;
  $("progress").hidden = false;
  document.body.className = "running";
  $("live").hidden = $("ask").hidden = false;
  $("goal").readOnly = true;
  $("goal").rows = 1;
  $("goal").placeholder = "正在读取执行记录…";
  $("progress").open = false;
  $("progress").querySelector("summary").textContent = "执行记录";
  for (const b of $("history").children)
    b.classList.toggle("active", b.dataset.id === run.runId);
  requestAnimationFrame(() => window.LiquidGlass?.refreshSurfaces?.());
  watch(
    (item.runId.startsWith("t-") ? "/assistant/" : "/") + item.runId,
    controller.signal,
  );
}

function readEvent(block) {
  const type = /^event:\s*(\w+)/m.exec(block)?.[1];
  const payload = JSON.parse(
    block
      .split("\n")
      .filter((x) => x.startsWith("data:"))
      .map((x) => x.slice(5))
      .join("\n"),
  );
  const label = {
    plan: payload.steps?.join(" → "),
    tool_started: "正在查询 " + payload.tool,
    tool_finished: payload.tool + " · " + payload.status,
    clarify: payload.question,
    status: payload.message || states[payload.state],
  }[type];
  return { type, payload, label };
}

async function watch(path, signal) {
  let cursor = 0,
    question = "",
    delay = 800,
    ended = false,
    retries = 0;
  while (!signal.aborted) {
    try {
      let eventsPath = path;
      if (path.startsWith("/assistant/")) {
        const turn = await api(path, undefined, signal);
        if (signal.aborted) return;
        const labels = {
          PROPOSAL: "制定方案",
          REPLY: "起草回答",
          STATUS: "读取状态",
          MEMORY: "引用历史",
          EDIT: "复算与编辑",
          MATH: "精确计算",
          KNOWLEDGE: "检索项目知识",
          ANALYSIS: "只读分析",
          DENY: "风险拦截",
          CLARIFY: "补充条件",
        };
        $("progress").querySelector("summary").textContent =
          turn.steps.length +
          "/" +
          turn.plan.length +
          " · " +
          turn.plan.map((x) => labels[x]).join(" → ") +
          (turn.skillName ? " · 技能：" + turn.skillName : "");
        if (!turn.childId) {
          if (turn.state === "RUNNING") {
            await new Promise((resolve) => setTimeout(resolve, 250));
            continue;
          }
          ended = true;
        } else eventsPath = "/" + turn.childId;
      }
      if (!ended) {
        const response = await api(
          eventsPath + "/events",
          undefined,
          signal,
          cursor,
        );
        let buffer = "";
        for await (const chunk of response.body.pipeThrough(
          new TextDecoderStream(),
        )) {
          if (signal.aborted) return;
          buffer += chunk;
          buffer = buffer.replaceAll("\r\n", "\n");
          let end;
          while ((end = buffer.indexOf("\n\n")) >= 0) {
            const block = buffer.slice(0, end);
            buffer = buffer.slice(end + 2);
            const id = Number(/^id:\s*(\d+)/m.exec(block)?.[1]);
            if (!id || id <= cursor) continue;
            const { type, payload, label } = readEvent(block);
            if (label) {
              add($("steps"), "li", finding(label));
              $("state").textContent =
                type === "plan"
                  ? "已制定计划"
                  : type === "clarify"
                    ? "待补充"
                    : finding(label);
            }
            stage(type, payload);
            if (type === "clarify") question = payload.question;
            if (type === "done") ended = true;
            $("progress").querySelector("summary").textContent =
              "执行记录 · " + $("steps").childElementCount + " 条";
            cursor = id;
            delay = 800;
          }
        }
      }
    } catch (e) {
      if (signal.aborted) return;
    }
    try {
      const snapshot = await api(path, undefined, signal);
      if (signal.aborted) return;
      run = { ...snapshot, goal: run.goal };
      if (snapshot.plan && snapshot.state === "RUNNING" && ended) {
        await new Promise((resolve) => setTimeout(resolve, 200));
        continue;
      }
      if (
        snapshot.plan &&
        snapshot.state !== "RUNNING" &&
        (ended || question || retries >= 2)
      ) {
        for (const step of snapshot.steps)
          add($("steps"), "li", step.action + " · " + step.output);
        if (snapshot.error) add($("answer"), "p", snapshot.error);
        if (
          snapshot.state === "CONFIRM" ||
          (["FAILED", "PARTIAL", "CANCELLED", "TIMED_OUT"].includes(
            snapshot.state,
          ) &&
            snapshot.retries < 2 &&
            (snapshot.confirmed ||
              !snapshot.plan.includes("ANALYSIS") ||
              ["saas", "ecommerce"].includes(snapshot.domainId)))
        ) {
          const confirm = snapshot.state === "CONFIRM";
          if (confirm)
            add(
              $("answer"),
              "p",
              "将使用当前数据源进行只读查询，分析模型会处理所需的元数据与结果。",
            );
          const b = add(
            $("answer"),
            "button",
            confirm ? "确认只读查询" : "重试未完成步骤",
            "artifact",
          );
          b.onclick = () => mutate(confirm ? "confirm" : "retry");
          $("live").hidden = true;
          $("state").textContent = states[snapshot.state];
          if (confirm) {
            $("ask").hidden = true;
            historyPage().catch(warn);
            return;
          }
        }
      }
      const waiting = run.state === "WAITING_USER";
      const done = [
        "FAILED",
        "PARTIAL",
        "TIMED_OUT",
        "COMPLETED",
        "CANCELLED",
      ].includes(run.state);
      if (
        (waiting && question) ||
        (done && ended) ||
        ((waiting || done) && ++retries >= 3)
      ) {
        $("state").textContent = states[run.state];
        document.body.className = waiting ? "waiting" : "finished";
        $("goal").readOnly = false;
        $("live").hidden = true;
        $("progress").open = waiting;
        $("cancel").hidden = done;
        $("ask").hidden = false;
        $("prompt").textContent = waiting
          ? question || "请补充信息"
          : "继续追问";
        $("goal").placeholder = waiting
          ? "输入补充信息"
          : "继续提问，或引用之前的结果";
        setButtonText($("submit"), waiting ? "提交补充" : "追问");
        workspace.finish(run);
        historyPage().catch(warn);
        requestAnimationFrame(() => window.LiquidGlass?.refreshSurfaces?.());
        return;
      }
    } catch (e) {
      if (signal.aborted) return;
    }
    $("state").textContent = $("goal").placeholder = "连接中断，正在恢复进度…";
    await new Promise((resolve) => setTimeout(resolve, delay));
    delay = Math.min(delay * 2, 8000);
  }
}

async function mutate(action) {
  const current = generation,
    goal = $("goal").value.trim();
  if ((!action || action === "clarify") && !goal) return;
  $("submit").disabled = $("cancel").disabled = true;
  try {
    if (!action && (await workspace.rechart(goal))) return;
    if (current !== generation) return;
    const body = ["cancel", "confirm", "retry"].includes(action)
      ? {}
      : action === "clarify"
        ? { questionId: run.pendingQuestionId, answer: goal }
        : {
            replyToTurnId: run?.runId.startsWith("t-") ? run.runId : null,
            evidenceTurnId: workspace.source(),
            domainId: $("domain").value,
            sessionId: session,
            mode: workspace.mode(),
            skillId:
              $("skill-select")?.value && $("skill-select").value !== "auto"
                ? $("skill-select").value
                : null,
            fileIds: attachedFiles.length ? attachedFiles.map((f) => f.fileId) : null,
            clientRequestId: crypto.randomUUID(),
            goal,
          };
    const prefix = !action || run.runId.startsWith("t-") ? "/assistant" : "";
    const data = await api(
      prefix + (action ? "/" + run.runId + "/" + action : ""),
      body,
    );
    if (current !== generation) return;
    if (!action && attachedFiles.length) {
      attachedFiles = [];
      renderAttachedFiles();
    }
    openRun({ ...data, goal: action ? $("title").textContent : goal });
    historyPage().catch(warn);
  } catch (e) {
    warn(e);
  } finally {
    $("submit").disabled = $("cancel").disabled = false;
  }
}

$("ask").onsubmit = (e) => {
  e.preventDefault();
  if ($("goal").readOnly || $("submit").disabled) return;
  mutate(run?.state === "WAITING_USER" ? "clarify" : "");
};

$("cancel").onclick = () => mutate("cancel");

window.DataAgentBridge = {
  getAuth: () => auth,
  warn,
  notify,
  openRun,
  historyPage,
  number,
  states,
  clearRun,
  getTheme: () => currentTheme,
  setTheme: (t) => applyTheme(t, true),
  setDomainOptions(list) {
    const sel = $("domain");
    const prev = sel.value;
    sel.replaceChildren();
    add(sel, "option", "通用 · 无数据源").value = "general";
    if (!capabilities.includes("ANALYSIS")) return;
    add(sel, "option", "电商交易").value = "ecommerce";
    add(sel, "option", "SaaS 订阅").value = "saas";
    for (const ds of list || []) {
      if (ds.builtin) continue;
      const opt = add(sel, "option", ds.name + " (" + ds.sourceType + ")");
      opt.value = ds.datasourceId;
    }
    if ([...sel.options].some((o) => o.value === prev)) sel.value = prev;
  },
  setSkillOptions(list) {
    const sel = $("skill-select");
    if (!sel) return;
    const prev = sel.value || "auto";
    sel.replaceChildren();
    add(sel, "option", "技能：自动匹配").value = "auto";
    for (const sk of list || []) {
      if (!sk.enabled) continue;
      add(sel, "option", "技能：" + sk.name).value = sk.skillId;
    }
    if ([...sel.options].some((o) => o.value === prev)) sel.value = prev;
  },
  selectSkill(skillId, requiresDataSource = false) {
    const sel = $("skill-select");
    if (sel && [...sel.options].some((o) => o.value === skillId)) {
      sel.value = skillId;
    }
    if (requiresDataSource && $("domain").value === "general") {
      const dsOpt = [...$("domain").options].find((o) => o.value !== "general");
      if (dsOpt) {
        $("domain").value = dsOpt.value;
        $("domain").onchange();
      }
    }
    $("goal").focus();
  },
};
