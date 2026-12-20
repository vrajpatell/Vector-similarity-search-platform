/* Minimal SVG charts for the vse console: line (with markers), grouped columns, horizontal bars.
   Colours come from CSS custom properties so light/dark mode is handled by the stylesheet. */
const Charts = (() => {
  const NS = "http://www.w3.org/2000/svg";
  const tooltip = () => document.getElementById("tooltip");
  const cssVar = (name) => getComputedStyle(document.documentElement).getPropertyValue(name).trim();

  function esc(s) {
    return String(s).replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c]));
  }

  function fmtCompact(v) {
    if (v == null || !isFinite(v)) return "–";
    const a = Math.abs(v);
    if (a >= 1e6) return (v / 1e6).toFixed(a >= 1e7 ? 0 : 1).replace(/\.0$/, "") + "M";
    if (a >= 1e4) return (v / 1e3).toFixed(a >= 1e5 ? 0 : 1).replace(/\.0$/, "") + "K";
    if (a >= 100) return Math.round(v).toLocaleString();
    if (a >= 1) return (+v.toFixed(1)).toLocaleString();
    return (+v.toFixed(3)).toString();
  }

  function linearTicks(min, max, count = 5) {
    const span = max - min || 1;
    const step0 = Math.pow(10, Math.floor(Math.log10(span / count)));
    const err = span / count / step0;
    const step = step0 * (err >= 7.5 ? 10 : err >= 3.5 ? 5 : err >= 1.5 ? 2 : 1);
    const ticks = [];
    for (let t = Math.ceil(min / step) * step; t <= max + step * 1e-9; t += step) ticks.push(+t.toFixed(10));
    return ticks;
  }

  function logDomain(values) {
    const pos = values.filter((v) => v > 0);
    // half a decade of headroom below the smallest value, so it never sits on the baseline
    const lo = Math.pow(10, Math.floor(Math.log10(Math.min(...pos) * 0.5)));
    const hi = Math.pow(10, Math.ceil(Math.log10(Math.max(...pos))));
    return [lo, hi === lo ? hi * 10 : hi];
  }

  function logTicks(lo, hi) {
    const ticks = [];
    const decades = Math.log10(hi / lo);
    for (let p = lo; p <= hi * 1.0001; p *= 10) {
      ticks.push(p);
      if (decades <= 2) {
        if (2 * p < hi) ticks.push(2 * p);
        if (5 * p < hi) ticks.push(5 * p);
      }
    }
    return ticks.sort((a, b) => a - b);
  }

  function scale(domain, range, log) {
    const [d0, d1] = domain;
    const [r0, r1] = range;
    if (log) {
      const l0 = Math.log10(d0), l1 = Math.log10(d1);
      return (v) => r0 + ((Math.log10(Math.max(v, d0)) - l0) / (l1 - l0)) * (r1 - r0);
    }
    return (v) => r0 + ((v - d0) / (d1 - d0 || 1)) * (r1 - r0);
  }

  function svgEl(el) {
    el.innerHTML = "";
    const w = el.clientWidth || 600;
    const h = el.clientHeight || 300;
    const svg = document.createElementNS(NS, "svg");
    svg.setAttribute("viewBox", `0 0 ${w} ${h}`);
    svg.setAttribute("role", "img");
    el.appendChild(svg);
    return { svg, w, h };
  }

  function showTip(evt, html) {
    const t = tooltip();
    t.innerHTML = html;
    t.hidden = false;
    const pad = 14;
    const r = t.getBoundingClientRect();
    let x = evt.clientX + pad, y = evt.clientY + pad;
    if (x + r.width > window.innerWidth - 8) x = evt.clientX - r.width - pad;
    if (y + r.height > window.innerHeight - 8) y = evt.clientY - r.height - pad;
    t.style.left = x + "px";
    t.style.top = y + "px";
  }
  function hideTip() { tooltip().hidden = true; }

  function tipHtml(title, color, rows) {
    return `<div class="tt-title">${color ? `<span class="key" style="background:${color}"></span>` : ""}${esc(title)}</div>` +
      rows.map(([k, v]) => `<div class="tt-row"><span>${esc(k)}</span><span>${esc(v)}</span></div>`).join("");
  }

  /** Builds an interactive legend; clicking toggles a series and calls onToggle(hiddenSet). */
  function legend(el, series, hidden, onToggle, square = false) {
    el.innerHTML = "";
    for (const s of series) {
      const b = document.createElement("button");
      b.type = "button";
      b.setAttribute("aria-pressed", String(!hidden.has(s.name)));
      b.innerHTML = `<span class="key ${square ? "sq" : ""}" style="background:${cssVar(s.colorVar)}"></span>${esc(s.name)}`;
      b.addEventListener("click", () => {
        hidden.has(s.name) ? hidden.delete(s.name) : hidden.add(s.name);
        onToggle(hidden);
      });
      el.appendChild(b);
    }
  }

  function add(svg, tag, attrs, text) {
    const e = document.createElementNS(NS, tag);
    for (const [k, v] of Object.entries(attrs)) e.setAttribute(k, v);
    if (text != null) e.textContent = text;
    svg.appendChild(e);
    return e;
  }

  /**
   * Line chart with markers. opts: {series:[{name,colorVar,points:[{x,y,...}]}], hidden:Set,
   * x:{label,min,max,format}, y:{label,log,format}, refLines:[{y,label}], tip:(s,p)=>[[k,v]..]}
   */
  function line(el, opts) {
    const { svg, w, h } = svgEl(el);
    const m = { top: 12, right: 24, bottom: 40, left: 58 };
    const visible = opts.series.filter((s) => !opts.hidden?.has(s.name) && s.points.length);
    const all = opts.series.flatMap((s) => s.points);
    if (!all.length) return;
    const ys = all.map((p) => p.y).concat((opts.refLines || []).map((r) => r.y));
    const xMin = opts.x.min ?? Math.min(...all.map((p) => p.x));
    const xMax = opts.x.max ?? Math.max(...all.map((p) => p.x));
    const yDom = opts.y.log ? logDomain(ys) : [0, Math.max(...ys) * 1.08];
    const X = scale([xMin, xMax], [m.left, w - m.right]);
    const Y = scale(yDom, [h - m.bottom, m.top], opts.y.log);

    const yTicks = opts.y.log ? logTicks(...yDom) : linearTicks(...yDom);
    for (const t of yTicks) {
      add(svg, "line", { x1: m.left, x2: w - m.right, y1: Y(t), y2: Y(t), class: "gridline" });
      add(svg, "text", { x: m.left - 8, y: Y(t) + 4, "text-anchor": "end" }, (opts.y.format || fmtCompact)(t));
    }
    for (const t of linearTicks(xMin, xMax, 6)) {
      add(svg, "text", { x: X(t), y: h - m.bottom + 16, "text-anchor": "middle" }, (opts.x.format || fmtCompact)(t));
    }
    add(svg, "line", { x1: m.left, x2: w - m.right, y1: h - m.bottom, y2: h - m.bottom, class: "baseline" });
    add(svg, "text", { x: (m.left + w - m.right) / 2, y: h - 6, "text-anchor": "middle", class: "axis-title" }, opts.x.label);
    add(svg, "text", { x: 12, y: (m.top + h - m.bottom) / 2, "text-anchor": "middle", class: "axis-title",
      transform: `rotate(-90 12 ${(m.top + h - m.bottom) / 2})` }, opts.y.label);

    for (const r of opts.refLines || []) {
      add(svg, "line", { x1: m.left, x2: w - m.right, y1: Y(r.y), y2: Y(r.y), class: "refline" });
      const lbl = add(svg, "text", { x: m.left + 6, y: Y(r.y) - 6, "text-anchor": "start", class: "label-primary" }, r.label);
      lbl.style.fontSize = "11px";
    }

    for (const s of visible) {
      const color = cssVar(s.colorVar);
      const pts = s.points;
      if (pts.length > 1) {
        add(svg, "path", { d: pts.map((p, i) => `${i ? "L" : "M"}${X(p.x)},${Y(p.y)}`).join(""),
          class: "series-line", stroke: color });
      }
      for (const p of pts) {
        add(svg, "circle", { cx: X(p.x), cy: Y(p.y), r: 4.5, fill: color, class: "marker" });
        const hit = add(svg, "circle", { cx: X(p.x), cy: Y(p.y), r: 12, fill: "transparent" });
        hit.style.cursor = "default";
        hit.addEventListener("mousemove", (e) => showTip(e, tipHtml(s.name, color, opts.tip(s, p))));
        hit.addEventListener("mouseleave", hideTip);
      }
    }
  }

  function columnPath(x, y, w, h, r) {
    r = Math.min(r, w / 2, h);
    return `M${x},${y + h}V${y + r}Q${x},${y} ${x + r},${y}H${x + w - r}Q${x + w},${y} ${x + w},${y + r}V${y + h}Z`;
  }

  /**
   * Grouped columns. opts: {groups:[label], series:[{name,colorVar,values:[v|null]}], hidden:Set,
   * y:{label,log,max,format}, tip:(gi,s)=>[[k,v]..]}
   */
  function columns(el, opts) {
    const { svg, w, h } = svgEl(el);
    const m = { top: 12, right: 12, bottom: 36, left: 54 };
    const series = opts.series.filter((s) => !opts.hidden?.has(s.name));
    const values = series.flatMap((s) => s.values).filter((v) => v != null);
    if (!values.length || !opts.groups.length) return;
    const yDom = opts.y.log ? logDomain(values) : [0, opts.y.max ?? Math.max(...values) * 1.08];
    const Y = scale(yDom, [h - m.bottom, m.top], opts.y.log);
    const yTicks = opts.y.log ? logTicks(...yDom) : linearTicks(...yDom, 4);
    for (const t of yTicks) {
      add(svg, "line", { x1: m.left, x2: w - m.right, y1: Y(t), y2: Y(t), class: "gridline" });
      add(svg, "text", { x: m.left - 8, y: Y(t) + 4, "text-anchor": "end" }, (opts.y.format || fmtCompact)(t));
    }
    add(svg, "text", { x: 12, y: (m.top + h - m.bottom) / 2, "text-anchor": "middle", class: "axis-title",
      transform: `rotate(-90 12 ${(m.top + h - m.bottom) / 2})` }, opts.y.label);
    const band = (w - m.left - m.right) / opts.groups.length;
    const barW = Math.min(24, (band * 0.75 - (series.length - 1) * 2) / Math.max(1, series.length));
    opts.groups.forEach((g, gi) => {
      const cx = m.left + band * gi + band / 2;
      const groupW = series.length * barW + (series.length - 1) * 2;
      add(svg, "text", { x: cx, y: h - m.bottom + 16, "text-anchor": "middle" }, g);
      series.forEach((s, si) => {
        const v = s.values[gi];
        if (v == null) return;
        const x = cx - groupW / 2 + si * (barW + 2);
        const y = Y(v);
        const color = cssVar(s.colorVar);
        add(svg, "path", { d: columnPath(x, y, barW, h - m.bottom - y, 4), fill: color });
        const hit = add(svg, "rect", { x: x - 1, y: m.top, width: barW + 2, height: h - m.bottom - m.top, fill: "transparent" });
        hit.addEventListener("mousemove", (e) => showTip(e, tipHtml(`${s.name} · ${g}`, color, opts.tip(gi, s))));
        hit.addEventListener("mouseleave", hideTip);
      });
    });
    add(svg, "line", { x1: m.left, x2: w - m.right, y1: h - m.bottom, y2: h - m.bottom, class: "baseline" });
  }

  /** Horizontal bars, one series. opts: {items:[{label,value,note}], format, colorVar, tip} */
  function hbars(el, opts) {
    const { svg, w, h } = svgEl(el);
    const items = opts.items;
    if (!items.length) return;
    const labelW = Math.min(160, w * 0.3);
    const m = { top: 4, right: 70, bottom: 4, left: labelW };
    const max = Math.max(...items.map((i) => i.value)) || 1;
    const X = scale([0, max], [m.left, w - m.right]);
    const band = (h - m.top - m.bottom) / items.length;
    const barH = Math.min(18, band * 0.62);
    const color = cssVar(opts.colorVar || "--series-1");
    items.forEach((it, i) => {
      const cy = m.top + band * i + band / 2;
      add(svg, "text", { x: m.left - 10, y: cy + 4, "text-anchor": "end", class: "label-primary" }, it.label);
      const x1 = X(it.value);
      const r = Math.min(4, (x1 - m.left) / 2);
      const d = `M${m.left},${cy - barH / 2}H${x1 - r}Q${x1},${cy - barH / 2} ${x1},${cy - barH / 2 + r}V${cy + barH / 2 - r}Q${x1},${cy + barH / 2} ${x1 - r},${cy + barH / 2}H${m.left}Z`;
      add(svg, "path", { d, fill: color });
      add(svg, "text", { x: x1 + 6, y: cy + 4, class: "label-primary" }, (opts.format || fmtCompact)(it.value));
      const hit = add(svg, "rect", { x: 0, y: cy - band / 2, width: w, height: band, fill: "transparent" });
      hit.addEventListener("mousemove", (e) => showTip(e, tipHtml(it.label, color, opts.tip ? opts.tip(it) : [["value", fmtCompact(it.value)]])));
      hit.addEventListener("mouseleave", hideTip);
    });
    add(svg, "line", { x1: m.left, x2: m.left, y1: m.top, y2: h - m.bottom, class: "baseline" });
  }

  return { line, columns, hbars, legend, fmtCompact, cssVar, esc, hideTip };
})();
