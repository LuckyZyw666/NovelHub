using System;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Threading.Tasks;
using System.Web.Script.Serialization;

namespace TomatoDesktop
{
    // The child is the only member of this job. Closing the last handle also
    // cleans up the service if the desktop process crashes.
    sealed class Core : IDisposable
    {
        [DllImport("kernel32.dll", SetLastError = true)] static extern IntPtr CreateJobObject(IntPtr attr, string name);
        [DllImport("kernel32.dll", SetLastError = true)] static extern bool SetInformationJobObject(IntPtr job, int kind, ref Limits limits, int size);
        [DllImport("kernel32.dll", SetLastError = true)] static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);
        [DllImport("kernel32.dll")] static extern bool CloseHandle(IntPtr handle);

        // JOBOBJECT_EXTENDED_LIMIT_INFORMATION, Win64
        [StructLayout(LayoutKind.Explicit, Size = 144)]
        struct Limits { [FieldOffset(16)] public uint Flags; }

        public readonly string Home;
        public readonly string DefaultBooks;
        public readonly string Secret = Guid.NewGuid().ToString("N") + Guid.NewGuid().ToString("N");
        public string Origin { get; private set; }
        public string Books { get; private set; }
        public bool Alive { get { return child != null && !child.HasExited; } }
        public int Pid { get { return child.Id; } }

        IntPtr job;
        Process child;
        readonly TaskCompletionSource<bool> listening = new TaskCompletionSource<bool>();
        readonly StringBuilder errors = new StringBuilder();

        public Core(string home, string books)
        {
            Home = home;
            Books = DefaultBooks = books;
        }

        public async Task Start()
        {
            Directory.CreateDirectory(Home);
            Directory.CreateDirectory(DefaultBooks);
            string exe = Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "TomatoCore.exe");
            if (!File.Exists(exe)) throw new FileNotFoundException("找不到 TomatoCore.exe，请完整解压绿色版或修复安装。");
            using (var sha = SHA256.Create())
            using (var file = File.OpenRead(exe))
            {
                string hash = BitConverter.ToString(sha.ComputeHash(file)).Replace("-", "");
                if (hash != Build.CoreHash) throw new InvalidDataException("下载核心文件校验失败，请重新解压或修复安装。");
            }

            var socket = new TcpListener(IPAddress.Loopback, 0);
            socket.Start();
            string addr;
            try { addr = socket.LocalEndpoint.ToString(); }
            finally { socket.Stop(); }
            Origin = "http://" + addr;
            var si = new ProcessStartInfo(exe, "--server --data-dir \"" + Home + "\"")
            {
                UseShellExecute = false, CreateNoWindow = true, WorkingDirectory = DefaultBooks,
                RedirectStandardOutput = true, RedirectStandardError = true, RedirectStandardInput = true,
                StandardErrorEncoding = Encoding.UTF8, StandardOutputEncoding = Encoding.UTF8
            };
            foreach (string key in new[] {"TOMATO_WEB_BASE_PATH", "TOMATO_WEB_ALLOWED_HOSTS", "TOMATO_WEB_TRUSTED_PROXIES"})
                si.EnvironmentVariables.Remove(key);
            si.EnvironmentVariables["TOMATO_WEB_ADDR"] = addr;
            si.EnvironmentVariables["TOMATO_WEB_PASSWORD"] = Secret;
            // Use the core's development-mode guard against replacing a pinned EXE.
            si.EnvironmentVariables["CARGO"] = "desktop-managed";
            job = CreateJobObject(IntPtr.Zero, null);
            var limits = new Limits { Flags = 0x2000 }; // JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
            if (job == IntPtr.Zero || !SetInformationJobObject(job, 9, ref limits, Marshal.SizeOf(limits)))
                throw new System.ComponentModel.Win32Exception();

            child = Process.Start(si);
            Attach(child);
            child.OutputDataReceived += (s, e) => {
                if (e.Data != null && e.Data.Contains("listening on " + Origin + "/"))
                    listening.TrySetResult(true);
            };
            child.ErrorDataReceived += (s, e) => {
                lock (errors) if (errors.Length < 1400 && e.Data != null) errors.AppendLine(e.Data);
            };
            child.BeginErrorReadLine();
            child.BeginOutputReadLine();
            child.StandardInput.Close();
            for (int i = 0; i < 300 && Alive && !listening.Task.IsCompleted; i++)
                await Task.Delay(100);
            if (!Alive || !listening.Task.IsCompleted)
            {
                string detail;
                lock (errors) detail = errors.ToString().Replace(Secret, "***");
                throw new Exception("下载服务未能启动，请检查配置或日志后重试。\n" + detail);
            }
            var status = await Get<Status>("/api/status");
            if (!status.locked || status.bind_addr != addr || status.version != Build.Version)
                throw new Exception("下载服务身份或版本不符。");
            Books = ResolveBooks(status.save_dir);
        }

        public void Attach(Process worker)
        {
            if (job == IntPtr.Zero || !AssignProcessToJobObject(job, worker.Handle))
            {
                var error = new System.ComponentModel.Win32Exception();
                if (!worker.HasExited) worker.Kill();
                throw error;
            }
        }

        public string ResolveBooks(string path)
        {
            return Path.GetFullPath(Path.Combine(DefaultBooks, path ?? ""));
        }

        public class Status { public string save_dir { get; set; } public bool locked { get; set; } public string bind_addr { get; set; } public string version { get; set; } }
        public class Jobs { public Item[] items { get; set; } }
        public class Item { public string state { get; set; } }
        public class Config { public string save_path { get; set; } }

        public async Task<T> Get<T>(string route)
        {
            if (!Alive) throw new InvalidOperationException("下载服务已停止。");
            var req = (HttpWebRequest)WebRequest.Create(Origin + route);
            req.Proxy = null;
            req.AllowAutoRedirect = false;
            req.Headers["x-tomato-password"] = Secret;
            using (var timer = new System.Threading.Timer(_ => req.Abort(), null, 3500, -1))
            using (var response = await req.GetResponseAsync())
            using (var reader = new StreamReader(response.GetResponseStream(), Encoding.UTF8))
                return new JavaScriptSerializer().Deserialize<T>(await reader.ReadToEndAsync());
        }

        public void Dispose()
        {
            if (job != IntPtr.Zero) { CloseHandle(job); job = IntPtr.Zero; }
            if (child != null)
            {
                try { if (!child.WaitForExit(1200)) child.Kill(); }
                catch (InvalidOperationException) { }
                child.Dispose();
                child = null;
            }
        }
    }
}
