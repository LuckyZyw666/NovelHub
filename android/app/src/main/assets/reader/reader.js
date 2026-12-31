const $ = id => document.getElementById(id);

const THEMES = {
  light: { bg: '#fbf9f8', fg: '#1f1717', link: '#b83227', scheme: 'light' },
  paper: { bg: '#f6f1e6', fg: '#2c241b', link: '#b83227', scheme: 'light' },
  green: { bg: '#dbe9d4', fg: '#213120', link: '#246b45', scheme: 'light' },
  sky:   { bg: '#e3edf4', fg: '#1c2b36', link: '#245e91', scheme: 'light' },
  cream: { bg: '#f2e6c8', fg: '#342919', link: '#a34a1b', scheme: 'light' },
  kraft: { bg: '#e0cfa9', fg: '#2f2214', link: '#8f331c', scheme: 'light' },
  slate: { bg: '#26292e', fg: '#cfd4dc', link: '#7fb2e5', scheme: 'dark' },
  dark:  { bg: '#171414', fg: '#d9cecd', link: '#ff948a', scheme: 'dark' },
};
const PAGE_MODES = new Set(['slide', 'curl', 'cover', 'none', 'scroll']);

const bridge = window.ReaderBridge || {
  getBookInfo: () => JSON.stringify({ title: '预览书籍', format: 'txt', size: 0, progress: {}, settings: {} }),
  log: () => {},
  saveProgress: () => {},
  saveSettings: () => {},
  setTheme: () => {},
  openExternal: () => {},
  share: () => {},
  close: () => history.back(),
};

const t0 = performance.now();
let lastStage = 'boot';
function rlog(msg) {
  try { bridge.log?.(`+${Math.round(performance.now() - t0)}ms ${msg}`); } catch (_) {}
}
function stage(name, detail = '') {
  lastStage = name;
  const txt = document.getElementById('loadingText');
  if (txt && !$('loading').hidden) txt.textContent = detail || `正在打开书籍（${name}）…`;
  rlog(`stage=${name}${detail ? ' ' + detail : ''}`);
}
window.addEventListener('error', e => rlog(`[window.error] ${e.message} @ ${e.filename}:${e.lineno}`));
window.addEventListener('unhandledrejection', e => rlog(`[unhandledrejection] ${e.reason?.stack || e.reason}`));
for (const sec of [5, 12, 25, 45, 75]) {
  setTimeout(() => {
    if (!$('loading').hidden) {
      rlog(`heartbeat ${sec}s 仍在加载 lastStage=${lastStage}`);
      if (sec >= 5) {
        $('loadingHint').hidden = false;
        $('loadingBack').hidden = false;
      }
    }
  }, sec * 1000);
}

const info = JSON.parse(bridge.getBookInfo());
const legacyFlow = info.settings?.flow === 'scrolled' ? 'scrolled' : 'paginated';
const initialPageMode = PAGE_MODES.has(info.settings?.pageMode)
  ? info.settings.pageMode
  : (legacyFlow === 'scrolled' ? 'scroll' : 'slide');
let settings = {
  theme: THEMES[info.settings?.theme] ? info.settings.theme : 'paper',
  fontSize: Number(info.settings?.fontSize) || 18,
  lineHeight: Number(info.settings?.lineHeight) || 1.75,
  pageMode: initialPageMode,
  flow: initialPageMode === 'scroll' ? 'scrolled' : 'paginated',
};
rlog(`init format=${info.format} file=${info.fileName || info.title} size=${info.size}B hasProgress=${Boolean(info.progress?.cfi || info.progress?.chapterIndex)} pageMode=${settings.pageMode} font=${settings.fontSize} lh=${settings.lineHeight} dpr=${(window.devicePixelRatio || 1).toFixed(2)}`);
let progress = info.progress || {};
let mode = info.format; // 'epub' | 'txt'
let epubView = null;
let epubReady = false;
let txtChapters = [];
let txtIndex = 0;
let txtPage = 0;
let txtPages = 1;
let txtStride = 0;
let txtReady = false;
let saveTimer = null;
let toastTimer = null;
let activeTurnCleanup = null;
let resizeTimer = null;
let activeTocKey = null;
let tocAllItems = [];
let tocOnSelect = null;
let tocSearchQuery = '';
let tocReversed = false;
let tocUsingSections = false;
let tocFilterTimer = null;
let tapLogCount = 0;
let lastTurnStartMs = 0;
let lastRelocateLogMs = 0;
let lastLoggedSection = -1;
const docCssCache = new WeakMap();

function showToast(msg, ms = 2400) {
  const el = $('readerToast');
  if (!el || !msg) return;
  el.textContent = msg;
  el.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { el.hidden = true; }, ms);
}

function showFirstOpenHint() {
  try {
    if (localStorage.getItem('novelhub_reader_toc_hint') === '1') return;
    localStorage.setItem('novelhub_reader_toc_hint', '1');
  } catch (_) {}
  showToast('点击屏幕中间可呼出菜单与目录', 2800);
}

function setBarsOpen(open) {
  document.body.classList.toggle('bars-open', open);
}
function toggleBars() {
  if (!$('tocDrawer').hidden || !$('settingsSheet').hidden) {
    closePanels();
    return;
  }
  setBarsOpen(!document.body.classList.contains('bars-open'));
}
function closePanels() {
  $('tocDrawer').hidden = true;
  $('settingsSheet').hidden = true;
  $('scrim').hidden = true;
}
function scrollActiveToc(behavior = 'auto') {
  const active = $('tocList').querySelector('.toc-item.active');
  if (active) active.scrollIntoView({ block: 'center', behavior });
  return Boolean(active);
}
function openToc() {
  $('settingsSheet').hidden = true;
  $('tocDrawer').hidden = false;
  $('scrim').hidden = false;
  rlog(`openToc items=${tocAllItems.length} active=${activeTocKey ?? 'none'}`);
  requestAnimationFrame(() => scrollActiveToc('auto'));
}
function openSettings() {
  $('tocDrawer').hidden = true;
  $('settingsSheet').hidden = false;
  $('scrim').hidden = false;
}
window.__readerBack = () => {
  if (!$('tocDrawer').hidden || !$('settingsSheet').hidden) {
    closePanels();
    return true;
  }
  return false;
};

function showError(message) {
  $('loading').hidden = true;
  $('errorText').textContent = message || '文件格式异常或已损坏。';
  $('errorBox').hidden = false;
}

function epubCSS() {
  const t = THEMES[settings.theme] || THEMES.paper;
  return `
    @namespace epub "http://www.idpf.org/2007/ops";
    html {
      color-scheme: ${t.scheme};
      background: ${t.bg} !important;
      color: ${t.fg} !important;
    }
    body {
      background: transparent !important;
      color: ${t.fg} !important;
      font-size: ${settings.fontSize}px !important;
      line-height: ${settings.lineHeight} !important;
      font-family: "Noto Serif SC", "Songti SC", "PingFang SC", system-ui, serif;
      word-break: break-word;
    }
    p, li, blockquote, dd {
      line-height: ${settings.lineHeight} !important;
      font-size: ${settings.fontSize}px !important;
      text-align: justify;
    }
    h1 { font-size: ${Math.round(settings.fontSize * 1.35)}px !important; line-height: 1.4; margin: 0.2em 0 0.9em; }
    h2 { font-size: ${Math.round(settings.fontSize * 1.2)}px !important; line-height: 1.4; margin: 0.4em 0 0.7em; }
    a:link, a:visited { color: ${t.link}; }
    img { max-width: 100% !important; height: auto !important; }
    pre { white-space: pre-wrap !important; }
  `;
}

function applySettings(persist = true) {
  const txtRatioBefore = (mode === 'txt' && txtReady) ? currentTxtRatio() : 0;
  if (!THEMES[settings.theme]) settings.theme = 'paper';
  if (!PAGE_MODES.has(settings.pageMode)) settings.pageMode = 'slide';
  settings.flow = settings.pageMode === 'scroll' ? 'scrolled' : 'paginated';
  document.documentElement.dataset.theme = settings.theme;
  document.documentElement.style.setProperty('--font-size', settings.fontSize + 'px');
  document.documentElement.style.setProperty('--line-height', String(settings.lineHeight));
  $('fontVal').textContent = String(settings.fontSize);
  document.querySelectorAll('#themeGroup .theme-chip').forEach(b => b.classList.toggle('active', b.dataset.theme === settings.theme));
  document.querySelectorAll('#lineGroup .seg-btn').forEach(b => b.classList.toggle('active', Math.abs(Number(b.dataset.line) - settings.lineHeight) < 0.08));
  document.querySelectorAll('#flowGroup .seg-btn').forEach(b => b.classList.toggle('active', b.dataset.mode === settings.pageMode));
  bridge.setTheme(settings.theme);
  if (persist) {
    bridge.saveSettings(JSON.stringify(settings));
    rlog(`settings pageMode=${settings.pageMode} theme=${settings.theme} font=${settings.fontSize} lh=${settings.lineHeight}`);
  }
  if (mode === 'epub' && epubView?.renderer) {
    if (settings.pageMode === 'slide') epubView.renderer.setAttribute('animated', '');
    else epubView.renderer.removeAttribute('animated');
    epubView.renderer.setAttribute('flow', settings.flow);
    epubView.renderer.setAttribute('max-column-count', window.innerWidth >= 768 && settings.flow === 'paginated' ? '2' : '1');
    epubView.renderer.setStyles?.(epubCSS());
  } else if (mode === 'txt' && txtReady) {
    applyTxtLayout(true, txtRatioBefore);
  }
  updateNavLabels();
}

