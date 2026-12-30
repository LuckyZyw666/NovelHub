/* Both search pages keep their own query, results and in-memory history. */
function setupSearch(section, resetResults) {
  const other = section.closest('#otherPage') !== null;
  const form = section.querySelector('form');
  const input = form.querySelector('input');
  const submit = form.querySelector('button');
  const heading = section.querySelector('h2');
  const card = form.parentElement;
  const hint = form.nextElementSibling;
  const shelf = document.createElement('div');
  shelf.className = 'book-shelf';
  card.after(shelf);
  card.classList.add('search-banner');
  card.prepend(heading);
  card.after(hint);
  hint.setAttribute('role', 'status');
  hint.setAttribute('aria-live', 'polite');
  const setResultsMode = active => {
    shelf.hidden = active;
    card.classList.toggle('compact', active);
    heading.textContent = active ? '搜索小说' : '想读哪本书？';
  };
  setResultsMode(false);
  const help = document.createElement('p');
  help.textContent = other ? '按书名或作者查找，比较不同书源的版本。' : '按书名搜索，也可以粘贴番茄分享链接直达详情。';
  heading.after(help);
  input.name = other ? 'otherQuery' : 'q';
  input.placeholder = other ? '输入书名、作者或书籍链接…' : '输入书名、书籍 ID 或分享链接…';
  input.setAttribute('aria-keyshortcuts', 'Control+k');
  input.required = true;
  input.spellcheck = false;
  form.setAttribute('role','search');
  form.prepend(document.querySelector('.nav a[href="#search"] svg').cloneNode(true));
  submit.innerHTML = '<span>搜索</span>';
  submit.insertAdjacentHTML('beforebegin', `
    <kbd>Ctrl K</kbd>
    <button type="button" class="clear-query" aria-label="清空搜索" title="清空搜索" hidden>
      <svg viewBox="0 0 24 24" width="17" height="17" fill="none" stroke="currentColor" stroke-width="1.65" stroke-linecap="round" aria-hidden="true"><path d="M6.5 6.5l11 11M17.5 6.5l-11 11"/></svg>
    </button>`);
  const clear = form.querySelector('.clear-query');
  const syncInput = () => {
    clear.hidden = !input.value && !shelf.hidden;
    form.querySelector('kbd').hidden = !clear.hidden;
    input.setCustomValidity(input.value && !input.value.trim() ? '请输入书名或书籍链接' : '');
  };
  input.addEventListener('input', syncInput);
  clear.onclick = () => {
    resetResults();
    hint.textContent = '';
    input.value = '';
    setResultsMode(false);
    input.dispatchEvent(new Event('input'));
    input.focus();
  };

  const classics = [
    ['西游记','吴承恩'], ['红楼梦','曹雪芹'], ['三国演义','罗贯中'],
    ['水浒传','施耐庵'], ['聊斋志异','蒲松龄'], ['山海经','佚名']
  ];
  const link = other ? '<a id="showSources" href="#status">查看支持的书源</a>' : '<a href="#library">浏览下载库</a>';
  shelf.innerHTML = `
    <div class="recent" hidden><span>最近搜索</span><div role="status"></div><button type="button" aria-label="清空最近搜索">清空</button></div>
    <div class="shelf-heading">
      <h3><svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.65" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
        <path d="M12 6.8C9.8 5.1 6.7 4.5 3.5 5.3v12.8c3.2-.8 6.3-.2 8.5 1.5 2.2-1.7 5.3-2.3 8.5-1.5V5.3c-3.2-.8-6.3-.2-8.5 1.5Z"/><path d="M12 6.8v12.8"/></svg>经典名著</h3>
      ${link}
    </div>
    <div class="classics">${classics.map(([title,author]) => `
      <button type="button" data-query="${title}" title="搜索《${title}》" aria-label="搜索《${title}》，${author}">
        <span class="cover" aria-hidden="true">${title}</span>
        <strong>${title}</strong><span class="author">${author}</span>
      </button>`).join('')}
    </div>`;
  const recent = shelf.querySelector('.recent');
  let queries = [];
  const showRecent = () => {
    recent.hidden = !queries.length;
    recent.querySelector('div').replaceChildren(...queries.map(query => {
      const b = document.createElement('button');
      b.type = 'button';
      b.dataset.query = b.textContent = query;
      b.title = '搜索“' + query + '”';
      return b;
    }));
  };
  const historyAction = recent.querySelector('button');
  let undoTimer;
  historyAction.onclick = () => {
    if (!queries.length) return;
    if (!undoTimer) {
      undoTimer = setTimeout(() => {
        if (document.activeElement === historyAction) input.focus();
        queries = [];
        showRecent();
        resetAction();
      }, 6000);
      recent.querySelector('div').textContent = '已清空';
      historyAction.textContent = '撤销';
      historyAction.setAttribute('aria-label','撤销清空最近搜索');
    } else {
      resetAction();
      showRecent();
    }
  };
  function resetAction() {
    clearTimeout(undoTimer);
    undoTimer = null;
    historyAction.textContent = '清空';
    historyAction.setAttribute('aria-label','清空最近搜索');
  }
  shelf.addEventListener('click', e => {
    const b = e.target.closest('[data-query]');
    if (!b) return;
    input.value = b.dataset.query;
    input.dispatchEvent(new Event('input'));
    input.focus();
    form.requestSubmit(submit);
  });
  return {
    start(query) {
      if (undoTimer) {
        queries = [];
        resetAction();
        showRecent();
      }
      if (query.length <= 40 && !/https?:|www\.|[/?#]/i.test(query)) {
        queries = [query, ...queries.filter(q => q !== query)].slice(0, 4);
        showRecent();
      }
      setResultsMode(true);
      syncInput();
    },
    finish(hasResults) {
      setResultsMode(hasResults);
      syncInput();
    },
    clear
  };
}

document.addEventListener('DOMContentLoaded', () => {
  const $ = s => document.querySelector(s);
  const send = hubBridge.post;
  const android = hubBridge.platform === 'android';
  document.body.classList.toggle('is-android', android);
  const button = (id, label, cmd) => {
    const b = document.createElement('button');
    b.type = 'button';
    b.id = id;
    b.textContent = label;
    b.onclick = () => send(cmd);
    return b;
  };
  const style = document.createElement('style');
  style.textContent = `/*STYLES*/`;
  document.head.append(style);
  // The core may leave the theme unset until the first manual toggle.
  const root = document.documentElement;
  if (!root.dataset.theme) {
    root.dataset.theme = matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
  }
  const brandMark = `<svg width="36" height="36" viewBox="0 0 40 40" aria-hidden="true">
    <path d="M5 10.5c5.8 0 11 2.2 14.2 6.2V34c-3.2-3.4-8.4-5-14.2-5a2 2 0 0 1-2-2V12.5a2 2 0 0 1 2-2Z"/>
    <path d="M35 10.5c-5.8 0-11 2.2-14.2 6.2V34c3.2-3.4 8.4-5 14.2-5a2 2 0 0 0 2-2V12.5a2 2 0 0 0-2-2Z"/>
    <path d="M9.5 4.8c4.3.7 8 2.9 10.5 6.4 2.5-3.5 6.2-5.7 10.5-6.4v4.4c-4.2.9-7.8 3.2-10.5 6.8-2.7-3.6-6.3-5.9-10.5-6.8Z"/></svg>`;
  $('.brand').innerHTML = `${brandMark}
    <h1 class="brand-meta"><span class="brand-title" translate="no">NovelHub</span><span class="brand-sub">小说下载器</span></h1>`;
  const skip = document.createElement('a');
  skip.href = '#main';
  skip.className = 'skip-link';
  skip.textContent = '跳到主内容';
  const main = $('.main-content');
  main.id = 'main';
  main.tabIndex = -1;
  skip.onclick = event => { event.preventDefault(); main.focus(); };
  document.body.prepend(skip);
  const iconSvg = (body, size = 18) => `<svg width="${size}" height="${size}" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.65" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${body}</svg>`;
  const navIcons = {
    search: '<circle cx="10.8" cy="10.8" r="6.8"/><path d="m16 16 4.2 4.2"/>',
    jobs: '<path d="M12 3.8v10.7m0 0-4-4m4 4 4-4"/><path d="M4.5 15.8v2.2a2.2 2.2 0 0 0 2.2 2.2h10.6a2.2 2.2 0 0 0 2.2-2.2v-2.2"/>',
    library: '<path d="M3.8 7.6A2.2 2.2 0 0 1 6 5.4h4.1l1.9 2.2H18a2.2 2.2 0 0 1 2.2 2.2v7.6A2.2 2.2 0 0 1 18 19.6H6a2.2 2.2 0 0 1-2.2-2.2Z"/><path d="M3.8 10.6h16.4" opacity=".42"/>',
    history: '<path d="M4.8 12a7.2 7.2 0 1 0 2.1-5.1L4.2 9.4"/><path d="M4.2 5.2v4.2h4.2"/><path d="M12 8.2V12l2.6 1.8"/>',
    updates: '<path d="M19.2 10.2A7.4 7.4 0 0 0 6.8 6.8L4.6 9"/><path d="M4.6 5.1V9h3.9"/><path d="M4.8 13.8a7.4 7.4 0 0 0 12.4 3.4l2.2-2.2"/><path d="M19.4 18.9V15h-3.9"/>',
    status: '<path d="M3.5 12h3.4l2.3-5.8 4.4 11.6 2.5-5.8h4.4"/>',
    config: '<circle cx="12" cy="12" r="2.9"/><path d="M19.4 12a7.4 7.4 0 0 0-.1-1.3l2-1.4-1.8-3.1-2.3.8a7.7 7.7 0 0 0-2.2-1.3l-.4-2.4h-3.6l-.4 2.4a7.7 7.7 0 0 0-2.2 1.3l-2.3-.8-1.8 3.1 2 1.4a7.4 7.4 0 0 0 0 2.6l-2 1.4 1.8 3.1 2.3-.8a7.7 7.7 0 0 0 2.2 1.3l.4 2.4h3.6l.4-2.4a7.7 7.7 0 0 0 2.2-1.3l2.3.8 1.8-3.1-2-1.4c.1-.4.1-.9.1-1.3Z"/>'
  };
  const glassIcons = {
    frosted: '<rect x="3.5" y="4.5" width="17" height="15" rx="4" fill="currentColor" fill-opacity=".22"/><path d="M8.2 14.5 14.5 8.2m-1.8 6.8 3.6-3.6" opacity=".62"/>',
    airy: '<rect x="3.5" y="5.5" width="16" height="14.5" rx="4" fill="currentColor" fill-opacity=".06"/><path d="M7.6 14.2 13.4 8.4m-1.4 6.6 3.4-3.4" opacity=".52"/><path d="M18.2 2.8v3.6m-1.8-1.8h3.6"/>'
  };
  const themeIcons = {
    sun: '<circle cx="12" cy="12" r="3.9" fill="currentColor" fill-opacity=".14"/><path d="M12 3.2v2m0 13.6v2M3.2 12h2m13.6 0h2m-15-6.2 1.4 1.4m9.6 9.6 1.4 1.4m0-12.4-1.4 1.4m-9.6 9.6-1.4 1.4"/>',
    moon: '<path d="M19.8 14.3A7.6 7.6 0 0 1 9.7 4.2a7.9 7.9 0 1 0 10.1 10.1Z" fill="currentColor" fill-opacity=".12"/><circle cx="17.8" cy="6.2" r=".9" fill="currentColor" stroke="none"/>'
  };
  const syncThemeIcon = () => {
    const icon = $('#themeIcon');
    if (!icon) return;
    const isDark = root.dataset.theme === 'dark';
    icon.setAttribute('stroke-width', '1.65');
    icon.setAttribute('stroke-linecap', 'round');
    icon.setAttribute('stroke-linejoin', 'round');
    const desired = isDark ? themeIcons.sun : themeIcons.moon;
    icon.dataset.hubIcon = isDark ? 'sun' : 'moon';
    icon.innerHTML = desired;
  };
  const glassBtn = document.createElement('button');
  glassBtn.type = 'button';
  glassBtn.id = 'glassToggle';
  glassBtn.className = 'theme-toggle';
  glassBtn.innerHTML = `<span id="glassIconWrap" aria-hidden="true"></span><span id="glassLabel"></span><span class="glass-state" aria-hidden="true"></span>`;
  const readGlass = () => {
    try { return localStorage.getItem('tnd.glass') === 'airy' ? 'airy' : 'frosted'; } catch { return 'frosted'; }
  };
  const applyGlass = mode => {
    const airy = mode === 'airy';
    root.dataset.glass = mode;
    glassBtn.setAttribute('aria-pressed', String(airy));
    const nextHint = airy ? '通透玻璃已开启，点击切换为凝练磨砂' : '通透玻璃已关闭（当前凝练磨砂），点击开启';
    glassBtn.title = nextHint;
    glassBtn.setAttribute('aria-label', nextHint);
    glassBtn.querySelector('#glassLabel').textContent = '通透玻璃';
    const wrap = glassBtn.querySelector('#glassIconWrap');
    wrap.innerHTML = iconSvg(glassIcons[mode]);
    wrap.style.display = 'inline-flex';
  };
  glassBtn.onclick = () => {
    const next = root.dataset.glass === 'airy' ? 'frosted' : 'airy';
    try { localStorage.setItem('tnd.glass', next); } catch {}
    applyGlass(next);
    // The local server uses a new port on restart, so the host also saves this preference.
    send('glass:' + next);
  };
  $('#themeToggle').before(glassBtn);
  applyGlass(readGlass());
  syncThemeIcon();
  new MutationObserver(syncThemeIcon).observe(root, {attributes: true, attributeFilter: ['data-theme']});
  for (const icon of document.querySelectorAll('.sidebar svg')) icon.setAttribute('aria-hidden','true');
  $('#themeToggle').setAttribute('aria-labelledby','themeLabel');
  const nav = $('.nav');
  nav.id = 'navigation';
  nav.setAttribute('aria-label','主导航');
  nav.insertAdjacentHTML('beforebegin', `<button type="button" id="navToggle" aria-controls="navigation" aria-expanded="false">
    ${iconSvg('<path d="M4.2 6.5h15.6M4.2 12h15.6M4.2 17.5h10.8"/>', 20)}
    菜单</button>`);
  const menu = $('#navToggle');
  const closeMenu = () => menu.setAttribute('aria-expanded','false');
  menu.onclick = () => menu.setAttribute('aria-expanded', menu.getAttribute('aria-expanded') !== 'true');
  nav.addEventListener('click', e => {
    if (!e.target.closest('a') || menu.getAttribute('aria-expanded') !== 'true') return;
    closeMenu();
    menu.focus();
  });
  document.addEventListener('keydown', e => {
    if (e.key === 'Escape' && menu.getAttribute('aria-expanded') === 'true') {
      closeMenu();
      menu.focus();
    }
  });
  for (const type of ['focusin', 'pointerdown']) {
    document.addEventListener(type, e => {
      if (!nav.contains(e.target) && !menu.contains(e.target)) closeMenu();
    });
  }
  matchMedia('(max-width: 768px)').addEventListener('change', closeMenu);
  for (const [key, label] of Object.entries({
    search:'搜索小说', jobs:'下载任务', library:'下载库', history:'下载历史',
    updates:'书籍更新', status:'运行状态', config:'配置'
  })) {
    const link = $('.nav a[href="#' + key + '"]');
    if (navIcons[key]) link.querySelector('svg')?.replaceWith(Object.assign(document.createElement('span'), {innerHTML: iconSvg(navIcons[key])}).firstElementChild);
    link.lastChild.textContent = label;
    nav.append(link);
  }
  const syncNavCurrent = () => {
    const current = location.hash || '#search';
    for (const link of nav.querySelectorAll('a')) {
      if (link.getAttribute('href') === current) link.setAttribute('aria-current', 'page');
      else link.removeAttribute('aria-current');
    }
  };
  syncNavCurrent();
  // Both versions of the free notice should link to the desktop project.
  for (const link of document.querySelectorAll('.free-notice a')) {
    link.href = 'https://github.com/LuckyZyw666/NovelHub';
  }
  const freeNotice = $('.sidebar-footer .free-notice');
  if (freeNotice) {
    const repoLink = freeNotice.querySelector('a');
    if (repoLink) {
      freeNotice.innerHTML = '完全免费 · ';
      freeNotice.append(repoLink);
      freeNotice.append(document.createElement('br'));
      freeNotice.append('如遇收费渠道请勿受骗');
    }
  }
  const open = button('openBooks','打开书库','books');
  open.insertAdjacentHTML('afterbegin', iconSvg('<path d="M3.8 18V6.8a2.2 2.2 0 0 1 2.2-2.2h3.9l1.9 2.2H18a2 2 0 0 1 2 2V11"/><path d="M3.8 18.2 6.1 12a1.8 1.8 0 0 1 1.7-1.2h12.6a1.1 1.1 0 0 1 1 1.5l-1.9 5.3a2 2 0 0 1-1.9 1.4H5.4a1.6 1.6 0 0 1-1.6-1.8Z"/>', 16));
  $('.main-content').prepend(open);
  $('#updates h2').textContent = '书籍更新';
  $('#status h2').textContent = '运行状态';
  $('#search th:nth-child(3)').textContent = '书籍 ID';
  $('#q').setAttribute('aria-label','搜索番茄小说，可输入书名、书籍 ID 或分享链接');
  $('#q').removeAttribute('title');
  $('#previewCover').width = 120;
  $('#previewCover').height = 160;
  $('#cfgRaw').setAttribute('aria-label','YAML 配置');
  $('#cfgRaw').placeholder = '加载中…';
  $('#historyKeyword').placeholder = '按书名、作者或 ID 筛选…';
  for (const field of document.querySelectorAll('input, textarea, select')) {
    if (!field.name && field.id) field.name = field.id;
    if (!field.autocomplete) field.autocomplete = 'off';
  }
  for (const msg of document.querySelectorAll('#configMsg, #cfgRawMsg, #cfgFullMsg, #appUpdateHint, #previewRangeHint')) {
    msg.setAttribute('role', 'status');
  }
  const submit = $('#searchForm button');
  const table = $('#search .table-wrap');
  table.hidden = true;
  const search = setupSearch($('#search'), () => {
    table.hidden = true;
    $('#searchResults').replaceChildren();
  });
  $('#q').addEventListener('input', e => {
    submit.querySelector('span').textContent = parseBookId(e.target.value.trim()) ? '查看详情' : '搜索';
  });
  document.addEventListener('keydown', e => {
    if (!e.ctrlKey || e.altKey || e.shiftKey || e.key.toLowerCase() !== 'k') return;
    if ($('dialog[open], .modal:not(.hidden)')) return;
    e.preventDefault();
    location.hash = '#search';
    const field = $(document.body.classList.contains('other') ? '#otherQuery' : '#q');
    field.focus();
    field.select();
  });
  // The bundled web form reports a task immediately for pasted IDs even
  // though the preview must still be confirmed. Let confirmPreview own that.
  $('#searchForm').addEventListener('submit', async event => {
    event.preventDefault();
    event.stopImmediatePropagation();
    const query = $('#q').value.trim();
    if (!query || submit.disabled) return;
    const hint = $('#searchHint');
    const id = parseBookId(query);
    hint.textContent = '';
    hint.classList.remove('is-loading', 'is-error');
    if (id) {
      await openPreview(id);
      return;
    }
    submit.disabled = true;
    hint.classList.add('is-loading');
    hint.textContent = '正在搜索…';
    search.start(query);
    search.clear.disabled = true;
    table.hidden = true;
    try {
      await doSearch(query);
      const found = !$('#searchResults .empty-row') && $('#searchResults').rows.length > 0;
      table.hidden = !found;
      search.finish(found);
      hint.textContent = found ? '找到 ' + $('#searchResults').rows.length + ' 本书' : '没有找到相关书籍，请换个书名或尝试其他书源。';
      for (const btn of table.querySelectorAll('.startDownload')) btn.textContent = '预览下载';
    } catch (error) {
      hint.classList.add('is-error');
      hint.textContent = '搜索失败，请重试。' + error.message;
      search.finish(false);
    } finally {
      hint.classList.remove('is-loading');
      search.clear.disabled = false;
      submit.disabled = false;
    }
  }, true);
  if (android) {
    $('#appUpdateCheck').parentElement.hidden = true;
    $('#appUpdateBanner').hidden = true;
  } else $('#appSelfUpdate').replaceWith(Object.assign(document.createElement('span'), {
    className:'small', textContent:'桌面版请通过整包升级。'
  }));
  $('#appUpdateCheck').textContent = '检查核心版本';
  const focusSearch = () => {
    if (!android && location.hash === '#search' && !document.body.classList.contains('other')) $('#q').focus();
  };
  window.addEventListener('hashchange', () => {
    syncNavCurrent();
    focusSearch();
    if (location.hash === '#library') refreshLibrary().catch(() => {});
    if (location.hash === '#history') refreshHistory().catch(() => {});
  });
  focusSearch();
  if (!android) $('#status .card').append(button('openLogs','配置与日志','logs'));
  // Upgrade the Tomato status card with a FlClash-style bento header and tiled metrics.
  const statusCard = $('#status .card');
  if (statusCard && !statusCard.querySelector('.status-hero-banner')) {
    const hero = document.createElement('div');
    hero.className = 'status-hero-banner';
    hero.innerHTML = `<div class="status-hero-main">
      <span class="status-pill">核心就绪</span>
      <div class="status-hero-title">番茄小说引擎</div>
      <div class="status-tags"><span class="status-tag">MIT</span><span class="status-tag jade">本地运行</span></div>
    </div>
    <div class="hero-seal" aria-hidden="true">${iconSvg(navIcons.status, 24)}</div>`;
    const grid = document.createElement('div');
    grid.className = 'status-grid';
    for (const row of [...statusCard.querySelectorAll(':scope > .row:not(.mt-16)')]) {
      grid.append(row);
    }
    statusCard.prepend(hero, grid);
  }
  $('#themeToggle').addEventListener('click', () => setTimeout(() => send('theme:' + document.documentElement.dataset.theme), 0));
  new MutationObserver(() => {
    for (const field of document.querySelectorAll('#configFullBody [data-key]:not([name])')) {
      field.name = field.dataset.key;
      field.autocomplete = 'off';
      if (!field.hasAttribute('aria-label') && !field.labels?.length) {
        field.setAttribute('aria-label', field.closest('.config-field')?.querySelector('.field-label')?.textContent || field.name);
      }
    }
    const input = $('input[data-key=save_path]');
    if (!input || $('#choosePath')) return;
    if (android) { input.readOnly = true; return; }
    const pick = button('choosePath','选择文件夹','pick');
    pick.title = '保存配置后重启桌面版以刷新下载库';
    input.after(pick);
    input.placeholder = '默认保存在文档下的小说下载器 / 番茄小说';
  }).observe($('#configFullBody'), {childList:true, subtree:true});
  hubBridge.onMessage(message => {
    if (typeof message !== 'string') return;
    const input = $('input[data-key=save_path]');
    if (input) {
      input.value = message;
      $('#cfgFullMsg').textContent = '请保存配置并重启桌面版，以刷新下载库。';
    }
  });
});
