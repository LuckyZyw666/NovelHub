using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using System.Windows.Forms;

namespace TomatoDesktop
{
    sealed partial class Desktop
    {
        // For library actions query is a relative filename, validated by LibraryFile.
        public class OtherRequest
        {
            public string action { get; set; }
            public string url { get; set; }
            public string format { get; set; }
            public string query { get; set; }
            public string id { get; set; }
            public int seq { get; set; }
            public int start { get; set; }
            public int end { get; set; }
            public bool skipFailed { get; set; }
        }
        public class OtherJob
        {
            public string id, title, source, url, format, time, file, error, state;
            public int start, end, done, failed;
            public bool skipFailed;
            public int[] missing;
        }
        public class OtherState
        {
            public string folder;
            public string format = "epub";
            public List<string> disabled = new List<string>();
            public List<OtherJob> pending = new List<OtherJob>();
            public List<OtherJob> history = new List<OtherJob>();
        }
        readonly JavaScriptSerializer json = new JavaScriptSerializer { MaxJsonLength = 4096000 };
        readonly string engine = Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "SoNovel");
        readonly List<OtherJob> jobs = new List<OtherJob>();
        readonly Dictionary<string,CancellationTokenSource> workers = new Dictionary<string,CancellationTokenSource>();
        bool pumping;
        string previewUrl, previewSource, previewTitle;
        int previewCount;
        OtherState other;
        string StateFile { get { return Path.Combine(core.Home,"other.json"); } }
        bool OtherBusy { get { return jobs.Any(x => x.state == "queued" || x.state == "running"); } }

        void InitOtherBooks(string parent)
        {
            if (File.Exists(StateFile))
            {
                try { other = json.Deserialize<OtherState>(File.ReadAllText(StateFile)); }
                catch (Exception) { other = null; }
            }
            if (other == null || String.IsNullOrEmpty(other.folder) || !Path.IsPathRooted(other.folder))
                other = new OtherState { folder = Path.Combine(parent,"其他小说") };
            if (other.history == null) other.history = new List<OtherJob>();
            if (other.disabled == null) other.disabled = new List<string>();
            foreach (var job in other.pending ?? new List<OtherJob>())
            {
                Guid id;
                if (job == null || !Guid.TryParseExact(job.id,"N",out id) || !IsFormat(job.format) ||
                    job.start < 1 || job.end < job.start || jobs.Any(j => j.id == job.id)) continue;
                job.state = "paused";
                job.done = job.failed = 0;
                job.error = null;
                job.missing = null;
                jobs.Add(job);
            }
        }

        string SnapshotPath(OtherJob job)
        {
            return Path.Combine(core.Home,"queue",job.id + ".json");
        }

        void ForgetSnapshot(OtherJob job)
        {
            try { File.Delete(SnapshotPath(job)); }
            catch (IOException) {} catch (UnauthorizedAccessException) {}
        }

        bool SaveOther()
        {
            try
            {
                other.pending = jobs.Where(j => j.state == "queued" || j.state == "running" || j.state == "paused").ToList();
                string tmp = StateFile + ".tmp";
                File.WriteAllText(tmp,json.Serialize(other));
                if (File.Exists(StateFile)) File.Replace(tmp,StateFile,null);
                else File.Move(tmp,StateFile);
                return true;
            }
            catch (Exception e) { SendOther("notice","保存任务、历史或设置失败：" + e.Message,0); return false; }
        }

        void SendOther(string type, object data, int seq)
        {
            if (closing || web.IsDisposed || web.CoreWebView2 == null) return;
            web.CoreWebView2.PostWebMessageAsJson(json.Serialize(new { type, data, seq }));
        }
        void State()
        {
            SendOther("state",new { other.folder, other.history, other.format, other.disabled, jobs, busy = OtherBusy },0);
        }

        void OpenOtherBooks()
        {
            try { Directory.CreateDirectory(other.folder); OpenFolder(other.folder); }
            catch (Exception e) { MessageBox.Show(this,e.Message,Title); }
        }