function updateNavLabels() {
  if (mode === 'txt' && settings.pageMode === 'scroll') {
    $('btnPrev').textContent = '上一章';
    $('btnNext').textContent = '下一章';
  } else if (settings.pageMode === 'scroll') {
    $('btnPrev').textContent = '上一节';
    $('btnNext').textContent = '下一节';
  } else {
    $('btnPrev').textContent = '上一页';
    $('btnNext').textContent = '下一页';
  }
}

function cancelActiveTurn() {
  if (activeTurnCleanup) {
    const fn = activeTurnCleanup;
    activeTurnCleanup = null;
    fn();
  }
}

function captureEpubSnapshot() {
  const snapT0 = performance.now();
  const doc = epubView?.renderer?.getContents?.()?.[0]?.doc;
  if (!doc?.body) return null;
  if ((doc.body.outerHTML?.length || 0) > 120000) return null;
  const frame = doc.defaultView?.frameElement;
  const fRect = frame?.getBoundingClientRect?.();
  if (!fRect || fRect.width <= 0 || fRect.height <= 0) return null;
  const host = document.createElement('div');
  host.className = 'page-fx-sheet';
  host.setAttribute('aria-hidden', 'true');
  const shadow = host.attachShadow({ mode: 'open' });
  const t = THEMES[settings.theme] || THEMES.paper;
  let cssText = docCssCache.get(doc);
  if (cssText == null) {
    cssText = '';
    for (const sheet of Array.from(doc.styleSheets || [])) {
      try {
        for (const rule of Array.from(sheet.cssRules || [])) cssText += rule.cssText + '\n';
      } catch (_) {
        if (sheet.ownerNode?.tagName === 'STYLE') cssText += (sheet.ownerNode.textContent || '') + '\n';
      }
    }
    docCssCache.set(doc, cssText);
  }
  const baseStyle = document.createElement('style');
  baseStyle.textContent = `
    :host { display: block; width: 100%; height: 100%; overflow: hidden; background: ${t.bg}; color: ${t.fg}; contain: layout style paint; }
    ${cssText}
    .snap-html { position: absolute; overflow: visible !important; }
    .snap-body { background: transparent !important; }
    img { max-width: 100% !important; height: auto !important; }
  `;
  shadow.appendChild(baseStyle);

  const htmlCs = doc.defaultView.getComputedStyle(doc.documentElement);
  const bodyCs = doc.defaultView.getComputedStyle(doc.body);
  const snapHtml = document.createElement('div');
  snapHtml.className = 'snap-html';
  snapHtml.style.cssText = doc.documentElement.style.cssText || '';
  snapHtml.style.left = `${fRect.left}px`;
  snapHtml.style.top = `${fRect.top}px`;
  snapHtml.style.width = `${doc.documentElement.getBoundingClientRect().width || fRect.width}px`;
  snapHtml.style.height = `${doc.documentElement.getBoundingClientRect().height || fRect.height}px`;
  snapHtml.style.overflow = 'visible';
  snapHtml.style.boxSizing = 'border-box';
  snapHtml.style.color = htmlCs.color;
  snapHtml.style.background = 'transparent';

  const snapBody = document.createElement('div');
  snapBody.className = 'snap-body';
  snapBody.style.cssText = doc.body.style.cssText || '';
  snapBody.style.color = bodyCs.color;
  snapBody.style.fontFamily = bodyCs.fontFamily;
  snapBody.style.fontSize = bodyCs.fontSize;
  snapBody.style.lineHeight = bodyCs.lineHeight;
  snapBody.style.writingMode = bodyCs.writingMode;
  snapBody.style.direction = bodyCs.direction;
  for (const child of Array.from(doc.body.childNodes)) {
    const clone = child.cloneNode(true);
    if (clone.nodeType === 1) {
      if (clone.tagName === 'SCRIPT') continue;
      clone.querySelectorAll?.('script').forEach(s => s.remove());
    }
    snapBody.appendChild(clone);
  }
  snapHtml.appendChild(snapBody);
  shadow.appendChild(snapHtml);
  host.dataset.snapMs = String(Math.round(performance.now() - snapT0));
  return host;
}

function captureTxtSnapshot() {
  const src = $('txtArticle');
  if (!src) return null;
  const host = document.createElement('div');
  host.className = 'page-fx-sheet';
  host.setAttribute('aria-hidden', 'true');
  const clone = src.cloneNode(true);
  clone.removeAttribute('id');
  clone.querySelectorAll?.('[id]').forEach(el => el.removeAttribute('id'));
  clone.style.transition = 'none';
  host.appendChild(clone);
  return host;
}

const clamp = (v, min, max) => Math.max(min, Math.min(max, v));
const easeOutCubic = x => 1 - (1 - x) ** 3;
const easeOutQuart = x => 1 - (1 - x) ** 4;
const isDarkTheme = () => settings.theme === 'dark' || settings.theme === 'slate';

function createVelocityTracker() {
  const samples = [];
  return {
    push(x, y, t) {
      samples.push({ x, y, t });
      const cutoff = t - 110;
      while (samples.length > 2 && samples[0].t < cutoff) samples.shift();
    },
    velocity(nowT) {
      if (samples.length < 2) return 0;
      const last = samples[samples.length - 1];
      if (nowT != null && nowT - last.t > 90) return 0;
      const first = samples[0];
      const dt = last.t - first.t;
      return dt >= 1 ? (last.x - first.x) / dt : 0;
    },
  };
}

function lineIntersect(p1, p2, p3, p4) {
  const den = (p1.x - p2.x) * (p3.y - p4.y) - (p1.y - p2.y) * (p3.x - p4.x);
  if (Math.abs(den) < 1e-4) return { x: (p1.x + p3.x) / 2, y: (p1.y + p3.y) / 2 };
  const t = ((p1.x - p3.x) * (p3.y - p4.y) - (p1.y - p3.y) * (p3.x - p4.x)) / den;
  return { x: p1.x + t * (p2.x - p1.x), y: p1.y + t * (p2.y - p1.y) };
}

function sampleQuad(p0, p1, p2, steps = 10) {
  const pts = [];
  for (let i = 0; i <= steps; i++) {
    const t = i / steps;
    const u = 1 - t;
    pts.push({
      x: u * u * p0.x + 2 * u * t * p1.x + t * t * p2.x,
      y: u * u * p0.y + 2 * u * t * p1.y + t * t * p2.y,
    });
  }
  return pts;
}

function toPolyCSS(pts) {
  return 'polygon(' + pts.map(p => `${p.x.toFixed(1)}px ${p.y.toFixed(1)}px`).join(',') + ')';
}

// Bézier page-curl geometry inspired by gedoor/legado SimulationPageDelegate.
function computeCurlGeometry(ax, ay, W, H, curlStyle) {
  const clampedAx = clamp(ax, -W * 1.15, W - 1.5);
  if (curlStyle === 'cylinder') {
    const pull = clamp(W - clampedAx, 0, W * 2.15);
    const gx = clamp((clampedAx + W) / 2, -W * 0.25, W);
    const wave = Math.sin(clamp(pull / W, 0, 1) * Math.PI);
    const bulge = wave * 20;
    const flare = wave * 26;
    const foldTop = { x: gx - bulge * 0.35, y: 0 };
    const foldMid = { x: gx + bulge * 0.22, y: H * 0.5 };
    const foldBot = { x: gx - bulge * 0.35, y: H };
    const foldCurve = sampleQuad(foldTop, foldMid, foldBot, 10);
    const tipTop = { x: clampedAx, y: -flare * 0.45 };
    const tipBot = { x: clampedAx, y: H + flare * 0.45 };
    const frontPoly = [{ x: 0, y: 0 }, { x: 0, y: H }, ...foldCurve.slice().reverse()];
    const backPoly = [...foldCurve, tipBot, tipTop];
    return {
      kind: 'cylinder',
      frontPoly,
      backPoly,
      matrix: `matrix(-1, 0, 0, 1, ${(2 * gx).toFixed(2)}, 0)`,
      foldA: foldTop,
      foldB: foldBot,
      tipA: tipTop,
      tipB: tipBot,
      g: { x: gx, y: H * 0.5 },
      progress: clamp(pull / W, 0, 1),
    };
  }

  const isBottom = curlStyle === 'bottom';
  const rawY = isBottom ? ay : H - ay;
  const pullX = Math.max(2, W - clampedAx);
  const maxLift = Math.min(H * 0.44, pullX * 0.72 + 18);
  const cyA = clamp(rawY, H - maxLift, H - 5);
  const a = { x: clampedAx, y: cyA };
  const f = { x: W, y: H };
  const g = { x: (a.x + f.x) / 2, y: (a.y + f.y) / 2 };
  const dx = Math.max(1, f.x - g.x);
  const dy = Math.max(1, f.y - g.y);
  const e = { x: g.x - (dy * dy) / dx, y: f.y };
  const h = { x: f.x, y: g.y - (dx * dx) / dy };
  const c = { x: e.x - (f.x - e.x) / 2, y: f.y };
  const j = { x: f.x, y: h.y - (f.y - h.y) / 2 };
  const b = lineIntersect(a, e, c, j);
  const k = lineIntersect(a, h, c, j);

  const flipY = p => (isBottom ? p : { x: p.x, y: H - p.y });
  const cPts = sampleQuad(c, e, b, 10);
  const kPts = sampleQuad(k, h, j, 10);
  const frontCanon = [{ x: 0, y: 0 }, { x: 0, y: H }, ...cPts, ...kPts, { x: W, y: 0 }];
  const backCanon = [b, a, k];

  const gReal = flipY(g);
  const eReal = flipY(e);
  const hReal = flipY(h);
  const theta = Math.atan2(hReal.y - eReal.y, hReal.x - eReal.x);
  const c2 = Math.cos(2 * theta);
  const s2 = Math.sin(2 * theta);
  const tx = gReal.x - c2 * gReal.x - s2 * gReal.y;
  const ty = gReal.y - s2 * gReal.x + c2 * gReal.y;

  return {
    kind: 'corner',
    frontPoly: isBottom ? frontCanon : frontCanon.map(flipY).reverse(),
    backPoly: isBottom ? backCanon : backCanon.map(flipY).reverse(),
    matrix: `matrix(${c2.toFixed(4)}, ${s2.toFixed(4)}, ${s2.toFixed(4)}, ${(-c2).toFixed(4)}, ${tx.toFixed(2)}, ${ty.toFixed(2)})`,
    foldA: flipY(b),
    foldB: flipY(k),
    tipA: flipY(a),
    tipB: flipY(a),
    g: gReal,
    creaseA: flipY(c),
    creaseB: flipY(j),
    progress: clamp(pullX / W, 0, 1),
  };
}

