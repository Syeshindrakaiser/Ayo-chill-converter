async function show(b64, ext) {
  const out = document.getElementById('out');
  try {
    const zip = await JSZip.loadAsync(b64, {base64: true});
    if (ext.startsWith('doc')) { await wordFix(zip); await docx.renderAsync(await zip.generateAsync({type: 'blob'}), out, null, {inWrapper: true, experimental: true}); await paginate(out); await groupArt(zip, out); fitPages(out); }
    else if (ext.startsWith('xls')) await sheets(zip, out);
    else await slides(zip, out);
  } catch (e) { out.textContent = 'Cannot display: ' + e.message; }
  document.title = 'ready';
}
const all = (n, t) => n ? [...n.getElementsByTagName(t)] : [];
const one = (n, t) => all(n, t)[0];
const num = (n, a) => +(n && n.getAttribute(a) || 0);
const el = (tag, css, parent) => { const e = document.createElement(tag); e.style.cssText = css || ''; parent.appendChild(e); return e; };
async function xml(zip, p) { const f = zip.file(p); return f ? new DOMParser().parseFromString(await f.async('string'), 'application/xml') : null; }
async function rels(zip, part) {
  const i = part.lastIndexOf('/'), dir = part.slice(0, i), map = {};
  for (const r of all(await xml(zip, dir + '/_rels/' + part.slice(i + 1) + '.rels'), 'Relationship')) {
    const t = r.getAttribute('Target');
    const path = new URL(t, 'http://x/' + dir + '/').pathname.slice(1);
    map[r.getAttribute('Id')] = {path, type: r.getAttribute('Type').split('/').pop()};
  }
  return map;
}
const byType = (r, t) => (Object.values(r).find(x => x.type === t) || {}).path;

