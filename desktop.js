document.addEventListener('DOMContentLoaded', () => {
  const $ = s => document.querySelector(s);
  const send = text => window.chrome.webview.postMessage(text);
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
  $('.brand').innerHTML = `<svg width="34" height="34" viewBox="0 0 36 36" aria-hidden="true">
    <rect width="36" height="36" rx="11" fill="#e94e38"/>
    <path d="M7 10Q13 9 17 13V27Q13 24 7 24M29 10Q23 9 19 13V27Q23 24 29 24" fill="white"/>
    <path d="M18 10Q17 4 24 5Q23 10 18 10" fill="#ffda8f"/></svg>小说下载器`;
  const nav = $('.nav');
  for (const [key, label] of Object.entries({
    search:'搜索小说', jobs:'下载任务', library:'下载库', history:'下载历史',
    updates:'书籍更新', status:'运行状态', config:'配置'
  })) {
    const link = $('.nav a[href="#' + key + '"]');
    link.lastChild.textContent = label;
    nav.append(link);
  }
  const open = button('openBooks','打开书库','books');
  open.insertAdjacentHTML('afterbegin', `<svg width="17" height="17" viewBox="0 0 24 24" fill="none"
    stroke="currentColor" stroke-width="1.8" stroke-linejoin="round">
    <path d="M3 19V5Q3 4 4 4H10L12 7H20V11M3 20L6 11H23L20 20Z"/></svg>`);
  $('#search h2').textContent = '搜索小说';
  $('#search h2').append(open);
  $('#q').placeholder = '输入书名、书籍 ID 或粘贴分享链接';
  const submit = $('#searchForm button');
  submit.innerHTML = $('.nav a[href="#search"] svg').outerHTML + '搜索';
  $('#q').addEventListener('input', e => {
    submit.lastChild.textContent = parseBookId(e.target.value.trim()) ? '查看详情' : '搜索';
  });
  const table = $('#search .table-wrap');
  table.hidden = true;
  table.insertAdjacentHTML('beforebegin', `<div id="emptySearch">
    <!--BOOKS-->
    <strong>想读哪本书？</strong>
    <p>按书名搜索，或粘贴分享链接直接查看书籍详情。</p>
    <a href="#library">浏览已下载的书籍 <span>→</span></a>
  </div>`);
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
    if (id) {
      await openPreview(id);
      return;
    }
    submit.disabled = true;
    hint.textContent = '正在搜索…';
    $('#emptySearch').hidden = true;
    table.hidden = false;
    try {
      await doSearch(query);
      hint.textContent = '';
    } catch (error) {
      hint.textContent = '搜索失败，请重试。' + error.message;
      table.hidden = true;
    } finally {
      submit.disabled = false;
    }
  }, true);
  $('#appSelfUpdate').replaceWith(Object.assign(document.createElement('span'), {
    className:'small', textContent:'桌面版请通过整包升级。'
  }));
  $('#appUpdateCheck').textContent = '检查核心版本';
  const focusSearch = () => { if (location.hash === '#search') $('#q').focus(); };
  window.addEventListener('hashchange', focusSearch);
  window.addEventListener('hashchange', () => {
    if (location.hash === '#library') refreshLibrary().catch(() => {});
    if (location.hash === '#history') refreshHistory().catch(() => {});
  });
  focusSearch();
  $('#status .card').append(button('openLogs','配置与日志','logs'));
  $('#themeToggle').addEventListener('click', () => setTimeout(() => send('theme:' + document.documentElement.dataset.theme), 0));
  new MutationObserver(() => {
    const input = $('input[data-key=save_path]');
    if (!input || $('#choosePath')) return;
    const pick = button('choosePath','选择文件夹','pick');
    pick.title = '保存配置后重启桌面版以刷新下载库';
    input.after(pick);
    input.placeholder = '默认保存在文档下的小说下载器 / 番茄小说';
  }).observe($('#configFullBody'), {childList:true, subtree:true});
  window.chrome.webview.addEventListener('message', event => {
    if (typeof event.data !== 'string') return;
    const input = $('input[data-key=save_path]');
    if (input) {
      input.value = event.data;
      $('#cfgFullMsg').textContent = '请保存配置并重启桌面版，以刷新下载库。';
    }
  });
});