function drawCurlShadows(ctx, geom, W, H, dark) {
  ctx.clearRect(0, 0, W, H);
  const strength = Math.sin(clamp(geom.progress, 0.02, 0.98) * Math.PI * 0.92);
  if (strength <= 0.01) return;

  const drawPoly = pts => {
    ctx.beginPath();
    pts.forEach((p, idx) => (idx === 0 ? ctx.moveTo(p.x, p.y) : ctx.lineTo(p.x, p.y)));
    ctx.closePath();
  };

  if (geom.kind === 'cylinder') {
    const { foldA, foldB, tipA, tipB } = geom;
    const fx = (foldA.x + foldB.x) / 2;
    const tx = (tipA.x + tipB.x) / 2;
    const w = Math.max(24, Math.min(90, (W - fx) * 0.55 + 22));
    // Cast shadow onto next page
    const gNext = ctx.createLinearGradient(fx, 0, fx + w, 0);
    gNext.addColorStop(0, `rgba(0,0,0,${(dark ? 0.44 : 0.24) * strength})`);
    gNext.addColorStop(0.45, `rgba(0,0,0,${(dark ? 0.18 : 0.08) * strength})`);
    gNext.addColorStop(1, 'rgba(0,0,0,0)');
    ctx.fillStyle = gNext;
    ctx.fillRect(fx - 2, 0, w + 4, H);

    // Cylinder highlight & crease shading on backside flap
    const bw = Math.max(12, Math.abs(fx - tx));
    const gBack = ctx.createLinearGradient(tx, 0, fx, 0);
    gBack.addColorStop(0, `rgba(0,0,0,${(dark ? 0.34 : 0.18) * strength})`);
    gBack.addColorStop(0.28, `rgba(255,255,255,${(dark ? 0.08 : 0.36) * strength})`);
    gBack.addColorStop(0.75, `rgba(0,0,0,${(dark ? 0.08 : 0.05) * strength})`);
    gBack.addColorStop(1, `rgba(0,0,0,${(dark ? 0.32 : 0.18) * strength})`);
    ctx.save();
    drawPoly(geom.backPoly);
    ctx.clip();
    ctx.fillStyle = gBack;
    ctx.fillRect(Math.min(tx, fx) - 20, -40, bw + 40, H + 80);
    ctx.restore();

    // Soft shadow cast onto front page from lifted flap edge
    const edgeW = Math.min(44, bw * 0.4 + 14);
    const gFront = ctx.createLinearGradient(tx - edgeW, 0, tx, 0);
    gFront.addColorStop(0, 'rgba(0,0,0,0)');
    gFront.addColorStop(1, `rgba(0,0,0,${(dark ? 0.38 : 0.18) * strength})`);
    ctx.fillStyle = gFront;
    ctx.fillRect(tx - edgeW, 0, edgeW + 2, H);
    return;
  }

  // Corner curl shadows
  const { foldA, foldB, tipA } = geom;
  const fdx = foldB.x - foldA.x;
  const fdy = foldB.y - foldA.y;
  const len = Math.max(1, Math.hypot(fdx, fdy));
  // Unit normal pointing toward revealed corner (right/down)
  let nx = -fdy / len;
  let ny = fdx / len;
  if (nx < 0) { nx = -nx; ny = -ny; }

  // Shadow onto next page along the crease
  const spread = 24 + 54 * strength;
  const gNext = ctx.createLinearGradient(
    geom.g.x, geom.g.y,
    geom.g.x + nx * spread, geom.g.y + ny * spread
  );
  gNext.addColorStop(0, `rgba(0,0,0,${(dark ? 0.45 : 0.24) * strength})`);
  gNext.addColorStop(0.45, `rgba(0,0,0,${(dark ? 0.18 : 0.08) * strength})`);
  gNext.addColorStop(1, 'rgba(0,0,0,0)');
  ctx.save();
  ctx.fillStyle = gNext;
  const band = [
    { x: foldA.x - fdx * 2, y: foldA.y - fdy * 2 },
    { x: foldB.x + fdx * 2, y: foldB.y + fdy * 2 },
    { x: foldB.x + fdx * 2 + nx * spread, y: foldB.y + fdy * 2 + ny * spread },
    { x: foldA.x - fdx * 2 + nx * spread, y: foldA.y - fdy * 2 + ny * spread },
  ];
  drawPoly(band);
  ctx.fill();
  ctx.restore();

  // Shading on backside flap (crease -> curled tip)
  const gBack = ctx.createLinearGradient(geom.g.x, geom.g.y, tipA.x, tipA.y);
  gBack.addColorStop(0, `rgba(0,0,0,${(dark ? 0.34 : 0.18) * strength})`);
  gBack.addColorStop(0.32, `rgba(255,255,255,${(dark ? 0.08 : 0.32) * strength})`);
  gBack.addColorStop(0.85, `rgba(0,0,0,${(dark ? 0.08 : 0.05) * strength})`);
  gBack.addColorStop(1, `rgba(0,0,0,${(dark ? 0.26 : 0.14) * strength})`);
  ctx.save();
  drawPoly(geom.backPoly);
  ctx.clip();
  ctx.fillStyle = gBack;
  ctx.fillRect(0, 0, W, H);
  ctx.restore();

  // Soft drop shadow from flap edges onto front page
  ctx.save();
  ctx.strokeStyle = `rgba(0,0,0,${(dark ? 0.36 : 0.18) * strength})`;
  ctx.lineWidth = 14;
  ctx.lineJoin = 'round';
  ctx.beginPath();
  ctx.moveTo(foldA.x, foldA.y);
  ctx.lineTo(tipA.x, tipA.y);
  ctx.lineTo(foldB.x, foldB.y);
  ctx.stroke();
  ctx.restore();
}

function animateTween(duration, ease, onUpdate, onDone, tokenCheck) {
  let start = 0;
  function step(now) {
    if (!tokenCheck()) return;
    if (!start) start = now;
    const t = clamp((now - start) / Math.max(1, duration), 0, 1);
    onUpdate(ease(t), t);
    if (t < 1) requestAnimationFrame(step);
    else onDone?.();
  }
  requestAnimationFrame(step);
}