async function sheets(zip, out) {
  const shared = all(await xml(zip, 'xl/sharedStrings.xml'), 'si').map(s => all(s, 't').map(t => t.textContent).join(''));
  const book = await xml(zip, 'xl/workbook.xml'), r = await rels(zip, 'xl/workbook.xml');
  const styles = await xml(zip, 'xl/styles.xml');
  const formats = all(one(styles, 'cellXfs'), 'xf').map(x => num(x, 'numFmtId'));
  const custom = {}; all(styles, 'numFmt').forEach(f => custom[num(f, 'numFmtId')] = f.getAttribute('formatCode'));
  const bar = el('div', 'height:48px;background:#fff;white-space:nowrap;overflow:auto;width:100vw', out);
  const area = el('div', '', out);
  const col = s => [...s].reduce((n, c) => n * 26 + c.charCodeAt(0) - 64, 0);
  const letters = n => n ? letters(Math.floor((n - 1) / 26)) + String.fromCharCode(65 + (n - 1) % 26) : '';
  async function draw(path) {
    const doc = await xml(zip, path), cells = {}; let rows = 0, cols = 0;
    for (const c of all(doc, 'c')) {
      const m = /([A-Z]+)(\d+)/.exec(c.getAttribute('r') || ''); if (!m) continue;
      const x = col(m[1]), y = +m[2]; 
      let v = (one(c, 'v') || {}).textContent || '';
      const type = c.getAttribute('t'), f = formats[num(c, 's')], code = (custom[f] || '').replace(/"[^"]*"|\[[^\]]*\]/g, '');
      if (type === 's') v = shared[+v];
      else if (type === 'inlineStr') v = all(c, 't').map(t => t.textContent).join('');
      else if (type === 'b') v = v === '1' ? 'TRUE' : 'FALSE';
      else if (v && (!type || type === 'n')) {
        if ((f >= 14 && f <= 17) || f === 22 || /[yd]/i.test(code)) v = new Date((+v - 25569) * 864e5).toISOString().slice(0, 10);
        else if (f === 9 || f === 10 || code.includes('%')) v = +(v * 100).toFixed(2) + '%';
        else v = String(+(+v).toPrecision(12));
      }
      if (v !== '') { cells[y + ':' + x] = v; rows = Math.max(rows, y); cols = Math.max(cols, x); }
    }
    // A merge can name a single cell ("A1"), so the end falls back to the start
    const merges = all(doc, 'mergeCell').map(m => { const [a, b = a] = m.getAttribute('ref').split(':').map(t => { const p = /([A-Z]+)(\d+)/.exec(t); return [+p[2], col(p[1])]; }); return [a, b]; });
    for (const [, end] of merges) { rows = Math.max(rows, end[0]); cols = Math.max(cols, end[1]); }
    const wide = [];
    for (const c of all(doc, 'col')) for (let x = num(c, 'min'); x <= Math.min(num(c, 'max'), cols); x++) wide[x] = Math.max(30, Math.round(num(c, 'width') * 7 + 5));
    let extra = 0, left, total;
    const H = 28, G = 56, CAP = 8e6;
    area.textContent = '';
    const info = el('div', 'height:32px;line-height:32px;padding-left:8px;font:13px sans-serif;white-space:nowrap', area);
    const label = el('span', 'margin-right:12px', info), more = el('button', '', info);
    const view = el('div', 'position:fixed;left:0;right:0;top:80px;bottom:0;overflow:auto;background:#fff', area);
    const space = el('div', 'position:relative', view);
    const layer = el('div', 'position:sticky;left:0;top:0;width:0;height:0;font:13px sans-serif', space);
    function layout() {
      left = [0];
      for (let x = 1; x <= cols + extra; x++) left[x] = left[x - 1] + (wide[x] || 90);
      total = [G + left[cols + extra], H * (rows + 1)];
      space.style.width = Math.min(total[0], CAP) + 'px';
      space.style.height = Math.min(total[1], CAP) + 'px';
      label.textContent = rows + ' rows × ' + cols + ' columns';
      more.textContent = extra ? 'Original size only' : '+200 blank columns';
      paint();
    }
    // Map the scroll position, so very long sheets stay reachable
    const pos = (at, size, full) => full <= CAP ? at : at * (full - size) / (CAP - size);
    function box(x, y, w, h, text, head) {
      const d = el('div', `position:absolute;left:${x}px;top:${y}px;width:${w}px;height:${h}px;box-sizing:border-box;border-right:1px solid #ccc;border-bottom:1px solid #ccc;padding:5px 6px;overflow:hidden;white-space:pre;background:${head ? '#eee' : '#fff'}`, layer);
      d.textContent = text;
    }
    function paint() {
      const vw = view.clientWidth, vh = view.clientHeight;
      const sx = pos(view.scrollLeft, vw, total[0]), sy = pos(view.scrollTop, vh, total[1]);
      let x0 = 1; while (x0 < cols + extra && left[x0] <= sx) x0++;
      let x1 = x0; while (x1 < cols + extra && left[x1] < sx + vw) x1++;
      const y0 = Math.floor(sy / H) + 1, y1 = Math.min(rows, y0 + Math.ceil(vh / H));
      const X = x => G + left[x - 1] - sx, Y = y => H * y - sy;
      layer.textContent = '';
      const hidden = {}, big = [];
      for (const [a, b] of merges) {
        if (b[0] < y0 || a[0] > y1 || b[1] < x0 || a[1] > x1) continue;
        for (let y = Math.max(a[0], y0); y <= Math.min(b[0], y1); y++) for (let x = Math.max(a[1], x0); x <= Math.min(b[1], x1); x++) hidden[y + ':' + x] = 1;
        big.push([a, b]);
      }
      for (let y = y0; y <= y1; y++) for (let x = x0; x <= x1; x++) if (!hidden[y + ':' + x]) box(X(x), Y(y), left[x] - left[x - 1], H, cells[y + ':' + x] || '');
      for (const [a, b] of big) box(X(a[1]), Y(a[0]), left[b[1]] - left[a[1] - 1], H * (b[0] - a[0] + 1), cells[a.join(':')] || '');
      for (let x = x0; x <= x1; x++) box(X(x), 0, left[x] - left[x - 1], H, letters(x), true);
      for (let y = y0; y <= y1; y++) box(0, Y(y), G, H, y, true);
      box(0, 0, G, H, '', true);
    }
    more.onclick = () => { extra = extra ? 0 : 200; layout(); };
    view.onscroll = paint;
    layout();
  }
  const list = all(book, 'sheet').map(s => [s.getAttribute('name'), r[s.getAttribute('r:id')].path]);
  const tab = 'margin:6px 0 0 6px;padding:9px 16px;border:0;border-radius:10px;font:600 14px sans-serif;';
  const mark = i => [...bar.children].forEach((b, j) => b.style.cssText = tab + (i === j ? 'color:#fff;background:linear-gradient(135deg,#2563eb,#7c3aed,#db2777)' : 'color:#3730a3;background:#eef2ff'));
  list.forEach(([name], i) => { const b = el('button', '', bar); b.append(name); b.onclick = () => { mark(i); draw(list[i][1]); }; });
  mark(0);
  await draw(list[0][1]);
}

