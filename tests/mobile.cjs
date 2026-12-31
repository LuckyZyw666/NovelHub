// Run with playwright-core and a local checkout of the pinned Tomato UI.
const fs = require('node:fs');
const assert = require('node:assert/strict');
const {chromium} = require('playwright-core');
const templates = process.env.TOMATO_UI || '../Tomato-Novel-Downloader/src/ui/web/templates';
const mobile = 'android/app/src/main/assets/web/';
const read = path => fs.readFileSync(path, 'utf8');
const html = read(templates + '/index.html').replaceAll('{{WEB_BASE_PATH}}','')
  .replace(/{{FREE_NOTICE(_MOBILE)?}}/g, '')
  .replace('</head>', '<link rel="stylesheet" href="/hub/desktop.css"><link rel="stylesheet" href="/hub/mobile.css"></head>')
  .replace('</body>', ['bridge','desktop','other','android'].map(n=>'<script src="/hub/'+n+'.js"></script>').join('')+'</body>');
(async () => {
  const browser = await chromium.launch({executablePath:process.env.CHROME,channel:process.env.CHROME ? undefined : 'chrome'});
  try {
    const page = await browser.newPage({hasTouch:true,isMobile:true});
    page.setDefaultTimeout(5000);
    const errors = [];
    page.on('pageerror',e=>errors.push(e.message));
    await page.addInitScript(() => {
      const state = {name:'1.2.0',code:2,auto:true,mirror:'',version:1,count:16,phase:'',bytes:0};
      window.updateCommands = [];
      window.glassCommands = [];
      window.batteryCommands = [];
      window.AndroidBridge = {post(raw) {
        if (raw.startsWith('battery:')) {
          window.batteryCommands.push(raw);
          if (raw !== 'battery:open') window.__hubEmit({type:'battery',data:{ignoring:false,showHint:false}});
          return;
        }
        if (raw.startsWith('glass:')) {
          window.glassCommands.push(raw);
          return;
        }
        if (/^(update|rules):/.test(raw)) {
          window.updateCommands.push(raw);
          state.show = raw === 'update:check';
          if (state.show) state.release = {name:'1.3.0',date:'2026-12-29',size:8388608,
            notes:'<b>更新说明</b>\n' + '书源'.repeat(80)};
          if (raw === 'update:download') Object.assign(state,{phase:'download',bytes:4194304,source:'镜像'});
          if (raw === 'update:cancel') Object.assign(state,{phase:'',message:'已取消'});
          if (raw === 'rules:update') Object.assign(state,{remote:true,version:2});
          if (raw === 'rules:reset') Object.assign(state,{remote:false,version:1});
          if (raw.startsWith('update:mirror:')) state.mirror = raw.slice('update:mirror:'.length);
          if (raw.startsWith('update:test:')) state.diagnostic = '直连 98 ms · 成功';
          window.__hubEmit({type:'update',data:state});
          return;
        }
        if (!raw.startsWith('so:')) return;
        const {action,seq,query} = JSON.parse(raw.slice(3));
        const emit = (type,data)=>setTimeout(()=>window.__hubEmit({type,data,seq}), 0);
        if (action === 'state') emit('state',{jobs:[],history:[],folder:'其他小说',format:'epub'});
        if (action === 'search') {
          if (query === '无可用版本') {
            emit('results',{items:[], checked:1, total:1, rejected:2});
            emit('searched',1);
            return;
          }
          for (const sourceName of ['书海阁小说网','乙']) {
            emit('results',{checked:0,total:2,items:[{bookName:'西游记',author:'吴承恩',
              sourceName,url:'https://book.example/'+sourceName, latestChapter:'最新章节'.repeat(25)}]});
          }
          emit('results',{items:[],checked:2,total:2,rejected:3,skipped:1});
          emit('searched',2);
        }
      }};
    });
    await page.route('**/*', route => {
      const path = new URL(route.request().url()).pathname;
      if (path === '/') return route.fulfill({contentType:'text/html; charset=utf-8',body:html});
      if (path.startsWith('/api/')) return route.fulfill({json:{items:[],version:'2.5.3',config:{},locked:true}});
      if (path.endsWith('.ico')) return route.fulfill({status:204});
      const file = path.split('/').pop();
      const base = path.startsWith('/assets/') ? templates+'/' : file.endsWith('.jpg') ? 'assets/' :
        ['android.js','mobile.css'].includes(file) ? mobile : '';
      return route.fulfill({path:base+file});
    });
    for (const width of [360,390,412]) for (const mode of ['light','dark']) {
      await page.setViewportSize({width,height:844});
      await page.emulateMedia({colorScheme:mode});
      await page.goto('about:blank');
      await page.goto('http://127.0.0.1:41003/#search');
      await page.waitForSelector('body.is-android',{timeout:4000});
      await page.evaluate(t=>document.documentElement.dataset.theme=t,mode);
      assert.equal(await page.locator('.nav a:visible').count(),4);
      await page.evaluate(()=>new Promise(done=>requestAnimationFrame(()=>requestAnimationFrame(()=>done()))));
      assert.equal(await page.evaluate(()=>scrollY),0);
      if (process.env.SHOTS) await page.screenshot({path:process.env.SHOTS+'/'+width+mode+'.png'});
      const glass = page.locator('#glassToggle');
      assert.equal(await glass.getAttribute('aria-pressed'),'false');
      for (const choice of ['airy','frosted']) {
        await glass.click();
        assert.equal(await glass.getAttribute('aria-pressed'),String(choice === 'airy'));
        assert.deepEqual(await page.evaluate(()=>[document.documentElement.dataset.glass,
          localStorage.getItem('tnd.glass')]),[choice,choice]);
      }
      assert.deepEqual(await page.evaluate(()=>window.glassCommands),['glass:airy','glass:frosted']);
      await page.evaluate(()=>location.hash='jobs');
      await page.waitForSelector('#jobs.active');
      const hint = page.locator('#jobs .batteryHint');
      assert.ok(await hint.isHidden());
      const battery = ignoring => page.evaluate(ignoring=>
        window.__hubEmit({type:'battery',data:{ignoring,showHint:true}}), ignoring);
      await battery(false);
      await hint.locator('summary').click();
      assert.equal(await hint.locator('li:visible').count(),4);
      assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth),width);
      if (process.env.SHOTS) await page.screenshot({path:process.env.SHOTS+'/battery'+width+mode+'.png'});
      await hint.locator('.batteryBtn').click();
      await battery(true);
      assert.ok(await hint.isHidden());
      await battery(false);
      for (const hash of ['jobs','library','history','updates','config','status','search']) {
        await page.evaluate(key=>location.hash=key,hash);
        await page.waitForSelector('#'+hash+'.active',{timeout:2000});
        assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth),width);
      }
      await page.evaluate(()=>location.hash='config');
      const card = page.locator('#config .hubUpdates');
      assert.match(await card.locator('.appBuild').textContent(), /1\.2\.0/);
      await card.locator('[data-send="update:check"]').click();
      const dialog = page.locator('#hubUpdate');
      assert.ok(await dialog.isVisible());
      assert.equal(await dialog.locator('b').count(), 0);
      assert.ok(await dialog.evaluate(d=>d.scrollWidth <= d.clientWidth + 1));
      await dialog.locator('[data-send="update:download"]').click();
      assert.match(await dialog.locator('.updateTransfer').textContent(),/50%/);
      if (process.env.SHOTS) await page.screenshot({path:process.env.SHOTS+'/update'+width+mode+'.png'});
      await dialog.locator('[data-send="update:cancel"]').click();
      assert.equal(await dialog.locator('.updateMessage').textContent(),'已取消');
      await page.evaluate(()=>window.__hubEmit({type:'update',data:{bytes:8388608,release:{name:'1.3.0',size:8388608,ready:true}}}));
      await dialog.locator('[data-send="update:install"]').click();
      assert.ok(await page.evaluate(()=>window.updateCommands.includes('update:install')));
      await dialog.locator('[data-send="later"]').click();
      await card.locator('summary').click();
      await card.locator('.mirrorUrl').fill('https://mirror.example/');
      await card.locator('[data-send="save"]').click();
      await card.locator('[data-send="test"]').click();
      assert.match(await card.locator('.updateReport').textContent(), /98 ms/);
      await card.locator('[data-send="rules:update"]').click();
      assert.match(await card.locator('.ruleVersion').textContent(), /在线 v2/);
      await card.locator('[data-send="rules:reset"]').click();
      assert.match(await card.locator('.ruleVersion').textContent(), /内置 v1/);
      if (process.env.SHOTS) await page.screenshot({path:process.env.SHOTS+'/settings'+width+mode+'.png'});
      await page.evaluate(()=>location.hash='search');
      await page.click('#others');
      await page.fill('#otherQuery','无可用版本');
      await page.click('#otherSearch button[type=submit]');
      await page.waitForSelector('.otherHint.is-error');
      assert.match(await page.locator('.otherHint').textContent(), /均无法预览/);
      assert.equal(await page.isVisible('#otherResults'),false);
      await page.fill('#otherQuery','西游记');
      await page.click('#otherSearch button[type=submit]');
      await page.waitForSelector('.versions',{timeout:3000});
      assert.equal(await page.locator('.versions option').count(),2);
      assert.match(await page.locator('.otherHint').textContent(), /2 个版本可预览.*已隐藏 3 个.*1 个版本未完成检测/);
      for (const hash of ['search','library','history','jobs','config','status']) {
        await page.evaluate(key=>location.hash=key,hash);
        await page.waitForSelector('#otherPage [data-page="'+hash+'"]:visible',{timeout:2000});
        if (hash === 'jobs') {
          await page.locator('#otherPage .dismissBattery').click();
          assert.equal(await page.locator('.batteryHint:not([hidden])').count(),0);
          assert.deepEqual(await page.evaluate(()=>window.batteryCommands),
            ['battery:status','battery:open','battery:dismiss']);
        }
        const overflow = await page.evaluate(()=>[document.documentElement,...document.querySelectorAll('.main-content,.table-wrap,.nav')]
          .filter(el=>el.clientWidth && el.scrollWidth>el.clientWidth+1).map(el=>el.className+':'+el.scrollWidth));
        assert.deepEqual(overflow,[],[width,mode,hash,...overflow].join(' '));
      }
      assert.equal(await page.locator('#otherPage .hubUpdates').count(), 1);
      assert.deepEqual(errors,[]);
      console.log('OK',width,mode);
    }
  } finally { await browser.close(); }
})().catch(e=>{console.error(e);process.exitCode=1});
