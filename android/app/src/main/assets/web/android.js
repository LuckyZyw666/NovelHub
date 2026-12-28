(() => {
  const request = window.fetch;
  window.fetch = async function (url, options) {
    const response = await request.call(window, url, options);
    if (response.ok && url === '/api/jobs' && options?.method === 'POST') {
      hubBridge.post('tomato:download');
    }
    return response;
  };

  window.hubBack = () => {
    const dialog = document.querySelector('dialog[open]');
    if (dialog) { dialog.close(); return true; }
    const modal = document.querySelector('.modal:not(.hidden)');
    const close = modal?.querySelector('button[id$=Close]');
    if (close) { close.click(); return true; }
    if (location.hash !== '#search') { location.hash = '#search'; return true; }
    return false;
  };

  document.addEventListener('DOMContentLoaded', () => {
    const library = document.querySelector('#libraryBody');
    new MutationObserver(() => {
      for (const a of library.querySelectorAll('td:last-child a[href^="/download/"]:not([data-share])')) {
        a.dataset.share = 'true';
        a.textContent = '分享';
      }
      for (const a of library.querySelectorAll('a[href^="/download-zip/"]')) a.hidden = true;
    }).observe(library, {childList:true});
    library.addEventListener('click', event => {
      const link = event.target.closest('a[href^="/download/"]');
      if (!link) return;
      event.preventDefault();
      hubBridge.post('so:' + JSON.stringify({action:link.dataset.share ? 'share' : 'open',
        tomato:true, query:decodeURIComponent(link.pathname.slice('/download/'.length))}));
    });
    document.querySelectorAll('[data-tab="yaml"], [data-tab="full"]').forEach(el => el.hidden = true);
    for (const section of document.querySelectorAll('#config, [data-page="config"]')) {
      section.insertAdjacentHTML('beforeend', '<p class="k">锁屏后下载中断时，可在系统设置的应用电池管理中允许 NovelHub 后台运行。</p>');
    }
  });
})();