async function slides(zip, out) {
  const css = document.createElement('style'); document.head.appendChild(css);
  const main = 'ppt/presentation.xml', pres = await xml(zip, main), pr = await rels(zip, main);
  const size = one(pres, 'p:sldSz'), W = num(size, 'cx') / 12700, H = num(size, 'cy') / 12700;
  window.slideSize = [W, H];
  css.textContent = `@media print{@page{size:${W}pt ${H}pt;margin:0}body{background:#fff!important}*{-webkit-print-color-adjust:exact}.frame{width:${W}pt!important;height:${H}pt!important;margin:0!important;box-shadow:none!important;break-after:page}.slide{transform:none!important}}`;
  const theme = await xml(zip, byType(pr, 'theme') || 'ppt/theme/theme1.xml');
  const scheme = {};
  for (const c of (one(theme, 'a:clrScheme') || {children: []}).children) {
    const v = c.firstElementChild; scheme[c.localName] = '#' + (v.getAttribute('lastClr') || v.getAttribute('val'));
  }
  const alias = {tx1: 'dk1', bg1: 'lt1', tx2: 'dk2', bg2: 'lt2'};
  const color = fill => {
    const c = fill && fill.firstElementChild; if (!c) return '';
    const v = c.getAttribute('val');
    let hex = c.localName === 'schemeClr' ? scheme[alias[v] || v] : c.localName === 'srgbClr' ? '#' + v : '';
    if (!hex) return '';
    const mod = one(c, 'a:lumMod'), off = one(c, 'a:lumOff');
    if (mod) hex = '#' + [1, 3, 5].map(i => Math.min(255, Math.round(parseInt(hex.substr(i, 2), 16) * num(mod, 'val') / 1e5 + 255 * num(off, 'val') / 1e5)).toString(16).padStart(2, '0')).join('');
    return hex;
  };
  const kid = (n, t) => n && [...n.children].find(c => c.tagName === t);
  const solid = n => color(kid(n, 'a:solidFill'));
  const ph = s => one(s, 'p:ph');
  const kind = q => (q.getAttribute('type') || 'body').replace('ctrTitle', 'title').replace(/^(subTitle|obj)$/, 'body');
  const match = (doc, p) => {
    const list = doc ? all(doc, 'p:sp').filter(ph) : [], idx = p.getAttribute('idx');
    return (idx && list.find(s => ph(s).getAttribute('idx') === idx)) || list.find(s => kind(ph(s)) === kind(p));
  };
  const fonts = {};
  for (const [k, t] of [['mj', 'a:majorFont'], ['mn', 'a:minorFont']]) { const f = one(one(theme, t), 'a:latin'); fonts[k] = f && f.getAttribute('typeface'); }
  const family = name => {
    if (name && name[0] === '+') name = fonts[name.slice(1, 3)];
    if (!name) return 'sans-serif';
    const serif = /playfair|times|georgia|garamond|merriweather|cambria|serif|roman|lora/i.test(name) && !/sans/i.test(name);
    return `"${name.replace(/"/g, '')}",${serif ? 'serif' : 'sans-serif'}`;
  };

  for (const id of all(pres, 'p:sldId')) {
    const path = pr[id.getAttribute('r:id')].path;
    const layers = [{path}];
    for (const t of ['slideLayout', 'slideMaster']) {
      const last = layers[layers.length - 1];
      const next = byType(await rels(zip, last.path), t); if (next) layers.push({path: next});
    }
    for (const l of layers) { l.doc = await xml(zip, l.path); l.rels = await rels(zip, l.path); }
    const master = layers[2] && layers[2].doc;
    const scale = (innerWidth - 16) / W;
    const frame = el('div', `width:${W * scale}px;height:${H * scale}px;margin:8px;overflow:hidden;box-shadow:0 0 6px #0005`, out);
    const page = el('div', `position:relative;overflow:hidden;width:${W}pt;height:${H}pt;background:#fff;transform-origin:0 0;font-family:sans-serif`, frame);
    frame.className = 'frame'; page.className = 'slide';
    page.style.transform = `scale(${scale * 0.75})`;
    const bg = layers.map(l => one(l.doc, 'p:bg')).find(Boolean);
    if (bg) page.style.background = color(one(bg, 'a:solidFill') || one(bg, 'p:bgRef')) || '#fff';
    const place = (x, css) => {
      const o = kid(x, 'a:off'), e = kid(x, 'a:ext');
      return `position:absolute;left:${num(o, 'x') / 12700}pt;top:${num(o, 'y') / 12700}pt;width:${num(e, 'cx') / 12700}pt;height:${num(e, 'cy') / 12700}pt;` + (css || '');
    };
    async function image(layer, blip, box) {
      const rel = blip && layer.rels[blip.getAttribute('r:embed')], f = rel && zip.file(rel.path);
      if (!f) return;
      const type = rel.path.endsWith('svg') ? 'svg+xml' : rel.path.split('.').pop();
      const crop = one(box.shape, 'a:srcRect'), part = a => num(crop, a) / 1e5;
      const fw = 1 - part('l') - part('r') || 1, fh = 1 - part('t') - part('b') || 1;
      if (one(box.shape, 'a:xfrm') && one(box.shape, 'a:xfrm').getAttribute('flipH') === '1') box.style.transform += ' scaleX(-1)';
      box.style.overflow = 'hidden';
      el('img', `position:absolute;width:${100 / fw}%;height:${100 / fh}%;left:${-100 * part('l') / fw}%;top:${-100 * part('t') / fh}%`, box).src = `data:image/${type};base64,` + await f.async('base64');
    }
    async function walk(layer, tree, parent) {
      for (const s of tree ? tree.children : []) {
        const p = ph(s);
        if (layer !== layers[0] && p) continue;
        if (s.tagName === 'p:grpSp') {
          const x = one(kid(s, 'p:grpSpPr'), 'a:xfrm');
          if (!x) { await walk(layer, s, parent); continue; }
          const g = el('div', place(x), parent), co = kid(x, 'a:chOff'), ce = kid(x, 'a:chExt'), e = kid(x, 'a:ext');
          const inner = el('div', 'position:absolute;transform-origin:0 0', g);
          const sx = num(e, 'cx') / (num(ce, 'cx') || 1), sy = num(e, 'cy') / (num(ce, 'cy') || 1);
          inner.style.transform = `scale(${sx},${sy}) translate(${-num(co, 'x') / 12700}pt,${-num(co, 'y') / 12700}pt)`;
          await walk(layer, s, inner);
          continue;
        }
        const lay = p && match(layers[1] && layers[1].doc, p), chain = [s, lay, p && match(master, (lay && ph(lay)) || p)].filter(Boolean);
        const xf = chain.map(n => one(n, 'a:xfrm') || one(n, 'p:xfrm')).find(Boolean);
        if (!xf) continue;
        const props = kid(s, 'p:spPr');
        const geom = one(props, 'a:prstGeom'), shape = geom && geom.getAttribute('prst');
        const line = kid(props, 'a:ln');
        const box = el('div', place(xf, 'overflow:hidden;box-sizing:border-box;'), parent);
        if (num(xf, 'rot')) box.style.transform = `rotate(${num(xf, 'rot') / 60000}deg)`;
        if (solid(props)) box.style.background = solid(props);
        else if (kid(props, 'a:gradFill')) box.style.background = color(one(props, 'a:gs'));
        if (solid(line)) box.style.border = `1pt solid ${solid(line)}`;
        if (shape === 'ellipse') box.style.borderRadius = '50%';
        if (shape === 'roundRect') box.style.borderRadius = '8pt';
        box.shape = s;
        await image(layer, one(s, 'a:blip'), box);
        const table = one(s, 'a:tbl');
        if (table) {
          const t = el('table', 'border-collapse:collapse;width:100%;font-size:14pt', box);
          for (const row of all(table, 'a:tr')) {
            const tr = el('tr', '', t);
            for (const c of all(row, 'a:tc')) el('td', 'border:1px solid #999;padding:3pt;background:' + solid(kid(c, 'a:tcPr')), tr).textContent = all(c, 'a:t').map(x => x.textContent).join('');
          }
        }
        const body = kid(s, 'p:txBody'); if (!body) continue;
        const type = chain.map(n => ph(n) && ph(n).getAttribute('type')).find(Boolean) || '';
        const title = /title/i.test(type);
        const txStyle = one(master, p ? (title ? 'p:titleStyle' : 'p:bodyStyle') : 'p:otherStyle');
        const anchor = chain.map(n => { const b = one(n, 'a:bodyPr'); return b && b.getAttribute('anchor'); }).find(Boolean);
        box.style.cssText += `;display:flex;flex-direction:column;padding:3.6pt 7.2pt;justify-content:${anchor === 'ctr' ? 'center' : anchor === 'b' ? 'flex-end' : 'flex-start'}`;
        const counts = [];
        for (const para of all(body, 'a:p')) {
          const pp = kid(para, 'a:pPr'), tag = `a:lvl${num(pp, 'lvl') + 1}pPr`;
          const styles = [pp, ...chain.map(n => one(one(n, 'a:lstStyle'), tag)), one(txStyle, tag)].filter(Boolean);
          const attr = (list, a) => list.map(n => n.getAttribute(a)).find(v => v != null);
          const defs = styles.map(n => kid(n, 'a:defRPr')).filter(Boolean);
          const div = el('div', 'white-space:pre-wrap;line-height:1.2;flex-shrink:0', box);
          const align = attr(styles, 'algn');
          div.style.textAlign = align === 'ctr' ? 'center' : align === 'r' ? 'right' : align === 'just' ? 'justify' : 'left';
          const first = kid(para, 'a:r');
          const size = (attr([first && kid(first, 'a:rPr'), ...defs].filter(Boolean), 'sz') || 1800) / 100;
          div.style.fontSize = size + 'pt';
          const find = t => styles.map(n => kid(n, t)).find(Boolean);
          const gap = t => { const n = find(t); if (!n) return 0; const pts = kid(n, 'a:spcPts'); return pts ? num(pts, 'val') / 100 : size * 1.2 * num(kid(n, 'a:spcPct'), 'val') / 1e5; };
          div.style.marginTop = gap('a:spcBef') + 'pt';
          div.style.marginBottom = gap('a:spcAft') + 'pt';
          const spacing = find('a:lnSpc');
          if (spacing && kid(spacing, 'a:spcPct')) div.style.lineHeight = 1.2 * num(kid(spacing, 'a:spcPct'), 'val') / 1e5;
          const marL = attr(styles, 'marL'), indent = +attr(styles, 'indent') || 0;
          div.style.paddingLeft = (marL != null ? marL / 12700 : num(pp, 'lvl') * 18) + 'pt';
          const mark = styles.map(n => kid(n, 'a:buNone') || kid(n, 'a:buChar') || kid(n, 'a:buAutoNum')).find(Boolean);
          const level = num(pp, 'lvl');
          if (mark && mark.tagName === 'a:buAutoNum' && one(para, 'a:t')) counts[level] = (counts[level] || num(mark, 'startAt') || 1) + 1;
          else if (one(para, 'a:t')) counts[level] = 0;
          if (mark && mark.tagName !== 'a:buNone' && one(para, 'a:t')) {
            const n = counts[level] - 1, type = mark.getAttribute('type') || '';
            const text = mark.tagName === 'a:buChar' ? mark.getAttribute('char') : (type.startsWith('alpha') ? String.fromCharCode((type.includes('Uc') ? 64 : 96) + n) : n) + (type.includes('ParenR') ? ')' : '.');
            div.style.textIndent = indent / 12700 + 'pt';
            el('span', `display:inline-block;text-indent:0;min-width:${Math.max(-indent / 12700, size)}pt`, div).textContent = text;
          }
          for (const r of para.children) {
            if (r.tagName === 'a:br') { div.append('\n'); continue; }
            if (r.tagName !== 'a:r' && r.tagName !== 'a:fld') continue;
            const rp = kid(r, 'a:rPr'), from = [rp, ...defs].filter(Boolean);
            const span = el('span', '', div);
            span.textContent = (one(r, 'a:t') || {}).textContent || '';
            span.style.fontSize = (attr(from, 'sz') || 1800) / 100 + 'pt';
            if (attr(from, 'b') === '1') span.style.fontWeight = 'bold';
            if (attr(from, 'i') === '1') span.style.fontStyle = 'italic';
            const font = kid(s, 'p:style');
            const face = from.map(n => kid(n, 'a:latin')).find(Boolean);
            span.style.fontFamily = family(face ? face.getAttribute('typeface') : title ? '+mj-lt' : '+mn-lt');
            div.style.color = span.style.color = from.map(solid).find(Boolean) || color(one(font, 'a:fontRef')) || scheme.dk1 || '#000';
          }
          if (!div.textContent) div.style.minHeight = '12pt';
        }
      }
    }
    for (const l of [...layers].reverse()) await walk(l, one(l.doc, 'p:spTree'), page);
  }
  pager(out, W, H);
}

