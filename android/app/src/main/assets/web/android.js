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
    const isTomatoSearch = !!(info && info.sameOrigin && info.method === 'GET' && info.path === '/api/search');
    const started = isTomatoSearch ? performance.now() : 0;
    let queryLabel = '';
    if (isTomatoSearch) {
      try {
        const rawUrl = typeof url === 'string' ? url : url instanceof URL ? url.href : url?.url || '';
        const parsed = new URL(rawUrl, location.href);
        queryLabel = parsed.searchParams.get('q') || parsed.searchParams.get('keyword') || '';
      } catch {}
    }
    try {
      const response = await request.call(window, url, options);
      if (isTomatoSearch) {
        const ms = Math.round(performance.now() - started);
        response.clone().json().then(data => {
          const count = Array.isArray(data?.items) ? data.items.length : (Array.isArray(data?.books) ? data.books.length : 0);
          hubBridge.post(`logs:search:[番茄小说] 搜索「${queryLabel}」 HTTP ${response.status} 结果=${count} 耗时=${ms}ms`);
        }).catch(() => {
          hubBridge.post(`logs:search:[番茄小说] 搜索「${queryLabel}」 HTTP ${response.status} 耗时=${ms}ms`);
        });
      }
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
    } catch (err) {
      if (isTomatoSearch) {
        const ms = Math.round(performance.now() - started);
        hubBridge.post(`logs:search:[番茄小说] 搜索「${queryLabel}」 失败 耗时=${ms}ms 原因=${err?.message || err}`);
      }
      throw err;
    }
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
        const rel = decodeURIComponent(a.pathname.slice('/download/'.length));
        if (/\.(epub|txt)$/i.test(rel) && !a.parentElement?.querySelector('button[data-read-path]')) {
          const btn = document.createElement('button');
          btn.type = 'button';
          btn.className = 'sm primary';
          btn.dataset.readPath = rel;
          btn.textContent = '阅读';
          a.before(btn);
        }
      }
      for (const a of library.querySelectorAll('a[href^="/download-zip/"]')) a.hidden = true;
    }).observe(library, {childList:true});
    library.addEventListener('click', event => {
      const readBtn = event.target.closest('button[data-read-path]');
      if (readBtn) {
        event.preventDefault();
        hubBridge.post('so:' + JSON.stringify({action:'read', tomato:true, query:readBtn.dataset.readPath}));
        return;
      }
      const link = event.target.closest('a[href^="/download/"]');
      if (!link) return;
      event.preventDefault();
      hubBridge.post('so:' + JSON.stringify({action:link.dataset.share ? 'share' : 'open',
        tomato:true, query:decodeURIComponent(link.pathname.slice('/download/'.length))}));
    });
    document.querySelectorAll('[data-tab="yaml"], [data-tab="full"]').forEach(el => el.hidden = true);
    setupSpeedControls();
    setupDiagnostics();
    setupLogs();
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
        <p>NovelHub · 免费开源 · <a href="https://github.com/LuckyZyw666/NovelHub">Github 地址</a></p>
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

  function setupSpeedControls() {
    const configPanel = document.querySelector('#configPanelQuick');
    if (!configPanel || configPanel.querySelector('.speedCard')) return;
    const presets = {
      safe: { max_workers: 4, min_wait_time: 150, max_wait_time: 350, min_connect_timeout: 2.0, request_timeout: 20, max_retries: 3 },
      balanced: { max_workers: 6, min_wait_time: 60, max_wait_time: 180, min_connect_timeout: 1.5, request_timeout: 15, max_retries: 3 },
      fast: { max_workers: 10, min_wait_time: 0, max_wait_time: 50, min_connect_timeout: 1.0, request_timeout: 12, max_retries: 2 }
    };
    const card = document.createElement('div');
    card.className = 'card speedCard';
    card.innerHTML = `
      <h3>番茄下载速度策略</h3>
      <p class="k speedNote">提高并发可加快下载；若频繁超时或失败，建议切回「稳妥」。</p>
      <div class="speedPreset" role="group" aria-label="下载速度策略">
        <button type="button" data-preset="safe">稳妥</button>
        <button type="button" data-preset="balanced">均衡</button>
        <button type="button" data-preset="fast">极速</button>
      </div>
      <label class="updateLine speedTextOnly">
        <span>仅下载正文<small class="k">跳过段评、图片与转码</small></span>
        <input type="checkbox" class="autoUpdate textOnlyToggle">
      </label>
      <div class="k speedMsg" role="status"></div>`;
    configPanel.append(card);
    const msg = card.querySelector('.speedMsg');
    const toggle = card.querySelector('.textOnlyToggle');
    let loadedCfg = null;
    const markPreset = name => {
      card.querySelectorAll('[data-preset]').forEach(btn => {
        btn.setAttribute('aria-pressed', String(btn.dataset.preset === name));
      });
    };
    const inferPreset = cfg => {
      const w = Number(cfg?.max_workers || 0);
      const wait = Number(cfg?.min_wait_time ?? 999);
      if (w >= 9 || wait === 0) return 'fast';
      if (w >= 6 || wait <= 80) return 'balanced';
      return 'safe';
    };
    const load = async () => {
      try {
        const res = await fetch('/api/config/full', { credentials: 'same-origin' });
        if (!res.ok) return;
        loadedCfg = await res.json();
        markPreset(inferPreset(loadedCfg));
        toggle.checked = !loadedCfg.enable_segment_comments && !loadedCfg.download_comment_images &&
          !loadedCfg.download_comment_avatars && !loadedCfg.force_convert_images_to_jpeg &&
          !loadedCfg.convert_heic_to_jpeg;
      } catch {}
    };
    const savePatch = async (patch, label) => {
      msg.textContent = '正在应用…';
      try {
        if (!loadedCfg) await load();
        if (!loadedCfg) throw new Error('暂无法读取核心配置');
        const next = { ...loadedCfg, ...patch };
        const res = await fetch('/api/config/full', {
          method: 'POST',
          credentials: 'same-origin',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(next)
        });
        if (!res.ok) throw new Error('保存失败 ' + res.status);
        loadedCfg = next;
        msg.textContent = '已应用：' + label;
      } catch (e) {
        msg.textContent = e.message || '应用失败';
      }
    };
    card.addEventListener('click', event => {
      const btn = event.target.closest('[data-preset]');
      if (!btn) return;
      const key = btn.dataset.preset;
      markPreset(key);
      savePatch(presets[key], btn.textContent + '策略');
    });
    toggle.onchange = () => {
      const textOnly = toggle.checked;
      savePatch(textOnly ? {
        enable_segment_comments: false,
        download_comment_images: false,
        download_comment_avatars: false,
        force_convert_images_to_jpeg: false,
        convert_heic_to_jpeg: false
      } : {
        enable_segment_comments: true
      }, textOnly ? '仅下载正文' : '允许抓取段评');
    };
    load();
  }

  function setupDiagnostics() {
    const cards = [];
    for (const section of document.querySelectorAll('#status, #otherPage [data-page="status"]')) {
      const anchor = section.querySelector('.card');
      if (!anchor || section.querySelector('.diagCard')) continue;
      const card = document.createElement('div');
      card.className = 'card diagCard';
      card.innerHTML = `
        <div class="updateLine diagHead">
          <strong>后台速度与电源诊断</strong>
          <button type="button" class="sm diagRefresh">刷新</button>
        </div>
        <div class="status-grid diagGrid">
          <div class="row"><span class="k">近 60 秒速度</span><span class="diagRate">空闲</span></div>
          <div class="row"><span class="k">屏幕 / 省电</span><span class="diagPower">—</span></div>
          <div class="row"><span class="k">电池豁免</span><span class="diagBattery">—</span></div>
          <div class="row"><span class="k">当前引擎</span><span class="diagEngine">空闲</span></div>
        </div>`;
      anchor.after(card);
      cards.push(card);
      card.querySelector('.diagRefresh').onclick = () => hubBridge.post('diagnostics:status');
    }
    const labels = { tomato: '番茄小说', other: '其他小说', export: '导出书库', idle: '空闲' };
    hubBridge.onMessage(message => {
      if (message?.type !== 'diagnostics' || !message.data) return;
      const d = message.data;
      const rate = d.active && d.ratePerMin > 0 ? d.ratePerMin + ' 章/分' : (d.waitingForCore ? '等待响应' : '空闲');
      const power = [
        d.screenOn === false ? '息屏' : '亮屏',
        d.doze ? 'Doze' : '',
        d.powerSave ? '省电模式' : ''
      ].filter(Boolean).join(' · ') || '—';
      const bat = d.batteryUnrestricted ? '已豁免' : '未豁免';
      const eng = labels[d.engine] || '空闲';
      for (const card of cards) {
        card.querySelector('.diagRate').textContent = rate;
        card.querySelector('.diagPower').textContent = power;
        card.querySelector('.diagBattery').textContent = bat;
        card.querySelector('.diagEngine').textContent = eng;
      }
    });
    window.addEventListener('load', () => hubBridge.post('diagnostics:status'), { once: true });
    window.addEventListener('hashchange', () => {
      if (location.hash === '#status') hubBridge.post('diagnostics:status');
    });
  }

  function setupLogs() {
    const cards = [];
    let currentLogName = '';
    let clearConfirmTimer = null;
    let clearArmed = false;

    const dialog = document.createElement('dialog');
    dialog.id = 'hubLogDialog';
    dialog.setAttribute('aria-labelledby', 'hubLogTitle');
    dialog.innerHTML = `
      <div class="dialogTitle"><h3 id="hubLogTitle">下载日志</h3>
        <button type="button" id="hubLogClose" aria-label="关闭日志">关闭</button></div>
      <div class="k logMeta"></div>
      <pre class="logViewer" tabindex="0"></pre>
      <div class="updateActions">
        <button type="button" class="primary" data-log-act="export">导出到 Download</button>
        <button type="button" data-log-act="share">分享</button>
        <button type="button" data-log-act="copy">复制</button>
      </div>`;
    document.body.append(dialog);
    dialog.querySelector('#hubLogClose').onclick = () => dialog.close();
    dialog.onclick = event => {
      const act = event.target.closest('button')?.dataset.logAct;
      if (!act || !currentLogName) return;
      if (act === 'export') hubBridge.post('logs:export:' + currentLogName);
      if (act === 'share') hubBridge.post('logs:share:' + currentLogName);
      if (act === 'copy') {
        const text = dialog.querySelector('.logViewer').textContent || '';
        navigator.clipboard?.writeText(text).catch(() => {});
        const btn = event.target.closest('button');
        const old = btn.textContent;
        btn.textContent = '已复制';
        setTimeout(() => { if (btn.isConnected) btn.textContent = old; }, 1600);
      }
    };

    const fmtSize = bytes => bytes >= 1024 ? (bytes / 1024).toFixed(1) + ' KB' : bytes + ' B';
    const escapeHtml = s => String(s ?? '').replace(/[&<>"']/g, c => ({ '&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;' }[c]));

    for (const section of document.querySelectorAll('#status, #otherPage [data-page="status"]')) {
      const anchor = section.querySelector('.diagCard') || section.querySelector('.card');
      if (!anchor || section.querySelector('.logsCard')) continue;
      const card = document.createElement('div');
      card.className = 'card logsCard';
      card.innerHTML = `
        <div class="updateLine diagHead">
          <strong>下载日志</strong>
          <div class="logHeadActions">
            <button type="button" class="sm logsRefresh">刷新</button>
            <button type="button" class="sm logsClear">清空</button>
          </div>
        </div>
        <p class="k logsHint">自动记录下载、搜索、预览与书源测活耗时和错误详情（含 search.log），最多保留最近 30 份。</p>
        <div class="logsList"></div>`;
      anchor.after(card);
      cards.push(card);
      card.querySelector('.logsRefresh').onclick = () => hubBridge.post('logs:list');
      card.querySelector('.logsClear').onclick = event => {
        const btn = event.currentTarget;
        if (clearArmed) {
          clearTimeout(clearConfirmTimer);
          clearArmed = false;
          cards.forEach(c => {
            const b = c.querySelector('.logsClear');
            b.textContent = '清空';
            b.classList.remove('danger-confirm');
          });
          hubBridge.post('logs:clear');
        } else {
          clearArmed = true;
          btn.textContent = '确认清空？';
          btn.classList.add('danger-confirm');
          clearTimeout(clearConfirmTimer);
          clearConfirmTimer = setTimeout(() => {
            clearArmed = false;
            cards.forEach(c => {
              const b = c.querySelector('.logsClear');
              b.textContent = '清空';
              b.classList.remove('danger-confirm');
            });
          }, 3200);
        }
      };
      card.addEventListener('click', event => {
        const btn = event.target.closest('button[data-log-name]');
        if (!btn) return;
        const name = btn.dataset.logName;
        const action = btn.dataset.logAction;
        if (action === 'view') {
          currentLogName = name;
          hubBridge.post('logs:view:' + name);
        } else if (action === 'export') {
          hubBridge.post('logs:export:' + name);
        } else if (action === 'share') {
          hubBridge.post('logs:share:' + name);
        }
      });
    }

    hubBridge.onMessage(message => {
      if (message?.type === 'logs') {
        const items = Array.isArray(message.data) ? message.data : [];
        const html = items.length ? items.map(item => `
          <div class="logItem">
            <div class="logItemHead">
              <strong>${escapeHtml(item.label || item.name)}</strong>
              <span class="k">${escapeHtml(fmtSize(item.bytes || 0))} · ${escapeHtml(item.time || '')}</span>
            </div>
            <div class="logItemFile k">${escapeHtml(item.name || '')}</div>
            <div class="logItemActions">
              <button type="button" class="sm primary" data-log-action="view" data-log-name="${escapeHtml(item.name)}">查看</button>
              <button type="button" class="sm" data-log-action="export" data-log-name="${escapeHtml(item.name)}">导出</button>
              <button type="button" class="sm" data-log-action="share" data-log-name="${escapeHtml(item.name)}">分享</button>
            </div>
          </div>`).join('') : '<p class="k logEmpty">暂无日志，搜索或开始下载后会自动生成。</p>';
        cards.forEach(c => { c.querySelector('.logsList').innerHTML = html; });
      }
      if (message?.type === 'logContent' && message.data) {
        currentLogName = message.data.name || currentLogName;
        dialog.querySelector('#hubLogTitle').textContent = '下载日志';
        dialog.querySelector('.logMeta').textContent = currentLogName;
        dialog.querySelector('.logViewer').textContent = message.data.content || '';
        if (!dialog.open) dialog.showModal();
      }
    });

    window.addEventListener('load', () => hubBridge.post('logs:list'), { once: true });
    window.addEventListener('hashchange', () => {
      if (location.hash === '#status') hubBridge.post('logs:list');
    });
  }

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
      const pct = release.size > 0 ? Math.max(0, Math.min(100, d.bytes * 100 / release.size)) : 0;
      progress.max = release.size;
      progress.value = d.bytes;
      progress.style.setProperty('--pct', pct.toFixed(2) + '%');
      progress.classList.toggle('is-empty', pct <= 0);
      progress.classList.toggle('is-complete', pct >= 99.5);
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
