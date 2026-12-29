(() => {
  const request = window.fetch;
  let tomatoActive = false;
  const parseRequest = (input, options) => {
    try {
      const rawUrl = typeof input === 'string' ? input : input instanceof URL ? input.href : input?.url || '';
      const parsed = new URL(rawUrl, location.href);
      const method = (options?.method || (typeof input === 'object' && input?.method) || 'GET').toUpperCase();
      return { path: parsed.pathname, method, sameOrigin: parsed.origin === location.origin };
    } catch {
      return null;
    }
  };
  const isTomatoJobStart = info => info && info.sameOrigin && info.method === 'POST' &&
    (info.path === '/api/jobs' || /^\/api\/jobs\/[^/]+\/(retry|resume|restart|start)$/.test(info.path));
  window.fetch = async function (url, options) {
    const info = parseRequest(url, options);
    const response = await request.call(window, url, options);
    if (response.ok && info) {
      if (isTomatoJobStart(info)) {
        tomatoActive = true;
        hubBridge.post('tomato:download');
      } else if (info.sameOrigin && info.method === 'GET' && info.path === '/api/jobs') {
        response.clone().json().then(data => {
          const active = Array.isArray(data?.items) &&
            data.items.some(item => item?.state === 'running' || item?.state === 'queued');
          if (active && !tomatoActive) hubBridge.post('tomato:active');
          tomatoActive = active;
        }).catch(() => {});
      }
    }
    return response;
  };
  document.addEventListener('visibilitychange', () => {
    if (!document.hidden && document.body?.classList.contains('other')) {
      hubBridge.post('so:{"action":"state"}');
    }
  });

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
    const nav = document.querySelector('#navigation');
    const links = {search:'搜索', jobs:'任务', library:'书库', config:'设置'};
    const subs = document.createElement('nav');
    subs.id = 'subnav';
    subs.setAttribute('aria-label','更多页面');
    document.querySelector('#sourceBar').after(subs);
    for (const link of nav.querySelectorAll('a')) {
      const label = links[link.hash.slice(1)];
      if (label) link.lastChild.textContent = label;
      else link.hidden = true;
    }
    function sync() {
      const key = location.hash.slice(1);
      const book = ['history','library','updates'].includes(key);
      const settings = ['config','status'].includes(key);
      const selected = book ? 'library' : settings ? 'config' : key;
      for (const link of nav.querySelectorAll('a')) {
        link.classList.toggle('active', link.hash === '#'+selected);
        if (link.classList.contains('active')) link.setAttribute('aria-current','page');
        else link.removeAttribute('aria-current');
      }
      const tabs = book ? {library:'已下载',history:'历史',updates:'更新'} :
        settings ? {config:'偏好设置',status:'运行状态'} : {};
      subs.hidden = !book && !settings;
      subs.replaceChildren();
      for (const [id,label] of Object.entries(tabs)) {
        if (id === 'updates' && document.body.classList.contains('other')) continue;
        const a = document.createElement('a');
        a.href = '#'+id;
        a.textContent = label;
        if (id === key) a.setAttribute('aria-current','page');
        subs.append(a);
      }
      window.scrollTo(0,0);
    }
    window.addEventListener('hashchange',sync);
    document.querySelector('#sources').addEventListener('click',sync);
    document.addEventListener('focusin', e => {
      if (e.target.matches('#q,#otherQuery')) setTimeout(()=>e.target.scrollIntoView({block:'nearest'}),300);
    });
    document.querySelector('#q').placeholder = '书名、ID 或分享链接';
    document.querySelector('#otherQuery').placeholder = '书名、作者或链接';
    sync();
    window.addEventListener('load', () => requestAnimationFrame(() => window.scrollTo(0,0)));
    hubBridge.post('theme:'+document.documentElement.dataset.theme);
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
      section.insertAdjacentHTML('beforeend', '<p>NovelHub · 免费开源 · <a href="https://github.com/LuckyZyw666/NovelHub/tree/android">Android 修改源码</a></p><p class="k">Tomato 2.5.3 · MIT ／ so-novel 1.12.1 · AGPL-3.0</p>');
      section.insertAdjacentHTML('beforeend', '<p class="k">锁屏后下载中断时，可在系统设置的应用电池管理中允许 NovelHub 后台运行。</p><div class="actions"><button type="button" class="sm batteryBtn">后台电池设置</button><span class="k batteryStatus"></span></div>');
    }
    const updateBattery = ignoring => {
      document.querySelectorAll('.batteryStatus').forEach(el => {
        el.textContent = ignoring ? '已允许后台无限制运行' : '建议设为无限制以避免锁屏中断';
      });
    };
    document.addEventListener('click', event => {
      if (event.target.closest('.batteryBtn')) hubBridge.post('battery:open');
    });
    hubBridge.onMessage(message => {
      if (message?.type === 'battery') updateBattery(!!message.data?.ignoring);
    });
    hubBridge.post('battery:status');
  });
})();
