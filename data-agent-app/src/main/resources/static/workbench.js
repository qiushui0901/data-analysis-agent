"use strict";
const workspace = (() => {
  const popup = $("popup"),
    panel = $("results"),
    detail = $("detail");
  const mobile = matchMedia("(max-width:940px)"),
    dark = matchMedia("(prefers-color-scheme:dark)");
  const kinds = { bar: "柱状图", line: "折线图", pie: "饼图" };
  let items = [],
    versions = [],
    selected,
    current,
    timer;
  const key = (name) => "workspace." + $("user").value + "." + name;
  const pref = (name) => localStorage.getItem(key(name));
  const save = (name, value) => localStorage.setItem(key(name), value);
  const mode = () => pref("mode") || "standard";
  function button(parent, label, action) {
    const b = add(parent, "button", label);
    b.type = "button";
    b.onclick = () =>
      Promise.resolve()
        .then(() => action(b))
        .catch(warn);
    return b;
  }
  function options(parent, values, value, change) {
    const s = add(parent, "select");
    for (const [id, label] of Object.entries(values))
      add(s, "option", label).value = id;
    s.value = value;
    s.onchange = () => change(s.value);
    return s;
  }
  function dialog(title, anchor) {
    popup.replaceChildren();
    popup.removeAttribute("style");
    popup.className = anchor ? "anchored" : "";
    const header = add(popup, "header");
    add(header, "strong", title);
    button(header, "×", () => popup.close()).ariaLabel = "关闭";
    if (!popup.open) popup.showModal();
    popup.scrollTop = 0;
    if (anchor) {
      const rect = anchor.getBoundingClientRect();
      requestAnimationFrame(() => {
        if (!popup.classList.contains("anchored")) return;
        popup.style.left =
          Math.max(8, Math.min(innerWidth - popup.offsetWidth - 8, rect.left)) +
          "px";
        popup.style.top =
          Math.max(
            8,
            Math.min(
              innerHeight - popup.offsetHeight - 8,
              rect.top - popup.offsetHeight - 4,
            ),
          ) + "px";
      });
    }
  }
  popup.onclick = (e) => {
    if (e.target !== popup) return;
    const r = popup.getBoundingClientRect();
    if (
      e.clientX < r.left ||
      e.clientX > r.right ||
      e.clientY < r.top ||
      e.clientY > r.bottom
    )
      popup.close();
  };
  function download(name, content, type = "application/json") {
    const a = document.createElement("a");
    a.href = URL.createObjectURL(new Blob([content], { type }));
    a.download = name;
    a.click();
    setTimeout(() => URL.revokeObjectURL(a.href), 5000);
  }
  const title = (i) => i.title || i.goal;
  const path = (i) => "/" + i.runId;
  const thread = (i) =>
    items
      .filter((x) => x.domainId === i.domainId && x.sessionId === i.sessionId)
      .reverse();
  async function snapshot(i) {
    const [data, edits] = await Promise.all([
      api((i.runId.startsWith("t-") ? "/assistant" : "") + path(i)),
      api(path(i) + "/charts"),
    ]);
    return { ...i, ...data, edits };
  }
  function menu(i, anchor) {
    dialog("会话操作", anchor);
    async function update(change) {
      await api(path(i) + "/organization", {
        title: i.title,
        pinned: i.pinned,
        archived: i.archived,
        ...change,
      });
      popup.close();
      if ((change.removed || change.archived) && run?.sessionId === i.sessionId)
        clearRun();
      await historyPage();
    }
    button(popup, i.pinned ? "取消置顶" : "置顶", () =>
      update({ pinned: !i.pinned }),
    );
    button(popup, "重命名", () => {
      dialog("重命名会话");
      const input = add(popup, "input");
      input.maxLength = 120;
      input.value = title(i).slice(0, 120);
      input.select();
      const ok = button(
        popup,
        "保存",
        () => input.value.trim() && update({ title: input.value.trim() }),
      );
      input.onkeydown = (e) => {
        if (e.key === "Enter") ok.click();
      };
    });
    button(popup, "导出会话", async () => {
      const data = [];
      for (const turn of thread(i)) data.push(await snapshot(turn));
      download("会话.json", JSON.stringify(data, null, 2));
      popup.close();
    });
    button(popup, i.archived ? "取消归档" : "归档", () =>
      update({ archived: !i.archived }),
    );
    button(popup, "删除", () => {
      dialog("删除整个会话？");
      add(popup, "p", "所有追问和成果将从历史中移除，运行审计记录仍保留。");
      button(popup, "取消", () => popup.close());
      button(popup, "确认删除", () => update({ removed: true })).className =
        "danger";
    });
  }
  function sessions() {
    const latest = new Map();
    for (const item of items)
      latest.has(JSON.stringify([item.domainId, item.sessionId])) ||
        latest.set(JSON.stringify([item.domainId, item.sessionId]), item);
    return [...latest.values()];
  }
  function history(data) {
    items = data;
    const nav = $("history");
    nav.replaceChildren();
    const today = new Date();
    today.setHours(0, 0, 0, 0);
    const groups = ["置顶", "今天", "昨天", "近 7 天", "更早"].map((label) => ({
      label,
      rows: [],
    }));
    for (const i of sessions()) {
      if (i.archived) continue;
      const age = today - Date.parse(i.createdAt);
      groups[
        i.pinned
          ? 0
          : age <= 0
            ? 1
            : age <= 86400000
              ? 2
              : age <= 518400000
                ? 3
                : 4
      ].rows.push(i);
    }
    for (const { label, rows } of groups) {
      if (rows.length) add(nav, "small", label);
      for (const i of rows) {
        const row = add(nav, "div", "", "entry");
        const b = button(row, "", () => openRun(i));
        b.dataset.id = i.runId;
        b.classList.toggle(
          "active",
          i.domainId === run?.domainId && i.sessionId === run?.sessionId,
        );
        add(b, "span", title(i));
        const unread =
          pref(i.runId) !== i.state &&
          ["COMPLETED", "PARTIAL"].includes(i.state);
        add(
          b,
          "time",
          (unread ? "● 未读 · " : "") +
            (states[i.state] || i.state) +
            " · " +
            new Date(i.createdAt).toLocaleDateString("zh-CN"),
        );
        b.title = title(i);
        const more = button(row, "•••", (el) => menu(i, el));
        more.ariaLabel = "更多操作";
        row.oncontextmenu = (e) => {
          e.preventDefault();
          menu(i, b);
        };
      }
    }
    clearTimeout(timer);
    if (
      data.some(
        (i) =>
          ![
            "PARTIAL",
            "COMPLETED",
            "FAILED",
            "CANCELLED",
            "TIMED_OUT",
          ].includes(i.state),
      )
    )
      timer = setTimeout(() => historyPage().catch(warn), 6000);
  }
  function library(label) {
    dialog(label);
    const input = add(popup, "input");
    input.placeholder = "搜索标题或问题";
    const list = add(popup, "div");
    input.oninput = () => {
      list.replaceChildren();
      const rows =
        label === "归档会话"
          ? sessions().filter((i) => i.archived)
          : items.filter(
              (i) =>
                !i.archived &&
                (label !== "分析报告" ||
                  ["COMPLETED", "PARTIAL"].includes(i.state)),
            );
      for (const i of rows.filter((i) =>
        (title(i) + " " + i.goal)
          .toLowerCase()
          .includes(input.value.toLowerCase()),
      )) {
        const row = add(list, "div", "", "entry");
        button(
          row,
          title(i) + (i.title ? " · " + i.goal : "") + " · " + states[i.state],
          () => {
            popup.close();
            openRun(i);
          },
        );
        button(row, "•••", (el) => menu(i, el));
      }
      if (!list.children.length) add(list, "p", "暂无匹配记录");
    };
    input.oninput();
    input.focus();
  }
  const system = () => applyTheme(dark.matches ? "dark" : "light");
  if (localStorage.getItem(THEME_KEY) === "system") system();
  dark.onchange = () => {
    if (localStorage.getItem(THEME_KEY) === "system") system();
  };
  function settings(section) {
    dialog("设置");
    const tabs = add(popup, "div", "", "categories");
    for (const name of [
      "个人资料",
      "外观",
      "模型",
      "分析偏好",
      "快捷键",
      "帮助与关于",
    ])
      button(tabs, name, () => settings(name)).classList.toggle(
        "chosen",
        section === name,
      );
    const content = add(popup, "section");
    add(content, "h3", section);
    if (section === "个人资料")
      add(content, "p", "当前账号　" + $("identity").textContent);
    if (section === "外观")
      options(
        content,
        { light: "浅蓝白", dark: "深海蓝", system: "跟随系统" },
        localStorage.getItem(THEME_KEY) || currentTheme,
        (v) => {
          localStorage.setItem(THEME_KEY, v);
          if (v === "system") system();
          else applyTheme(v);
        },
      );
    if (section === "模型")
      button(content, "管理模型配置与用量", () => {
        popup.close();
        PlatformUI.switchView("models");
      });
    if (section === "分析偏好") {
      options(
        add(content, "label", "分析深度　"),
        { quick: "快速", standard: "标准", deep: "深入" },
        mode(),
        (v) => save("mode", v),
      );
      options(
        add(content, "label", "成果面板　"),
        { auto: "自动展开", manual: "手动打开" },
        pref("panel") || "auto",
        (v) => save("panel", v),
      );
    }
    if (section === "快捷键")
      add(
        content,
        "p",
        "⌘ / Ctrl + K　搜索会话\n⌘ / Ctrl + Enter　发送问题\nEsc　关闭浮层",
      );
    if (section === "帮助与关于")
      add(
        content,
        "p",
        "DataAnaAgent · v0.4\n选择数据源后输入问题。点击成果卡查看证据、SQL 和执行过程。输入“换成折线图”可直接复用现有数据。",
      );
  }
  $("identity").onclick = () => {
    dialog($("identity").textContent, $("identity"));
    for (const name of ["个人资料", "外观", "设置", "快捷键", "帮助与关于"])
      button(popup, name, () => settings(name === "设置" ? "分析偏好" : name));
    button(popup, "归档会话", () => library("归档会话"));
    button(popup, "退出登录", () => $("logout").click());
  };
  $("fold").onclick = () => $("desk").classList.toggle("compact");
  for (const [symbol, name, action] of [
    ["＋", "新建会话", () => $("fresh").click()],
    ["⌕", "搜索会话　⌘ K", () => library("搜索会话")],
    ["▤", "数据源", () => PlatformUI.switchView("datasources")],
    ["▥", "分析报告", () => library("分析报告")],
    ["◷", "分析任务", () => library("分析任务")],
  ]) {
    const b = button($("shortcuts"), symbol, action);
    add(b, "span", name);
    b.title = name;
  }
  document.addEventListener("keydown", (e) => {
    if ($("desk").hidden) return;
    if (e.key === "Escape" && !popup.open && !panel.hidden)
      $("dismiss").click();
    if (!(e.ctrlKey || e.metaKey)) return;
    if (e.key.toLowerCase() === "k") {
      e.preventDefault();
      library("搜索会话");
    }
    if (e.key === "Enter" && e.target === $("goal")) $("ask").requestSubmit();
  });
  function reset() {
    panel.hidden = true;
    panel.classList.remove("full");
    $("past").replaceChildren();
    $("answer").replaceChildren();
    $("version").replaceChildren();
    versions = [];
    selected = current = null;
    $("expand").textContent = "全屏";
  }
  const messageHosts = new WeakMap();
  function start(item) {
    for (const i of thread(item).filter(
      (i) =>
        i.runId !== item.runId &&
        (!item.createdAt ||
          Date.parse(i.createdAt) <= new Date(item.createdAt).getTime()),
    )) {
      const msg = add($("past"), "section");
      add(msg, "h3", i.goal);
      snapshot(i)
        .then((data) => {
          if (msg.isConnected && data.report) renderMessage(msg, data);
        })
        .catch(warn);
    }
  }
  function showCitation(cit, index) {
    dialog("引用 [" + index + "] · " + cit.docTitle);
    const meta = add(popup, "div", "", "popup-meta");
    add(meta, "span", "v" + (cit.docVersion || 1), "cap-tag");
    if (cit.headingPath) add(meta, "span", cit.headingPath, "cap-tag");
    if (cit.locationLabel) add(meta, "span", cit.locationLabel, "cap-tag");
    if (typeof cit.score === "number")
      add(meta, "span", "相关度 " + Math.round(cit.score * 100) + "%", "cap-tag");
    const box = add(popup, "div", "", "popup-chunk");
    add(box, "p", cit.snippet || "");
  }
  function renderCitations(parent, citations) {
    if (!Array.isArray(citations) || !citations.length) return;
    const bar = add(parent, "div", "", "citation-bar");
    citations.forEach((cit, idx) => {
      const b = button(
        bar,
        "[" + (idx + 1) + "] " + cit.docTitle + (cit.locationLabel ? " · " + cit.locationLabel : ""),
        () => showCitation(cit, idx + 1),
      );
      b.className = "citation-pill";
    });
  }
  function renderMessage(parent, data) {
    messageHosts.set(data, parent);
    const r = data.report;
    if (data.evidenceRefs?.length && !data.citations?.length)
      add(parent, "small", "来源 · " + data.evidenceRefs.join(" · "));
    if (data.plan && !r.evidenceCards?.length) {
      add(parent, "p", r.executiveSummary).style.whiteSpace = "pre-wrap";
      renderCitations(parent, data.citations);
      const actRow = add(parent, "div", "", "msg-export-row");
      button(actRow, "导出 Markdown", () =>
        download("回答.md", r.executiveSummary, "text/markdown"),
      );
      if (data.runId && window.PlatformUI?.exportArtifact) {
        button(actRow, "导出 Excel", () =>
          window.PlatformUI.exportArtifact(data.runId, "xlsx"),
        );
      }
      return;
    }
    add(
      parent,
      "p",
      r.executiveSummary || r.rawFallbackText || r.conclusions?.[0]?.statement,
    );
    renderCitations(parent, data.citations);
    if (
      !r.evidenceCards?.length &&
      !r.chartSpecs?.length &&
      (r.conclusions?.length || 0) <= 1 &&
      !r.recommendations?.length
    ) {
      for (const c of r.conclusions || [])
        if (c.statement !== parent.lastChild.textContent)
          add(parent, "p", finding(c.statement));
      return;
    }
    const base = { data };
    button(
      parent,
      "查看分析成果　·　" + (r.evidenceCards?.length || 0) + " 组证据　↗",
      () => show(base, "报告"),
    ).className = "artifact";
    for (const edit of data.edits) {
      add(parent, "h3", edit.prompt);
      add(parent, "p", insight(data, edit));
      button(parent, "已复用查询结果　·　" + kinds[edit.kind] + "　↗", () =>
        show({ data, edit }, "图表"),
      ).className = "artifact";
    }
    return base;
  }
  async function finish(data) {
    save(data.runId, data.state);
    if (!data.report) return;
    const ticket = generation;
    let edits = [];
    try {
      edits = await api(path(data) + "/charts");
    } catch (e) {
      warn(e);
    }
    if (ticket !== generation) return;
    current = { ...data, edits };
    const base = renderMessage($("answer"), current);
    if (
      base &&
      pref("closed." + session) !== "yes" &&
      pref("panel") !== "manual" &&
      $("view-workbench").hidden === false
    )
      show({ ...base, edit: edits.at(-1) }, edits.length ? "图表" : "报告");
    $("answer").scrollIntoView({ block: "nearest" });
  }
  const cards = (v) => v.data.report.evidenceCards || [];
  function show(v, tab) {
    selected = v;
    for (const b of $("pages").children) {
      b.hidden =
        (b.textContent === "SQL" && !cards(v).some((c) => c.sql)) ||
        (b.textContent === "图表" &&
          !cards(v).some((c) => series(c).length) &&
          !v.data.report.chartSpecs?.length) ||
        (b.textContent === "数据" && !cards(v).length);
    }
    versions = [
      { data: v.data },
      ...v.data.edits.map((edit) => ({ data: v.data, edit })),
    ];
    const sel = $("version");
    sel.replaceChildren();
    versions.forEach(
      (x, n) =>
        (add(
          sel,
          "option",
          n ? "V" + (n + 1) + " · " + kinds[x.edit.kind] : "V1 · 原报告",
        ).value = n),
    );
    sel.selectedIndex = versions.findIndex((x) => x.edit === v.edit);
    sel.onchange = () =>
      show(versions[sel.selectedIndex], sel.selectedIndex ? "图表" : "报告");
    panel.hidden = false;
    save("closed." + session, "no");
    report(v.data.report, v.data);
    for (const edit of v.data.edits.slice(0, sel.selectedIndex)) {
      const note = add($("report"), "section", "", "report-solid-card");
      add(note, "h3", edit.prompt);
      add(note, "p", insight(v.data, edit));
      button(note, "查看" + kinds[edit.kind], () =>
        show({ data: v.data, edit }, "图表"),
      );
    }
    display(tab);
  }
  $("dismiss").onclick = () => {
    panel.hidden = true;
    panel.classList.remove("full");
    $("expand").textContent = "全屏";
    save("closed." + session, "yes");
  };
  $("expand").onclick = () => {
    $("expand").textContent = panel.classList.toggle("full") ? "还原" : "全屏";
  };
  $("resize").onpointerdown = (e) => {
    const grip = e.currentTarget;
    grip.setPointerCapture(e.pointerId);
    grip.onpointermove = (e) =>
      $("desk").style.setProperty(
        "--result-width",
        Math.min(innerWidth - 630, Math.max(355, innerWidth - e.clientX)) +
          "px",
      );
    grip.onlostpointercapture = () => (grip.onpointermove = null);
  };
  $("exportResult").onclick = () =>
    download(
      "分析成果.json",
      JSON.stringify(
        {
          ...selected.data,
          edits: selected.data.edits.slice(0, $("version").selectedIndex),
        },
        null,
        2,
      ),
    );
  for (const name of ["报告", "图表", "数据", "SQL", "执行过程"])
    button($("pages"), name, () => display(name));
  function display(tab) {
    for (const b of $("pages").children)
      b.classList.toggle("chosen", b.textContent === tab);
    $("content").scrollTop = 0;
    $("report").hidden = tab !== "报告";
    detail.replaceChildren();
    if (tab === "报告") return;
    if (tab === "执行过程") {
      if (selected.data.runId === run.runId)
        detail.append($("steps").cloneNode(true));
      else {
        const list = add(detail, "ol");
        if (selected.data.steps) {
          for (const step of selected.data.steps)
            add(list, "li", step.action + " · " + step.output);
          return;
        }
        api(path(selected.data) + "/events", undefined, controller.signal, 0)
          .then((response) => response.text())
          .then((text) => {
            for (const block of text.replaceAll("\r\n", "\n").split("\n\n")) {
              if (!/^event:/m.test(block)) continue;
              const { label } = readEvent(block);
              if (label) add(list, "li", finding(label));
            }
          })
          .catch(warn);
      }
      detail.querySelector("ol")?.removeAttribute("id");
      return;
    }
    if (tab === "图表") {
      cards(selected).forEach((c, i) => {
        if (selected.edit && i !== selected.edit.index) return;
        const points = series(c);
        if (points.length)
          plot(
            c.title,
            points,
            i,
            selected.edit?.kind || selected.data.chart || "bar",
          );
      });
      if (!detail.children.length)
        for (const s of selected.data.report.chartSpecs || []) {
          const pts = (s.series || [])
            .filter((p) => Number.isFinite(Number(p.y)))
            .map((p) => [p.x, Number(p.y)]);
          if (pts.length) plot(s.title, pts, -1, "bar");
        }
    } else
      for (const c of cards(selected)) {
        if (tab === "数据") grid(c);
        else if (c.sql) {
          add(detail, "h3", c.title);
          button(detail, "复制 SQL", async () => {
            await navigator.clipboard.writeText(c.sql);
            notify("已复制 SQL");
          });
          add(detail, "pre", c.sql);
        }
      }
    if (!detail.children.length) add(detail, "p", "本次分析没有可展示的" + tab);
  }
  function grid(c) {
    add(detail, "h3", c.title + (c.truncated ? "（部分数据）" : ""));
    const filter = add(detail, "input");
    filter.placeholder = "筛选当前结果";
    let rows,
      sort = -1,
      dir = 1;
    button(detail, "导出 CSV", () => {
      const csv = [c.columns, ...rows]
        .map((row) =>
          row
            .map((v) => {
              const raw = String(v ?? "");
              return (
                '"' +
                (typeof v === "string" && /^\s*[=+@-]/.test(raw) ? "'" : "") +
                raw.replaceAll('"', '""') +
                '"'
              );
            })
            .join(","),
        )
        .join("\r\n");
      download("查询结果.csv", "\uFEFF" + csv, "text/csv");
    });
    const table = add(add(detail, "div", "", "scroll"), "table");
    function draw() {
      rows = c.rows.filter((r) =>
        r.join(" ").toLowerCase().includes(filter.value.toLowerCase()),
      );
      if (sort >= 0)
        rows.sort(
          (a, b) =>
            dir *
            (typeof a[sort] === "number" && typeof b[sort] === "number"
              ? a[sort] - b[sort]
              : String(a[sort]).localeCompare(String(b[sort]), "zh", {
                  numeric: true,
                })),
        );
      table.replaceChildren();
      const head = add(table, "tr");
      c.columns.forEach((name, i) =>
        button(
          add(head, "th"),
          name + (sort === i ? (dir === 1 ? " ↑" : " ↓") : " ↕"),
          () => {
            dir = sort === i ? -dir : 1;
            sort = i;
            draw();
          },
        ),
      );
      for (const row of rows) {
        const tr = add(table, "tr");
        row.forEach((v) => add(tr, "td", v ?? "—"));
      }
    }
    filter.oninput = draw;
    draw();
  }
  function insight(data, edit) {
    const c = data.report.evidenceCards[edit.index];
    const points = series(c);
    if (!points.length) return "当前证据没有可绘制的数值。";
    const high = points.reduce((a, b) => (a[1] >= b[1] ? a : b));
    const low = points.reduce((a, b) => (a[1] <= b[1] ? a : b));
    const metric = c.columns.find(
      (_, i) => i > 0 && c.rows.some((r) => Number.isFinite(r[i])),
    );
    const scope = c.truncated ? "已展示的部分数据" : "本次结果";
    return (
      "证据 " +
      (edit.index + 1) +
      " · " +
      scope +
      "中，" +
      metric +
      (high[1] === low[1]
        ? " 均为 " + number.format(high[1])
        : " 最高为 " +
          high[0] +
          "（" +
          number.format(high[1]) +
          "），最低为 " +
          low[0] +
          "（" +
          number.format(low[1]) +
          "）") +
      "。"
    );
  }
  function series(c) {
    const idx = c.columns.findIndex(
      (_, i) => i > 0 && c.rows.some((r) => Number.isFinite(r[i])),
    );
    return c.rows
      .filter((r) => Number.isFinite(r[idx]))
      .map((r) => [String(r[0]), r[idx]]);
  }
  function plot(title, pts, index, kind) {
    const box = add(detail, "section");
    add(
      box,
      "h3",
      title +
        (index >= 0
          ? " · " +
            cards(selected)[index].columns.find(
              (_, i) =>
                i > 0 &&
                cards(selected)[index].rows.some((r) => Number.isFinite(r[i])),
            )
          : ""),
    );
    const types = { ...kinds };
    if (pts.some((p) => p[1] < 0) || !pts.some((p) => p[1] > 0))
      delete types.pie;
    if (capabilities.includes("EDIT"))
      options(box, types, kind, (v) => {
        if (index >= 0)
          appendEdit(selected.data, "切换为" + types[v], v, index).catch(warn);
        else {
          kind = v;
          draw();
        }
      });
    const canvas = add(box, "canvas");
    canvas.width = 960;
    canvas.height = 540;
    button(box, "下载 PNG", () =>
      canvas.toBlob((blob) => download("图表.png", blob, "image/png")),
    );
    const ctx = canvas.getContext("2d");
    function draw() {
      ctx.fillStyle = currentTheme === "dark" ? "#10223c" : "#fff";
      ctx.fillRect(0, 0, 960, 540);
      ctx.font = "22px sans-serif";
      ctx.textAlign = "center";
      const ink = currentTheme === "dark" ? "#eef6ff" : "#193556";
      const vals = pts.map((p) => p[1]),
        lo = Math.min(0, ...vals),
        hi = Math.max(0, ...vals);
      const y = (v) => 450 - ((v - lo) * 380) / (hi - lo || 1);
      const sum = vals.reduce((a, b) => a + b, 0);
      const step = 900 / pts.length;
      let angle = -Math.PI / 2;
      ctx.strokeStyle = "#4285fa";
      ctx.lineWidth = 5;
      if (kind === "line") {
        ctx.beginPath();
        pts.forEach(([, v], i) => ctx.lineTo(30 + step * (i + 0.5), y(v)));
        ctx.stroke();
      }
      pts.forEach(([label, v], i) => {
        const x = 30 + step * (i + 0.5);
        ctx.fillStyle = "#4285fa";
        if (kind === "pie") {
          const end = angle + (Math.PI * 2 * v) / sum;
          ctx.fillStyle = "hsl(" + ((210 + i * 53) % 360) + " 70% 54%)";
          ctx.beginPath();
          ctx.moveTo(480, 265);
          ctx.arc(480, 265, 185, angle, end);
          ctx.fill();
          if (v / sum > 0.045) {
            ctx.fillStyle = ink;
            ctx.fillText(
              label + " " + ((v / sum) * 100).toFixed(1) + "%",
              480 + 225 * Math.cos((angle + end) / 2),
              270 + 225 * Math.sin((angle + end) / 2),
              185,
            );
          }
          angle = end;
          return;
        }
        if (kind === "bar")
          ctx.fillRect(x - step * 0.29, y(v), step * 0.58, y(0) - y(v));
        else {
          ctx.beginPath();
          ctx.arc(x, y(v), 7, 0, Math.PI * 2);
          ctx.fill();
        }
        if (i % Math.ceil(pts.length / 10)) return;
        ctx.fillStyle = ink;
        ctx.fillText(
          number.format(v),
          x,
          y(v) - 16,
          Math.min(160, step * Math.ceil(pts.length / 10)),
        );
        ctx.fillText(
          label,
          x,
          502,
          Math.min(160, step * Math.ceil(pts.length / 10)),
        );
      });
    }
    draw();
  }
  async function appendEdit(data, prompt, kind, index) {
    const ticket = generation;
    const edit = await api(path(data) + "/charts", { prompt, kind, index });
    if (ticket !== generation) return;
    data.edits.push(edit);
    const v = { data, edit };
    const parent = messageHosts.get(data);
    add(parent, "h3", prompt);
    add(parent, "p", insight(data, edit));
    button(parent, "已复用查询结果　·　" + kinds[kind] + "　↗", () =>
      show(v, "图表"),
    ).className = "artifact";
    if (
      !panel.hidden ||
      (pref("closed." + session) !== "yes" && pref("panel") !== "manual")
    )
      show(v, "图表");
    parent.scrollIntoView({ block: "nearest" });
  }
  async function rechart(goal) {
    const m =
      /^(?:请|帮我|把它|把图表|把图|将图表|用|改用|换成|换为|改成|改为|切换为|展示|画|一张|一个|\s)*(折线图|柱状图|饼图)[。！!？?]*$/.exec(
        goal,
      );
    if (!capabilities.includes("EDIT") || !m || !run?.report) return false;
    if (
      run.plan &&
      (run.state !== "COMPLETED" ||
        Date.now() - run.evidenceTime > 900000 ||
        run.report.dataGaps?.length ||
        run.report.evidenceCards.some(
          (c) => c.truncated || c.rowCount !== c.rows.length,
        ))
    )
      return false;
    const data = !panel.hidden && selected ? selected.data : current;
    if (!data) return false;
    const kind = Object.keys(kinds).find((k) => kinds[k] === m[1]);
    const index =
      selected?.data === data && selected.edit
        ? selected.edit.index
        : (data.report.evidenceCards || []).findIndex((c) => {
            const p = series(c);
            return (
              p.length &&
              (kind !== "pie" ||
                (p.every((x) => x[1] >= 0) && p.some((x) => x[1] > 0)))
            );
          });
    if (index < 0) return false;
    if (kind === "pie") {
      const points = series(data.report.evidenceCards[index]);
      if (points.some((p) => p[1] < 0) || !points.some((p) => p[1] > 0))
        return false;
    }
    await appendEdit(data, goal, kind, index);
    $("goal").value = "";
    return true;
  }
  const source = () =>
    !panel.hidden &&
    selected?.data.runId.startsWith("t-") &&
    cards(selected).length
      ? selected.data.runId
      : null;
  return { source, mode, history, start, reset, finish, rechart };
})();
