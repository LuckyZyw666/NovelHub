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
      <svg viewBox="0 0 24 24" width="18" height="18" aria-hidden="true"><path d="M6 6l12 12M6 18L18 6" stroke="currentColor" stroke-width="2" stroke-linecap="round"/></svg>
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
      <h3><svg width="21" height="21" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-linejoin="round" stroke-width="1.8" aria-hidden="true">
        <path d="M12 6Q7 3 2 5v14q5-2 10 1 5-3 10-1V5Q17 3 12 6v14"/></svg>经典名著</h3>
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
  $('.brand').innerHTML = `<svg width="38" height="38" viewBox="0 0 40 40" aria-hidden="true">
    <path fill="#285ab4" d="M2 9q10 0 17 7v20Q12 31 2 31Z"/>
    <path fill="#427be0" d="M38 9q-10 0-17 7v20q7-5 17-5Z"/>
    <path fill="#81b5f5" d="M6 3q8 1 14 8 6-7 14-8v5q-7 1-14 7Q13 9 6 8Z"/></svg>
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
  for (const icon of document.querySelectorAll('.sidebar svg')) icon.setAttribute('aria-hidden','true');
  $('#themeToggle').setAttribute('aria-labelledby','themeLabel');
  const nav = $('.nav');
  nav.id = 'navigation';
  nav.setAttribute('aria-label','主导航');
  nav.insertAdjacentHTML('beforebegin', `<button type="button" id="navToggle" aria-controls="navigation" aria-expanded="false">
    <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="M3 5h18M3 12h18M3 19h18"/></svg>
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
  open.insertAdjacentHTML('afterbegin', `<svg width="16" height="16" viewBox="0 0 24 24" fill="none"
    stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
    <path d="M3 19V5Q3 4 4 4H10L12 7H20V11M3 20L6 11H23L20 20Z"/></svg>`);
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