function createInteractiveSession({ pageMode, dir, startY, viewEl, captureSnapshot, applyForward, applyUndo }) {
  cancelActiveTurn();
  const W = window.innerWidth || 390;
  const H = window.innerHeight || 844;
  const dark = isDarkTheme();
  const forward = dir > 0;
  const token = { alive: true };
  const snapshot = captureSnapshot?.() || null;
  const snapMs = Number(snapshot?.dataset?.snapMs || 0);
  let turnPromise = null;
  let turnStarted = false;
  const startTurn = () => {
    if (turnStarted || !token.alive) return turnPromise;
    turnStarted = true;
    lastTurnStartMs = performance.now();
    turnPromise = Promise.resolve(applyForward()).then(res => {
      const dt = Math.round(performance.now() - lastTurnStartMs);
      if (res?.turned === false) rlog(`turn dropped mode=${pageMode} dir=${dir} reason=${res.reason} snapMs=${snapMs}ms`);
      else if (res?.crossed || dt >= 80 || snapMs >= 16) rlog(`turn mode=${pageMode} dir=${dir} dt=${dt}ms snapMs=${snapMs}ms${res?.crossed ? ' cross=1' : ''}`);
      return res;
    });
    return turnPromise;
  };

  const layer = document.createElement('div');
  layer.className = 'page-fx-layer';

  const cleanViewStyle = () => {
    viewEl.style.clipPath = '';
    viewEl.style.transform = '';
    viewEl.style.transformOrigin = '';
    viewEl.style.boxShadow = '';
    viewEl.style.zIndex = '';
  };

  let cleaned = false;
  const cleanup = () => {
    if (cleaned) return;
    cleaned = true;
    token.alive = false;
    layer.remove();
    cleanViewStyle();
    if (activeTurnCleanup === cleanup) activeTurnCleanup = null;
  };
  activeTurnCleanup = cleanup;

  if (pageMode === 'cover') {
    const sheet = snapshot || Object.assign(document.createElement('div'), { className: 'page-fx-sheet' });
    const edge = document.createElement('div');
    edge.className = 'page-fx-paper-edge';
    if (forward) {
      layer.appendChild(sheet);
      document.body.appendChild(layer);
      viewEl.style.zIndex = '12';
      viewEl.style.boxShadow = '-14px 0 32px rgba(0,0,0,0.22)';
      viewEl.style.transform = `translateX(${W}px)`;
      requestAnimationFrame(startTurn);
      let curX = W;
      return {
        update(x) {
          if (!token.alive) return;
          curX = clamp(x, 0, W);
          viewEl.style.transform = `translateX(${curX.toFixed(1)}px)`;
        },
        finish(commit) {
          if (!token.alive) return;
          if (commit) startTurn();
          const target = commit ? 0 : W;
          const dist = Math.abs(target - curX);
          const dur = Math.round(clamp((dist / W) * 260, 130, 260));
          const startX = curX;
          animateTween(dur, easeOutQuart, p => {
            viewEl.style.transform = `translateX(${(startX + (target - startX) * p).toFixed(1)}px)`;
          }, async () => {
            if (!commit && turnStarted) {
              try {
                const res = await turnPromise;
                if (res?.turned !== false) await applyUndo?.();
              } catch (_) {}
            }
            cleanup();
          }, () => token.alive);
        },
        cancel: cleanup,
      };
    }

    // Cover backward: current snapshot slides off to the right revealing prev page underneath
    layer.classList.add('top');
    edge.style.left = '0';
    edge.style.right = 'auto';
    edge.style.background = 'linear-gradient(to right, rgba(0,0,0,0.18), rgba(0,0,0,0))';
    sheet.style.boxShadow = '-14px 0 32px rgba(0,0,0,0.22)';
    sheet.appendChild(edge);
    layer.appendChild(sheet);
    document.body.appendChild(layer);
    requestAnimationFrame(startTurn);
    let curX = 0;
    return {
      update(x) {
        if (!token.alive) return;
        curX = clamp(x, 0, W);
        sheet.style.transform = `translateX(${curX.toFixed(1)}px)`;
      },
      finish(commit) {
        if (!token.alive) return;
        if (commit) startTurn();
        const target = commit ? W : 0;
        const dist = Math.abs(target - curX);
        const dur = Math.round(clamp((dist / W) * 260, 130, 260));
        const startX = curX;
        animateTween(dur, easeOutQuart, p => {
          sheet.style.transform = `translateX(${(startX + (target - startX) * p).toFixed(1)}px)`;
        }, async () => {
          if (!commit && turnStarted) {
            try {
              const res = await turnPromise;
              if (res?.turned !== false) await applyUndo?.();
            } catch (_) {}
          }
          cleanup();
        }, () => token.alive);
      },
      cancel: cleanup,
    };
  }

  // Curl (仿真) — real-time Bézier paper curl (single DOM snapshot, 1x shadow canvas)
  const curlStyle = startY < H * 0.35 ? 'top' : (startY > H * 0.65 ? 'bottom' : 'cylinder');
  const canvas = document.createElement('canvas');
  canvas.className = 'curl-canvas';
  canvas.width = Math.round(W);
  canvas.height = Math.round(H);
  const ctx = canvas.getContext('2d');

  if (forward) {
    layer.classList.add('top');
    const frontSheet = snapshot || Object.assign(document.createElement('div'), { className: 'page-fx-sheet' });
    frontSheet.className = 'page-fx-sheet';
    const backSheet = document.createElement('div');
    backSheet.className = 'page-fx-sheet curl-back-sheet';
    const backTint = document.createElement('div');
    backTint.className = 'curl-back-tint';
    backSheet.appendChild(backTint);

    layer.appendChild(canvas);
    layer.appendChild(frontSheet);
    layer.appendChild(backSheet);
    document.body.appendChild(layer);

    let lastAx = W - 4;
    let lastAy = curlStyle === 'top' ? 18 : (curlStyle === 'bottom' ? H - 18 : H * 0.5);
    const draw = (ax, ay) => {
      lastAx = ax;
      lastAy = ay;
      const geom = computeCurlGeometry(ax, ay, W, H, curlStyle);
      frontSheet.style.clipPath = toPolyCSS(geom.frontPoly);
      backSheet.style.clipPath = toPolyCSS(geom.backPoly);
      if (ctx) drawCurlShadows(ctx, geom, W, H, dark);
    };
    draw(lastAx, lastAy);
    requestAnimationFrame(startTurn);

    return {
      update(ax, ay) {
        if (!token.alive) return;
        draw(ax, ay);
      },
      finish(commit) {
        if (!token.alive) return;
        if (commit) startTurn();
        const startAx = lastAx;
        const startAy = lastAy;
        const targetAx = commit ? -W * 1.08 : W - 2;
        const targetAy = curlStyle === 'top'
          ? (commit ? H * 0.34 : 12)
          : (curlStyle === 'bottom' ? (commit ? H * 0.66 : H - 12) : H * 0.5);
        const dist = Math.abs(targetAx - startAx);
        const dur = Math.round(clamp((dist / W) * 280, 140, 290));
        animateTween(dur, easeOutCubic, p => {
          const arc = (commit && curlStyle !== 'cylinder') ? Math.sin(p * Math.PI) * (curlStyle === 'bottom' ? -24 : 24) : 0;
          draw(startAx + (targetAx - startAx) * p, startAy + (targetAy - startAy) * p + arc);
        }, async () => {
          if (!commit && turnStarted) {
            try {
              const res = await turnPromise;
              if (res?.turned !== false) await applyUndo?.();
            } catch (_) {}
          }
          cleanup();
        }, () => token.alive);
      },
      cancel: cleanup,
    };
  }

  // Curl backward: current page stays beneath; real previous page unfolds smoothly from left edge!
  const oldSheet = snapshot || Object.assign(document.createElement('div'), { className: 'page-fx-sheet' });
  layer.appendChild(oldSheet);
  const fxTop = document.createElement('div');
  fxTop.className = 'page-fx-layer top';
  fxTop.appendChild(canvas);
  document.body.appendChild(layer);
  document.body.appendChild(fxTop);
  viewEl.style.zIndex = '12';
  const origCleanup = cleanup;
  const fullCleanup = () => {
    fxTop.remove();
    origCleanup();
  };
  activeTurnCleanup = fullCleanup;

  let lastX = 12;
  const drawPrev = x => {
    lastX = x;
    const clampedX = clamp(x, 0, W * 1.08);
    const wave = Math.sin(clamp(clampedX / W, 0, 1) * Math.PI) * 18;
    const curve = sampleQuad(
      { x: clampedX - wave * 0.35, y: 0 },
      { x: clampedX + wave * 0.28, y: H * 0.5 },
      { x: clampedX - wave * 0.35, y: H },
      10
    );
    const reveal = [{ x: 0, y: 0 }, ...curve, { x: 0, y: H }];
    viewEl.style.clipPath = toPolyCSS(reveal);
    if (ctx) {
      ctx.clearRect(0, 0, W, H);
      const strength = Math.sin(clamp(clampedX / W, 0.02, 0.98) * Math.PI * 0.92);
      if (strength > 0.01) {
        const w = 26 + 52 * strength;
        const g = ctx.createLinearGradient(clampedX - 6, 0, clampedX + w, 0);
        g.addColorStop(0, `rgba(0,0,0,${(dark ? 0.44 : 0.22) * strength})`);
        g.addColorStop(0.4, `rgba(0,0,0,${(dark ? 0.16 : 0.08) * strength})`);
        g.addColorStop(1, 'rgba(0,0,0,0)');
        ctx.fillStyle = g;
        ctx.fillRect(clampedX - 6, 0, w + 8, H);
        const edge = ctx.createLinearGradient(clampedX - 24, 0, clampedX, 0);
        edge.addColorStop(0, 'rgba(0,0,0,0)');
        edge.addColorStop(1, `rgba(0,0,0,${(dark ? 0.2 : 0.1) * strength})`);
        ctx.fillStyle = edge;
        ctx.fillRect(clampedX - 24, 0, 24, H);
      }
    }
  };
  drawPrev(lastX);
  requestAnimationFrame(startTurn);
  return {
    update(ax) {
      if (!token.alive) return;
      drawPrev(ax);
    },
    finish(commit) {
      if (!token.alive) return;
      if (commit) startTurn();
      const startX = lastX;
      const targetX = commit ? W * 1.06 : 0;
      const dist = Math.abs(targetX - startX);
      const dur = Math.round(clamp((dist / W) * 280, 140, 290));
      animateTween(dur, easeOutCubic, p => {
        drawPrev(startX + (targetX - startX) * p);
      }, async () => {
        if (!commit && turnStarted) {
          try {
            const res = await turnPromise;
            if (res?.turned !== false) await applyUndo?.();
          } catch (_) {}
        }
        fullCleanup();
      }, () => token.alive);
    },
    cancel: fullCleanup,
  };
}

async function runPageTransition({ pageMode, dir, viewEl, captureSnapshot, applyTurn }) {
  cancelActiveTurn();
  if (pageMode !== 'cover' && pageMode !== 'curl') {
    return applyTurn();
  }
  const W = window.innerWidth || 390;
  const H = window.innerHeight || 844;
  const startY = pageMode === 'curl' ? H * 0.78 : H * 0.5;
  const session = createInteractiveSession({
    pageMode,
    dir,
    startY,
    viewEl,
    captureSnapshot,
    applyForward: applyTurn,
    applyUndo: null,
  });
  if (pageMode === 'cover') {
    session.update(dir > 0 ? W : 0);
  } else {
    session.update(dir > 0 ? W - 6 : 12, startY);
  }
  requestAnimationFrame(() => session.finish(true));
}

function turnEpub(dir) {
  if (!epubView) return;
  const r = epubView.renderer;
  if (r && !r.scrolled) {
    if (dir < 0 && r.atStart) return;
    if (dir > 0 && r.atEnd) return;
  }
  return runPageTransition({
    pageMode: settings.pageMode,
    dir,
    viewEl: $('epubView'),
    captureSnapshot: captureEpubSnapshot,
    applyTurn: () => {
      lastTurnStartMs = performance.now();
      return (dir > 0 ? epubView.next() : epubView.prev()).then(res => {
        if (settings.pageMode !== 'curl' && settings.pageMode !== 'cover') {
          const dt = Math.round(performance.now() - lastTurnStartMs);
          if (res?.turned === false) rlog(`turn dropped mode=${settings.pageMode} dir=${dir} reason=${res.reason}`);
          else if (res?.crossed || dt >= 80) rlog(`turn mode=${settings.pageMode} dir=${dir} dt=${dt}ms${res?.crossed ? ' cross=1' : ''}`);
        }
        return res;
      });
    },
  });
}