// Refit only when the screen itself changes size, never because of a pinch zoom
function onScreenChange(fn) {
  const size = () => document.documentElement.clientWidth + 'x' + document.documentElement.clientHeight;
  let last = size();
  addEventListener('resize', () => { if (size() !== last) { last = size(); fn(); } });
}

// Print view: shrink each Word page to the screen width. Auto margins never clip the left edge.
function fitPages(out) {
  el('style', '', document.head).textContent = 'html{-webkit-text-size-adjust:none;text-size-adjust:none}.docx-wrapper{background:#e8e8e8!important;padding:8px!important;align-items:flex-start!important}.docx-wrapper>section.docx{margin:0 auto 8px!important;flex-shrink:0}';
  const fit = () => { for (const p of out.querySelectorAll('section.docx')) { p.style.zoom = 1; p.style.zoom = Math.min(1, (document.documentElement.clientWidth - 16) / p.offsetWidth); } };
  fit(); onScreenChange(fit);
}

// One slide at a time: swipe or use the buttons
function pager(out, W, H) {
  const frames = [...out.querySelectorAll('.frame')]; if (!frames.length) return;
  el('style', '', document.head).textContent = '@media screen{body{background:#e8e8e8!important}.nav button{border:0;border-radius:14px;padding:12px 24px;font:600 15px sans-serif;color:#fff;background:linear-gradient(135deg,#2563eb,#7c3aed,#db2777);box-shadow:0 4px 12px #7c3aed55;transition:transform .12s}.nav button:active{transform:scale(.94)}.nav button:disabled{background:#d1d5db;box-shadow:none}.nav span{padding:6px 16px;border-radius:14px;background:#eef2ff;color:#3730a3;font-weight:600}}@media print{.nav{display:none!important}.frame{display:block!important}}';
  const nav = el('div', 'position:fixed;left:0;right:0;bottom:0;height:68px;display:flex;box-shadow:0 -2px 10px #0001;justify-content:space-around;align-items:center;background:#fff;font:16px sans-serif', out);
  nav.className = 'nav';
  const button = t => { const b = el('button', '', nav); b.textContent = t; return b; };
  const prev = button('Previous'), count = el('span', '', nav), next = button('Next');
  const mode = button('');
  let at = 0, x0 = null, scroll = true;
  function show(i) {
    at = Math.max(0, Math.min(frames.length - 1, i));
    const wide = (document.documentElement.clientWidth - 16) / (W * 4 / 3);
    const scale = Math.max(0.05, scroll ? wide : Math.min(wide, (nav.getBoundingClientRect().top - 16) / (H * 4 / 3)));
    frames.forEach((f, n) => {
      f.style.display = scroll || n === at ? 'block' : 'none';
      f.style.width = W * 4 / 3 * scale + 'px'; f.style.height = H * 4 / 3 * scale + 'px';
      f.style.margin = scroll ? '8px auto' : Math.max(8, (nav.getBoundingClientRect().top - H * 4 / 3 * scale) / 2) + 'px auto';
      f.firstChild.style.transform = `scale(${scale})`;
    });
    if (!scroll) scrollTo(0, 0);
    prev.disabled = at === 0; next.disabled = at === frames.length - 1;
    count.textContent = (at + 1) + ' / ' + frames.length;
    prev.hidden = next.hidden = count.hidden = scroll;
    mode.textContent = scroll ? '▶ Play' : 'Scroll';
    out.style.paddingBottom = scroll ? '76px' : '0';
  }
  mode.onclick = () => { if (scroll) at = Math.max(0, frames.findIndex(f => f.getBoundingClientRect().bottom > f.offsetHeight / 2)); scroll = !scroll; show(at); };
  prev.onclick = () => show(at - 1); next.onclick = () => show(at + 1);
  addEventListener('touchstart', e => { x0 = e.touches.length === 1 ? e.touches[0].clientX : null; });
  addEventListener('touchend', e => { if (!scroll && x0 !== null && (!window.visualViewport || visualViewport.scale < 1.05)) { const d = e.changedTouches[0].clientX - x0; if (Math.abs(d) > 60) show(at + (d < 0 ? 1 : -1)); } });
  onScreenChange(() => show(at));
  show(0);
}