        void ChooseOtherFolder()
        {
            if (OtherBusy || closing) return;
            using (var picker = new FolderBrowserDialog { Description = "选择其他小说保存文件夹", SelectedPath = other.folder })
            {
                if (picker.ShowDialog(this) != DialogResult.OK || closing) return;
                other.folder = picker.SelectedPath;
                SaveOther();
                State();
                ListOther();
            }
        }

        static bool IsFormat(string ext) { return ext == "txt" || ext == "epub" || ext == "pdf"; }
        // Keep file operations within the selected library, including nested folders.
        string LibraryFile(string relative)
        {
            if (String.IsNullOrWhiteSpace(relative) || Path.IsPathRooted(relative) ||
                !IsFormat(Path.GetExtension(relative).TrimStart('.').ToLowerInvariant()))
                throw new IOException("请刷新下载库后重试。");
            string path = other.folder;
            foreach (var part in relative.Split('\\'))
            {
                if (part.Length == 0 || part.EndsWith(".") || part.EndsWith(" ") ||
                    part.IndexOfAny(Path.GetInvalidFileNameChars()) >= 0) throw new IOException("文件路径无效。");
                path = Path.Combine(path,part);
                if ((File.GetAttributes(path) & FileAttributes.ReparsePoint) != 0)
                    throw new IOException("无法打开链接文件或链接目录。");
            }
            if (!File.Exists(path)) throw new IOException("文件已移动或删除，请刷新下载库。");
            return path;
        }

        static IEnumerable<FileInfo> BooksIn(string folder)
        {
            var pending = new Stack<DirectoryInfo>();
            pending.Push(new DirectoryInfo(folder));
            while (pending.Count != 0)
            {
                FileSystemInfo[] entries;
                try { entries = pending.Pop().GetFileSystemInfos(); }
                catch (UnauthorizedAccessException) { continue; }
                catch (IOException) { continue; }
                foreach (var entry in entries)
                {
                    if ((entry.Attributes & FileAttributes.ReparsePoint) != 0) continue;
                    var dir = entry as DirectoryInfo;
                    if (dir != null) pending.Push(dir);
                    else if (IsFormat(entry.Extension.TrimStart('.').ToLowerInvariant())) yield return (FileInfo)entry;
                }
            }
        }

        int libraryVersion;
        async void ListOther()
        {
            int version = ++libraryVersion;
            string folder = other.folder;
            try
            {
                var list = await Task.Run(() => {
                    var root = Directory.CreateDirectory(folder).FullName.TrimEnd('\\') + "\\";
                    return BooksIn(root).OrderByDescending(f => f.LastWriteTime)
                        .Select(f => new { name = f.FullName.Substring(root.Length), bytes = f.Length,
                            time = f.LastWriteTime.ToString("yyyy-MM-dd HH:mm") }).ToArray();
                });
                if (version == libraryVersion) SendOther("library",list,0);
            }
            catch (Exception e) { SendOther("notice","书库读取失败：" + e.Message,0); }
        }

        class SourceInfo { public string name, url; }
        readonly object sourcesLock = new object();
        SourceInfo[] cachedSources;
        string cachedSourcesPath;
        DateTime cachedSourcesTime;
        SourceInfo[] Sources()
        {
            string path = Path.Combine(engine,"rules","main.json");
            DateTime mtime = File.GetLastWriteTimeUtc(path);
            lock (sourcesLock)
            {
                if (cachedSources != null && cachedSourcesPath == path && cachedSourcesTime == mtime)
                    return cachedSources;
                string rules = File.ReadAllText(path);
                cachedSources = json.Deserialize<Dictionary<string,object>[]>(rules)
                    .Where(s => !s.ContainsKey("disabled") || !Convert.ToBoolean(s["disabled"]))
                    .Select(s => new SourceInfo { name = ReadText(s,"name"), url = ReadText(s,"url") }).ToArray();
                cachedSourcesPath = path;
                cachedSourcesTime = mtime;
                return cachedSources;
            }
        }

        bool probing;
        async Task ProbeSources()
        {
            if (probing) return;
            probing = true;
            try
            {
                using (var slots = new SemaphoreSlim(4))
                {
                    await Task.WhenAll(Sources().Select(async source => {
                        await slots.WaitAsync();
                        try { if (!closing) await Probe(source.url); }
                        finally { slots.Release(); }
                    }));
                }
            }
            finally { probing = false; SendOther("probeDone",true,0); }
        }