function attachEpubSwipeTurn(target) {
  let sx = 0, sy = 0, dx = 0, dy = 0, startY = 0;
  let tracking = false, swiping = false, session = null, rafPending = false;
  let lastX = 0, lastY = 0, lastDir = 1, tracker = null;
  const shouldIntercept = () => (
    settings.pageMode === 'curl' || settings.pageMode === 'cover' || settings.pageMode === 'none'
  );
  const flush = () => {
    rafPending = false;
    if (!session) return;
    const W = window.innerWidth || 390;
    const H = window.innerHeight || 844;
    if (settings.pageMode === 'cover') {
      session.update(lastDir > 0 ? W + dx : dx);
    } else if (settings.pageMode === 'curl') {
      if (lastDir > 0) {
        const curlX = W + dx * 1.18;
        const baseY = startY < H * 0.35 ? 12 : (startY > H * 0.65 ? H - 12 : H * 0.5);
        session.update(curlX, baseY + dy * 0.55);
      } else {
        session.update(Math.max(2, dx * 1.18));
      }
    }
  };
  target.addEventListener('touchstart', e => {
    if (!shouldIntercept() || e.touches.length !== 1) { tracking = false; return; }
    const t = e.touches[0];
    sx = t.screenX;
    sy = t.screenY;
    startY = t.clientY;
    dx = 0;
    dy = 0;
    tracking = true;
    swiping = false;
    session = null;
    tracker = createVelocityTracker();
    tracker.push(sx, sy, e.timeStamp);
  }, { capture: true, passive: true });
  target.addEventListener('touchmove', e => {
    if (!tracking || !shouldIntercept()) return;
    if (e.touches.length > 1) {
      tracking = false;
      swiping = false;
      if (session) { session.finish(false); session = null; }
      return;
    }
    const t = e.touches[0];
    dx = t.screenX - sx;
    dy = t.screenY - sy;
    lastX = t.screenX;
    lastY = t.clientY;
    tracker.push(t.screenX, t.screenY, e.timeStamp);
    if (!swiping && (Math.abs(dx) > 8 || Math.abs(dy) > 8)) {
      if (Math.abs(dx) >= Math.abs(dy) * 1.1) {
        swiping = true;
        const isRtl = epubView?.book?.dir === 'rtl';
        lastDir = dx < 0 ? (isRtl ? -1 : 1) : (isRtl ? 1 : -1);
        const r = epubView?.renderer;
        const blocked = r && !r.scrolled && ((lastDir < 0 && r.atStart) || (lastDir > 0 && r.atEnd));
        if (!blocked && (settings.pageMode === 'curl' || settings.pageMode === 'cover')) {
          const forwardFn = () => (lastDir > 0 ? epubView.next() : epubView.prev());
          const undoFn = () => (lastDir > 0 ? epubView.prev() : epubView.next());
          session = createInteractiveSession({
            pageMode: settings.pageMode,
            dir: lastDir,
            startY,
            viewEl: $('epubView'),
            captureSnapshot: captureEpubSnapshot,
            applyForward: forwardFn,
            applyUndo: undoFn,
          });
        }
      } else {
        tracking = false;
        return;
      }
    }
    if (swiping) {
      e.preventDefault();
      e.stopPropagation();
      if (session && !rafPending) {
        rafPending = true;
        requestAnimationFrame(flush);
      }
    }
  }, { capture: true, passive: false });
  target.addEventListener('touchcancel', () => {
    tracking = false;
    swiping = false;
    if (session) { session.finish(false); session = null; }
  }, { capture: true, passive: true });
  target.addEventListener('touchend', e => {
    if (!tracking) return;
    tracking = false;
    if (!swiping || !shouldIntercept()) return;
    swiping = false;
    e.stopPropagation();
    const W = window.innerWidth || 390;
    const vx = tracker ? tracker.velocity(e.timeStamp) : 0;
    if (session) {
      const movedRatio = Math.abs(dx) / Math.max(1, W);
      const isRtl = epubView?.book?.dir === 'rtl';
      const vSign = (lastDir > 0 ? -1 : 1) * (isRtl ? -1 : 1);
      const commit = (movedRatio > 0.2 && (vSign * vx) > -0.15) || (vSign * vx) > 0.24;
      const s = session;
      session = null;
      s.finish(commit);
    } else if (settings.pageMode === 'none' && Math.abs(dx) > 42) {
      const isRtl = epubView?.book?.dir === 'rtl';
      turnEpub(dx < 0 ? (isRtl ? -1 : 1) : (isRtl ? 1 : -1));
    }
  }, { capture: true, passive: false });
}

function scheduleSaveProgress(payload) {
  progress = payload;
  clearTimeout(saveTimer);
  saveTimer = setTimeout(() => bridge.saveProgress(JSON.stringify(payload)), 450);
}

function setActiveToc(key) {
  const next = key == null ? null : String(key);
  if (activeTocKey === next) return;
  activeTocKey = next;
  const list = $('tocList');
  list.querySelectorAll('.toc-item.active').forEach(el => el.classList.remove('active'));
  if (next == null) return;
  const target = Array.from(list.children).find(el => el.dataset.key === next);
  if (target) target.classList.add('active');
}

function safeDecodeURI(str) {
  try { return decodeURI(str); } catch (_) { return str; }
}

