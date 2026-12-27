using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using System.Windows.Forms;

namespace TomatoDesktop
{
    sealed partial class Desktop
    {
        // The browser never supplies command line arguments, paths, or executable names.
        public class OtherRequest
        {
            public string action, url, format;
            public string query { get; set; }
            public string id { get; set; }
            public int seq { get; set; }
            public int start, end;
        }
        public class OtherJob
        {
            public string id, title, source, url, format, time, file, error, state;
            public int start, end, done;
        }
        public class OtherState
        {
            public string folder;
            public string format = "epub";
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
        }

        void SaveOther()
        {
            try
            {
                string tmp = StateFile + ".tmp";
                File.WriteAllText(tmp,json.Serialize(other));
                if (File.Exists(StateFile)) File.Replace(tmp,StateFile,null);
                else File.Move(tmp,StateFile);
            }
            catch (Exception e) { SendOther("error","保存历史或设置失败：" + e.Message,0); }
        }

        void SendOther(string type, object data, int seq)
        {
            if (closing || web.IsDisposed || web.CoreWebView2 == null) return;
            web.CoreWebView2.PostWebMessageAsJson(json.Serialize(new { type, data, seq }));
        }
        void State()
        {
            SendOther("state",new { other.folder, other.history, other.format, jobs, busy = OtherBusy },0);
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
        void ListOther()
        {
            try
            {
                Directory.CreateDirectory(other.folder);
                var list = new DirectoryInfo(other.folder).EnumerateFiles()
                    .Where(f => IsFormat(f.Extension.TrimStart('.').ToLowerInvariant()) && (f.Attributes & FileAttributes.ReparsePoint) == 0)
                    .OrderByDescending(f => f.LastWriteTime)
                    .Select(f => new { name = f.Name, bytes = f.Length, time = f.LastWriteTime.ToString("yyyy-MM-dd HH:mm") })
                    .ToArray();
                SendOther("library",list,0);
            }
            catch (Exception e) { SendOther("error","书库读取失败：" + e.Message,0); }
        }

        void StopWorkers()
        {
            foreach (var w in workers.Values.ToArray()) w.Cancel();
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
                    case "sources":
                        string rules = File.ReadAllText(Path.Combine(engine,"rules","main.json"));
                        var sources = json.Deserialize<Dictionary<string,object>[]>(rules);
                        SendOther("sources", sources.Where(s => !s.ContainsKey("disabled") || !Convert.ToBoolean(s["disabled"]))
                            .Select(s => new {name = ReadText(s,"name"), url = ReadText(s,"url")}).ToArray(),0);
                        break;
                    case "locate":
                        if (String.IsNullOrWhiteSpace(r.query) || Path.GetFileName(r.query) != r.query ||
                            r.query.IndexOfAny(Path.GetInvalidFileNameChars()) >= 0 ||
                            !IsFormat(Path.GetExtension(r.query).TrimStart('.').ToLowerInvariant())) return;
                        string path = Path.Combine(other.folder,r.query);
                        if (!File.Exists(path)) throw new Exception("文件已移动或删除，请刷新下载库。");
                        Process.Start(new ProcessStartInfo(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Windows),
                            "explorer.exe"), "/select,\"" + path + "\"") { UseShellExecute = false });
                        break;
                    case "library": ListOther(); break;
                    case "pick": BeginInvoke(new Action(ChooseOtherFolder)); break;
                    case "format":
                        if (IsFormat(r.format)) { other.format = r.format; SaveOther(); State(); }
                        break;
                    case "stop":
                        CancelWorker("lookup");
                        previewUrl = null;
                        break;
                    case "search": case "preview": case "check":
                        CancelWorker("lookup");
                        previewUrl = null;
                        await RunWorker(r,"lookup",null);
                        break;
                    case "download":
                        if (String.IsNullOrEmpty(previewUrl) || r.url != previewUrl || r.start < 1 || r.end < r.start ||
                            r.end > previewCount || !IsFormat(r.format))
                            throw new Exception("请重新预览书籍，检查章节范围和格式。");
                        Enqueue(previewTitle,previewSource,r);
                        previewUrl = null;
                        break;
                    case "cancel":
                        var job = jobs.FirstOrDefault(j => j.id == r.id);
                        if (job != null && job.state == "queued") { job.state = "cancelled"; State(); }
                        else if (job != null && job.state == "running") CancelWorker(job.id);
                        break;
                    case "clear":
                        jobs.RemoveAll(j => j.id == r.id && j.state != "running" && j.state != "queued");
                        State();
                        break;
                }
            }
            catch (OperationCanceledException) { }
            catch (Exception e) { SendOther("error",e.Message,r == null ? 0 : r.seq); }
        }

        void Enqueue(string title, string source, OtherRequest r)
        {
            if (jobs.Any(j => (j.state == "queued" || j.state == "running") && j.url == r.url &&
                j.start == r.start && j.end == r.end && j.format == r.format))
                throw new Exception("相同任务已在队列中。");
            jobs.Add(new OtherJob { id = Guid.NewGuid().ToString("N"), title = title, source = source, url = r.url,
                state = "queued", start = r.start, end = r.end, format = r.format });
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
                        var r = new OtherRequest { action = "download", url = job.url,
                            start = job.start, end = job.end, format = job.format };
                        await RunWorker(r,job.id,job);
                        job.state = "done";
                    }
                    catch (OperationCanceledException) { job.state = "cancelled"; }
                    catch (Exception e) { job.state = "failed"; job.error = e.Message; }
                    if (closing) return;
                    job.time = DateTime.Now.ToString("yyyy-MM-dd HH:mm");
                    other.history.Insert(0,job);
                    if (other.history.Count > 300) other.history.RemoveRange(300,other.history.Count-300);
                    SaveOther();
                    State();
                    if (job.state == "done") ListOther();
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

        async Task RunWorker(OtherRequest request, string key, OtherJob job)
        {
            string work = Path.Combine(core.Home,"work",Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(work);
            var timeout = new CancellationTokenSource();
            var cancel = new CancellationTokenSource();
            workers[key] = cancel;
            try
            {
                var startInfo = new ProcessStartInfo
                {
                    FileName = Path.Combine(engine,"runtime","bin","java.exe"),
                    Arguments = "-Xmx512m -Dfile.encoding=UTF-8 -Djava.awt.headless=true -cp \"" +
                        Path.Combine(engine,"bridge") + ";" + Path.Combine(engine,"app.jar") + "\" NovelWorker \"" + engine + "\"",
                    WorkingDirectory = work, UseShellExecute = false, CreateNoWindow = true,
                    RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true,
                    StandardOutputEncoding = Encoding.UTF8, StandardErrorEncoding = Encoding.UTF8
                };
                foreach (string name in new[] { "_JAVA_OPTIONS","JAVA_TOOL_OPTIONS","JDK_JAVA_OPTIONS" })
                    startInfo.EnvironmentVariables.Remove(name);
                using (var proc = Process.Start(startInfo))
                using (var stop = CancellationTokenSource.CreateLinkedTokenSource(cancel.Token,timeout.Token))
                using (stop.Token.Register(() => { try { if (!proc.HasExited) proc.Kill(); } catch (InvalidOperationException) {} }))
                {
                    core.Attach(proc);
                    proc.BeginErrorReadLine();
                    byte[] bytes = Encoding.UTF8.GetBytes(json.Serialize(request));
                    proc.StandardInput.BaseStream.Write(bytes,0,bytes.Length);
                    proc.StandardInput.Close();
                    timeout.CancelAfter(job == null ? 90000 : 210000);
                    string line, result = null, error = null;
                    bool finished = false;
                    try
                    {
                        while ((line = await proc.StandardOutput.ReadLineAsync()) != null)
                        {
                            if (stop.IsCancellationRequested || closing) break;
                            if (!line.StartsWith("{",StringComparison.Ordinal)) continue;
                            var packet = json.Deserialize<Dictionary<string,object>>(line);
                            string type = ReadText(packet,"type");
                            object data = packet["data"];
                            var obj = data as Dictionary<string,object>;
                            if (type == "error") error = Convert.ToString(data);
                            else if (job != null)
                            {
                                if (type == "progress")
                                {
                                    timeout.CancelAfter(210000);
                                    job.done = Convert.ToInt32(obj["done"]);
                                    SendOther("progress",new {job.id,job.done},0);
                                }
                                if (type == "complete") { result = Convert.ToString(data); finished = true; }
                            }
                            else
                            {
                                if (type == "preview")
                                {
                                    previewUrl = ReadText(obj,"url");
                                    previewTitle = ReadText(obj,"title");
                                    previewSource = ReadText(obj,"source");
                                    previewCount = Convert.ToInt32(obj["count"]);
                                }
                                finished = type == "preview" || type == "searched" || type == "checked";
                                SendOther(type,data,request.seq);
                            }
                        }
                        await Task.Run(() => proc.WaitForExit());
                        cancel.Token.ThrowIfCancellationRequested();
                        if (timeout.IsCancellationRequested) throw new TimeoutException("书源响应超时，请更换书源或稍后重试。");
                        if (error != null) throw new Exception(error);
                        if (proc.ExitCode != 0 || !finished) throw new Exception("其他小说服务未能完成请求，请检查运行文件或更换书源。");
                        if (job != null)
                            job.file = await Task.Run(() => Publish(work,result,job,other.folder));
                    }
                    finally { if (!proc.HasExited) proc.Kill(); }
                }
            }
            finally
            {
                CancellationTokenSource current;
                if (workers.TryGetValue(key, out current) && current == cancel) workers.Remove(key);
                timeout.Dispose();
                cancel.Dispose();
                // Only this request's generated directory, never the public book library.
                try { Directory.Delete(work,true); } catch (IOException) {} catch (UnauthorizedAccessException) {}
            }
        }
    }
}