        // Probe only bundled homepages. A successful response does not validate parsing rules.
        async Task Probe(string url)
        {
            var watch = Stopwatch.StartNew();
            string status;
            bool ok = false;
            var req = (HttpWebRequest)WebRequest.Create(url);
            req.Proxy = null;
            req.UserAgent = "NovelHub/1.0";
            req.MaximumAutomaticRedirections = 3;
            using (var timer = new CancellationTokenSource(6000))
            using (timer.Token.Register(req.Abort))
            {
                try
                {
                    using (var response = (HttpWebResponse)await req.GetResponseAsync())
                    {
                        ok = (int)response.StatusCode >= 200 && (int)response.StatusCode < 300;
                        status = ok ? "可访问" : "HTTP " + (int)response.StatusCode;
                    }
                }
                catch (WebException e)
                {
                    using (var response = e.Response as HttpWebResponse)
                    {
                        status = response != null ? "HTTP " + (int)response.StatusCode :
                            timer.IsCancellationRequested || e.Status == WebExceptionStatus.Timeout ? "连接超时" :
                            e.Status == WebExceptionStatus.TrustFailure || e.Status == WebExceptionStatus.SecureChannelFailure ? "证书或 TLS 异常" :
                            e.Status == WebExceptionStatus.NameResolutionFailure ? "域名解析失败" : "无法连接";
                    }
                }
            }
            SendOther("probeResult",new {url,ok,status,ms = watch.ElapsedMilliseconds},0);
        }

        void StopWorkers()
        {
            foreach (var w in workers.Values.ToArray()) w.Cancel();
            if (lookup != null) {
                KillWorker(lookup);
                RemoveWork(lookupDir);
            }
        }
        void CancelWorker(string key)
        {
            CancellationTokenSource c;
            if (workers.TryGetValue(key,out c)) c.Cancel();
        }
        static string ReadText(Dictionary<string,object> obj, string key)
        {
            object value;
            return obj.TryGetValue(key, out value) ? Convert.ToString(value) : "";
        }

