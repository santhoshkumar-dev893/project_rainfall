// <customer-360> : framework-free Web Component. Knows nothing about Zoho or any domain.
// It fetches the layout and the data from the API and renders the panels the layout asks for.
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

  function section(title, inner, partial) {
    const el = document.createElement("section");
    el.className = "c360-panel";
    el.innerHTML = `<h3>${esc(title)}${partial ? ` <span class="c360-badge">partial</span>` : ""}</h3>${inner}`;
    return el;
  }

  // Per-source states from the 360 JSON "sources" array. Failed sources are never shown as "nothing found".
  const FAILED = { TIMEOUT: 1, SOURCE_ERROR: 1, RATE_LIMITED: 1 };
  const names = (list) => list.map((s) => esc(s.label || s.id)).join(", ");

  // Status notes for one panel ("holdings" | "timeline"); shown = rows actually displayed.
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
    return { notes: notes.join(""), problem, partial: shown > 0 && problem };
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
  const list = (v) => (Array.isArray(v) ? v : []);
  const num = (v) => (typeof v === "number" && Number.isFinite(v) ? v : 0);
  const notes = (n) => list(n).map((t) => `<p class="c360-hint">${esc(t)}</p>`).join("");
  const partialBadge = (p) => (p ? ` <span class="c360-badge">partial</span>` : "");
  const MONTH_NAMES = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];
  // "2026-03" -> "Mar 2026"; anything else is shown as it came.
  const month = (v) => {
    const m = /^(\d{4})-(\d{2})$/.exec(String(v));
    return m && MONTH_NAMES[m[2] - 1] ? `${MONTH_NAMES[m[2] - 1]} ${m[1]}` : String(v ?? "");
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

  function chart(c, currency) {
    const points = list(c.points);
    const drawn = c.state === "OK" && points.length
      ? (c.kind === "column" ? columns(c, points, currency) : bars(c, points, currency))
      : `<p class="empty">${esc(STATE_TEXT[c.state] || "Not available")}.</p>`;
    return `<figure class="c360-chart" data-state="${esc(c.state)}"><figcaption>${esc(c.title)}${partialBadge(c.partial)}</figcaption>${drawn}${notes(c.notes)}</figure>`;
  }

  const PANELS = {
    "insights": (panel, data, labels) => {
      const insights = data.insights || {};
      const kpis = list(insights.kpis), charts = list(insights.charts);
      if (!kpis.length && !charts.length) return null;
      const tiles = kpis.length ? `<ul class="c360-kpis">${kpis.map((k) => tile(k, panel.currency)).join("")}</ul>` : "";
      return section(labels.insights || "At a glance", tiles + charts.map((c) => chart(c, panel.currency)).join(""));
    },

    // panel.hideEmpty (company header) leaves out fields that have no value.
    "profile-card": (panel, data, labels) => section(labels.customer || "Customer",
      `<dl>${panel.fields.filter((f) => !panel.hideEmpty || get(data.profile, f)).map((f) => `<dt>${esc(FIELD_LABELS[f] || f)}</dt><dd>${esc(get(data.profile, f) || "—")}</dd>`).join("")}</dl>`),

    "contacts-list": (panel, data, labels) => {
      const rows = Array.isArray(data.contacts) ? data.contacts : [];
      const st = sourceStatus(data, "contacts", rows.length);
      const list = rows.length === 0 ? "" :
        `<ul class="timeline">${rows.map((c) =>
          `<li>${esc(scalar(c.name))}<time>${esc([c.role, c.email, c.phone].map((v) => String(scalar(v))).filter(Boolean).join(" · "))}</time></li>`).join("")}</ul>`;
      return section(labels.contacts || "Contacts", body(list, rows.length, st, "No contacts found."), st.partial);
    },

    "holdings-table": (panel, data, labels) => {
      const rows = Array.isArray(data.holdings) ? data.holdings : [];
      const st = sourceStatus(data, "holdings", rows.length);
      const table = rows.length === 0 ? "" :
        `<table><thead><tr>${panel.columns.map((c) => `<th>${esc(c.title)}</th>`).join("")}</tr></thead>
       <tbody>${rows.map((h) => `<tr>${panel.columns.map((c) => `<td>${fmt(get(h, c.key), c.format, (h.attributes && h.attributes.currency) || panel.currency)}</td>`).join("")}</tr>`).join("")}</tbody></table>`;
      return section(labels.holdings || "Holdings", body(table, rows.length, st, "None found."), st.partial);
    },

    "timeline": (panel, data, labels) => {
      const rows = (Array.isArray(data.timeline) ? data.timeline : []).slice(0, panel.limit || 20);
      const st = sourceStatus(data, "timeline", rows.length);
      const list = rows.length === 0 ? "" :
        `<ul class="timeline">${rows.map((e) =>
          `<li><span class="chip">${esc(scalar(e.channel))}</span> ${esc(scalar(e.summary))}<time>${esc([String(scalar(e.at)).slice(0, 10), String(scalar(e.kind))].filter(Boolean).join(" · "))}</time></li>`).join("")}</ul>`;
      return section(labels.timeline || "Timeline", body(list, rows.length, st, "No interactions found."), st.partial);
    },
  };

  const REQUEST_TIMEOUT_MS = 20000;
  // A tenant or customer id that was never resolved can arrive as the text "undefined" or "null".
  const usable = (v) => !!v && v !== "undefined" && v !== "null";

  class Customer360 extends HTMLElement {
    static get observedAttributes() { return ["customer-id", "tenant"]; }
    // How API calls are made. Inside Zoho CRM, widget.html swaps this for a call through the Zoho connection,
    // which adds the signed-in user's Zoho token. The plain fetch below only works against a local dev engine.
    request = fetchJson;
    attributeChangedCallback() { if (this.isConnected) this.load(); }
    connectedCallback() { this.load(); }
    disconnectedCallback() { this._seq = (this._seq || 0) + 1; if (this._abort) this._abort.abort(); }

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
        this.innerHTML = "";
        for (const panel of config.panels) {
          const render = PANELS[panel.type];
          const el = render && render(panel, data, config.labels || {});
          if (el) this.append(el);
        }
        for (const btn of this.querySelectorAll("[data-c360-retry]")) btn.addEventListener("click", () => this.load());
      } catch (err) {
        if (seq !== this._seq) return;
        if (err.status === 409) {
          this.innerHTML = `<p class="empty" role="status">Customer 360 isn't set up for this CRM yet. An admin can set it up from the Customer 360 settings page.</p>`;
        } else {
          this.innerHTML = `<p class="error" role="alert">Couldn't load the customer view. ${esc(err.message)} <button type="button" class="c360-retry" data-c360-retry>Retry</button></p>`;
          this.querySelector("[data-c360-retry]").addEventListener("click", () => this.load());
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
