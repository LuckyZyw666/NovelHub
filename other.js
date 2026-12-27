document.addEventListener('DOMContentLoaded', () => {
  const $ = s => document.querySelector(s);
  const send = (action, body = {}) => chrome.webview.postMessage('so:' + JSON.stringify({action, ...body}));
  const main = $('.main-content');
  const sourceBar = document.createElement('div');
  sourceBar.id = 'sourceBar';
  sourceBar.innerHTML = `
    <div id="sources" role="group" aria-label="选择小说来源">
      <button id="tomato" aria-pressed="true">
        <svg width="21" height="21" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
         <path d="M12 8.3C8 4 1.8 7.4 2 13.5 2.2 19.3 7 22 12 22s9.8-2.7 10-8.5C22.2 7.4 16 4 12 8.3Z"/>
         <path d="M12 7C10 4 6 5 5 3c3-.6 5 .1 6 1 0-2 1-3 3-3l-1 3c2-1 4-1 6-1-1 2-5 1-7 4Z"/></svg>番茄小说<span id="tomatoCount"></span>
      </button>
      <button id="others" aria-pressed="false">
        <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linejoin="round" aria-hidden="true">
         <path d="M3 4h5v16H3zm5 0h5v16H8zm6 2 4-1 4 14-4 1zM3 8h5m0 8h5"/></svg>其他小说<span id="otherCount"></span>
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
      <div id="otherResults" hidden>
        <div class="resultHead"><strong>搜索结果</strong><select id="filterSource" aria-label="筛选书源"></select></div>
        <div class="table-wrap"><table class="table">
          <thead><tr><th>书名</th><th>作者</th><th>书源</th><th>操作</th></tr></thead><tbody></tbody>
        </table></div>
      </div>
    </section>
    <section data-page="jobs"><h2>下载任务</h2><div id="otherJobs"></div></section>
    <section data-page="library">
      <h2>下载库 <button id="reloadOther">刷新</button></h2><p class="otherPath k"></p>
      <div class="table-wrap"><table class="table"><thead><tr><th>文件名</th><th>大小</th><th>修改时间</th><th>操作</th></tr></thead>
        <tbody id="otherFiles"></tbody></table></div>
    </section>
    <section data-page="history"><h2>下载历史</h2><div id="otherHistory"></div></section>
    <section data-page="status">
      <h2>运行状态</h2>
      <div class="card"><div class="row"><span class="k">下载核心</span>
        <a href="https://github.com/freeok/so-novel" target="_blank" rel="noopener" class="link-primary">so-novel v1.12.1</a>
      </div><div class="row"><span class="k">保存目录</span><span class="otherPath"></span></div>
      <div class="row"><span class="k">内置书源</span><span id="sourceTotal"></span></div>
      <div id="sourceNames"></div><p class="k">书源由 so-novel 提供，实际可用性取决于各站点的访问情况。</p></div>
    </section>
    <section data-page="config"><h2>配置</h2>
      <div class="card">
        <div class="config-field"><label for="otherFormat" class="field-label">默认格式</label><select id="otherFormat">
          <option value="epub">EPUB</option><option value="txt">TXT</option><option value="pdf">PDF</option></select></div>
        <div class="config-field"><span class="field-label">保存路径</span><span class="otherPath"></span><button id="pickOther">选择文件夹</button></div>
        <p class="k">更改后自动保存，只影响其他小说的新任务。已下载的文件保留在原位置。</p>
      </div>
    </section>
    <dialog id="otherDialog" aria-labelledby="detailHeading">
      <div class="dialogTitle"><h3 id="detailHeading">书籍详情</h3><button aria-label="关闭" id="hidePreview">×</button></div>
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
  let other = false, current = {}, seq = 0, busy = false, preview, keyword = '';
  const results = [], seenUrls = new Set();
  const val = text => esc(String(text ?? ''));
  const src = text => '<span class="sourceTag">' + val(text) + '</span>';
  const hint = (text, mode = '') => {
    const el = $('.otherHint');
    el.textContent = text;
    el.classList.toggle('is-loading', mode === 'loading');
    el.classList.toggle('is-error', mode === 'error');
  };
  const idleIcon = `<svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
    <path d="M4 19.5v-15A2.5 2.5 0 0 1 6.5 2H20v20H6.5a2.5 2.5 0 0 1 0-5H20"/></svg>`;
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
  function switchPage() {
    if (!other) return;
    let key = location.hash.slice(1);
    if (!['search','jobs','history','library','config','status'].includes(key)) {
      location.hash = '#search'; return;
    }
    for (const s of page.querySelectorAll('[data-page]')) s.hidden = s.dataset.page !== key;
    if (key === 'library') send('library');
    if (key === 'search') q.focus();
  }
  const choose = useOther => {
    other = useOther;
    document.body.classList.toggle('other',other);
    $('#tomato').setAttribute('aria-pressed',!other);
    $('#others').setAttribute('aria-pressed',other);
    open.onclick = () => other ? send('folder') : chrome.webview.postMessage('books');
    if (other) { send('state'); switchPage(); }
    else if (location.hash === '#search') $('#q').focus();
  };
  $('#tomato').onclick = () => choose(false);
  $('#others').onclick = () => choose(true);
  window.addEventListener('hashchange',switchPage);
  const search = setupSearch(page.querySelector('[data-page="search"]'), () => {
    resetLookup();
    results.length = 0;
    seenUrls.clear();
    $('#otherResults tbody').replaceChildren();
    $('#otherResults').hidden = true;
  });
  $('#reloadOther').onclick = () => send('library');
  $('#pickOther').onclick = () => send('pick');
  $('#otherFormat').onchange = e => send('format',{format:e.target.value});
  for (const field of page.querySelectorAll('select, input[type=number]')) {
    field.name = field.id;
    field.autocomplete = 'off';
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
    // Preserve the selected book when another source inserts rows above it.
    const focused = document.activeElement?.dataset.preview;
    const items = results.filter(r => !filter.value || r.sourceName === filter.value)
      .sort((a,b) => score(a)-score(b) || a.bookName.length-b.bookName.length);
    $('#otherResults tbody').innerHTML = items.map(r =>
      `<tr><td>${val(r.bookName)}</td><td>${val(r.author?.replace(/^作者[:：]\s*/,'') || '未知')}</td><td>${src(r.sourceName)}</td>
        <td><button class="sm primary" data-preview="${r.index}">预览下载</button></td></tr>`).join('');
    if (focused !== undefined) $('#otherResults [data-preview="' + focused + '"]')?.focus();
  }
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
    const row = btn && results[btn.dataset.preview];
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
    results.length = 0;
    seenUrls.clear();
    keyword = query.toLowerCase();
    filter.replaceChildren(new Option('全部书源',''));
    $('#otherResults').hidden = true;
    search.start(query);
    busy = true; goLabel();
    hint('正在从多个书源搜索…', 'loading');
    send('search',{query,seq:++seq});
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
      skipFailed:$('#skipFailed').checked,seq});
  };
  let pendingCancelId = null, pendingCancelTimer = null;
  function renderJobs(el, list, history) {
    const emptyMarkup = `<div class="card idle-card">
      <div class="idle-icon">${idleIcon}</div>
      <strong>暂无其他小说的下载${history ? '历史' : '任务'}</strong>
      <p>${history ? '完成的下载记录会自动保留在这里，方便重新预览或定位。' : '在搜索页选择书源并预览目录后，可将章节加入下载队列。'}</p>
      <button type="button" class="sm primary" data-go-search>去搜索小说</button>
    </div>`;
    el.innerHTML = list.map((j,i) => {
      const state = {running:'下载中',queued:'排队中',done:'已完成',partial:'已导出，存在缺章',failed:'失败',cancelled:'已取消'}[j.state];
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
        ${active ? '<div class="progressRow"><progress aria-label="下载章节" value="'+j.done+'" max="'+total+'"></progress><span class="k jobProgress">'+j.done+' / '+total+'</span></div>' : ''}
        <div class="actions">
        ${active ? `<button class="sm ${isConfirm ? 'danger-confirm' : ''}" data-cancel="${val(j.id)}">${isConfirm ? '确认取消？' : '取消任务'}</button>` :
          '<button class="sm" data-retry="'+i+'">重新预览</button>' +
          (j.file ? '<button class="sm primary" data-view>查看书库</button>' : '') +
          (history ? '' : '<button class="sm" data-clear="'+val(j.id)+'">移除记录</button>')}
        </div></article>`;
    }).join('') || emptyMarkup;
    el.onclick = e => {
      const btn = e.target.closest('button');
      if (!btn) return;
      const d = btn.dataset;
      if (d.goSearch !== undefined) { location.hash = '#search'; return; }
      if (d.retry !== undefined) viewBook(list[d.retry].url);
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
      if (d.clear) send('clear',{id:d.clear});
      if (d.view !== undefined) location.hash = '#library';
    };
  }
  chrome.webview.addEventListener('message', e => {
    const {type,data,seq:reply} = e.data;
    if (!type || (reply && reply !== seq)) return;
    if (type === 'error') {
      if (busy) search.finish(!!results.length);
      busy = false; goLabel();
      if (dialog.open) { form.hidden = true; $('#otherDetails').innerHTML = `<div class="detailError">${val(data)}</div>`; }
      else if (other && location.hash === '#search') hint(data, 'error');
      else notify(data);
    }
    if (type === 'results') {
      for (const item of data.items) {
        if (seenUrls.has(item.url)) continue;
        seenUrls.add(item.url);
        results.push({...item, index:results.length});
        if (![...filter.options].some(o => o.value === item.sourceName)) filter.add(new Option(item.sourceName,item.sourceName));
      }
      hint(`已查询 ${data.checked} / ${data.total} 个书源，找到 ${results.length} 条结果`, busy ? 'loading' : '');
      $('#otherResults').hidden = !results.length;
      showResults();
    }
    if (type === 'searched') {
      busy = false; goLabel();
      hint(results.length ? `已查询 ${data} 个书源，找到 ${results.length} 条结果` : '没有找到匹配结果。请尝试完整书名，部分书源可能暂时无法访问。', results.length ? '' : 'error');
      search.finish(!!results.length);
    }
    if (type === 'preview') {
      preview = data;
      $('#otherDetails').innerHTML = `<h3>${val(data.title)}</h3>
        <div class="detailMeta"><span>${val(data.author || '未知作者')}</span>${src(data.source)}<span>共 ${data.count} 章</span></div>
        ${data.intro ? `<p class="intro">${val(data.intro.slice(0,220))}</p>` : ''}
        <details><summary>目录预览（前 ${data.titles.length} 章）</summary>
        <ol>${data.titles.map(t => '<li>'+val(t)+'</li>').join('')}</ol></details>`;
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
      $('#pickOther').disabled = data.busy;
      $('#pickOther').title = data.busy ? '任务完成后可以更改目录' : '';
      const n = data.jobs.filter(j => ['running','queued'].includes(j.state)).length;
      $('#otherCount').textContent = n || '';
      renderJobs($('#otherJobs'),data.jobs,false);
      renderJobs($('#otherHistory'),data.history,true);
    }
    if (type === 'progress') {
      const job = current.jobs?.find(j => j.id === data.id);
      if (!job) return;
      job.done = data.done;
      job.failed = data.failed;
      const card = $('#otherJobs [data-id="'+data.id+'"]');
      if (!card) return;
      const total = job.end-job.start+1;
      card.querySelector('progress').value = job.done;
      card.querySelector('.jobProgress').textContent = job.done+' / '+total;
      if (job.failed) card.querySelector('.stateText').textContent = job.failed+' 章失败';
      else if (job.done === total) card.querySelector('.stateText').textContent = '正在合并';
    }
    if (type === 'library') {
      $('#otherFiles').innerHTML = data.map((f,i) => `<tr><td>${val(f.name)}</td><td>${fmtBytes(f.bytes)}</td>
         <td>${val(f.time)}</td><td><button class="sm" data-file="${i}">定位文件</button></td></tr>`).join('') ||
         '<tr class="empty-row"><td colspan="4">暂无已下载的书籍</td></tr>';
      $('#otherFiles').onclick = event => {
        const btn = event.target.closest('button[data-file]');
        const file = btn && data[btn.dataset.file];
        if (file) send('locate',{query:file.name});
      };
    }
    if (type === 'sources') {
      $('#sourceTotal').textContent = data.length + ' 个';
      $('#sourceNames').innerHTML = data.map(item => '<span class="sourceTag" title="'+val(item.url)+'">'+val(item.name)+'</span>').join(' ');
    }
  });
  new MutationObserver(() => {
    $('#tomatoCount').textContent = document.querySelectorAll('#jobsBody .state-running,#jobsBody .state-queued').length || '';
  }).observe($('#jobsBody'),{childList:true});
  send('state');
  send('sources');
  choose(false);
});
