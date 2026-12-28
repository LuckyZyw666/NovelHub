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
    const errors = [];
    page.on('pageerror',e=>errors.push(e.message));
    await page.addInitScript(() => {
      window.AndroidBridge = {post(raw) {
        if (!raw.startsWith('so:')) return;
        const {action,seq} = JSON.parse(raw.slice(3));
        const emit = (type,data)=>setTimeout(()=>window.__hubEmit({type,data,seq}), 0);
        if (action === 'state') emit('state',{jobs:[],history:[],folder:'其他小说',format:'epub'});
        if (action === 'search') {
          emit('results',{items:['书海阁小说网','乙'].map(sourceName=>({bookName:'西游记',author:'吴承恩',
            sourceName,url:'https://book.example/'+sourceName, latestChapter:'最新章节'.repeat(25)}))});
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
      for (const hash of ['jobs','library','history','updates','config','status','search']) {
        await page.evaluate(key=>location.hash=key,hash);
        await page.waitForSelector('#'+hash+'.active',{timeout:2000});
        assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth),width);
      }
      await page.click('#others');
      await page.fill('#otherQuery','西游记');
      await page.click('#otherSearch button[type=submit]');
      await page.waitForSelector('.versions',{timeout:3000});
      for (const hash of ['search','library','history','jobs','config','status']) {
        await page.evaluate(key=>location.hash=key,hash);
        await page.waitForSelector('#otherPage [data-page="'+hash+'"]:visible',{timeout:2000});
        const overflow = await page.evaluate(()=>[document.documentElement,...document.querySelectorAll('.main-content,.table-wrap,.nav')]
          .filter(el=>el.clientWidth && el.scrollWidth>el.clientWidth+1).map(el=>el.className+':'+el.scrollWidth));
        assert.deepEqual(overflow,[],[width,mode,hash,...overflow].join(' '));
      }
      assert.deepEqual(errors,[]);
      console.log('OK',width,mode);
    }
  } finally { await browser.close(); }
})().catch(e=>{console.error(e);process.exitCode=1});
