// <customer-360> : framework-free Web Component. Knows nothing about Zoho or any domain.
// It fetches the layout and the data from the API and renders one screen: a header, then tabs.
// A tab or a card exists only when the data for it exists, so the screen adapts to the modules and fields an org has.
//
// SOURCE BOUNDARY: every tab reads only from the 360 response (profile, profile.fields, holdings, timeline, insights,
// contacts, sources) through viewModel() below. Nothing here knows where a value came from. A source other than the
// CRM (for example a core banking API) is added on the server by filling the same response fields and adding a
// `sources` entry for it; this file does not change. Role views and actions are not part of this screen yet.
(function () {
  const esc = (v) => String(v ?? "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
  // Never prints "null"/"undefined" or "[object Object]": missing and non-scalar values show a dash.
  const scalar = (v) => (v == null || typeof v === "object") ? "" : v;
  // panel.currency is an ISO code from the layout; INR stays the default. An invalid code falls back to INR.
  const fmt = (v, f, currency) => {
    if (v == null || typeof v === "object" || v === "") return "—";
    if (f === "inr" && typeof v === "number") {
      const code = /^[A-Za-z]{3}$/.test(currency || "") ? String(currency).toUpperCase() : "INR";
      try { return esc(new Intl.NumberFormat("en-IN", { style: "currency", currency: code, maximumFractionDigits: 0 }).format(v)); }
      catch (e) { return esc(v); }
    }
    return esc(v);
  };
  const get = (obj, path) => path.split(".").reduce((o, k) => (o == null ? o : o[k]), obj);
  const FIELD_LABELS = { displayName: "Name", organisation: "Organisation", segment: "Segment", email: "Email", phone: "Phone", industry: "Industry", owner: "Owner" };
  const list = (v) => (Array.isArray(v) ? v : []);
  const num = (v) => (typeof v === "number" && Number.isFinite(v) ? v : 0);

  // Per-source states from the 360 JSON "sources" array. Failed sources are never shown as "nothing found".
  const FAILED = { TIMEOUT: 1, SOURCE_ERROR: 1, RATE_LIMITED: 1 };
  const names = (l) => l.map((s) => esc(s.label || s.id)).join(", ");

  // Status notes for one panel ("holdings" | "timeline" | "contacts"); shown = rows actually displayed.
  function sourceStatus(data, panelName, shown) {
    const all = Array.isArray(data.sources) ? data.sources : [];
    const mine = all.filter((s) => s && s.panel === panelName);
    const denied = mine.filter((s) => s.state === "NO_PERMISSION");
    const failed = mine.filter((s) => FAILED[s.state]);
    const trunc = mine.filter((s) => s.truncated);
    const notes = [];
    if (denied.length) notes.push(`<p class="c360-note" data-kind="denied">No access to ${names(denied)}.</p>`);
    if (failed.length) notes.push(`<p class="error c360-note" data-kind="failed">Couldn't load ${names(failed)}. <button type="button" class="c360-retry" data-c360-retry>Retry</button></p>`);
    if (trunc.length) notes.push(`<p class="c360-note" data-kind="truncated">Showing the first ${esc(shown)}, more exist (${names(trunc)}).</p>`);
    const problem = denied.length + failed.length > 0;
    return { notes: notes.join(""), problem, partial: shown > 0 && problem, configured: mine.length > 0 };
  }

  // Rows, or the right message when there are none. "None found" only when no source failed.
  function body(rowsHtml, shown, st, emptyText) {
    if (shown > 0) return rowsHtml + st.notes;
    return (st.problem ? "" : `<p class="empty">${esc(emptyText)}</p>`) + st.notes;
  }

  // ---- KPI tiles and charts. The engine computes them; a state other than OK is said in words, never as a zero.
  const STATE_TEXT = {
    NO_DATA: "No data",
    NOT_PERMITTED: "No access",
    FAILED: "Couldn't load",
    HIDDEN: "Hidden (masked field)",
    MIXED_CURRENCY: "Several currencies, not added",
    NOT_ENOUGH: "Not enough data to chart",
  };
  const notes = (n) => list(n).map((t) => `<p class="c360-hint">${esc(t)}</p>`).join("");
  const partialBadge = (p) => (p ? ` <span class="c360-badge">partial</span>` : "");
  const MONTH_NAMES = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];
  // "2026-03" -> "Mar 2026"; anything else is shown as it came.
  const month = (v) => {
    const m = /^(\d{4})-(\d{2})$/.exec(String(v));
    return m && MONTH_NAMES[m[2] - 1] ? `${MONTH_NAMES[m[2] - 1]} ${m[1]}` : String(v ?? "");
  };
  // "2027-02-10" or "2027-02-10T09:00:00+05:30" -> "10 Feb 2027"; anything else is shown as it came.
  const day = (v) => {
    const m = /^(\d{4})-(\d{2})-(\d{2})/.exec(String(v));
    return m && MONTH_NAMES[m[2] - 1] ? `${Number(m[3])} ${MONTH_NAMES[m[2] - 1]} ${m[1]}` : String(v ?? "");
  };

  function tile(k, currency) {
    const amounts = list(k.amounts);
    const records = k.count == null ? "" : `${num(k.count)} record${k.count === 1 ? "" : "s"}`;
    let value, sub;
    if (amounts.length) {
      value = amounts.map((a) => `<span>${fmt(a.value, "inr", a.currency || currency)}</span>`).join("");
      sub = [k.measure, records].filter(Boolean).join(" · ");
    } else if (k.state === "OK") {
      value = `<span>${num(k.count)}</span>`;
      sub = "";
    } else {
      value = `<span class="c360-state">${esc(STATE_TEXT[k.state] || "Not available")}</span>`;
      sub = records;
    }
    return `<li class="c360-kpi" data-state="${esc(k.state)}"><span class="c360-kpi-label">${esc(k.label)}${partialBadge(k.partial)}</span>
      <span class="c360-kpi-value">${value}</span>${sub ? `<span class="c360-hint">${esc(sub)}</span>` : ""}${notes(k.notes)}</li>`;
  }

  const shown = (c, v, currency) => (c.unit === "money" ? fmt(v, "inr", c.currency || currency) : esc(num(v)));

  // Horizontal bars: the label and value are real text, the SVG bar only repeats them.
  function bars(c, points, currency) {
    const max = Math.max(0, ...points.map((p) => num(p.value)));
    return `<ul class="c360-bars">${points.map((p) => {
      const width = max > 0 ? Math.max(0, (num(p.value) / max) * 100) : 0;
      return `<li><span class="c360-bar-label">${esc(p.label)}${partialBadge(p.partial)}</span><span class="c360-bar-value">${shown(c, p.value, currency)}</span>
        <svg class="c360-bar" width="100%" height="8" aria-hidden="true" focusable="false"><rect width="${width.toFixed(1)}%" height="8" rx="4"></rect></svg></li>`;
    }).join("")}</ul>`;
  }

  // Columns over time, with a tooltip per column and the same figures as a table.
  function columns(c, points, currency) {
    const W = 288, H = 96, BASE = 80, slot = W / points.length;
    const max = Math.max(0, ...points.map((p) => num(p.value)));
    const marks = points.map((p, i) => {
      const h = max > 0 ? (Math.max(0, num(p.value)) / max) * 66 : 0;
      const x = i * slot + 3, w = slot - 6, r = Math.min(4, h, w / 2), top = BASE - h;
      const path = h > 0 ? `<path d="M${x} ${BASE}V${top + r}q0 ${-r} ${r} ${-r}h${w - 2 * r}q${r} 0 ${r} ${r}V${BASE}z"></path>` : "";
      const peak = max > 0 && num(p.value) === max ? `<text x="${x + w / 2}" y="${top - 3}">${esc(num(p.value))}</text>` : "";
      return `<g><title>${esc(month(p.label))}: ${esc(num(p.value))}</title><rect class="c360-hit" x="${i * slot}" y="0" width="${slot}" height="${BASE}"></rect>${path}${peak}<text x="${x + w / 2}" y="${H - 4}">${esc(month(p.label).slice(0, 1))}</text></g>`;
    }).join("");
    const label = `${c.title}: ${points.map((p) => `${month(p.label)} ${num(p.value)}`).join(", ")}`;
    return `<svg class="c360-columns" viewBox="0 0 ${W} ${H}" role="img" aria-label="${esc(label)}"><line x1="0" y1="${BASE}" x2="${W}" y2="${BASE}"></line>${marks}</svg>
      <details><summary>Show as table</summary><table><thead><tr><th>Month</th><th>Count</th></tr></thead>
      <tbody>${points.map((p) => `<tr><td>${esc(month(p.label))}</td><td>${shown(c, p.value, currency)}</td></tr>`).join("")}</tbody></table></details>`;
  }

  // The server decides the kind (a donut only for a few non-negative shares of one measure). The legend repeats every figure as text.
  const compact = (v) => new Intl.NumberFormat("en-IN", { notation: "compact", maximumFractionDigits: 1 }).format(v);
  // Defensive only: a donut that cannot be drawn honestly (negative or zero total) is drawn as bars instead.
  const canDonut = (points) => points.length >= 2 && points.every((p) => num(p.value) >= 0) && points.reduce((a, p) => a + num(p.value), 0) > 0;
  function donut(c, points, currency) {
    const R = 58, SIZE = 150, CIRC = 2 * Math.PI * R;
    const total = points.reduce((a, p) => a + num(p.value), 0);
    let off = 0;
    const arcs = points.map((p, i) => {
      const len = (num(p.value) / total) * CIRC, dash = Math.max(len - 2, 0);
      const out = `<circle class="c360-arc c${i % 7}" cx="75" cy="75" r="${R}" stroke-dasharray="${dash.toFixed(2)} ${(CIRC - dash).toFixed(2)}" stroke-dashoffset="${(-off).toFixed(2)}" transform="rotate(-90 75 75)"><title>${esc(p.label)}: ${esc(num(p.value))}</title></circle>`;
      off += len;
      return out;
    }).join("");
    const label = `${c.title}: ${points.map((p) => `${p.label} ${num(p.value)}`).join(", ")}`;
    const svg = `<svg class="c360-donut" viewBox="0 0 ${SIZE} ${SIZE}" role="img" aria-label="${esc(label)}"><circle class="c360-arc-bg" cx="75" cy="75" r="${R}"></circle>${arcs}
      <text x="75" y="71" class="c360-donut-k">Total</text><text x="75" y="88" class="c360-donut-v">${esc(compact(total))}</text></svg>`;
    const legend = `<ul class="c360-legend">${points.map((p, i) => `<li><i class="c360-sw c${i % 7}"></i><span class="c360-legend-t">${esc(p.label)}${partialBadge(p.partial)}</span>
      <span class="c360-legend-v">${shown(c, p.value, currency)} <span class="c360-hint-inline">${Math.round((num(p.value) / total) * 100)}%</span></span></li>`).join("")}</ul>`;
    return `<div class="c360-donut-wrap">${svg}${legend}</div>`;
  }

  // A series over time as a line: every point has a tooltip, and the same figures are listed as a table.
  function line(c, points, currency) {
    const W = 288, H = 96, BASE = 80, TOP = 14, n = points.length;
    const vals = points.map((p) => num(p.value));
    const lo = Math.min(0, ...vals), hi = Math.max(0, ...vals), span = hi - lo || 1;
    const x = (i) => 6 + (i * (W - 12)) / Math.max(n - 1, 1);
    const y = (v) => TOP + (1 - (v - lo) / span) * (BASE - TOP);
    const path = vals.map((v, i) => `${i ? "L" : "M"}${x(i).toFixed(1)} ${y(v).toFixed(1)}`).join("");
    const dots = points.map((p, i) => `<g><title>${esc(month(p.label))}: ${esc(num(p.value))}</title><circle cx="${x(i).toFixed(1)}" cy="${y(num(p.value)).toFixed(1)}" r="2.5"></circle></g>`).join("");
    const peak = vals.indexOf(hi);
    const peakText = hi > 0 ? `<text x="${x(peak).toFixed(1)}" y="${(y(hi) - 5).toFixed(1)}">${esc(hi)}</text>` : "";
    const ends = `<text x="6" y="${H - 4}" class="c360-line-end">${esc(month(points[0].label))}</text><text x="${W - 6}" y="${H - 4}" class="c360-line-end c360-line-last">${esc(month(points[n - 1].label))}</text>`;
    const label = `${c.title}: ${points.map((p) => `${month(p.label)} ${num(p.value)}`).join(", ")}`;
    return `<svg class="c360-line" viewBox="0 0 ${W} ${H}" role="img" aria-label="${esc(label)}"><line x1="0" y1="${y(0).toFixed(1)}" x2="${W}" y2="${y(0).toFixed(1)}"></line>
      <path d="${path}"></path>${dots}${peakText}${ends}</svg>
      <details><summary>Show as table</summary>${plainTable(c, points, currency, ["Month", "Count"])}</details>`;
  }

  // A small table; the column names come from the server for a table chart and are escaped like any other text.
  function plainTable(c, points, currency, cols) {
    return `<div class="c360-tbl-wrap"><table class="c360-tbl"><thead><tr><th>${esc(cols[0])}</th><th>${esc(cols[1])}</th></tr></thead>
      <tbody>${points.map((p) => `<tr><td data-l="${esc(cols[0])}">${esc(month(p.label))}${partialBadge(p.partial)}</td><td class="num" data-l="${esc(cols[1])}">${shown(c, p.value, currency)}</td></tr>`).join("")}</tbody></table></div>`;
  }

  // caption=false when the card around the chart already carries the title.
  function chart(c, currency, caption = true) {
    const points = list(c.points);
    const cols = list(c.columns).map(String);
    let drawn;
    if (c.state === "OK" && points.length) {
      // Kinds from the server: donut, bar, column, line, table. An older server sent only bar and column;
      // anything unknown is drawn as bars, which are always honest.
      if (c.kind === "column") drawn = columns(c, points, currency);
      else if (c.kind === "line" && points.length >= 2) drawn = line(c, points, currency);
      else if (c.kind === "table") drawn = plainTable(c, points, currency, [cols[0] || "Category", cols[1] || "Value"]);
      else if (c.kind === "donut" && canDonut(points)) drawn = donut(c, points, currency);
      else drawn = bars(c, points, currency);
    } else if (c.kind === "kpi") {
      // One value or one category: the tile above already carries it, so nothing is drawn twice.
      drawn = `<p class="empty">${esc(c.why || "Shown as a tile, not a chart")}</p>`;
    } else {
      drawn = `<p class="empty">${esc(STATE_TEXT[c.state] || "Not available")}.</p>`;
    }
    const why = c.why && c.state === "OK" && points.length ? ` title="${esc(c.why)}"` : "";
    return `<figure class="c360-chart" data-state="${esc(c.state)}" data-kind="${esc(c.kind || "bar")}"${why}>${caption ? `<figcaption>${esc(c.title)}${partialBadge(c.partial)}</figcaption>` : ""}${drawn}${notes(c.notes)}</figure>`;
  }

  // ---- Small icons for the header (fixed markup, no data in it).
  const ICON = {
    mail: `<path d="M3 6h18v12H3z"/><path d="m3 7 9 6 9-6"/>`,
    phone: `<path d="M5 4h4l2 5-2.5 1.5a11 11 0 0 0 5 5L15 13l5 2v4a2 2 0 0 1-2 2A16 16 0 0 1 3 6a2 2 0 0 1 2-2z"/>`,
    building: `<path d="M4 21V4h10v17M14 9h6v12M8 8h2M8 12h2M8 16h2"/>`,
    user: `<circle cx="12" cy="8" r="4"/><path d="M4 21a8 8 0 0 1 16 0"/>`,
  };
  const icon = (n) => `<svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true" focusable="false">${ICON[n]}</svg>`;

  // ---- View model: the only place that reads the 360 response and the layout. Tabs are decided here, from data.
  function viewModel(config, data) {
    const labels = config.labels || {};
    const panels = list(config.panels);
    const panelOf = (type) => panels.find((p) => p && p.type === type);
    const profile = data.profile || {};
    const holdings = list(data.holdings), timeline = list(data.timeline), contacts = list(data.contacts);
    const insights = data.insights || {};
    const kpis = list(insights.kpis), charts = list(insights.charts);
    const hp = panelOf("holdings-table"), tp = panelOf("timeline"), cp = panelOf("contacts-list"), pp = panelOf("profile-card");
    // A tab is shown when it has rows, or when a source for it failed or was refused (that must not look like "nothing").
    const holdingsSt = sourceStatus(data, "holdings", holdings.length);
    const timelineSt = sourceStatus(data, "timeline", timeline.length);
    const contactsSt = sourceStatus(data, "contacts", contacts.length);
    // Header values that are already in the hero or the summary: the field list does not repeat them.
    const summary = (pp ? list(pp.fields) : ["organisation", "segment", "industry", "owner", "email", "phone"])
      .filter((f) => f !== "displayName").map((f) => ({ label: FIELD_LABELS[f] || f, value: get(profile, f) })).filter((x) => x.value);
    const seen = new Set(summary.map((x) => x.value));
    const fields = list(profile.fields).filter((f) => f && (f.value == null ? f.masked : !seen.has(f.value)));
    return {
      labels, profile, holdings, timeline, contacts, kpis, charts, summary, fields,
      currency: (hp && hp.currency) || (panelOf("insights") && panelOf("insights").currency),
      hp, tp, holdingsSt, timelineSt, contactsSt,
      showInsights: !!panelOf("insights") && (kpis.length > 0 || charts.length > 0),
      showHoldings: !!hp && (holdings.length > 0 || holdingsSt.problem),
      showTimeline: !!tp && (timeline.length > 0 || timelineSt.problem),
      showContacts: !!cp && (contacts.length > 0 || contactsSt.problem),
      showProfile: summary.length + fields.length > 0,
    };
  }

  // ---- Header
  const initials = (name) => String(name || "").split(/\s+/).filter(Boolean).slice(0, 2).map((w) => w[0].toUpperCase()).join("") || "?";
  function hero(vm) {
    const p = vm.profile;
    const pills = [p.segment && `<li class="c360-pill">${esc(p.segment)}</li>`, p.owner && `<li class="c360-pill">Owner: <b>${esc(p.owner)}</b></li>`,
      p.industry && `<li class="c360-pill">${esc(p.industry)}</li>`].filter(Boolean).join("");
    const chips = [["building", "Organisation", p.organisation], ["mail", "Email", p.email], ["phone", "Phone", p.phone]]
      .filter((c) => c[2]).map((c) => `<div class="c360-hc"><span class="c360-hc-ic">${icon(c[0])}</span><span class="c360-hc-t"><span class="c360-hc-k">${esc(c[1])}</span><span class="c360-hc-v">${esc(c[2])}</span></span></div>`).join("");
    return `<header class="c360-hero"><div class="c360-hero-in"><div class="c360-hero-top"><div class="c360-avatar" aria-hidden="true">${esc(initials(p.displayName))}</div>
      <div class="c360-hero-id"><div class="c360-eyebrow">${esc(vm.labels.customer || "Customer")}</div><h1>${esc(p.displayName || "Unnamed customer")}</h1>
      ${pills ? `<ul class="c360-pills">${pills}</ul>` : ""}</div></div>${chips ? `<div class="c360-hero-contact">${chips}</div>` : ""}</div></header>`;
  }

  // ---- Cards
  const card = (title, inner, badge) => `<section class="c360-card"><div class="c360-card-h"><h3>${esc(title)}${badge ? ` <span class="c360-badge">partial</span>` : ""}</h3></div><div class="c360-card-b">${inner}</div></section>`;

  function holdingsTable(vm) {
    const cols = list(vm.hp && vm.hp.columns);
    const rows = vm.holdings;
    const table = rows.length === 0 ? "" :
      `<div class="c360-tbl-wrap"><table class="c360-tbl"><thead><tr>${cols.map((c) => `<th>${esc(c.title)}</th>`).join("")}</tr></thead>
       <tbody>${rows.map((h) => `<tr>${cols.map((c) => `<td data-l="${esc(c.title)}"${c.format === "inr" ? ` class="num"` : ""}>${fmt(get(h, c.key), c.format, (h.attributes && h.attributes.currency) || vm.currency)}</td>`).join("")}</tr>`).join("")}</tbody></table></div>`;
    return body(table, rows.length, vm.holdingsSt, "None found.");
  }

  // The top few holdings with a link to the full tab.
  function holdingsSummary(vm) {
    const top = vm.holdings.slice(0, 5);
    const rows = top.map((h) => `<li class="c360-lrow"><span class="c360-lmain"><span class="c360-lt">${esc(scalar(h.label))}</span>${h.status ? `<span class="c360-chip">${esc(h.status)}</span>` : ""}</span>
      <span class="c360-lr">${fmt(h.value, "inr", (h.attributes && h.attributes.currency) || vm.currency)}</span></li>`).join("");
    const more = vm.holdings.length > top.length ? `<p class="c360-more"><button type="button" class="c360-link" data-c360-go="holdings">Show all ${esc(vm.holdings.length)}</button></p>` : "";
    return card(vm.labels.holdings || "Holdings", `<ul class="c360-list">${rows}</ul>${more}${vm.holdingsSt.notes}`, vm.holdingsSt.partial);
  }

  function timelineList(vm) {
    const rows = vm.timeline.slice(0, (vm.tp && vm.tp.limit) || 20);
    const html = rows.length === 0 ? "" :
      `<ul class="c360-tl">${rows.map((e) =>
        `<li><span class="c360-chip">${esc(scalar(e.channel))}</span> ${esc(scalar(e.summary))}<time>${esc([e.at ? day(scalar(e.at)) : "", String(scalar(e.kind))].filter(Boolean).join(" · "))}</time></li>`).join("")}</ul>`;
    return body(html, rows.length, vm.timelineSt, "No interactions found.");
  }

  function contactsList(vm) {
    const html = vm.contacts.length === 0 ? "" :
      `<ul class="c360-tl">${vm.contacts.map((c) =>
        `<li>${esc(scalar(c.name))}<time>${esc([c.role, c.email, c.phone].map((v) => String(scalar(v))).filter(Boolean).join(" · "))}</time></li>`).join("")}</ul>`;
    return body(html, vm.contacts.length, vm.contactsSt, "No contacts found.");
  }

  // One field value by its type. A masked field with no value says so; it never shows a guess.
  function fieldValue(f) {
    if (f.value == null) return f.masked ? `<span class="c360-masked">Hidden</span>` : "—";
    const v = String(f.value);
    let text;
    if (f.type === "date" || f.type === "datetime") text = day(v);
    else if (f.type === "boolean") text = v === "true" ? "Yes" : v === "false" ? "No" : v;
    else if ((f.type === "number" || f.type === "currency") && v.trim() !== "" && Number.isFinite(Number(v))) text = new Intl.NumberFormat("en-IN").format(Number(v));
    else text = v;
    return `${esc(text)}${f.masked ? ` <span class="c360-masked" title="Partly hidden for privacy">masked</span>` : ""}`;
  }
  const GROUPS = [["contact", "Contact"], ["address", "Address"], ["dates", "Dates"], ["details", "Details"]];
  const kv = (items) => `<div class="c360-kv">${items.map((x) => `<div><span class="c360-k">${esc(x.label)}</span><span class="c360-v">${x.html}</span></div>`).join("")}</div>`;

  function profileTab(vm) {
    const cards = [];
    if (vm.summary.length) cards.push(card(vm.labels.customer || "Customer", kv(vm.summary.map((x) => ({ label: x.label, html: esc(x.value) })))));
    for (const [id, title] of GROUPS) {
      const items = vm.fields.filter((f) => (f.group || "details") === id || (id === "details" && !GROUPS.some((g) => g[0] === f.group)));
      if (items.length) cards.push(card(title, kv(items.map((f) => ({ label: f.label || f.key, html: fieldValue(f) })))));
    }
    return `<div class="c360-cols">${cards.join("")}</div>`;
  }

  function overviewTab(vm) {
    const parts = [];
    if (vm.showInsights) {
      if (vm.kpis.length) parts.push(`<ul class="c360-kpis">${vm.kpis.map((k) => tile(k, vm.currency)).join("")}</ul>`);
      if (vm.charts.length) parts.push(`<div class="c360-cols">${vm.charts.map((c) => card(c.title, chart(c, vm.currency, false), c.partial)).join("")}</div>`);
    }
    if (vm.showHoldings && vm.holdings.length) parts.push(holdingsSummary(vm));
    // With nothing else to show, a failed or refused source is said here instead of "nothing to show".
    const problems = [vm.holdingsSt, vm.timelineSt, vm.contactsSt].filter((s) => s.problem).map((s) => s.notes).join("");
    if (!parts.length) parts.push(problems ? `<div class="c360-card"><div class="c360-card-b">${problems}</div></div>` : `<p class="empty">Nothing to show for this customer yet.</p>`);
    return parts.join("");
  }

  // Tab list, in order. Each tab has its own panel; only the active one is visible.
  function tabsOf(vm) {
    const tabs = [{ id: "overview", label: "Overview", html: overviewTab(vm) }];
    if (vm.showProfile) tabs.push({ id: "profile", label: "Profile", html: profileTab(vm) });
    if (vm.showHoldings) tabs.push({ id: "holdings", label: vm.labels.holdings || "Holdings", html: `<div class="c360-card"><div class="c360-card-b">${holdingsTable(vm)}</div></div>` });
    if (vm.showTimeline) tabs.push({ id: "history", label: vm.labels.timeline || "History", html: `<div class="c360-card"><div class="c360-card-b">${timelineList(vm)}</div></div>` });
    if (vm.showContacts) tabs.push({ id: "contacts", label: vm.labels.contacts || "Contacts", html: `<div class="c360-card"><div class="c360-card-b">${contactsList(vm)}</div></div>` });
    return tabs;
  }

  // The whole screen as markup. active = the tab to show; a tab that no longer exists falls back to the overview.
  function renderHtml(config, data, active) {
    const vm = viewModel(config, data);
    const tabs = tabsOf(vm);
    const current = tabs.some((t) => t.id === active) ? active : "overview";
    const nav = `<div class="c360-tabs" role="tablist" aria-label="Customer sections">${tabs.map((t) =>
      `<button type="button" role="tab" id="c360-tab-${t.id}" class="c360-tab" aria-selected="${t.id === current}" aria-controls="c360-pane-${t.id}" tabindex="${t.id === current ? 0 : -1}" data-c360-tab="${t.id}">${esc(t.label)}</button>`).join("")}</div>`;
    const panes = tabs.map((t) => `<div role="tabpanel" id="c360-pane-${t.id}" class="c360-pane" aria-labelledby="c360-tab-${t.id}"${t.id === current ? "" : " hidden"}>${t.html}</div>`).join("");
    return `<div class="c360">${hero(vm)}<nav class="c360-nav">${nav}</nav>${panes}</div>`;
  }

  const REQUEST_TIMEOUT_MS = 20000;
  // A tenant or customer id that was never resolved can arrive as the text "undefined" or "null".
  const usable = (v) => !!v && v !== "undefined" && v !== "null";

  class Customer360 extends HTMLElement {
    static get observedAttributes() { return ["customer-id", "tenant"]; }
    // The screen as markup, without touching the page; used by the element and by checks that run without a browser.
    static html(config, data, active) { return renderHtml(config, data, active); }
    // How API calls are made. Inside Zoho CRM, widget.html swaps this for a call through the Zoho connection,
    // which adds the signed-in user's Zoho token. The plain fetch below only works against a local dev engine.
    request = fetchJson;
    constructor() {
      super();
      // One listener for every control on the screen, so a re-render never leaves stale handlers behind.
      this.addEventListener("click", (e) => {
        const t = e.target.closest && e.target.closest("[data-c360-tab],[data-c360-go],[data-c360-retry]");
        if (!t || !this.contains(t)) return;
        if (t.hasAttribute("data-c360-retry")) this.load();
        else this.select(t.getAttribute("data-c360-tab") || t.getAttribute("data-c360-go"), true);
      });
      this.addEventListener("keydown", (e) => {
        const t = e.target.closest && e.target.closest("[data-c360-tab]");
        if (!t) return;
        const all = [...this.querySelectorAll("[data-c360-tab]")];
        const at = all.indexOf(t);
        const next = { ArrowRight: (at + 1) % all.length, ArrowLeft: (at - 1 + all.length) % all.length, Home: 0, End: all.length - 1 }[e.key];
        if (next == null) return;
        e.preventDefault();
        this.select(all[next].getAttribute("data-c360-tab"), true);
      });
    }
    attributeChangedCallback() { if (this.isConnected) this.load(); }
    connectedCallback() { this.load(); }
    disconnectedCallback() { this._seq = (this._seq || 0) + 1; if (this._abort) this._abort.abort(); }

    // Shows one tab: the panes are already in the page, so charts are not drawn again.
    select(id, focus) {
      const tab = this.querySelector(`[data-c360-tab="${CSS.escape(String(id))}"]`);
      if (!tab) return;
      this._tab = id;
      for (const b of this.querySelectorAll("[data-c360-tab]")) {
        const on = b === tab;
        b.setAttribute("aria-selected", String(on));
        b.tabIndex = on ? 0 : -1;
      }
      for (const p of this.querySelectorAll(".c360-pane")) p.hidden = p.id !== `c360-pane-${id}`;
      if (focus) tab.focus();
    }

    async load() {
      const apiBase = this.getAttribute("api-base");
      const customerId = this.getAttribute("customer-id");
      const tenant = this.getAttribute("tenant");
      if (!apiBase || !usable(customerId) || !usable(tenant)) {
        // Still invalidate any in-flight load so its older response cannot render over this state.
        this._seq = (this._seq || 0) + 1;
        if (this._abort) this._abort.abort();
        return;
      }
      // Sequence number: a slow older response must never overwrite a newer one.
      const seq = (this._seq = (this._seq || 0) + 1);
      if (this._abort) this._abort.abort();
      const ctl = (this._abort = new AbortController());
      const base = `${apiBase}/api/v1/tenants/${encodeURIComponent(tenant)}`;
      this.innerHTML = `<p class="loading" role="status" aria-live="polite">Loading…</p>`;
      try {
        const [config, data] = await withTimeout(Promise.all([
          this.request(`${base}/ui-config`, { signal: ctl.signal }),
          this.request(`${base}/customers/${encodeURIComponent(customerId)}/360`, { signal: ctl.signal }),
        ]), REQUEST_TIMEOUT_MS, ctl);
        if (seq !== this._seq) return;
        if (!config || !Array.isArray(config.panels) || !data || typeof data !== "object") throw new Error("Unexpected response from the engine");
        this.innerHTML = renderHtml(config, data, this._tab);
      } catch (err) {
        if (seq !== this._seq) return;
        if (err.status === 409) {
          this.innerHTML = `<p class="empty" role="status">Customer 360 isn't set up for this CRM yet. An admin can set it up from the Customer 360 settings page.</p>`;
        } else {
          this.innerHTML = `<p class="error" role="alert">Couldn't load the customer view. ${esc(err.message)} <button type="button" class="c360-retry" data-c360-retry>Retry</button></p>`;
        }
      }
    }
  }

  // Rejects (and aborts the request) when the call takes too long. The Zoho connection hook cannot be aborted,
  // so the race is what guarantees the widget stops waiting.
  function withTimeout(promise, ms, controller) {
    let timer;
    const timeout = new Promise((_, reject) => {
      timer = setTimeout(() => { controller.abort(); const e = new Error("The request timed out"); e.status = 0; reject(e); }, ms);
    });
    return Promise.race([promise, timeout]).finally(() => clearTimeout(timer));
  }

  async function fetchJson(url, opts) {
    const r = await fetch(url, { headers: { Accept: "application/json" }, signal: opts && opts.signal });
    if (!r.ok) { const e = new Error(`${r.status} ${r.statusText}`); e.status = r.status; throw e; }
    return r.json();
  }

  customElements.define("customer-360", Customer360);
})();