// Wide floating pictures squeeze text into a one-letter column: give them their own line
async function wordFix(zip) {
  window.lifts = [];
  // "No border" settings in lists are drawn by docx.js as boxes
  for (const x of zip.file(/^word\/[^/]+\.xml$/)) zip.file(x.name, (await x.async('string')).replace(/<w:bdr w:val="(none|nil)"[^>]*\/>/g, ''));
  const f = zip.file('word/document.xml'); if (!f) return;
  zip.file('word/document.xml', (await f.async('string')).replace(/<wp:anchor [\s\S]*?<\/wp:anchor>/g, a => {
    if (+(a.match(/<wp:extent cx="(\d+)"/) || [0, 0])[1] < 3500000) return a;
    const up = a.match(/<wp:positionV[^>]*>\s*<wp:posOffset>-(\d+)/); window.lifts.push(up ? up[1] / 12700 : 0);
    // The text in Word goes above and below these, never beside or across them
    return a.replace(/<wp:wrap(Square|Tight|Through)\b[^>]*?(\/>|>[\s\S]*?<\/wp:wrap\1>)/, '<wp:wrapTopAndBottom/>');
  }));
}

// docx.js only breaks at saved page breaks, so split long pages and repeat the header and footer
async function paginate(out) {
  for (const e of out.querySelectorAll('[style*="font-family"]')) if (!/serif|mono|var\(/.test(e.style.fontFamily)) e.style.fontFamily += ', Arial, sans-serif';
  // Word's "single" line is about 1.15 times the font size; docx.js uses 1.0, which moves page breaks
  for (const c of out.parentNode.querySelectorAll('style')) if (c.textContent.includes('docx')) c.textContent = c.textContent.replace(/line-height:\s*(\d*\.?\d+)(?=\s*[;}])/g, (m, n) => 'line-height: ' + (n * 1.15).toFixed(3));
  for (const e of out.querySelectorAll('[style*="line-height"]')) if (/^[\d.]+$/.test(e.style.lineHeight)) e.style.lineHeight = e.style.lineHeight * 1.15;
  // Empty lines still take up space in Word
  for (const p of out.querySelectorAll('article p')) if (!p.textContent && !p.querySelector('img,svg,br')) p.append('\u200b');
  await Promise.all([...out.querySelectorAll('img')].map(i => i.decode().catch(() => {})));
  // Word draws a wide picture after its line of text, lifted by its negative offset
  let n = 0;
  for (const img of out.querySelectorAll('article p img')) {
    const p = img.closest('p'), wrap = img.parentElement;
    if (img.offsetWidth < p.parentElement.clientWidth * 0.55 || !p.textContent.trim()) continue;
    p.append(wrap);
    wrap.style.display = 'block';
    const lift = window.lifts[n++] || 0;
    if (lift) { wrap.style.marginTop = `calc(-${lift}pt - 1.2em)`; p.dataset.lift = lift; }
    img.style.mixBlendMode = 'multiply';
  }
  for (const page of [...out.querySelectorAll('section.docx')]) {
    const art = page.querySelector(':scope > article'); if (!art) continue;
    const cs = getComputedStyle(page), max = parseFloat(cs.minHeight) - parseFloat(cs.paddingTop) - parseFloat(cs.paddingBottom);
    if (!(max > 100) || art.offsetHeight <= max) continue;
    const blocks = [...art.children]; art.textContent = '';
    const blank = page.cloneNode(true);
    let box = art, last = page;
    const next = () => { const n = blank.cloneNode(true); last.after(n); last = n; box = n.querySelector(':scope > article'); };
    const add = block => {
      box.append(block);
      if (box.offsetHeight <= max) return;
      // A closing picture may use the blank lines above it, so it stays on this page
      if (block.querySelector('img')) {
        const hidden = [];
        for (let e = block.previousElementSibling; e && box.offsetHeight > max && !e.textContent.replace(/[\s\u200b]/g, '') && !e.querySelector('img'); e = e.previousElementSibling) { e.style.display = 'none'; hidden.push(e); }
        if (box.offsetHeight <= max) return;
        hidden.forEach(e => e.style.display = '');
      }
      if (block.tagName === 'TABLE' && block.rows.length > 1) {
        const rest = block.cloneNode(false), cols = block.querySelector('colgroup');
        if (cols) rest.append(cols.cloneNode(true));
        while (box.offsetHeight > max && block.rows.length > 1) rest.insertBefore(block.rows[block.rows.length - 1], rest.rows[0] || null);
        if (rest.rows.length) { next(); add(rest); }
      } else if (box.children.length > 1) {
        // A heading moves to the next page together with what follows it
        const old = box, heads = [];
        block.remove();
        let room = block.dataset.lift ? block.dataset.lift * 4 / 3 + 30 : 0;
        while (old.children.length > 1 && (room > 0 || /heading/i.test(old.lastElementChild.className))) { room -= old.lastElementChild.offsetHeight; heads.unshift(old.lastElementChild); old.lastElementChild.remove(); }
        next(); box.append(...heads); add(block);
      }
    };
    blocks.forEach(add);
    // A lifted picture must not climb into the header at the top of a new page
    for (let q = page; q; q = q === last ? null : q.nextElementSibling) for (const p of q.querySelectorAll('article p[data-lift]')) {
      const short = p.dataset.lift * 4 / 3 - (p.offsetTop - p.parentElement.offsetTop);
      if (short > 0) p.style.marginTop = short + 'px';
    }
    // Drop pages that ended up holding only empty lines
    for (let q = last; q !== page; ) {
      const before = q.previousElementSibling, body = q.querySelector(':scope > article');
      if (!body.textContent.replace(/[\s\u200b]/g, '') && !body.querySelector('img,svg,table')) q.remove();
      q = before;
    }
  }
}

