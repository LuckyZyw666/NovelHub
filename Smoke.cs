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
        async Task TestOtherManagement(int sourceCount)
        {
            var browser = web.CoreWebView2;
            await browser.ExecuteScriptAsync("location.hash='#status';document.querySelector('#sourceNames input').click()");
            await Expect("document.querySelector('#sourceTotal').textContent === '已启用 " + (sourceCount - 1) + " / " + sourceCount + "'");
            if (json.Deserialize<OtherState>(File.ReadAllText(StateFile)).disabled.Count != 1)
                throw new Exception("Source preference not persisted");
            await browser.ExecuteScriptAsync("document.querySelector('#sourceNames input').click()");
            await Expect("document.querySelector('#sourceTotal').textContent === '已启用 " + sourceCount + " / " + sourceCount + "'");
            await Task.Delay(300);
            using (var file = File.Create(Path.Combine(testDir,"sources.png")))
                await browser.CapturePreviewAsync(CoreWebView2CapturePreviewImageFormat.Png,file);

            var nested = Directory.CreateDirectory(Path.Combine(other.folder,"合集"));
            File.WriteAllText(Path.Combine(nested.FullName,"下册.TXT"),"test");
            File.WriteAllText(Path.Combine(nested.FullName,"隐藏.log"),"test");
            await browser.ExecuteScriptAsync("location.hash='#library'");
            await Expect("document.querySelector('#otherFiles').textContent.includes('下册.TXT') && document.querySelectorAll('#otherFiles [data-action=open]').length===1");
            if (LibraryFile(@"合集\下册.TXT") != Path.Combine(nested.FullName,"下册.TXT"))
                throw new Exception("Incorrect nested file");
            try { LibraryFile(@"合集\..\合集\下册.TXT"); throw new Exception("Traversal accepted"); }
            catch (IOException) {}
            await browser.ExecuteScriptAsync("document.querySelector('#fileFormat').value='PDF';document.querySelector('#fileFormat').dispatchEvent(new Event('change'))");
            await Expect("document.querySelector('#fileCount').textContent==='0 个文件'");
            await browser.ExecuteScriptAsync("document.querySelector('#fileFormat').value='';location.hash='#search'");
            File.Delete(Path.Combine(nested.FullName,"下册.TXT"));

            await browser.ExecuteScriptAsync("document.querySelector('#filterSource').replaceChildren(new Option('全部书源',''))");
            SendOther("results",new { source="甲", issue="HTTP 429", @checked=1, total=1, items=new[] {
                new {bookName="西游记",author="吴承恩",sourceName="甲",url="a"},
                new {bookName="西游记",author="作者：吴承恩",sourceName="乙",url="b"},
                new {bookName="西游记",author="佚名",sourceName="丙",url="c"}
            }},0);
            await Expect("document.querySelectorAll('#otherResults tbody tr').length===2 && document.querySelectorAll('.versions option').length===2 && document.querySelector('#sourceIssues').textContent.includes('429')");
            await browser.ExecuteScriptAsync("document.querySelector('#otherSearch .clear-query').click()");
            await Expect("document.querySelector('#sourceIssues').hidden && document.querySelector('#otherResults').hidden");

            var saved = new OtherJob { id=Guid.NewGuid().ToString("N"), title="待恢复", state="running",
                format="txt", start=2, end=4, skipFailed=true };
            jobs.Add(saved);
            if (!SaveOther()) throw new Exception("Queue not saved");
            jobs.Clear();
            InitOtherBooks(testDir);
            if (jobs.Count != 1 || jobs[0].state != "paused" || jobs[0].start != 2 || !jobs[0].skipFailed)
                throw new Exception("Pending download was not restored");
            jobs.Add(new OtherJob { id=Guid.NewGuid().ToString("N"), title="已保存", state="done",
                format="txt", start=1, end=1 });
            State();
            await Expect("!!document.querySelector('#otherJobs [data-resume]') && !document.querySelector('#clearDone').disabled");
            await browser.ExecuteScriptAsync("location.hash='#jobs'");
            await Expect("document.querySelector('#clearDone').offsetWidth>0");
            await browser.ExecuteScriptAsync("document.querySelector('#clearDone').click();document.querySelector('#confirmOther [value=ok]').click()");
            await Expect("document.querySelector('#clearDone').disabled && !!document.querySelector('#otherJobs [data-resume]')");
            await browser.ExecuteScriptAsync("document.querySelector('#otherJobs [data-clear]').click();document.querySelector('#confirmOther [value=ok]').click()");
            await Expect("!!document.querySelector('#otherJobs .is-cancelled')");
            if (json.Deserialize<OtherState>(File.ReadAllText(StateFile)).pending.Count != 0)
                throw new Exception("Discarded download still pending");
            jobs.Clear();
            State();
            await browser.ExecuteScriptAsync("location.hash='#search'");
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
            int sourceCount = Sources().Length;
            if (sourceCount < 16) throw new Exception("Missing bundled search sources");
            await Expect("document.body.classList.contains('other') && document.querySelector('#otherSearch').offsetWidth > 0 && document.querySelector('#search').offsetWidth === 0 && document.querySelectorAll('#sourceNames span').length === " + sourceCount);
            await Task.Delay(400);
            using (var file = File.Create(Path.Combine(testDir,"other.png")))
                await browser.CapturePreviewAsync(CoreWebView2CapturePreviewImageFormat.Png,file);
            await RunLookup(new OtherRequest { action = "check" });
            var firstLookup = lookup;
            await RunLookup(new OtherRequest { action = "check" });
            if (firstLookup != lookup || lookup.HasExited) throw new Exception("Lookup JVM was not reused");
            await TestOtherManagement(sourceCount);
            if (Environment.GetEnvironmentVariable("NOVELHUB_LIVE_TEST") == "1")
            {
                await browser.ExecuteScriptAsync("document.querySelector('#otherQuery').value='西游记';document.querySelector('#otherSearch').requestSubmit()");
                await Expect("document.querySelector('.otherHint').textContent.startsWith('已查询 " + sourceCount + " 个书源') && document.querySelector('#otherResults tbody').textContent.includes('西游记')",750);
                using (var file = File.Create(Path.Combine(testDir,"results.png")))
                    await browser.CapturePreviewAsync(CoreWebView2CapturePreviewImageFormat.Png,file);
                // Public search indexes vary. The direct URL exercises the same preview when this source is absent.
                var route = await browser.ExecuteScriptAsync(
                    "(() => { const row=Array.from(document.querySelectorAll('#otherResults tbody tr')).find(r=>r.cells[0].textContent==='西游记' && r.cells[1].textContent.includes('吴承恩') && r.cells[2].textContent.includes('第八中文网'));" +
                    "if(row){const opt=Array.from(row.querySelectorAll('option')).find(o=>o.textContent.startsWith('第八中文网'));if(opt)opt.selected=true;row.querySelector('button').click(); return 'result'}" +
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
