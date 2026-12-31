document.addEventListener('DOMContentLoaded', () => {
  const $ = s => document.querySelector(s);
  const send = (action, body = {}) => hubBridge.post('so:' + JSON.stringify({action, ...body}));
  const main = $('.main-content');
  const sourceBar = document.createElement('div');
  sourceBar.id = 'sourceBar';
  sourceBar.innerHTML = `
    <div id="sources" role="group" aria-label="选择小说来源">
      <button id="tomato" aria-pressed="true">
        <svg width="19" height="19" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.65" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
         <path fill="currentColor" fill-opacity=".16" d="M12 7.8c-4.6-1.8-8.6 1.5-8.6 6.2 0 4.3 3.7 7 8.6 7s8.6-2.7 8.6-7c0-4.7-4-8-8.6-6.2Z"/>
         <path d="M12 7.6c-.4-2 .4-3.7 1.8-4.6m-1.8 4.6C10.5 6 8.8 5.2 6.8 5.5m5.2 2.1c1.5-1.6 3.2-2.4 5.2-2.1m-8 6.3a3.6 3.6 0 0 1 1.8-2"/></svg>番茄小说<span id="tomatoCount"></span>
      </button>
      <button id="others" aria-pressed="false">
        <svg width="19" height="19" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.65" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
         <rect x="3" y="4.2" width="4.4" height="15.6" rx="1.2" fill="currentColor" fill-opacity=".1"/><rect x="8.8" y="4.2" width="4.4" height="15.6" rx="1.2"/><rect x="15.1" y="4.8" width="4.4" height="14.8" rx="1.2" transform="rotate(-11 17.3 19.6)"/><path d="M5.2 8.2v7.6m5.8-7.6v7.6" opacity=".8"/></svg>其他小说<span id="otherCount"></span>
      </button>
      <button id="classics" aria-pressed="false">
        <svg width="19" height="19" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.65" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
         <path fill="currentColor" fill-opacity=".12" d="M4.5 5.4A2.1 2.1 0 0 1 6.6 3.3H12v16.4H6.6a2.1 2.1 0 0 0-2.1 2.1Z"/><path d="M12 3.3h5.4a2.1 2.1 0 0 1 2.1 2.1v16.4a2.1 2.1 0 0 0-2.1-2.1H12Z"/><path d="M15.6 7.8v3.4m-1.7-1.7h3.4" opacity=".8"/></svg>经典公版<span id="classicCount"></span>
      </button>
    </div>`;
  main.prepend(sourceBar);
  const open = $('#openBooks');
  sourceBar.append(open);
  const page = document.createElement('div');
  page.id = 'otherPage';
  main.append(page);
  page.innerHTML = `
    <section data-page="search">
      <h2>搜索小说</h2>
      <div class="card">
        <form id="otherSearch" class="form-inline-stretch">
          <input id="otherQuery" type="text" aria-label="搜索其他小说，可输入书名、作者或书籍链接" autocomplete="off" maxlength="2048">
          <button type="submit" class="primary">搜索</button>
        </form>
        <div class="otherHint" role="status"></div>
      </div>
      <details id="sourceIssues" hidden><summary></summary><ul></ul></details>
      <div id="otherResults" hidden>
        <div class="resultHead"><strong id="bookCount">搜索结果</strong><select id="filterSource" aria-label="筛选书源"></select></div>
        <div class="table-wrap"><table class="table">
          <thead><tr><th>书名</th><th>作者</th><th>书源</th><th>操作</th></tr></thead><tbody></tbody>
        </table></div>
      </div>
    </section>
    <section data-page="jobs"><h2>下载任务<button id="clearDone" disabled>清除已完成</button></h2>
      <p id="pausedHint" class="k" hidden></p><div id="otherJobs"></div></section>
    <section data-page="library">
      <h2>下载库 <button id="reloadOther">刷新</button></h2><p class="otherPath k"></p>
      <div class="resultHead libraryTools">
        <input type="text" id="fileQuery" aria-label="搜索文件名或子目录" placeholder="搜索文件名或子目录…">
        <select id="fileFormat" aria-label="筛选文件格式"><option value="">全部格式</option>
          <option>TXT</option><option>EPUB</option><option>PDF</option></select>
        <span id="fileCount" class="k" role="status"></span>
      </div>
      <div class="table-wrap"><table class="table"><thead><tr><th>文件名</th><th>大小</th><th>修改时间</th><th>操作</th></tr></thead>
        <tbody id="otherFiles"></tbody></table></div>
    </section>
    <section data-page="history"><h2>下载历史<button id="clearHistory" disabled>清空历史</button></h2>
      <div class="resultHead"><input type="text" id="historyQuery" aria-label="筛选下载历史" placeholder="搜索书名、书源或文件名…">
        <span id="historyCount" class="k" role="status"></span></div><div id="otherHistory"></div></section>
    <section data-page="status">
      <h2>运行状态</h2>
      <div class="card">
        <div class="status-hero-banner">
          <div class="status-hero-main">
            <span class="status-pill">引擎就绪</span>
            <div class="status-hero-title"><a href="https://github.com/freeok/so-novel" target="_blank" rel="noopener">so-novel v1.12.1</a></div>
            <div class="status-tags"><span class="status-tag">AGPL-3.0</span><span class="status-tag jade">多书源聚合</span></div>
          </div>
          <div class="hero-seal" aria-hidden="true"><svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M3.5 12h3.4l2.3-5.8 4.4 11.6 2.5-5.8h4.4"/></svg></div>
        </div>
        <div class="status-grid">
          <div class="row"><span class="k">内核版本</span><span class="status-val">v1.12.1</span></div>
          <div class="row"><span class="k">保存目录</span><span class="otherPath"></span></div>
        </div>
      </div>
      <div class="resultHead"><strong>搜索书源</strong><span id="sourceTotal" class="k"></span>
        <button id="probeSources" class="primary">一键测活</button></div>
      <p class="k" id="sourceHelp">勾选参与下次搜索的书源。检测仅访问书源首页，实际搜索和下载还取决于解析规则。</p>
      <p class="k" id="probeStatus" role="status"></p>
      <div class="table-wrap"><table class="table"><thead><tr><th>参与搜索</th><th>域名</th><th>首页状态</th><th>耗时</th></tr></thead>
        <tbody id="sourceNames"></tbody></table></div>
    </section>
    <section data-page="config"><h2>配置</h2>
      <div class="card">
        <div class="config-field"><label for="otherFormat" class="field-label">默认格式</label><select id="otherFormat">
          <option value="epub">EPUB</option><option value="txt">TXT</option><option value="pdf">PDF</option></select></div>
        <div class="config-field" id="otherToSimplifiedRow"><label class="toggle-line" for="otherToSimplified"><input type="checkbox" id="otherToSimplified"><span>导出时繁体转简体</span></label></div>
        <div class="config-field"><span class="field-label">保存路径</span><span class="otherPath"></span><button id="pickOther">选择文件夹</button></div>
        <p class="k">更改后自动保存，只影响其他小说的新导出文件。章节缓存保留原文，搜索与预览保持原样。</p>
      </div>
    </section>
    <dialog id="confirmOther" aria-labelledby="confirmTitle">
      <h3 id="confirmTitle"></h3><p>只移除记录，已下载的文件会保留。</p>
      <form method="dialog" class="actions"><button value="cancel" autofocus>取消</button>
        <button value="ok" class="danger-confirm">确认移除</button></form>
    </dialog>
    <dialog id="otherDialog" aria-labelledby="detailHeading">
      <div class="dialogTitle"><h3 id="detailHeading">书籍详情</h3><button aria-label="关闭" id="hidePreview"><svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" aria-hidden="true"><path d="M6.5 6.5l11 11M17.5 6.5l-11 11"/></svg></button></div>
      <div id="otherDetails" aria-live="polite"></div>
      <form id="otherDownload" hidden>
        <div class="config-field"><label for="outFormat">文件格式</label><select id="outFormat"></select></div>
        <div class="config-field"><label for="firstChapter">章节范围</label><input id="firstChapter" type="number" min="1" required>
          至 <input aria-label="结束章节" id="lastChapter" type="number" min="1" required><button type="button" id="everyChapter">全部</button></div>
        <div id="selection" role="status" class="k"></div>
        <label class="skip-failed"><input type="checkbox" id="skipFailed" name="skipFailed">
          重试后仍有失败章节时，导出缺章文件</label>
        <div class="actions"><button type="button" id="dismiss">取消</button>
          <button type="submit" class="primary">加入下载任务</button></div>
      </form>
    </dialog>
  `;
  const dialog = $('#otherDialog');
  const q = $('#otherQuery'), go = $('#otherSearch button'), form = $('#otherDownload');
  const first = $('#firstChapter'), last = $('#lastChapter'), filter = $('#filterSource');
  let mode = 'tomato', other = false, current = {}, seq = 0, busy = false, preview, keyword = '';
  const results = [], seenUrls = new Set();
  const val = text => esc(String(text ?? ''));
  const src = text => '<span class="sourceTag">' + val(text) + '</span>';
  const hint = (text, mode = '') => {
    const el = $('.otherHint');
    el.textContent = text;
    el.classList.toggle('is-loading', mode === 'loading');
    el.classList.toggle('is-error', mode === 'error');
  };
  const idleIcon = `<svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.65" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
    <path d="M5.5 19.2v-13A2.4 2.4 0 0 1 7.9 3.8h10.6v16.4H7.9a2.4 2.4 0 0 1-2.4-2.4Zm0 0a2.4 2.4 0 0 1 2.4-2.4h10.6"/><path d="M10.2 8.2h4.6" opacity=".65"/></svg>`;
  const skeletonMarkup = `<div class="skeleton-wrap" aria-busy="true">
    <span class="sr-only">正在读取书籍信息和目录…</span>
    <div class="skeleton skeleton-title"></div>
    <div class="skeleton skeleton-meta"></div>
    <div class="skeleton skeleton-line"></div>
    <div class="skeleton skeleton-line"></div>
    <div class="skeleton skeleton-line short"></div>
    <div class="skeleton skeleton-block"></div>
  </div>`;
  const notice = document.createElement('div');
  notice.id = 'hubNotice';
  notice.setAttribute('role','alert');
  document.body.append(notice);
  let noticeTimer;
  const notify = msg => {
    clearTimeout(noticeTimer);
    notice.textContent = msg;
    noticeTimer = setTimeout(() => notice.textContent = '', 5000);
  };
  const confirmBox = $('#confirmOther');
  function confirmAction(title, action, id) {
    $('#confirmTitle').textContent = title;
    confirmBox.returnValue = '';
    confirmBox.onclose = () => { if (confirmBox.returnValue === 'ok') send(action,{id}); };
    confirmBox.showModal();
  }
  $('#clearDone').onclick = () => confirmAction('清除所有已完成的任务？','clearDone');
  $('#clearHistory').onclick = () => confirmAction('清空全部下载历史？','clearHistory');
  let historyDirty = true;
  const catalogOf = j => (j?.catalog === 'classic' ? 'classic' : 'other');
  const visibleJobs = () => (current.jobs || []).filter(j => catalogOf(j) === mode);
  const visibleHistory = () => (current.history || []).filter(j => catalogOf(j) === mode);
  function showHistory() {
    historyDirty = false;
    const query = $('#historyQuery').value.toLowerCase().trim();
    const list = visibleHistory().filter(j =>
      [j.title,j.source,j.file].some(value => value?.toLowerCase().includes(query)));
    $('#historyCount').textContent = list.length + ' 条记录';
    renderJobs($('#otherHistory'),list,true);
  }
  $('#historyQuery').oninput = showHistory;

  let files = [];
  function showFiles() {
    const query = $('#fileQuery').value.toLowerCase().trim(), format = $('#fileFormat').value;
    const rows = [];
    files.forEach((f,i) => {
      if (!f.name.toLowerCase().includes(query) || (format && !f.name.toUpperCase().endsWith('.'+format))) return;
      const canRead = hubBridge.platform === 'android' && /\.(epub|txt)$/i.test(f.name);
      const canConvert = canRead && !!f.traditional;
      rows.push(`<tr><td>${val(f.name)}</td><td>${fmtBytes(f.bytes)}</td>
        <td>${val(f.time)}</td><td><div class="file-actions">
        ${canConvert ? '<button class="sm" data-file="'+i+'" data-action="convert">转简体</button>' : ''}
        ${canRead ? '<button class="sm primary" data-file="'+i+'" data-action="read">阅读</button>' : ''}
        <button class="sm" data-file="${i}" data-action="open">打开</button>
        ${hubBridge.platform === 'android'
          ? '<button class="sm" data-file="'+i+'" data-action="share">分享</button>'
          : '<button class="sm" data-file="'+i+'" data-action="locate">定位文件</button>'}</div></td></tr>`);
    });
    $('#fileCount').textContent = rows.length + ' 个文件';
    $('#otherFiles').innerHTML = rows.join('') || '<tr class="empty-row"><td colspan="4">' +
      (files.length ? '没有符合条件的文件，请更换筛选条件。' : '暂无已下载的书籍') + '</td></tr>';
  }
  $('#fileQuery').oninput = showFiles;
  $('#fileFormat').onchange = showFiles;
  $('#otherFiles').onclick = event => {
    const btn = event.target.closest('button[data-file]');
    if (!btn) return;
    if (btn.dataset.action === 'convert') {
      if (btn.disabled) return;
      btn.disabled = true;
      btn.textContent = '转换中…';
    }
    send(btn.dataset.action,{query:files[btn.dataset.file].name});
  };

  let sourceList = [], classicSourceList = [], tested = 0, reachable = 0;
  const activeSourceList = () => mode === 'classic' ? classicSourceList : sourceList;
  const activeDisabled = () => mode === 'classic' ? (current.classicDisabled || []) : (current.disabled || []);
  function showSources(data) {
    sourceList = data;
    if (mode !== 'classic') renderSourceTable(sourceList);
  }
  function showClassicSources(data) {
    classicSourceList = data;
    if (mode === 'classic') renderSourceTable(classicSourceList);
  }
  function renderSourceTable(data) {
    $('#sourceNames').innerHTML = data.map((item,i) => {
      const tag = item.tag ? `<span class="badge warning source-tag">${val(item.tag)}</span>` : '';
      const note = item.note ? `<div class="k source-note">${val(item.note)}</div>` : '';
      return `<tr>
        <td><label><input type="checkbox" name="source" data-source="${i}"><span>${val(item.name)}</span>${tag}</label>${note}</td>
        <td class="k">${val(new URL(item.url).hostname)}</td><td>未检测</td><td>—</td></tr>`;
    }).join('');
    const help = $('#sourceHelp');
    if (help) {
      help.textContent = mode === 'classic'
        ? '勾选参与下次搜索的公版书源。检测仅访问维基文库接口，实际搜索和下载还取决于网络状况。'
        : data.some(s => s.defaultEnabled === false)
          ? '勾选参与下次搜索的书源。部分书源受地区或网络环境影响默认未勾选，可按需开启并用“一键测活”确认；检测仅访问首页。'
          : '勾选参与下次搜索的书源。检测仅访问书源首页，实际搜索和下载还取决于解析规则。';
    }
    syncSources();
  }
  function syncSources() {
    const list = activeSourceList();
    const dis = activeDisabled();
    let enabled = 0;
    for (const field of $('#sourceNames').querySelectorAll('input')) {
      const item = list[field.dataset.source];
      field.checked = !!item && !dis.includes(item.url);
      if (field.checked) enabled++;
    }
    $('#sourceTotal').textContent = '已启用 ' + enabled + ' / ' + list.length;
  }
  $('#sourceNames').onchange = e => {
    const item = activeSourceList()[e.target.dataset.source];
    if (!item) return;
    send(mode === 'classic' ? 'toggleClassic' : 'toggleSource', {url: item.url});
  };
  $('#probeSources').onclick = () => {
    tested = reachable = 0;
    $('#probeSources').disabled = true;
    $('#probeStatus').textContent = mode === 'classic' ? '正在检测维基文库接口…' : '正在检测书源首页…';
    for (const row of $('#sourceNames').rows) {
      row.cells[2].className = '';
      row.cells[2].textContent = '检测中…';
      row.cells[3].textContent = '—';
    }
    send('probe', mode === 'classic' ? {catalog: 'classic'} : {});
  };
  function probeResult(data, expectedMode) {
    if (mode !== expectedMode) return;
    const list = activeSourceList();
    const row = $('#sourceNames').rows[list.findIndex(s => s.url === data.url)];
    if (!row) return;
    if (data.ok) reachable++;
    row.cells[2].className = data.ok ? 'available' : 'error';
    const guide = {'HTTP 403':'拒绝访问','HTTP 404':'页面不存在','HTTP 429':'请求过于频繁'};
    row.cells[2].textContent = guide[data.status] ? data.status + ' ' + guide[data.status] : data.status;
    row.cells[3].textContent = data.ms + ' ms';
    $('#probeStatus').textContent = '已检测 ' + (++tested) + ' / ' + list.length + ' 个书源';
  }

  const choices = new Map();
  let rejected = 0, skipped = 0;
  function clearSearchExtras() {
    choices.clear();
    rejected = skipped = 0;
    $('#sourceIssues').hidden = true;
    $('#sourceIssues ul').replaceChildren();
  }

  function switchPage() {
    if (!other) return;
    let key = location.hash.slice(1);
    if (!['search','jobs','history','library','config','status'].includes(key)) {
      location.hash = '#search'; return;
    }
    for (const s of page.querySelectorAll('[data-page]')) s.hidden = s.dataset.page !== key;
    if (key === 'library') send('library');
    if (key === 'history' && historyDirty) showHistory();
    if (key === 'search' && hubBridge.platform === 'desktop') q.focus();
  }
  const otherCards = [
    ['西游记','西游记','吴承恩'], ['红楼梦','红楼梦','曹雪芹'], ['三国演义','三国演义','罗贯中'],
    ['水浒传','水浒传','施耐庵'], ['聊斋志异','聊斋志异','蒲松龄'], ['山海经','山海经','佚名']
  ];
  const classicCards = [
    ['西游记','西游记','吴承恩'], ['红楼梦','红楼梦','曹雪芹'], ['三国演义','三国演义','罗贯中'],
    ['水浒传','水浒传','施耐庵'], ['聊斋志异','聊斋志异','蒲松龄'], ['Pride and Prejudice','傲慢与偏见','Jane Austen']
  ];
  function syncModeChrome() {
    const isClassic = mode === 'classic';
    const bannerHelp = page.querySelector('.search-banner > p');
    if (bannerHelp) bannerHelp.textContent = isClassic
      ? '检索中英文维基文库中的免费公版经典（不含现代版权书）。'
      : '按书名或作者查找，比较不同书源的版本。';
    q.placeholder = isClassic
      ? '输入公版书名或维基文库链接…'
      : (hubBridge.platform === 'android' ? '书名、作者或链接' : '输入书名、作者或书籍链接…');
    const shelfHeading = page.querySelector('.shelf-heading h3');
    if (shelfHeading && shelfHeading.lastChild) shelfHeading.lastChild.textContent = isClassic ? '公版精选' : '经典名著';
    const shelfLink = page.querySelector('#showSources');
    if (shelfLink) shelfLink.textContent = isClassic ? '查看公版来源' : '查看支持的书源';
    const cardsBox = page.querySelector('.classics');
    if (cardsBox) {
      const list = isClassic ? classicCards : otherCards;
      cardsBox.innerHTML = list.map(([queryText, label, author]) => `
        <button type="button" data-query="${val(queryText)}" title="搜索《${val(label)}》" aria-label="搜索《${val(label)}》，${val(author)}">
          <span class="cover" aria-hidden="true">${val(label)}</span>
          <strong>${val(label)}</strong><span class="author">${val(author)}</span>
        </button>`).join('');
    }
    const heroTitle = page.querySelector('.status-hero-title a');
    const heroTags = page.querySelector('.status-tags');
    const heroVer = page.querySelector('.status-val');
    if (heroTitle) {
      heroTitle.href = isClassic ? 'https://zh.wikisource.org/' : 'https://github.com/freeok/so-novel';
      heroTitle.textContent = isClassic ? '维基文库公版适配器' : 'so-novel v1.12.1';
    }
    if (heroTags) heroTags.innerHTML = isClassic
      ? '<span class="status-tag">CC BY-SA / 公有领域</span><span class="status-tag jade">免费合法 · 免代理</span>'
      : '<span class="status-tag">AGPL-3.0</span><span class="status-tag jade">多书源聚合</span>';
    if (heroVer) heroVer.textContent = isClassic ? 'MediaWiki API (zh/en)' : 'v1.12.1';
    $('#probeSources').disabled = false;
    $('#probeSources').textContent = '一键测活';
    $('#probeStatus').textContent = '';
    delete $('#otherJobs').dataset.emptyMode;
    delete $('#otherHistory').dataset.emptyMode;
    renderSourceTable(activeSourceList());
  }
  const choose = nextMode => {
    if (typeof nextMode === 'boolean') nextMode = nextMode ? 'other' : 'tomato';
    const changed = nextMode !== mode;
    mode = nextMode;
    other = mode !== 'tomato';
    document.body.classList.toggle('other', other);
    document.body.classList.toggle('classic', mode === 'classic');
    $('#tomato').setAttribute('aria-pressed', mode === 'tomato');
    $('#others').setAttribute('aria-pressed', mode === 'other');
    $('#classics').setAttribute('aria-pressed', mode === 'classic');
    open.onclick = () => other ? send('folder') : hubBridge.post('books');
    if (other) {
      if (changed) {
        resetLookup();
        clearSearchExtras();
        results.length = 0;
        seenUrls.clear();
        filter.replaceChildren(new Option('全部书源',''));
        $('#otherResults tbody').replaceChildren();
        $('#otherResults').hidden = true;
        hint('');
        syncModeChrome();
      }
      send('state');
      switchPage();
    } else if (location.hash === '#search' && hubBridge.platform === 'desktop') $('#q').focus();
  };
  $('#tomato').onclick = () => choose('tomato');
  $('#others').onclick = () => choose('other');
  $('#classics').onclick = () => choose('classic');
  window.addEventListener('hashchange',switchPage);
  const search = setupSearch(page.querySelector('[data-page="search"]'), () => {
    resetLookup();
    clearSearchExtras();
    results.length = 0;
    seenUrls.clear();
    $('#otherResults tbody').replaceChildren();
    $('#otherResults').hidden = true;
  });
  $('.otherHint').after($('#sourceIssues'));
  $('#reloadOther').onclick = () => send('library');
  $('#pickOther').onclick = () => send('pick');
  $('#otherFormat').onchange = e => send('format',{format:e.target.value});
  if (hubBridge.platform !== 'android') $('#otherToSimplifiedRow').hidden = true;
  $('#otherToSimplified').onchange = e => send('toSimplified',{enabled:e.target.checked});
  for (const field of page.querySelectorAll('select, input[type=number], input[type=text]')) {
    field.name = field.id;
    field.autocomplete = 'off';
  }
  if (hubBridge.platform === 'android') {
    $('#otherFormat option[value="pdf"]').remove();
    $('#fileFormat option:last-child').remove();
    $('#pickOther').hidden = true;
  }
  $('#outFormat').innerHTML = $('#otherFormat').innerHTML;
  function goLabel() {
    q.readOnly = busy;
    go.querySelector('span').textContent = busy ? '停止搜索' : /^https?:\/\//i.test(q.value.trim()) ? '查看详情' : '搜索';
  }
  q.oninput = goLabel;
  function showResults() {
    const score = r => {
      const title = String(r.bookName || '').toLowerCase(), author = String(r.author || '').replace(/^作者[:：]\s*/,'').toLowerCase();
      if (title === keyword || author === keyword) return 0;
      if (title.startsWith(keyword) || author.startsWith(keyword)) return 1;
      if (title.includes(keyword) || author.includes(keyword)) return 2;
      return 3;
    };
    const groups = new Map();
    const normalize = text => text.normalize('NFKC').trim().replace(/\s+/g,' ').toLowerCase();
    for (const r of results) {
      if (filter.value && r.sourceName !== filter.value) continue;
      const title = (r.bookName || '').trim(), author = (r.author || '').replace(/^作者[:：]\s*/,'').trim();
      const key = title && author && !['未知','未知作者'].includes(author)
        ? JSON.stringify([normalize(title),normalize(author)]) : String(r.index);
      if (!groups.has(key)) groups.set(key,{title,author,items:[],rank:score(r)});
      groups.get(key).items.push(r);
    }
    const active = document.activeElement;
    const focusId = active?.closest('#otherResults tr')?.dataset.group;
    const sorted = [...groups.values()].sort((a,b) => a.rank-b.rank || a.title.length-b.title.length);
    $('#bookCount').textContent = '搜索结果（' + sorted.length + ' 本）';
    $('#otherResults tbody').innerHTML = sorted.map(({title,author,items}) => {
      const first = items[0], selected = choices.get(first.index) ?? first.index;
      const sources = items.length === 1 ? src(first.sourceName) :
        `<select class="versions" name="edition" aria-label="选择书源，共 ${items.length} 个版本">
          ${items.map(r => `<option value="${r.index}" ${r.index===selected?'selected':''}>${val(r.sourceName)}${r.latestChapter && r.latestChapter!=='/' ? ' / '+val(r.latestChapter) : ''}</option>`).join('')}
        </select><small class="k">${items.length} 个版本</small>`;
      return `<tr data-group="${first.index}"><td>${val(title)}</td><td>${val(author || '未知')}</td><td>${sources}</td>
        <td><button class="sm primary" data-preview="${first.index}">预览下载</button></td></tr>`;
    }).join('');
    if (focusId) $('#otherResults tr[data-group="'+focusId+'"] '+(active.tagName==='SELECT'?'select':'button'))?.focus();
  }
  $('#otherResults tbody').onchange = e => {
    choices.set(Number(e.target.closest('tr').dataset.group), Number(e.target.value));
  };
  filter.onchange = showResults;
  function resetLookup() {
    if (busy) send('stop');
    busy = false; goLabel(); ++seq;
  }
  function viewBook(url) {
    if (busy) hint('已显示当前搜索结果');
    resetLookup();
    preview = null;
    $('#otherDetails').innerHTML = skeletonMarkup;
    form.hidden = true;
    if (!dialog.open) dialog.showModal();
    send('preview',{url,seq});
  }
  $('#otherResults').onclick = e => {
    const btn = e.target.closest('button[data-preview]');
    const row = btn && results[btn.closest('tr').querySelector('select')?.value ?? btn.dataset.preview];
    if (row) viewBook(row.url);
  };
  $('#otherSearch').onsubmit = e => {
    e.preventDefault();
    const query = q.value.trim();
    if (busy) {
      resetLookup();
      search.finish(!!results.length);
      hint(results.length ? '已停止搜索，保留当前结果。' : '已停止搜索。');
      return;
    }
    if (!query) return;
    if (/^https?:\/\//i.test(query)) { viewBook(query); return; }
    clearSearchExtras();
    results.length = 0;
    seenUrls.clear();
    keyword = query.toLowerCase();
    filter.replaceChildren(new Option('全部书源',''));
    $('#otherResults tbody').replaceChildren();
    $('#otherResults').hidden = true;
    search.start(query);
    busy = true; goLabel();
    hint(mode === 'classic'
      ? '正在检索维基文库并核验目录，能导出的公版书会陆续显示…'
      : '正在搜索并检查目录，能预览的版本会陆续显示…', 'loading');
    send('search', mode === 'classic' ? {query, catalog:'classic', seq:++seq} : {query, seq:++seq});
  };
  function updateRange() {
    const n = +last.value - +first.value + 1;
    const valid = n > 0 && first.checkValidity() && last.checkValidity();
    $('#selection').textContent = valid ? '已选 ' + n + ' 章' : '请检查章节起止位置';
    $('#otherDownload [type=submit]').disabled = !valid;
  }
  function allChapters() {
    first.value = 1;
    first.max = last.max = last.value = preview.count;
    updateRange();
  }
  first.oninput = last.oninput = updateRange;
  $('#everyChapter').onclick = allChapters;
  $('#hidePreview').onclick = $('#dismiss').onclick = () => dialog.close();
  dialog.onclose = () => { send('stop'); ++seq; preview = null; };
  form.onsubmit = e => {
    e.preventDefault();
    if (!preview || +first.value > +last.value) return;
    $('#otherDownload [type=submit]').disabled = true;
    send('download',{url:preview.url,format:$('#outFormat').value,start:+first.value,end:+last.value,
      skipFailed:$('#skipFailed').checked,catalog:preview.catalog || (mode === 'classic' ? 'classic' : 'other'),seq});
  };
  let pendingCancelId = null, pendingCancelTimer = null;
  const stateLabels = {paused:'等待恢复',running:'下载中',queued:'排队中',done:'已完成',partial:'已导出，存在缺章',failed:'失败',cancelled:'已取消'};
  function jobSignature(j, history) {
    return JSON.stringify([history ? 1 : 0, j.id, j.state, j.title, j.source, j.format,
      j.start, j.end, j.time || '', j.file || '', j.error || '', j.missing || []]);
  }
  function progressPct(done, total) {
    return total > 0 ? Math.max(0, Math.min(100, (done || 0) * 100 / total)) : 0;
  }
  function updateActiveCard(card, j) {
    const total = j.end-j.start+1;
    const done = j.done || 0;
    const pct = progressPct(done, total);
    const bar = card.querySelector('progress');
    const label = card.querySelector('.jobProgress');
    const stateEl = card.querySelector('.stateText');
    if (bar) {
      bar.max = total;
      bar.value = done;
      bar.style.setProperty('--pct', pct.toFixed(2) + '%');
      bar.classList.toggle('is-empty', pct <= 0);
      bar.classList.toggle('is-complete', pct >= 99.5);
    }
    if (label) label.textContent = done + ' / ' + total;
    if (stateEl) {
      if (j.failed) stateEl.textContent = j.failed + ' 章失败';
      else if (j.done === total) stateEl.textContent = '正在合并';
      else stateEl.textContent = stateLabels[j.state] || '';
    }
  }
  function jobMarkup(j, i, history) {
    const state = stateLabels[j.state];
    const total = j.end-j.start+1;
    const active = ['running','queued'].includes(j.state);
    const isConfirm = pendingCancelId === j.id;
    return `<article class="card soJob" data-id="${val(j.id)}">
      <div class="jobHeader"><strong>${val(j.title)}</strong>${src(j.source)}
        <span class="stateText is-${val(j.state)} ${j.state==='failed'?'error':''}">${state}</span></div>
      <div class="k">${val(j.format.toUpperCase())} · 第 ${j.start}–${j.end} 章${j.time ? ' · ' + val(j.time) : ''}</div>
      ${j.file ? '<p>'+val(j.file)+'</p>' : ''}
      ${j.error ? '<p class="error">'+val(j.error)+'</p>' : ''}
      ${j.missing?.length ? '<details class="missing"><summary>查看失败章节（'+j.missing.length+' 章）</summary><p>第 '+val(j.missing.join('、'))+' 章</p></details>' : ''}
      ${active ? (() => {
        const pct = progressPct(j.done || 0, total);
        const cls = pct <= 0 ? ' is-empty' : pct >= 99.5 ? ' is-complete' : '';
        return '<div class="progressRow"><progress class="'+cls.trim()+'" style="--pct:'+pct.toFixed(2)+'%" aria-label="下载章节" value="'+(j.done||0)+'" max="'+total+'"></progress><span class="k jobProgress">'+(j.done||0)+' / '+total+'</span></div>';
      })() : ''}
      <div class="actions">
      ${j.state === 'paused' ? `<button class="sm" data-clear="${val(j.id)}">放弃任务</button>
        <button class="sm primary" data-resume="${val(j.id)}">继续下载</button>` :
        active ? `<button class="sm ${isConfirm ? 'danger-confirm' : ''}" data-cancel="${val(j.id)}">${isConfirm ? '确认取消？' : '取消任务'}</button>` :
        (!history && j.state === 'failed' && hubBridge.platform === 'android' ? '<button class="sm primary" data-resume="'+val(j.id)+'">继续下载</button>' : '') +
        (j.state === 'partial' && j.missing?.length ? '<button class="sm primary" data-retry-missing="'+val(j.id)+'">补下缺章</button>' : '') +
        '<button class="sm" data-retry="'+i+'">重新预览</button>' +
        (j.file ? '<button class="sm '+(j.state === 'partial' ? '' : 'primary')+'" data-view>查看书库</button>' : '') +
        (history ? '<button class="sm" data-delete="'+val(j.id)+'">删除历史</button>' : '<button class="sm" data-clear="'+val(j.id)+'">移除记录</button>')}
      </div></article>`;
  }
  function bindJobsClick(el) {
    if (el.dataset.bound) return;
    el.dataset.bound = '1';
    el.addEventListener('click', e => {
      const btn = e.target.closest('button');
      if (!btn) return;
      const list = el._jobsList || [];
      const d = btn.dataset;
      if (d.goSearch !== undefined) { location.hash = '#search'; return; }
      if (d.retryMissing) { send('retryMissing', {id: d.retryMissing}); return; }
      if (d.retry !== undefined && list[d.retry]) viewBook(list[d.retry].url);
      if (d.cancel) {
        if (pendingCancelId === d.cancel) {
          clearTimeout(pendingCancelTimer);
          pendingCancelId = null;
          send('cancel',{id:d.cancel});
        } else {
          pendingCancelId = d.cancel;
          btn.textContent = '确认取消？';
          btn.classList.add('danger-confirm');
          clearTimeout(pendingCancelTimer);
          pendingCancelTimer = setTimeout(() => {
            if (pendingCancelId === d.cancel) {
              pendingCancelId = null;
              if (btn.isConnected) {
                btn.textContent = '取消任务';
                btn.classList.remove('danger-confirm');
              }
            }
          }, 3200);
        }
      }
      if (d.resume) send('resume',{id:d.resume});
      if (d.delete) confirmAction('删除这条下载历史？','deleteHistory',d.delete);
      if (d.clear) {
        const paused = list.find(j => j.id === d.clear)?.state === 'paused';
        confirmAction(paused ? '放弃这项未完成的下载？' : '移除这条任务记录？',paused ? 'cancel' : 'clear',d.clear);
      }
      if (d.view !== undefined) location.hash = '#library';
    });
  }
  function renderJobs(el, list, history) {
    el._jobsList = list;
    bindJobsClick(el);
    if (!list.length) {
      const emptyKind = history && visibleHistory().length ? 'filtered' : 'empty';
      if (el.dataset.emptyMode === emptyKind) return;
      el.dataset.emptyMode = emptyKind;
      el.innerHTML = emptyKind === 'filtered'
        ? '<p class="k">没有符合条件的记录，请更换关键词。</p>'
        : `<div class="card idle-card">
          <div class="idle-icon">${idleIcon}</div>
          <strong>暂无${mode === 'classic' ? '经典公版' : '其他小说'}的下载${history ? '历史' : '任务'}</strong>
          <p>${history ? '完成的下载记录会自动保留在这里，方便重新预览或定位。' : '在搜索页选择书源并预览目录后，可将章节加入下载队列。'}</p>
          <button type="button" class="sm primary" data-go-search>去搜索小说</button>
        </div>`;
      return;
    }
    if (el.dataset.emptyMode) {
      delete el.dataset.emptyMode;
      el.replaceChildren();
    }
    const existing = new Map();
    const openMissing = new Set();
    for (const node of [...el.children]) {
      if (!node.dataset?.id) { node.remove(); continue; }
      existing.set(node.dataset.id, node);
      if (node.querySelector('details.missing[open]')) openMissing.add(node.dataset.id);
    }
    const kept = new Set();
    list.forEach((j, i) => {
      kept.add(j.id);
      const sig = jobSignature(j, history);
      let card = existing.get(j.id);
      if (!card || card.dataset.sig !== sig) {
        const temp = document.createElement('div');
        temp.innerHTML = jobMarkup(j, i, history);
        const next = temp.firstElementChild;
        next.dataset.sig = sig;
        if (openMissing.has(j.id)) next.querySelector('details.missing')?.setAttribute('open', '');
        if (card) card.replaceWith(next);
        card = next;
      } else {
        const retryBtn = card.querySelector('button[data-retry]');
        if (retryBtn) retryBtn.dataset.retry = String(i);
      }
      if (['running','queued'].includes(j.state)) updateActiveCard(card, j);
      const at = el.children[i];
      if (at !== card) el.insertBefore(card, at || null);
    });
    for (const [id, node] of existing) {
      if (!kept.has(id)) node.remove();
    }
  }
  hubBridge.onMessage(message => {
    const {type,data,seq:reply} = message;
    if (!type || (reply && reply !== seq)) return;
    if (type === 'notice') { notify(data); return; }
    if (type === 'error') {
      if (busy) search.finish(!!results.length);
      busy = false; goLabel();
      if (dialog.open) { form.hidden = true; $('#otherDetails').innerHTML = `<div class="detailError">${val(data)}</div>`; }
      else if (other && location.hash === '#search') hint(data, 'error');
      else notify(data);
    }
    if (type === 'results') {
      if (data.catalog && data.catalog !== mode) return;
      rejected += data.rejected || 0;
      skipped += data.skipped || 0;
      if (data.issue) {
        const issues = $('#sourceIssues');
        const li = document.createElement('li');
        li.textContent = data.source + '：' + data.issue;
        issues.querySelector('ul').append(li);
        issues.querySelector('summary').textContent = issues.querySelectorAll('li').length + ' 个书源请求异常';
        issues.hidden = false;
      }
      const previous = results.length;
      for (const item of data.items) {
        if (seenUrls.has(item.url)) continue;
        seenUrls.add(item.url);
        results.push({...item, index:results.length});
        if (![...filter.options].some(o => o.value === item.sourceName)) filter.add(new Option(item.sourceName,item.sourceName));
      }
      hint(`正在检查目录，已完成 ${data.checked} / ${data.total} 个书源，${results.length} 个版本可预览`, busy ? 'loading' : '');
      if (results.length !== previous) {
        $('#otherResults').hidden = false;
        showResults();
      }
    }
    if (type === 'searched') {
      busy = false; goLabel();
      const summary = results.length ? `已查询 ${data} 个书源，${results.length} 个版本可预览` +
        (rejected ? `，已隐藏 ${rejected} 个无法预览的版本` : '') :
        rejected || skipped ? '已检测的版本均无法预览，请稍后重试。' :
        '没有找到匹配结果。请尝试完整书名，部分书源可能暂时无法访问。';
      hint(summary + (skipped ? `（${skipped} 个版本未完成检测，可缩小搜索范围后重试）` : ''), results.length ? '' : 'error');
      search.finish(!!results.length);
    }
    if (type === 'preview') {
      preview = data;
      $('#otherDetails').innerHTML = `<h3>${val(data.title)}</h3>
        <div class="detailMeta"><span>${val(data.author || '未知作者')}</span>${src(data.source)}<span>共 ${data.count} 章</span></div>
        ${data.intro ? `<p class="intro">${val(data.intro.slice(0,220))}</p>` : ''}
        <details><summary>目录预览（前 ${data.titles.length} 章）</summary>
        <ol>${data.titles.map(t => '<li>'+val(t)+'</li>').join('')}</ol></details>
        ${data.latest?.length ? '<h4>最新章节</h4><ol start="'+(data.count-data.latest.length+1)+'">'+
          data.latest.map(t => '<li>'+val(t)+'</li>').join('')+'</ol>' : ''}`;
      form.hidden = false;
      $('#skipFailed').checked = false;
      $('#outFormat').value = current.format || 'epub';
      allChapters();
    }
    if (type === 'queued') { dialog.close(); location.hash = '#jobs'; }
    if (type === 'state') {
      current = data;
      page.querySelectorAll('.otherPath').forEach(el => el.textContent = data.folder);
      $('#otherFormat').value = data.format;
      if ($('#otherToSimplified')) $('#otherToSimplified').checked = !!data.toSimplified;
      $('#pickOther').disabled = data.busy;
      $('#pickOther').title = data.busy ? '任务完成后可以更改目录' : '';
      const jobs = visibleJobs();
      const hist = visibleHistory();
      const otherActive = data.jobs.filter(j => catalogOf(j) === 'other' && ['running','queued','paused'].includes(j.state)).length;
      const classicActive = data.jobs.filter(j => catalogOf(j) === 'classic' && ['running','queued','paused'].includes(j.state)).length;
      $('#otherCount').textContent = otherActive || '';
      $('#classicCount').textContent = classicActive || '';
      renderJobs($('#otherJobs'),jobs,false);
      const paused = jobs.filter(j => j.state === 'paused').length;
      $('#pausedHint').hidden = !paused;
      $('#pausedHint').textContent = '上次有 ' + paused + ' 项下载未完成。点击继续下载可复用已缓存章节。';
      $('#clearDone').disabled = !jobs.some(j => j.state === 'done');
      $('#clearHistory').disabled = !hist.length;
      historyDirty = true;
      if (other && location.hash === '#history') showHistory();
      syncSources();
    }
    if (type === 'progress') {
      const job = current.jobs?.find(j => j.id === data.id);
      if (!job) return;
      job.done = data.done;
      job.failed = data.failed;
      const card = [...$('#otherJobs').children].find(el => el.dataset?.id === data.id);
      if (!card) return;
      updateActiveCard(card, job);
    }
    if (type === 'library') { files = data; showFiles(); }
    if (type === 'sources') showSources(data);
    if (type === 'classicSources') showClassicSources(data);
    if (type === 'probeResult') probeResult(data, 'other');
    if (type === 'classicProbeResult') probeResult(data, 'classic');
    if (type === 'probeDone') {
      if (mode !== 'other') return;
      $('#probeSources').disabled = false;
      $('#probeSources').textContent = '重新测活';
      $('#probeStatus').textContent = '检测完成，' + reachable + ' / ' + sourceList.length + ' 个首页可访问。';
    }
    if (type === 'classicProbeDone') {
      if (mode !== 'classic') return;
      $('#probeSources').disabled = false;
      $('#probeSources').textContent = '重新测活';
      $('#probeStatus').textContent = '检测完成，' + reachable + ' / ' + classicSourceList.length + ' 个公版接口可访问。';
    }
  });
  new MutationObserver(() => {
    $('#tomatoCount').textContent = document.querySelectorAll('#jobsBody .state-running,#jobsBody .state-queued').length || '';
  }).observe($('#jobsBody'),{childList:true});
  send('state');
  send('sources');
  send('classicSources');
  choose('tomato');
});