// Grouped letterheads (logos, bars, text boxes) are skipped by docx.js, so draw them on every page
async function groupArt(zip, out) {
  const read = async n => zip.file(n) ? new DOMParser().parseFromString(await zip.file(n).async('string'), 'application/xml') : null;
  const all = (n, t) => n ? [...n.getElementsByTagName(t)] : [], one = (n, t) => all(n, t)[0];
  const num = (n, a) => +((n && n.getAttribute(a)) || 0);
  const doc = await read('word/document.xml'), rels = await read('word/_rels/document.xml.rels');
  for (const kind of ['header', 'footer']) {
    const ref = all(doc, `w:${kind}Reference`).find(r => r.getAttribute('w:type') === 'default'); if (!ref) continue;
    const name = all(rels, 'Relationship').find(r => r.getAttribute('Id') === ref.getAttribute('r:id')).getAttribute('Target');
    const part = await read('word/' + name), links = await read(`word/_rels/${name}.rels`);
    for (const anchor of all(part, 'wp:anchor')) {
      const group = one(anchor, 'wpg:wgp'); if (!group) continue;
      const at = t => +((one(one(anchor, t), 'wp:posOffset') || {}).textContent || 0);
      const gx = one(one(group, 'wpg:grpSpPr'), 'a:xfrm'), co = one(gx, 'a:chOff'), ce = one(gx, 'a:chExt'), ge = one(gx, 'a:ext');
      const sx = num(ge, 'cx') / num(ce, 'cx') || 1, sy = num(ge, 'cy') / num(ce, 'cy') || 1;
      for (const item of group.children) {
        const xf = one(item, 'a:xfrm'); if (!xf || item.localName === 'grpSpPr') continue;
        const o = one(xf, 'a:off'), e = one(xf, 'a:ext'), el = document.createElement('div');
        el.style.cssText = `position:absolute;overflow:hidden;line-height:1.15;white-space:nowrap;left:${(at('wp:positionH') + (num(o, 'x') - num(co, 'x')) * sx) / 12700}pt;top:${(at('wp:positionV') + (num(o, 'y') - num(co, 'y')) * sy) / 12700}pt;width:${num(e, 'cx') * sx / 12700}pt;height:${num(e, 'cy') * sy / 12700}pt`;
        const blip = one(item, 'a:blip'), shape = one(item, 'wps:spPr');
        if (blip) {
          const rel = all(links, 'Relationship').find(r => r.getAttribute('Id') === blip.getAttribute('r:embed'));
          const img = document.createElement('img'), path = 'word/' + rel.getAttribute('Target');
          img.src = `data:image/${path.endsWith('png') ? 'png' : 'jpeg'};base64,` + await zip.file(path).async('base64');
          img.style.cssText = 'width:100%;height:100%';
          el.append(img);
        }
        const fill = shape && [...shape.children].find(c => c.localName === 'solidFill');
        if (fill && one(fill, 'a:srgbClr')) el.style.background = '#' + one(fill, 'a:srgbClr').getAttribute('val');
        for (const p of all(one(item, 'w:txbxContent'), 'w:p')) {
          const line = document.createElement('div');
          for (const r of all(p, 'w:r')) {
            const span = document.createElement('span'), color = one(r, 'w:color');
            span.textContent = all(r, 'w:t').map(t => t.textContent).join('');
            span.style.cssText = `font:${one(r, 'w:b') ? 'bold ' : ''}${num(one(r, 'w:sz'), 'w:val') / 2 || 11}pt Carlito,Calibri,Arial,sans-serif;white-space:pre`;
            if (color) span.style.color = '#' + color.getAttribute('w:val');
            line.append(span);
          }
          el.append(line);
        }
        for (const page of out.querySelectorAll('section.docx')) { page.style.position = 'relative'; page.append(el.cloneNode(true)); }
      }
    }
  }
}
