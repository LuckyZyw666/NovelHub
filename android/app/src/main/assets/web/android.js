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
    setupUpdates();
    const guide = `<details class="batteryGuide">
      <summary>不同手机怎么设置？</summary>
      <p>在 NovelHub 应用信息里找到电池或耗电管理。不同系统的选项名称可能略有不同。</p>
      <ul>
        <li>小米 · 省电策略 → 无限制</li>
        <li>OPPO · 耗电管理 → 允许后台运行</li>
        <li>vivo · 后台耗电管理 → 允许后台高耗电</li>
        <li>华为 · 应用启动管理 → 手动管理 → 允许后台活动</li>
      </ul>
    </details>`;
    for (const heading of document.querySelectorAll('#jobs h2, #otherPage [data-page="jobs"] h2')) {
      heading.insertAdjacentHTML('afterend', `<aside class="card batteryHint" hidden>
        <strong>锁屏后下载变慢或中断？</strong>
        <p>可将 NovelHub 的电池使用设为「无限制」。这可能会增加耗电。</p>
        ${guide}
        <div class="actions"><button type="button" class="sm primary batteryBtn">打开应用设置</button>
          <button type="button" class="sm dismissBattery">不再提示</button></div>
      </aside>`);
    }
    for (const section of document.querySelectorAll('#config, [data-page="config"]')) {
      section.insertAdjacentHTML('beforeend', `<div class="card hubAbout">
        <div class="batteryRow">
          <p class="k">锁屏后下载中断时，可在系统设置的应用电池管理中允许 NovelHub 后台运行。</p>
          ${guide}
          <div class="actions"><button type="button" class="sm batteryBtn">后台电池设置</button><span class="k batteryStatus"></span></div>
        </div>
        <p>NovelHub · 免费开源 · <a href="https://github.com/LuckyZyw666/NovelHub/tree/main/android">Android 修改源码</a></p>
        <p class="k">Tomato 2.5.3 · MIT ／ so-novel 1.12.1 · AGPL-3.0</p>
      </div>`);
    }
    const updateBattery = ({ignoring, showHint} = {}) => {
      document.querySelectorAll('.batteryHint').forEach(el => {
        el.hidden = !showHint || ignoring;
      });
      document.querySelectorAll('.batteryStatus').forEach(el => {
        el.textContent = ignoring ? '已豁免系统电池优化' : '未豁免系统电池优化';
      });
    };
    document.addEventListener('click', event => {
      if (event.target.closest('.batteryBtn')) hubBridge.post('battery:open');
      if (event.target.closest('.dismissBattery')) hubBridge.post('battery:dismiss');
    });
    hubBridge.onMessage(message => {
      if (message?.type === 'battery') updateBattery(message.data);
    });
    hubBridge.post('battery:status');
  });

  function setupUpdates() {
    const cards = [];
    const dialog = document.createElement('dialog');
    dialog.id = 'hubUpdate';
    dialog.setAttribute('aria-labelledby', 'hubUpdateTitle');
    dialog.innerHTML = `
      <h3 id="hubUpdateTitle"></h3>
      <p class="k updateInfo"></p>
      <div class="updateNotes"></div>
      <div class="updateTransfer" hidden>
        <progress aria-label="安装包下载进度"></progress>
        <div class="k"></div>
      </div>
      <p role="status" class="updateMessage"></p>
      <div class="updateActions">
        <button class="primary" data-send="update:download">下载更新</button>
        <button class="primary" data-send="update:install">立即安装</button>
        <button data-send="update:cancel">取消下载</button>
        <button data-send="later">稍后</button>
      </div>
      <div class="updateActions secondary">
        <button data-send="update:browser">浏览器下载</button>
        <button data-send="update:ignore">忽略此版本</button>
      </div>`;
    document.body.append(dialog);
    const post = command => hubBridge.post(command);
    const open = () => {
      if (!dialog.open && !document.querySelector('dialog[open],.modal:not(.hidden)')) dialog.showModal();
    };
    dialog.onclick = event => {
      const action = event.target.closest('button')?.dataset.send;
      if (!action) return;
      if (action === 'later' || action === 'update:ignore') dialog.close();
      if (action !== 'later') post(action);
    };

    for (const section of document.querySelectorAll('#config, #otherPage [data-page="config"]')) {
      const card = document.createElement('div');
      card.className = 'card hubUpdates';
      card.innerHTML = `
        <h3>版本与更新</h3>
        <div class="updateLine"><div><strong>NovelHub</strong><div class="k appBuild"></div></div>
          <button type="button" class="sm primary" data-send="update:check">检查更新</button></div>
        <button type="button" data-send="show" hidden></button>
        <label class="updateLine">启动时自动检查更新<input type="checkbox" class="autoUpdate"></label>
        <div class="ruleBlock">
          <strong>书源规则</strong><div class="k ruleVersion"></div>
          <p class="ruleNotice"></p>
          <div class="updateActions">
            <button type="button" class="sm" data-send="rules:update">更新书源规则</button>
            <button type="button" class="sm" data-send="rules:reset">恢复内置规则</button>
          </div>
        </div>
        <details><summary>网络与镜像</summary>
          <p class="k">仅填写可信的 HTTPS 加速前缀。留空默认直连 GitHub。应用书源规则时还会直连核对官方清单。</p>
          <input class="mirrorUrl" type="url" spellcheck="false" autocomplete="off"
            aria-label="自定义镜像前缀" placeholder="https://mirror.example.com/">
          <div class="updateActions">
            <button type="button" class="sm" data-send="save">保存</button>
            <button type="button" class="sm" data-send="test">测试连接</button>
            <button type="button" class="sm" data-send="clear">清空</button>
          </div>
          <p class="k updateReport"></p>
          <button type="button" class="sm" data-send="rules:check">检查书源</button>
          <button type="button" class="sm" data-send="rules:update:force">重新下载规则</button>
        </details>
        <div class="updateMessage" role="status"></div>
        <button type="button" class="sm" data-send="update:cancel" hidden>取消</button>`;
      section.append(card);
      cards.push(card);
      const input = card.querySelector('.mirrorUrl');
      card.querySelector('.autoUpdate').onchange = event => post('update:auto:' + event.target.checked);
      card.onclick = event => {
        const action = event.target.closest('button')?.dataset.send;
        if (!action) return;
        if (action === 'show') return open();
        if (action === 'save' || action === 'clear') {
          if (action === 'clear') input.value = '';
          return post('update:mirror:' + input.value.trim());
        }
        if (action === 'test') return post('update:test:' + input.value.trim());
        post(action);
      };
    }
    const mb = bytes => (bytes / 1048576).toFixed(1) + ' MB';
    const phases = {check:'正在检查更新…', download:'正在下载更新…', rules:'正在更新书源…', test:'正在测试连接…'};
    let savedMirror;
    hubBridge.onMessage(event => {
      if (event?.type !== 'update') return;
      const d = event.data;
      const release = d.release;
      const downloading = d.phase === 'download';
      const status = phases[d.phase] || d.message || '';
      const nav = document.querySelector('#navigation a[href="#config"]');
      nav?.classList.toggle('hasUpdate', !!(d.ruleUpdate || release && !release.ignored));
      for (const card of cards) {
        const find = selector => card.querySelector(selector);
        find('.appBuild').textContent = 'v' + d.name + ' (build ' + d.code + ')' + (d.debug ? ' · 测试版，不覆盖正式版' : '');
        find('.ruleVersion').textContent = (d.remote ? '在线' : '内置') + ' v' + d.version + ' · ' + d.count + ' 个书源';
        find('.ruleNotice').textContent = d.ruleUpdate ? '可用 v' + d.ruleUpdate +
          (d.compatible ? '  ' + (d.ruleNotes || '') : ' · 请先升级应用') : '';
        find('.autoUpdate').checked = d.auto;
        if (savedMirror !== d.mirror) find('.mirrorUrl').value = d.mirror;
        find('.updateReport').textContent = d.diagnostic || '';
        find('.updateMessage').textContent = status;
        const show = find('[data-send="show"]');
        show.hidden = !release || release.ignored && !downloading && !release.ready;
        if (release) show.textContent = (downloading ? '查看下载进度' : release.ready ? '安装更新' : '查看更新') + ' · v' + release.name;
        for (const button of card.querySelectorAll('button')) {
          button.disabled = !!d.phase && !['show','update:cancel'].includes(button.dataset.send);
        }
        find('[data-send="rules:reset"]').disabled = !d.remote || !!d.phase;
        find('[data-send="update:cancel"]').hidden = !d.phase;
      }
      savedMirror = d.mirror;
      if (!release) return dialog.close();
      const find = selector => dialog.querySelector(selector);
      find('h3').textContent = (release.required ? '需要更新至 ' : 'NovelHub ') + 'v' + release.name;
      find('.updateInfo').textContent = release.date + ' · ' + mb(release.size);
      find('.updateNotes').textContent = release.notes || '暂无更新说明';
      find('.updateTransfer').hidden = !downloading;
      const progress = find('progress');
      progress.max = release.size;
      progress.value = d.bytes;
      find('.updateTransfer .k').textContent = [d.source, Math.floor(d.bytes * 100 / release.size) + '%',
        mb(d.bytes) + ' / ' + mb(release.size)].filter(Boolean).join(' · ');
      find('.updateMessage').textContent = downloading || d.show ? '' : status;
      find('[data-send="update:download"]').hidden = downloading || release.ready;
      find('[data-send="update:install"]').hidden = !release.ready;
      find('[data-send="update:cancel"]').hidden = !downloading;
      find('[data-send="update:ignore"]').hidden = downloading || release.required || release.ready;
      if (d.show) open();
    });
    window.addEventListener('load', () => post('update:status'), {once:true});
  }
})();
