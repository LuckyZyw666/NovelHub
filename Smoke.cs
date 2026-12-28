using System;
using System.IO;
using System.Net;
using System.Threading.Tasks;
using Microsoft.Web.WebView2.Core;

namespace TomatoDesktop
{
    sealed partial class Desktop
    {
        string testDir;
        static string TestDirectory(string[] args)
        {
            if (args.Length != 1 || args[0] != "--smoke-test") return null;
            return Directory.CreateDirectory(Path.Combine(Environment.CurrentDirectory, "smoke-" + Guid.NewGuid().ToString("N"))).FullName;
        }
        void PrepareTest()
        {
            Directory.CreateDirectory(core.DefaultBooks);
            File.WriteAllText(Path.Combine(core.DefaultBooks, "测试.txt"), "Tomato desktop");
        }
        async Task Expect(string expression, int attempts = 100)
        {
            string result = null;
            for (int i = 0; i < attempts; i++)
            {
                result = await web.CoreWebView2.ExecuteScriptAsync(expression);
                if (result == "true") return;
                await Task.Delay(110);
            }
            var detail = await web.CoreWebView2.ExecuteScriptAsync("['.otherHint','#otherDetails','#otherJobs','#hubNotice'].map(s=>document.querySelector(s)?.textContent?.slice(0,200))");
            throw new Exception("Failed: " + expression + " : " + result + " " + detail);
        }
        async Task RunTests()
        {
            File.WriteAllText(Path.Combine(testDir, "pid.txt"), core.Pid.ToString());
            var request = (HttpWebRequest)WebRequest.Create(core.Origin + "/api/jobs");
            request.Proxy = null;
            try { using (await request.GetResponseAsync()) throw new Exception("Anonymous access accepted"); }
            catch (WebException e)
            {
                using (var response = (HttpWebResponse)e.Response)
                    if (response == null || response.StatusCode != HttpStatusCode.Unauthorized) throw;
            }
            var browser = web.CoreWebView2;
            await Expect("document.querySelector('#search.active #q') !== null && document.getElementById('version').textContent === '" + Build.Version + "' && !!document.querySelector('#openBooks')");
            await Expect("document.querySelector('#libraryBody').textContent.includes('测试.txt')");
            await Expect("document.querySelector('.sidebar-footer .free-notice a')?.href === 'https://github.com/LuckyZyw666/NovelHub' && document.querySelector('.free-notice-mobile a')?.href === 'https://github.com/LuckyZyw666/NovelHub'");
            await Expect("innerWidth > 768 && typeof openPreview === 'function' && typeof doSearch === 'function' && typeof parseBookId === 'function'");
            await Task.Delay(700);
            using (var file = File.Create(Path.Combine(testDir, "search.png")))
                await browser.CapturePreviewAsync(CoreWebView2CapturePreviewImageFormat.Png, file);
            // Exercise the shelf and session history without contacting a book source.
            await browser.ExecuteScriptAsync(
                "(() => { const old = window.doSearch; try {" +
                "window.doSearch = async query => { document.getElementById('searchResults').innerHTML = '<tr><td></td></tr>';" +
                "document.querySelector('#searchResults td').textContent = query; };" +
                "document.querySelector('#search .classics button').click();" +
                "} finally { window.doSearch = old; } })()");
            await Expect("document.querySelector('#searchResults td')?.textContent === '西游记' && !document.querySelector('#search .table-wrap').hidden");
            await browser.ExecuteScriptAsync("document.querySelector('#search .clear-query').click()");
            await Expect("document.activeElement.id === 'q' && !document.getElementById('q').value && document.querySelector('#search .recent [data-query]')?.textContent === '西游记'");
            await Expect("document.querySelector('#otherPage .recent').hidden");
            await browser.ExecuteScriptAsync(
                "(() => { const el = document.querySelector('#q'); const old = window.openPreview;" +
                "window.openPreview = id => { document.title = 'preview-' + id }; el.value='https://fanqienovel.com/page/123456789';" +
                "document.querySelector('#searchForm').requestSubmit(); window.openPreview=old; })()");
            await Expect("document.title === 'preview-123456789' && !document.getElementById('searchHint').textContent");
            await browser.ExecuteScriptAsync("document.querySelector('#others').click()");
            await Expect("document.body.classList.contains('other') && document.querySelector('#otherSearch').offsetWidth > 0 && document.querySelector('#search').offsetWidth === 0 && document.querySelectorAll('#sourceNames span').length === 13");
            await Task.Delay(400);
            using (var file = File.Create(Path.Combine(testDir,"other.png")))
                await browser.CapturePreviewAsync(CoreWebView2CapturePreviewImageFormat.Png,file);
            await RunLookup(new OtherRequest { action = "check" });
            var firstLookup = lookup;
            await RunLookup(new OtherRequest { action = "check" });
            if (firstLookup != lookup || lookup.HasExited) throw new Exception("Lookup JVM was not reused");
            if (Environment.GetEnvironmentVariable("NOVELHUB_LIVE_TEST") == "1")
            {
                await browser.ExecuteScriptAsync("document.querySelector('#otherQuery').value='西游记';document.querySelector('#otherSearch').requestSubmit()");
                await Expect("document.querySelector('.otherHint').textContent.startsWith('已查询 13') && document.querySelector('#otherResults tbody').textContent.includes('西游记')",750);
                using (var file = File.Create(Path.Combine(testDir,"results.png")))
                    await browser.CapturePreviewAsync(CoreWebView2CapturePreviewImageFormat.Png,file);
                // Public search indexes vary. The direct URL exercises the same preview when this source is absent.
                var route = await browser.ExecuteScriptAsync(
                    "(() => { const row=Array.from(document.querySelectorAll('#otherResults tbody tr')).find(r=>r.cells[0].textContent==='西游记' && r.cells[1].textContent.includes('吴承恩') && r.cells[2].textContent==='第八中文网');" +
                    "if(row){row.querySelector('button').click(); return 'result'}" +
                    "document.querySelector('#otherQuery').value='https://www.d8zw.com/1/1303/'; document.querySelector('#otherSearch').requestSubmit(); return 'direct'; })()");
                File.WriteAllText(Path.Combine(testDir,"route.txt"),route);
                const string readDetails = "document.querySelector('#otherDialog').open && !document.querySelector('#otherDetails').textContent.includes('正在读取')";
                const string original = "!document.querySelector('#otherDownload').hidden && document.querySelector('#otherDetails').textContent.includes('吴承恩') && document.querySelector('#otherDetails h3')?.textContent==='西游记'";
                await Expect(readDetails,900);
                if (await browser.ExecuteScriptAsync(original) != "true")
                {
                    File.AppendAllText(Path.Combine(testDir,"route.txt"),await browser.ExecuteScriptAsync("document.querySelector('#otherDetails').textContent.slice(0,100)"));
                    await browser.ExecuteScriptAsync("document.querySelector('#hidePreview').click()");
                    await Task.Delay(400);
                    await browser.ExecuteScriptAsync("document.querySelector('#otherQuery').value='https://www.biquge365.net/book/21551/'; document.querySelector('#otherSearch').requestSubmit()");
                    await Expect(readDetails,900);
                }
                await Expect(original);
                using (var file = File.Create(Path.Combine(testDir,"preview.png")))
                    await browser.CapturePreviewAsync(CoreWebView2CapturePreviewImageFormat.Png,file);
                await browser.ExecuteScriptAsync("document.querySelector('#lastChapter').value=1; document.querySelector('#otherDownload').requestSubmit()");
                await Expect("location.hash==='#jobs' && document.querySelector('#otherJobs article') !== null");
                await browser.ExecuteScriptAsync("document.querySelector('#tomato').click()");
                await Expect("document.querySelector('#jobs.active').offsetWidth>0 && document.querySelector('#otherJobs').offsetWidth===0");
                await Expect("['已完成','失败'].includes(document.querySelector('#otherJobs .stateText')?.textContent)",1300);
                await Expect("document.querySelector('#otherJobs .stateText')?.textContent==='已完成'",4);
                await browser.ExecuteScriptAsync("document.querySelector('#others').click(); location.hash='#library'");
                await Expect("document.querySelector('#otherFiles').textContent.includes('.epub') && document.querySelector('#otherHistory').textContent.includes('已完成')");
            }
            await browser.ExecuteScriptAsync("document.querySelector('#tomato').click()");
            await browser.ExecuteScriptAsync("location.hash = '#config'; document.querySelector('[data-tab=full]').click()");
            await Expect("document.querySelector('#config.active #choosePath') !== null");
            await browser.ExecuteScriptAsync("document.querySelector('[data-tab=quick]').click(); document.getElementById('cfgNovelFormat').value='epub'; document.getElementById('configForm').requestSubmit()");
            await Expect("document.querySelector('#configMsg').textContent === '已保存'");
            await browser.ExecuteScriptAsync("location.hash='#jobs'");
            await Expect("document.querySelector('#jobs.active #jobsBody') !== null");
            await core.Get<Core.Jobs>("/api/jobs");
            File.WriteAllText(Path.Combine(testDir, "success.txt"), "Window, authentication, library, settings, navigation, jobs OK");
            Close();
        }
    }
}