        async void HandleOther(string text)
        {
            if (text.Length > 6000) return;
            OtherRequest r = null;
            try
            {
                r = json.Deserialize<OtherRequest>(text);
                switch (r.action)
                {
                    case "state": State(); break;
                    case "folder": OpenOtherBooks(); break;
                    case "sources": SendOther("sources",Sources(),0); break;
                    case "probe": await ProbeSources(); break;
                    case "toggleSource":
                        if (!Sources().Any(s => s.url == r.url)) return;
                        if (!other.disabled.Remove(r.url)) other.disabled.Add(r.url);
                        SaveOther();
                        State();
                        break;
                    case "open": case "locate":
                        var path = LibraryFile(r.query);
                        if (r.action == "open") Launch(path);
                        else Process.Start(new ProcessStartInfo(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Windows),
                            "explorer.exe"), "/select,\"" + path + "\"") { UseShellExecute = false });
                        break;
                    case "library": ListOther(); break;
                    case "pick": BeginInvoke(new Action(ChooseOtherFolder)); break;
                    case "format":
                        if (IsFormat(r.format)) { other.format = r.format; SaveOther(); State(); }
                        break;
                    case "stop":
                        CancelLookup();
                        break;
                    case "search": case "preview": case "check":
                        await RunLookup(r);
                        break;
                    case "download":
                        if (String.IsNullOrEmpty(previewUrl) || r.url != previewUrl || r.start < 1 || r.end < r.start ||
                            r.end > previewCount || !IsFormat(r.format))
                            throw new Exception("请重新预览书籍，检查章节范围和格式。");
                        Enqueue(previewTitle,previewSource,r);
                        previewUrl = null;
                        break;
                    case "resume":
                        var paused = jobs.FirstOrDefault(j => j.id == r.id && j.state == "paused");
                        if (paused == null) break;
                        if (!File.Exists(SnapshotPath(paused))) throw new Exception("任务目录已丢失，请重新预览后加入下载。");
                        paused.state = "queued";
                        SaveOther();
                        State();
                        Pump();
                        break;
                    case "cancel":
                        var job = jobs.FirstOrDefault(j => j.id == r.id);
                        if (job != null && (job.state == "queued" || job.state == "paused"))
                        {
                            job.state = "cancelled";
                            if (SaveOther()) ForgetSnapshot(job);
                            State();
                        }
                        else if (job != null && job.state == "running") CancelWorker(job.id);
                        break;
                    case "clear":
                        if (jobs.RemoveAll(j => j.id == r.id && j.state != "running" && j.state != "queued" && j.state != "paused") > 0)
                            SaveOther();
                        State();
                        break;
                    case "clearDone":
                        if (jobs.RemoveAll(j => j.state == "done") > 0)
                            SaveOther();
                        State();
                        break;
                    case "deleteHistory": case "clearHistory":
                        if (r.action == "clearHistory") other.history.Clear();
                        else other.history.RemoveAll(j => j.id == r.id);
                        SaveOther();
                        State();
                        break;
                }
            }
            catch (OperationCanceledException) { }
            catch (Exception e) { SendOther(r != null && r.seq != 0 ? "error" : "notice",e.Message,r == null ? 0 : r.seq); }
        }

        void Enqueue(string title, string source, OtherRequest r)
        {
            if (jobs.Any(j => (j.state == "queued" || j.state == "running" || j.state == "paused") && j.url == r.url &&
                j.start == r.start && j.end == r.end && j.format == r.format))
                throw new Exception("相同任务已在队列中，请在下载任务中查看。");
            var job = new OtherJob { skipFailed = r.skipFailed, id = Guid.NewGuid().ToString("N"), title = title, source = source, url = r.url,
                state = "queued", start = r.start, end = r.end, format = r.format };
            Directory.CreateDirectory(Path.Combine(core.Home,"queue"));
            try { File.Move(Path.Combine(lookupDir,"preview.json"),SnapshotPath(job)); }
            catch (IOException) { throw new Exception("无法保存目录，请检查磁盘空间后重新预览。"); }
            jobs.Add(job);
            if (!SaveOther())
            {
                jobs.Remove(job);
                ForgetSnapshot(job);
                throw new IOException("保存任务失败，请检查磁盘空间后重新预览。");
            }
            SendOther("queued",true,r.seq);
            State();
            Pump();
        }

        async void Pump()
        {
            if (pumping) return;
            pumping = true;
            try
            {
                OtherJob job;
                while (!closing && (job = jobs.FirstOrDefault(j => j.state == "queued")) != null)
                {
                    job.state = "running";
                    State();
                    try
                    {
                        await RunDownload(job);
                        job.state = job.failed > 0 ? "partial" : "done";
                    }
                    catch (OperationCanceledException) { job.state = "cancelled"; }
                    catch (Exception e) { job.state = "failed"; job.error = e.Message; }
                    if (closing) return;
                    job.time = DateTime.Now.ToString("yyyy-MM-dd HH:mm");
                    other.history.Insert(0,job);
                    if (other.history.Count > 300) other.history.RemoveRange(300,other.history.Count-300);
                    if (SaveOther()) ForgetSnapshot(job);
                    State();
                    if (job.file != null) ListOther();
                }
            }
            finally { pumping = false; }
        }

        static string Publish(string work, string file, OtherJob job, string folder)
        {
            if (String.IsNullOrEmpty(file) || file != Path.GetFileName(file) ||
                !file.EndsWith("."+job.format,StringComparison.OrdinalIgnoreCase))
                throw new InvalidDataException("下载核心没有生成有效文件。");
            var source = new FileInfo(Path.Combine(work,file));
            if (!source.Exists || source.Length == 0 || (source.Attributes & FileAttributes.ReparsePoint) != 0)
                throw new InvalidDataException("生成文件为空，请换源后重试。");
            Directory.CreateDirectory(folder);
            string stem = Path.GetFileNameWithoutExtension(file);
            if (stem.Length > 90) stem = stem.Substring(0,90);
            if (job.failed > 0) stem += " [缺章]";
            stem += String.Format(" [{0}-{1}]",job.start,job.end);
            for (int i=0; i<1000; i++)
            {
                string name = stem + (i == 0 ? "" : " (" + i + ")") + "." + job.format;
                string dest = Path.Combine(folder,name);
                if (File.Exists(dest)) continue;
                File.Move(source.FullName,dest);
                return name;
            }
            throw new IOException("同名文件过多，请更换保存目录。");
        }

        string NewWork()
        {
            string work = Path.Combine(core.Home,"work",Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(work);
            return work;
        }

        static void RemoveWork(string work)
        {
            // Only generated private work directories, never the public library or chapter cache.
            try { Directory.Delete(work,true); } catch (IOException) {} catch (UnauthorizedAccessException) {}
        }

        Process StartWorker(string work, string mode)
        {
            var startInfo = new ProcessStartInfo
            {
                FileName = Path.Combine(engine,"runtime","bin","java.exe"),
                Arguments = "-Xmx512m -Dfile.encoding=UTF-8 -Djava.awt.headless=true -cp \"" +
                    Path.Combine(engine,"bridge") + ";" + Path.Combine(engine,"app.jar") + "\" NovelWorker \"" +
                    engine + "\" " + mode + " \"" + Path.Combine(core.Home,"cache") + "\"",
                WorkingDirectory = work, UseShellExecute = false, CreateNoWindow = true,
                RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true,
                StandardOutputEncoding = Encoding.UTF8, StandardErrorEncoding = Encoding.UTF8
            };
            foreach (string name in new[] { "_JAVA_OPTIONS","JAVA_TOOL_OPTIONS","JDK_JAVA_OPTIONS" })
                startInfo.EnvironmentVariables.Remove(name);
            var proc = Process.Start(startInfo);
            try
            {
                core.Attach(proc);
                proc.BeginErrorReadLine();
                return proc;
            }
            catch { KillWorker(proc); proc.Dispose(); throw; }
        }

        static void KillWorker(Process proc)
        {
            try { if (proc != null && !proc.HasExited) proc.Kill(); }
            catch (InvalidOperationException) {}
            catch (System.ComponentModel.Win32Exception) {}
        }

        void WriteRequest(Process proc, object request)
        {
            byte[] bytes = Encoding.UTF8.GetBytes(json.Serialize(request) + "\n");
            proc.StandardInput.BaseStream.Write(bytes,0,bytes.Length);
            proc.StandardInput.BaseStream.Flush();
        }

        // One reader owns stdout for the lifetime of the lookup JVM. The wire sequence
        // is independent of the browser's sequence, which can restart on page reload.
        Process lookup;
        TaskCompletionSource<bool> pendingLookup;
        int lookupSeq, browserSeq;
        string lookupDir;

        void CancelLookup()
        {
            previewUrl = null;
            var pending = pendingLookup;
            if (pending == null) return;
            pendingLookup = null;
            try { WriteRequest(lookup,new { action = "stop", seq = lookupSeq }); }
            catch (IOException) { KillWorker(lookup); lookup = null; }
            pending.TrySetCanceled();
        }

        async Task RunLookup(OtherRequest request)
        {
            CancelLookup();
            if (lookup == null || lookup.HasExited)
            {
                lookupDir = NewWork();
                try { lookup = StartWorker(lookupDir,"lookup"); }
                catch { RemoveWork(lookupDir); throw; }
                ReadLookup(lookup,lookupDir);
            }
            var pending = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
            pendingLookup = pending;
            browserSeq = request.seq;
            try
            {
                WriteRequest(lookup,new {request.action,request.query,request.url,other.disabled,seq = ++lookupSeq});
                if (await Task.WhenAny(pending.Task,Task.Delay(90000)) != pending.Task && pendingLookup == pending)
                    throw new TimeoutException("书源响应超时，请更换书源或稍后重试。");
                await pending.Task;
            }
            finally
            {
                if (pendingLookup == pending)
                {
                    pendingLookup = null;
                    KillWorker(lookup);
                    lookup = null;
                }
            }
        }

        async void ReadLookup(Process proc, string work)
        {
            Exception failure = new IOException("查询进程已停止，请重试。");
            try
            {
                string line;
                while ((line = await proc.StandardOutput.ReadLineAsync()) != null)
                {
                    if (closing || lookup != proc) break;
                    if (pendingLookup == null || !line.StartsWith("{",StringComparison.Ordinal)) continue;
                    var packet = json.Deserialize<Dictionary<string,object>>(line);
                    int seq = Convert.ToInt32(packet["seq"]);
                    if (seq != lookupSeq && seq != 0) continue;
                    string type = ReadText(packet,"type");
                    object data = packet["data"];
                    if (type == "preview")
                    {
                        var obj = (Dictionary<string,object>)data;
                        previewUrl = ReadText(obj,"url");
                        previewTitle = ReadText(obj,"title");
                        previewSource = ReadText(obj,"source");
                        previewCount = Convert.ToInt32(obj["count"]);
                    }
                    if (type != "error") SendOther(type,data,browserSeq);
                    if (type == "results") continue;
                    var finished = pendingLookup;
                    pendingLookup = null;
                    if (type == "error") finished.TrySetException(new Exception(Convert.ToString(data)));
                    else finished.TrySetResult(true);
                }
            }
            catch (Exception e) { failure = e; }
            finally
            {
                if (lookup == proc)
                {
                    lookup = null;
                    if (pendingLookup != null) pendingLookup.TrySetException(failure);
                    pendingLookup = null;
                }
                KillWorker(proc);
                proc.Dispose();
                RemoveWork(work);
            }
        }

        async Task RunDownload(OtherJob job)
        {
            var work = NewWork();
            var timeout = new CancellationTokenSource();
            var cancel = new CancellationTokenSource();
            workers[job.id] = cancel;
            try
            {
                File.Copy(SnapshotPath(job),Path.Combine(work,"preview.json"));
                using (var proc = StartWorker(work,"download"))
                using (var stop = CancellationTokenSource.CreateLinkedTokenSource(cancel.Token,timeout.Token))
                using (stop.Token.Register(() => KillWorker(proc)))
                {
                    WriteRequest(proc,new {action = "download",job.url,job.start,job.end,job.format,job.skipFailed});
                    proc.StandardInput.Close();
                    timeout.CancelAfter(210000);
                    int expectedTotal = Math.Max(0, job.end - job.start + 1);
                    bool merging = false;
                    string line, result = null, error = null;
                    try
                    {
                        while ((line = await proc.StandardOutput.ReadLineAsync()) != null)
                        {
                            if (stop.IsCancellationRequested || closing) break;
                            if (!line.StartsWith("{",StringComparison.Ordinal)) continue;
                            var packet = json.Deserialize<Dictionary<string,object>>(line);
                            string type = ReadText(packet,"type");
                            object data = packet["data"];
                            if (type == "error") error = Convert.ToString(data);
                            if (type == "progress")
                            {
                                var obj = (Dictionary<string,object>)data;
                                job.done = Convert.ToInt32(obj["done"]);
                                job.failed = Convert.ToInt32(obj["failed"]);
                                if (expectedTotal > 0 && job.done >= expectedTotal)
                                {
                                    merging = true;
                                    timeout.CancelAfter(900000);
                                }
                                else timeout.CancelAfter(210000);
                                SendOther("progress",new {job.id,job.done,job.failed},0);
                            }
                            if (type == "diagnosis") job.error = Convert.ToString(data);
                            if (type == "missing") job.missing = json.ConvertToType<int[]>(data);
                            if (type == "complete") result = Convert.ToString(data);
                        }
                        await Task.Run(() => proc.WaitForExit());
                        cancel.Token.ThrowIfCancellationRequested();
                        if (timeout.IsCancellationRequested)
                            throw new TimeoutException(merging
                                ? "生成书籍文件超时，可尝试改用 TXT 或减少章节范围后重试。"
                                : "书源响应超时，请更换书源或稍后重试。");
                        if (error != null) throw new Exception(error);
                        if (proc.ExitCode != 0 || result == null) throw new Exception("其他小说服务未能完成请求，请检查运行文件或更换书源。");
                        job.file = await Task.Run(() => Publish(work,result,job,other.folder));
                    }
                    finally { KillWorker(proc); }
                }
            }
            finally
            {
                workers.Remove(job.id);
                timeout.Dispose();
                cancel.Dispose();
                RemoveWork(work);
            }
        }
    }
}