function findSectionIndexByHref(book, href) {
  if (!href || !book?.sections?.length) return -1;
  const [rawPath] = String(href).split('#');
  const candidates = new Set([
    rawPath,
    safeDecodeURI(rawPath),
    rawPath.replace(/^\.\//, ''),
    safeDecodeURI(rawPath).replace(/^\.\//, ''),
  ].map(s => s.toLowerCase()));
  return book.sections.findIndex(sec => {
    if (!sec?.id) return false;
    const id = String(sec.id);
    return candidates.has(id.toLowerCase()) || candidates.has(safeDecodeURI(id).toLowerCase());
  });
}

function flattenToc(items, level = 0, out = []) {
  for (const item of items || []) {
    const label = String(item.label || '').trim() || '未命名章节';
    const href = item.href ? String(item.href) : null;
    const key = item.id != null ? `id:${item.id}` : (href || `idx:${out.length}`);
    out.push({ id: item.id, label, href, level, key, navigable: Boolean(href) });
    if (item.subitems?.length) flattenToc(item.subitems, level + 1, out);
  }
  return out;
}

function buildSectionFallbackToc(book) {
  const sectionItems = [];
  (book.sections || []).forEach((sec, idx) => {
    if (sec.linear === 'no') return;
    const landmark = book.landmarks?.find(m => m.href && findSectionIndexByHref(book, m.href) === idx);
    const label = (landmark?.label && String(landmark.label).trim()) || `第 ${sectionItems.length + 1} 节`;
    sectionItems.push({
      label,
      href: null,
      sectionIndex: idx,
      level: 0,
      key: `sec:${idx}`,
      navigable: true,
    });
  });
  return sectionItems;
}

function renderTocItems() {
  const list = $('tocList');
  list.replaceChildren();
  const total = tocAllItems.length;
  const q = tocSearchQuery.trim().toLowerCase();
  const matched = q
    ? tocAllItems.filter(it => it.searchText.includes(q))
    : tocAllItems;
  const display = tocReversed ? matched.slice().reverse() : matched;
  $('tocCount').textContent = q ? `匹配 ${matched.length} / ${total} 项` : `共 ${total} 项`;
  if (!display.length) {
    const empty = document.createElement('div');
    empty.className = 'toc-empty';
    empty.textContent = total ? '未找到匹配章节' : '未检测到章节目录';
    list.appendChild(empty);
    return;
  }
  const frag = document.createDocumentFragment();
  for (const item of display) {
    const indentPx = item.level > 0 ? 18 + Math.min(item.level, 3) * 16 : 0;
    if (!item.navigable) {
      const group = document.createElement('div');
      group.className = 'toc-group';
      if (indentPx) group.style.paddingLeft = indentPx + 'px';
      group.textContent = item.label;
      frag.appendChild(group);
      continue;
    }
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'toc-item'
      + (item.level > 0 ? ' sub' : '')
      + (activeTocKey != null && item.key === activeTocKey ? ' active' : '');
    if (indentPx) btn.style.paddingLeft = indentPx + 'px';
    btn.dataset.key = item.key;
    btn.textContent = item.label;
    btn.onclick = () => {
      closePanels();
      setBarsOpen(false);
      tocOnSelect?.(item, item.origIndex);
    };
    frag.appendChild(btn);
  }
  list.appendChild(frag);
}

function renderToc(items, onSelect) {
  activeTocKey = null;
  tocSearchQuery = '';
  tocReversed = false;
  $('tocSearch').value = '';
  $('tocSearchClear').hidden = true;
  $('btnTocOrder').classList.remove('active');
  $('btnTocOrder').setAttribute('aria-pressed', 'false');
  tocAllItems = items.map((item, idx) => {
    const label = item.label || `第 ${idx + 1} 章`;
    return {
      ...item,
      label,
      key: String(item.key ?? idx),
      navigable: item.navigable !== false,
      origIndex: idx,
      searchText: label.toLowerCase(),
    };
  });
  tocOnSelect = onSelect;
  $('tocBookTitle').textContent = $('bookTitle').textContent;
  renderTocItems();
}

function viewportClickRatio(doc, e) {
  const w = window.innerWidth || doc.defaultView?.innerWidth || 1;
  const frame = doc.defaultView?.frameElement;
  if (frame) {
    const rect = frame.getBoundingClientRect();
    if (rect.width > 0) {
      const innerW = doc.defaultView?.innerWidth || rect.width;
      const scale = innerW > 0 ? rect.width / innerW : 1;
      return (rect.left + e.clientX * scale) / w;
    }
  }
  const r = epubView?.renderer;
  if (r && !r.scrolled && r.size > 0 && r.pages > 2) {
    const isRtl = r.getAttribute('dir') === 'rtl';
    const offset = isRtl
      ? (r.pages - 2 - r.page) * r.size
      : (r.page - 1) * r.size;
    const rRect = r.getBoundingClientRect();
    return (rRect.left + (e.clientX - offset)) / w;
  }
  return e.clientX / (doc.defaultView?.innerWidth || w);
}

function bindTapGuard(target, onTap) {
  let downX = 0;
  let downY = 0;
  let hasDown = false;
  target.addEventListener('pointerdown', e => {
    downX = e.clientX;
    downY = e.clientY;
    hasDown = true;
  }, { passive: true });
  target.addEventListener('click', e => {
    if (hasDown) {
      const dx = e.clientX - downX;
      const dy = e.clientY - downY;
      hasDown = false;
      if (dx * dx + dy * dy > 100) return;
    }
    onTap(e);
  });
}

async function jumpToEpubItem(view, book, item) {
  const primary = item.href ?? item.sectionIndex;
  if (primary == null) return;
  rlog(`toc jump label=${item.label} target=${primary}`);
  let target = primary;
  if (typeof primary === 'string' && !view.resolveNavigation(primary)) {
    const fallbackIdx = findSectionIndexByHref(book, primary);
    if (fallbackIdx >= 0) {
      rlog(`toc jump fallback href=${primary} -> section=${fallbackIdx}`);
      target = fallbackIdx;
    } else {
      rlog(`toc jump unresolved target=${primary}`);
      showToast('无法跳转到该章节');
      return;
    }
  }
  let resolved = await view.goTo(target);
  if (!resolved) {
    await new Promise(r => setTimeout(r, 120));
    resolved = await view.goTo(target);
  }
  if (!resolved && typeof target === 'string') {
    const fallbackIdx = findSectionIndexByHref(book, target);
    if (fallbackIdx >= 0) {
      rlog(`toc jump retry fallback section=${fallbackIdx}`);
      resolved = await view.goTo(fallbackIdx);
    }
  }
  if (!resolved) {
    rlog(`toc jump failed target=${target}`);
    showToast('无法跳转到该章节');
    return;
  }
  setActiveToc(item.key);
  if (item.label) $('chapterLabel').textContent = item.label;
}

async function initEpub() {
  $('flowRow').hidden = false;
  stage('import-foliate', '正在加载阅读引擎…');
  await import('./vendor/foliate-js/view.js');
  rlog('foliate-js view.js imported');
  const view = document.createElement('foliate-view');
  epubView = view;
  $('epubView').appendChild(view);
  $('epubView').hidden = false;

  stage('fetch-book', '正在读取书籍文件…');
  const fetchStart = performance.now();
  const res = await fetch('/book');
  rlog(`fetch /book headers status=${res.status} len=${res.headers.get('content-length')} dt=${Math.round(performance.now() - fetchStart)}ms`);
  if (!res.ok) throw new Error(`读取书籍失败 HTTP ${res.status}`);
  const blobStart = performance.now();
  const blob = await res.blob();
  rlog(`fetch /book blob done size=${blob.size}B dt=${Math.round(performance.now() - blobStart)}ms`);
  const file = new File([blob], info.fileName || 'book.epub', { type: 'application/epub+zip' });

  stage('view-open', '正在解析目录与章节…');
  const openStart = performance.now();
  await view.open(file);
  const { book } = view;
  const title = (typeof book.metadata?.title === 'string'
    ? book.metadata.title
    : book.metadata?.title && Object.values(book.metadata.title)[0]) || info.title;
  rlog(`view.open done dt=${Math.round(performance.now() - openStart)}ms sections=${book.sections?.length ?? 0} toc=${book.toc?.length ?? 0} fixed=${Boolean(view.isFixedLayout)} title=${title}`);
  $('bookTitle').textContent = title;
  document.title = title;

  view.renderer.setAttribute('margin', '52px');
  view.renderer.setAttribute('gap', '6%');
  view.renderer.setAttribute('max-inline-size', '760px');
  applySettings(false);

  book.transformTarget?.addEventListener('data', ({ detail }) => {
    detail.data = Promise.resolve(detail.data).catch(e => {
      rlog(`transform data err name=${detail.name} err=${e?.message || e}`);
      return '';
    });
  });

  let loggedFirstLoad = false;
  let loggedFirstRelocate = false;
  attachEpubSwipeTurn($('epubView'));
  bindTapGuard($('epubView'), e => {
    if (e.target.closest?.('a[href]')) return;
    const sel = window.getSelection?.();
    if (sel && !sel.isCollapsed) return;
    if (settings.flow === 'scrolled' || !$('tocDrawer').hidden || !$('settingsSheet').hidden) {
      toggleBars();
      return;
    }
    const ratio = e.clientX / (window.innerWidth || 1);
    if (tapLogCount < 5) {
      tapLogCount++;
      rlog(`outer tap ratio=${ratio.toFixed(3)}`);
    }
    const isRtl = view.book?.dir === 'rtl';
    if (ratio < 0.28) turnEpub(isRtl ? 1 : -1);
    else if (ratio > 0.72) turnEpub(isRtl ? -1 : 1);
    else toggleBars();
  });

  view.addEventListener('load', ({ detail: { doc, index } }) => {
    const loadNow = performance.now();
    if (!loggedFirstLoad) {
      loggedFirstLoad = true;
      rlog(`first section load index=${index}`);
    } else {
      const dt = lastTurnStartMs > 0 ? Math.round(loadNow - lastTurnStartMs) : -1;
      rlog(`section load index=${index}${dt >= 0 ? ` dt=${dt}ms` : ''}`);
    }
    attachEpubSwipeTurn(doc);
    bindTapGuard(doc, e => {
      if (e.target.closest?.('a[href]')) return;
      const sel = doc.defaultView?.getSelection?.();
      if (sel && !sel.isCollapsed) return;
      if (settings.flow === 'scrolled' || !$('tocDrawer').hidden || !$('settingsSheet').hidden) {
        toggleBars();
        return;
      }
      const ratio = viewportClickRatio(doc, e);
      if (tapLogCount < 5) {
        tapLogCount++;
        rlog(`tap ratio=${ratio.toFixed(3)} clientX=${Math.round(e.clientX)} innerW=${doc.defaultView?.innerWidth} winW=${window.innerWidth}`);
      }
      const isRtl = view.book?.dir === 'rtl';
      if (ratio < 0.28) turnEpub(isRtl ? 1 : -1);
      else if (ratio > 0.72) turnEpub(isRtl ? -1 : 1);
      else toggleBars();
    });
  });

  view.addEventListener('relocate', ({ detail }) => {
    const fraction = Math.max(0, Math.min(1, detail.fraction || 0));
    const sec = detail.section?.current ?? -1;
    if (!loggedFirstRelocate) {
      loggedFirstRelocate = true;
      lastLoggedSection = sec;
      rlog(`first relocate fraction=${fraction.toFixed(4)} hasCfi=${Boolean(detail.cfi)} toc=${detail.tocItem?.label || ''}`);
    } else {
      const now = performance.now();
      const secChanged = sec !== lastLoggedSection;
      if (secChanged || now - lastRelocateLogMs >= 250) {
        lastLoggedSection = sec;
        lastRelocateLogMs = now;
        const dt = lastTurnStartMs > 0 ? Math.round(now - lastTurnStartMs) : -1;
        rlog(`relocate reason=${detail.reason || 'auto'} sec=${sec} frac=${fraction.toFixed(4)}${dt >= 0 && dt < 3000 ? ` dt=${dt}ms` : ''}`);
      }
    }
    $('progressSlider').value = String(Math.round(fraction * 1000));
    $('pctLabel').textContent = Math.round(fraction * 100) + '%';
    let label = detail.tocItem?.label || '';
    let tocKey = null;
    if (!tocUsingSections && detail.tocItem) {
      tocKey = detail.tocItem.id != null ? `id:${detail.tocItem.id}` : detail.tocItem.href;
    } else if (tocUsingSections && detail.section?.current != null) {
      tocKey = `sec:${detail.section.current}`;
      if (!label) {
        const match = tocAllItems.find(it => it.key === tocKey);
        if (match) label = match.label;
      }
    }
    $('chapterLabel').textContent = label || `${Math.round(fraction * 100)}%`;
    if (tocKey != null) setActiveToc(tocKey);
    if (epubReady && detail.cfi) {
      scheduleSaveProgress({ cfi: detail.cfi, fraction, tocLabel: label });
    }
  });

  stage('render-toc', '正在构建目录…');
  const tocStart = performance.now();
  let flat = flattenToc(book.toc);
  if (flat.some(it => it.navigable)) {
    tocUsingSections = false;
  } else {
    tocUsingSections = true;
    flat = buildSectionFallbackToc(book);
  }
  renderToc(flat, item => {
    jumpToEpubItem(view, book, item).catch(e => {
      rlog(`goTo err ${e?.message || e}`);
      showToast('无法跳转到该章节');
    });
  });
  rlog(`renderToc done items=${flat.length} source=${tocUsingSections ? 'sections' : 'toc'} dt=${Math.round(performance.now() - tocStart)}ms`);

  stage('view-init', '正在排版首屏…');
  const initStart = performance.now();
  await view.init({
    lastLocation: progress.cfi || undefined,
    showTextStart: !progress.cfi,
  });
  rlog(`view.init done dt=${Math.round(performance.now() - initStart)}ms`);
  epubReady = true;
  $('loading').hidden = true;
  stage('ready', '');
  showFirstOpenHint();
}

async function fetchJson(url) {
  const res = await fetch(url);
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  return res.json();
}

function currentTxtRatio() {
  if (settings.pageMode === 'scroll') {
    const view = $('txtView');
    const maxScroll = Math.max(0, view.scrollHeight - view.clientHeight);
    return maxScroll > 0 ? Math.max(0, Math.min(1, view.scrollTop / maxScroll)) : 0;
  }
  return txtPages > 1 ? Math.max(0, Math.min(1, txtPage / (txtPages - 1))) : 0;
}

function updateTxtProgressUI() {
  const ratio = currentTxtRatio();
  const total = Math.max(1, txtChapters.length);
  const fraction = txtChapters.length <= 1 ? ratio : (txtIndex + ratio) / total;
  $('progressSlider').value = String(Math.round(Math.min(1, fraction) * 1000));
  $('pctLabel').textContent = Math.round(Math.min(1, fraction) * 100) + '%';
  $('txtPrev').disabled = txtIndex <= 0;
  $('txtNext').disabled = txtIndex >= txtChapters.length - 1;
  if (settings.pageMode === 'scroll') {
    $('btnPrev').disabled = txtIndex <= 0;
    $('btnNext').disabled = txtIndex >= txtChapters.length - 1;
  } else {
    $('btnPrev').disabled = txtIndex <= 0 && txtPage <= 0;
    $('btnNext').disabled = txtIndex >= txtChapters.length - 1 && txtPage >= txtPages - 1;
  }
  scheduleSaveProgress({ chapterIndex: txtIndex, scrollRatio: ratio, fraction });
}

function applyTxtLayout(preserveRatio = true, explicitRatio = null) {
  const view = $('txtView');
  const article = $('txtArticle');
  const ratio = explicitRatio != null
    ? Math.max(0, Math.min(1, explicitRatio))
    : (preserveRatio ? (Number(progress.scrollRatio) || 0) : 0);

  if (settings.pageMode === 'scroll') {
    view.classList.remove('paged');
    article.style.boxSizing = '';
    article.style.width = '';
    article.style.maxWidth = '';
    article.style.height = '';
    article.style.padding = '';
    article.style.margin = '';
    article.style.columnWidth = '';
    article.style.columnGap = '';
    article.style.columnFill = '';
    article.style.transition = '';
    article.style.transform = '';
    txtPage = 0;
    txtPages = 1;
    txtStride = 0;
    requestAnimationFrame(() => {
      const maxScroll = Math.max(0, view.scrollHeight - view.clientHeight);
      view.scrollTop = ratio > 0 ? Math.round(maxScroll * ratio) : 0;
      updateTxtProgressUI();
    });
    return;
  }

  view.classList.add('paged');
  const vw = Math.max(240, view.clientWidth || window.innerWidth || 360);
  const vh = Math.max(240, view.clientHeight || window.innerHeight || 640);
  const padX = vw >= 768 ? Math.max(40, Math.round((vw - 720) / 2)) : 20;
  const padY = 24;
  const colW = Math.max(180, vw - padX * 2);
  const gap = padX * 2;
  txtStride = vw;

  article.style.transition = 'none';
  article.style.transform = 'translateX(0px)';
  article.style.boxSizing = 'border-box';
  article.style.width = `${vw}px`;
  article.style.maxWidth = 'none';
  article.style.height = `${vh}px`;
  article.style.padding = `${padY}px ${padX}px ${padY}px`;
  article.style.margin = '0';
  article.style.columnWidth = `${colW}px`;
  article.style.columnGap = `${gap}px`;
  article.style.columnFill = 'auto';

  const articleLeft = article.getBoundingClientRect().left;
  let maxRight = 0;
  try {
    const range = document.createRange();
    range.selectNodeContents(article);
    const rects = range.getClientRects();
    for (const r of rects) {
      if (r.width > 0 && r.height > 0) maxRight = Math.max(maxRight, r.right - articleLeft);
    }
  } catch (_) {}
  const contentRight = Math.max(maxRight - padX, article.scrollWidth - padX);
  txtPages = Math.max(1, Math.ceil((contentRight - 2) / vw));
  txtPage = Math.max(0, Math.min(txtPages - 1, Math.round(ratio * (txtPages - 1))));
  article.style.transform = `translateX(${-txtPage * txtStride}px)`;
  updateTxtProgressUI();
}

function setTxtPage(page, animateSlide = false, dragRemainingPx = null) {
  const article = $('txtArticle');
  const clamped = Math.max(0, Math.min(txtPages - 1, page));
  txtPage = clamped;
  const dist = dragRemainingPx != null ? dragRemainingPx : txtStride;
  const dur = Math.round(clamp((Math.abs(dist) / Math.max(1, txtStride)) * 310, 150, 320));
  article.style.transition = animateSlide ? `transform ${dur}ms cubic-bezier(0.22, 1, 0.36, 1)` : 'none';
  article.style.transform = `translateX(${-txtPage * txtStride}px)`;
  updateTxtProgressUI();
}

function turnTxt(dir) {
  if (settings.pageMode === 'scroll') {
    return loadTxtChapter(txtIndex + (dir > 0 ? 1 : -1), 0);
  }
  const targetPage = txtPage + (dir > 0 ? 1 : -1);
  if (targetPage >= 0 && targetPage < txtPages) {
    return runPageTransition({
      pageMode: settings.pageMode,
      dir,
      viewEl: $('txtView'),
      captureSnapshot: captureTxtSnapshot,
      applyTurn: () => {
        setTxtPage(targetPage, settings.pageMode === 'slide');
      },
    });
  }
  const nextChapter = txtIndex + (dir > 0 ? 1 : -1);
  if (nextChapter < 0 || nextChapter >= txtChapters.length) return;
  return runPageTransition({
    pageMode: settings.pageMode,
    dir,
    viewEl: $('txtView'),
    captureSnapshot: captureTxtSnapshot,
    applyTurn: () => loadTxtChapter(nextChapter, dir > 0 ? 0 : 1),
  });
}

async function loadTxtChapter(index, restoreScroll = 0) {
  if (index < 0 || index >= txtChapters.length) return;
  const data = await fetchJson('/txt/chapter?index=' + index);
  txtIndex = index;
  $('txtTitle').textContent = data.title || `第 ${index + 1} 章`;
  $('chapterLabel').textContent = data.title || '';
  const body = $('txtBody');
  const frag = document.createDocumentFragment();
  for (const line of String(data.text || '').split('\n')) {
    const trimmed = line.trim();
    if (!trimmed) continue;
    const p = document.createElement('p');
    p.textContent = trimmed;
    frag.appendChild(p);
  }
  body.replaceChildren(frag);
  setActiveToc(String(index));
  progress = { chapterIndex: index, scrollRatio: restoreScroll, fraction: progress.fraction || 0 };
  applyTxtLayout(false, restoreScroll);
}

async function initTxt() {
  $('flowRow').hidden = false;
  $('bookTitle').textContent = info.title;
  document.title = info.title;
  stage('txt-toc', '正在建立章节索引…');
  const toc = await fetchJson('/txt/toc');
  txtChapters = toc.chapters || [];
  rlog(`txt toc done chapters=${txtChapters.length} charset=${toc.charset}`);
  if (!txtChapters.length) throw new Error('未读取到文本内容');
  $('txtView').hidden = false;
  applySettings(false);
  renderToc(txtChapters.map((c, i) => ({ label: c.title, key: String(i), level: 0 })), (_, idx) => {
    loadTxtChapter(idx, 0).catch(e => showError(e.message));
  });
  const startIdx = Math.max(0, Math.min(txtChapters.length - 1, Number(progress.chapterIndex) || 0));
  const startScroll = Number(progress.scrollRatio) || 0;
  stage('txt-chapter', `正在加载第 ${startIdx + 1} 章…`);
  await loadTxtChapter(startIdx, startScroll);
  txtReady = true;

  let scrollTimer = null;
  $('txtView').addEventListener('scroll', () => {
    if (settings.pageMode !== 'scroll') return;
    clearTimeout(scrollTimer);
    scrollTimer = setTimeout(updateTxtProgressUI, 350);
  }, { passive: true });

  // Interactive swipe support for TXT paged modes (slide 1:1 spring, curl Bézier, cover drag)
  let sx = 0, sy = 0, dx = 0, dy = 0, startY = 0, lastX = 0, lastY = 0, lastDir = 1;
  let tracking = false, swiping = false, session = null, tracker = null, rafPending = false;
  let origChapter = 0, origPage = 0, origPages = 1;
  const flushTxtFx = () => {
    rafPending = false;
    if (!session) return;
    const W = window.innerWidth || 390;
    const H = window.innerHeight || 844;
    if (settings.pageMode === 'cover') {
      session.update(lastDir > 0 ? W + dx : dx);
    } else if (settings.pageMode === 'curl') {
      if (lastDir > 0) {
        const curlX = W + dx * 1.18;
        const baseY = startY < H * 0.35 ? 12 : (startY > H * 0.65 ? H - 12 : H * 0.5);
        session.update(curlX, baseY + dy * 0.55);
      } else {
        session.update(Math.max(2, dx * 1.18));
      }
    }
  };
  $('txtView').addEventListener('touchstart', e => {
    if (settings.pageMode === 'scroll' || e.touches.length !== 1) { tracking = false; return; }
    sx = e.touches[0].clientX;
    sy = e.touches[0].clientY;
    startY = sy;
    dx = 0;
    dy = 0;
    tracking = true;
    swiping = false;
    session = null;
    tracker = createVelocityTracker();
    tracker.push(sx, sy, e.timeStamp);
  }, { passive: true });
  $('txtView').addEventListener('touchmove', e => {
    if (!tracking || settings.pageMode === 'scroll') return;
    if (e.touches.length > 1) {
      tracking = false;
      swiping = false;
      if (session) { session.finish(false); session = null; }
      return;
    }
    const cx = e.touches[0].clientX;
    const cy = e.touches[0].clientY;
    dx = cx - sx;
    dy = cy - sy;
    lastX = cx;
    lastY = cy;
    tracker.push(cx, cy, e.timeStamp);
    if (!swiping && (Math.abs(dx) > 8 || Math.abs(dy) > 8)) {
      if (Math.abs(dx) >= Math.abs(dy) * 1.1) {
        swiping = true;
        lastDir = dx < 0 ? 1 : -1;
        origChapter = txtIndex;
        origPage = txtPage;
        origPages = txtPages;
        const blocked = (lastDir < 0 && txtIndex <= 0 && txtPage <= 0)
          || (lastDir > 0 && txtIndex >= txtChapters.length - 1 && txtPage >= txtPages - 1);
        if (!blocked && (settings.pageMode === 'curl' || settings.pageMode === 'cover')) {
          const targetPage = txtPage + lastDir;
          const forwardFn = () => {
            if (targetPage >= 0 && targetPage < txtPages) {
              setTxtPage(targetPage, false);
              return;
            }
            return loadTxtChapter(txtIndex + lastDir, lastDir > 0 ? 0 : 1);
          };
          const undoFn = () => {
            if (txtIndex === origChapter) {
              setTxtPage(origPage, false);
              return;
            }
            return loadTxtChapter(origChapter, origPage / Math.max(1, origPages - 1));
          };
          session = createInteractiveSession({
            pageMode: settings.pageMode,
            dir: lastDir,
            startY,
            viewEl: $('txtView'),
            captureSnapshot: captureTxtSnapshot,
            applyForward: forwardFn,
            applyUndo: undoFn,
          });
        }
      } else {
        tracking = false;
        return;
      }
    }
    if (!swiping) return;
    e.preventDefault();
    if (settings.pageMode === 'slide') {
      const atStart = txtIndex <= 0 && txtPage <= 0 && dx > 0;
      const atEnd = txtIndex >= txtChapters.length - 1 && txtPage >= txtPages - 1 && dx < 0;
      const effectiveDx = (atStart || atEnd) ? dx * 0.25 : dx;
      const article = $('txtArticle');
      article.style.transition = 'none';
      article.style.transform = `translateX(${-txtPage * txtStride + effectiveDx}px)`;
    } else if (session && !rafPending) {
      rafPending = true;
      requestAnimationFrame(flushTxtFx);
    }
  }, { passive: false });
  $('txtView').addEventListener('touchcancel', () => {
    if (swiping && settings.pageMode === 'slide') setTxtPage(txtPage, true, Math.abs(dx));
    if (session) { session.finish(false); session = null; }
    tracking = false;
    swiping = false;
  }, { passive: true });
  $('txtView').addEventListener('touchend', e => {
    if (!tracking) return;
    tracking = false;
    if (!swiping || settings.pageMode === 'scroll') return;
    swiping = false;
    const W = Math.max(1, window.innerWidth || 390);
    const vx = tracker ? tracker.velocity(e.timeStamp) : 0;
    if (session) {
      const movedRatio = Math.abs(dx) / W;
      const vSign = lastDir > 0 ? -1 : 1;
      const commit = (movedRatio > 0.2 && (vSign * vx) > -0.15) || (vSign * vx) > 0.24;
      const s = session;
      session = null;
      s.finish(commit);
      return;
    }
    if (settings.pageMode === 'slide') {
      const ratio = dx / W;
      if (vx < -0.24 || (ratio < -0.2 && vx < 0.15)) {
        const nextPage = txtPage + 1;
        if (nextPage < txtPages) setTxtPage(nextPage, true, W + dx);
        else turnTxt(1);
      } else if (vx > 0.24 || (ratio > 0.2 && vx > -0.15)) {
        const prevPage = txtPage - 1;
        if (prevPage >= 0) setTxtPage(prevPage, true, W - dx);
        else turnTxt(-1);
      } else {
        setTxtPage(txtPage, true, Math.abs(dx));
      }
      return;
    }
    if (settings.pageMode === 'none' && Math.abs(dx) > 42) {
      turnTxt(dx < 0 ? 1 : -1);
    }
  }, { passive: true });

  bindTapGuard($('txtView'), e => {
    if (e.target.closest?.('button')) return;
    const sel = window.getSelection?.();
    if (sel && !sel.isCollapsed) return;
    if (settings.pageMode === 'scroll' || !$('tocDrawer').hidden || !$('settingsSheet').hidden) {
      toggleBars();
      return;
    }
    const ratio = e.clientX / (window.innerWidth || 1);
    if (ratio < 0.28) turnTxt(-1);
    else if (ratio > 0.72) turnTxt(1);
    else toggleBars();
  });

  $('txtPrev').onclick = () => loadTxtChapter(txtIndex - 1, 0);
  $('txtNext').onclick = () => loadTxtChapter(txtIndex + 1, 0);
  $('loading').hidden = true;
  stage('ready', '');
  showFirstOpenHint();
}

// Wire controls
$('btnBack').onclick = () => bridge.close();
$('loadingBack').onclick = () => bridge.close();
$('errorBack').onclick = () => bridge.close();
$('errorExternal').onclick = () => bridge.openExternal();
$('btnShare').onclick = () => bridge.share();
$('btnToc').onclick = openToc;
$('btnChapterTitle').onclick = openToc;
$('btnCloseToc').onclick = closePanels;
$('btnSettings').onclick = openSettings;
$('scrim').onclick = closePanels;
$('tocSearch').addEventListener('input', e => {
  tocSearchQuery = e.target.value;
  $('tocSearchClear').hidden = !tocSearchQuery;
  clearTimeout(tocFilterTimer);
  tocFilterTimer = setTimeout(renderTocItems, 80);
});
$('tocSearchClear').onclick = () => {
  tocSearchQuery = '';
  $('tocSearch').value = '';
  $('tocSearchClear').hidden = true;
  renderTocItems();
};
$('btnTocLocate').onclick = () => {
  if (activeTocKey == null) {
    showToast('暂无当前章节位置');
    return;
  }
  if (!scrollActiveToc('smooth') && tocSearchQuery) {
    tocSearchQuery = '';
    $('tocSearch').value = '';
    $('tocSearchClear').hidden = true;
    renderTocItems();
    requestAnimationFrame(() => scrollActiveToc('smooth'));
  }
};
$('btnTocOrder').onclick = () => {
  tocReversed = !tocReversed;
  $('btnTocOrder').classList.toggle('active', tocReversed);
  $('btnTocOrder').setAttribute('aria-pressed', String(tocReversed));
  renderTocItems();
  $('tocList').scrollTop = 0;
};
document.addEventListener('keydown', e => {
  if (e.key === 'Escape' && (!$('tocDrawer').hidden || !$('settingsSheet').hidden)) {
    closePanels();
  }
});

$('btnPrev').onclick = () => {
  if (mode === 'txt') turnTxt(-1);
  else turnEpub(-1);
};
$('btnNext').onclick = () => {
  if (mode === 'txt') turnTxt(1);
  else turnEpub(1);
};
$('progressSlider').addEventListener('change', e => {
  const frac = Math.max(0, Math.min(1, Number(e.target.value) / 1000));
  if (mode === 'txt') {
    const idx = Math.min(txtChapters.length - 1, Math.floor(frac * txtChapters.length));
    loadTxtChapter(idx, 0);
  } else {
    epubView?.goToFraction(frac).catch(() => {});
  }
});
$('progressSlider').addEventListener('input', e => {
  $('pctLabel').textContent = Math.round(Number(e.target.value) / 10) + '%';
});

document.querySelectorAll('#themeGroup .theme-chip').forEach(btn => {
  btn.onclick = () => { settings.theme = btn.dataset.theme; applySettings(true); };
});
document.querySelectorAll('#lineGroup .seg-btn').forEach(btn => {
  btn.onclick = () => { settings.lineHeight = Number(btn.dataset.line); applySettings(true); };
});
document.querySelectorAll('#flowGroup .seg-btn').forEach(btn => {
  btn.onclick = () => { settings.pageMode = btn.dataset.mode; applySettings(true); };
});
window.addEventListener('resize', () => {
  clearTimeout(resizeTimer);
  resizeTimer = setTimeout(() => {
    if (mode === 'epub' && epubView?.renderer) {
      epubView.renderer.setAttribute('max-column-count', window.innerWidth >= 768 && settings.flow === 'paginated' ? '2' : '1');
    } else if (mode === 'txt' && txtReady) {
      applyTxtLayout(true);
    }
  }, 120);
});
$('fontDec').onclick = () => { settings.fontSize = Math.max(14, settings.fontSize - 1); applySettings(true); };
$('fontInc').onclick = () => { settings.fontSize = Math.min(28, settings.fontSize + 1); applySettings(true); };

updateNavLabels();
(mode === 'epub' ? initEpub() : initTxt()).catch(err => {
  rlog(`[FATAL] stage=${lastStage} err=${err?.stack || err?.message || err}`);
  console.error(err);
  showError(err?.message || '无法解析此书籍，可尝试用外部阅读器打开。');
});
