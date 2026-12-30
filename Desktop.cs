using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

[assembly:AssemblyTitle("小说下载器 · 双源版")]
[assembly:AssemblyProduct("NovelHub")]
[assembly:AssemblyVersion("1.1.0.0")]

namespace TomatoDesktop
{
    sealed partial class Desktop : Form
    {
        const string Title = "小说下载器 · 双源版";
        const string RuntimeUrl = "https://developer.microsoft.com/microsoft-edge/webview2/";
        readonly Core core;
        readonly WebView2 web = new WebView2 { Dock = DockStyle.Fill, Visible = false };
        readonly Label loading = new Label { Dock = DockStyle.Fill, TextAlign = ContentAlignment.MiddleCenter,
            ForeColor = Color.FromArgb(50, 60, 76), Text = "正在打开书库…" };
        readonly NotifyIcon tray = new NotifyIcon();
        readonly System.Windows.Forms.Timer monitor = new System.Windows.Forms.Timer { Interval = 1200 };
        readonly EventWaitHandle activate;
        bool closing, checking, maximized, ready;
        readonly string themePath, glassPath;

        [STAThread]
        static int Main(string[] args)
        {
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            string test = TestDirectory(args);
            string key = @"Local\NovelHub.1." + (test == null ? Environment.UserName : Guid.NewGuid().ToString("N"));
            bool first;
            using (var signal = new EventWaitHandle(false, EventResetMode.AutoReset, key, out first))
            {
                if (!first) { signal.Set(); return 0; }
                try
                {
                    using (var window = new Desktop(signal, test))
                        Application.Run(window);
                }
                catch (Exception e)
                {
                    if (test == null) MessageBox.Show(e.Message, Title, MessageBoxButtons.OK, MessageBoxIcon.Error);
                    else File.WriteAllText(Path.Combine(test, "error.txt"), e.ToString());
                    return 1;
                }
            }
            return Environment.ExitCode;
        }

        Desktop(EventWaitHandle signal, string test)
        {
            activate = signal;
            testDir = test;
            string home = test ?? Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "NovelHub");
            string books = test == null
                ? Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.MyDocuments), "小说下载器", "番茄小说")
                : Path.Combine(test, "测试书库");
            core = new Core(home, books);
            InitOtherBooks(test ?? Path.GetDirectoryName(books));
            themePath = Path.Combine(home, "theme.txt");
            glassPath = Path.Combine(home, "glass.txt");
            Text = Title;
            Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
            StartPosition = FormStartPosition.CenterScreen;
            AutoScaleMode = AutoScaleMode.None;
            double dpi;
            using (var g = CreateGraphics()) dpi = g.DpiX / 96.0;
            var area = Screen.FromControl(this).WorkingArea;
            double scale = Math.Min(dpi, Math.Min(area.Width / 930.0, area.Height / 640.0));
            MinimumSize = new Size((int)(835 * scale), (int)(540 * scale));
            Size = new Size(Math.Min((int)(1120 * scale), area.Width - 48),
                            Math.Min((int)(770 * scale), area.Height - 48));
            web.ZoomFactor = scale / dpi;
            bool isDark = File.Exists(themePath) && File.ReadAllText(themePath).Trim() == "dark";
            BackColor = isDark ? Color.FromArgb(23, 18, 18) : Color.FromArgb(241, 236, 235);
            loading.ForeColor = isDark ? Color.FromArgb(235, 241, 252) : Color.FromArgb(26, 40, 65);
            loading.Font = new Font("Microsoft YaHei UI", 12);
            Controls.Add(web);
            Controls.Add(loading);
            tray.Icon = Icon;
            tray.Text = Title;
            tray.DoubleClick += (s, e) => RestoreWindow();
            tray.ContextMenuStrip = new ContextMenuStrip();
            tray.ContextMenuStrip.Items.Add("显示主窗口", null, (s, e) => RestoreWindow());
            tray.ContextMenuStrip.Items.Add("打开番茄小说书库", null, (s, e) => OpenBooks());
            tray.ContextMenuStrip.Items.Add("打开其他小说书库", null, (s, e) => OpenOtherBooks());
            tray.ContextMenuStrip.Items.Add("打开配置与日志", null, (s, e) => OpenFolder(core.Home));
            tray.ContextMenuStrip.Items.Add("-");
            tray.ContextMenuStrip.Items.Add("退出", null, (s, e) => Close());
            monitor.Tick += (s, e) => {
                if (ready && !core.Alive) Fail(new Exception("下载服务意外停止，请重新启动。"));
                else if (activate.WaitOne(0)) RestoreWindow();
            };
            Shown += Start;
            Resize += (s, e) => {
                if (WindowState == FormWindowState.Minimized && tray.Visible) Hide();
                else if (WindowState != FormWindowState.Minimized) maximized = WindowState == FormWindowState.Maximized;
            };
            FormClosing += ConfirmExit;
            FormClosed += (s, e) => {
                closing = true;
                monitor.Dispose();
                tray.Visible = false;
                tray.Dispose();
                StopWorkers();
                web.Dispose();
                core.Dispose();
            };
        }

        void RestoreWindow()
        {
            Show();
            WindowState = maximized ? FormWindowState.Maximized : FormWindowState.Normal;
            Activate();
            if (ready) web.Focus();
        }

        static string Resource(string name)
        {
            using (var reader = new StreamReader(Assembly.GetExecutingAssembly().GetManifestResourceStream(name)))
                return reader.ReadToEnd();
        }

        async void Start(object sender, EventArgs args)
        {
            try
            {
                if (testDir != null) PrepareTest();
                tray.Visible = testDir == null;
                monitor.Start();
                await core.Start();
                if (closing) return;
                loading.Text = "正在加载桌面界面…";
                var env = await CoreWebView2Environment.CreateAsync(null, Path.Combine(core.Home, "WebView"));
                if (closing) return;
                await web.EnsureCoreWebView2Async(env);
                if (closing) return;
                var browser = web.CoreWebView2;
                browser.Settings.AreDevToolsEnabled = false;
                browser.Settings.AreDefaultContextMenusEnabled = false;
                browser.Settings.IsStatusBarEnabled = false;
                browser.Settings.IsPasswordAutosaveEnabled = false;
                browser.Settings.IsGeneralAutofillEnabled = false;
                browser.Settings.AreHostObjectsAllowed = false;
                web.AllowExternalDrop = false;
                browser.PermissionRequested += (s, e) => e.State = CoreWebView2PermissionState.Deny;
                browser.NavigationStarting += (s, e) => {
                    if (!Local(e.Uri)) { e.Cancel = true; if (e.IsUserInitiated) External(e.Uri); }
                };
                browser.NewWindowRequested += (s, e) => {
                    e.Handled = true;
                    if (e.IsUserInitiated) External(e.Uri);
                };
                browser.AddWebResourceRequestedFilter(core.Origin + "/*", CoreWebView2WebResourceContext.All);
                browser.WebResourceRequested += (s, e) => {
                    if (!Local(e.Request.Uri)) return;
                    // Serve only our two bundled illustrations, without contacting the core.
                    var path = new Uri(e.Request.Uri).AbsolutePath;
                    if (e.Request.Method == "GET" && (path == "/hub/landscape.jpg" || path == "/hub/classics.jpg"))
                    {
                        var image = Assembly.GetExecutingAssembly().GetManifestResourceStream(Path.GetFileName(path));
                        e.Response = env.CreateWebResourceResponse(image, 200, "OK", "Content-Type: image/jpeg");
                        return;
                    }
                    if (!core.Alive || (e.Request.Method != "GET" && path == "/api/self_update"))
                    {
                        e.Response = env.CreateWebResourceResponse(null, 403, "Forbidden", "");
                        return;
                    }
                    e.Request.Headers.SetHeader("x-tomato-password", core.Secret);
                };
                browser.WebMessageReceived += NativeCommand;
                browser.DownloadStarting += SaveAs;
                browser.ProcessFailed += (s, e) => {
                    if (e.ProcessFailedKind == CoreWebView2ProcessFailedKind.BrowserProcessExited ||
                        e.ProcessFailedKind == CoreWebView2ProcessFailedKind.RenderProcessExited)
                        Fail(new Exception("窗口渲染进程已停止。"));
                };
                string theme = File.Exists(themePath) ? File.ReadAllText(themePath).Trim() : "";
                string glass = File.Exists(glassPath) ? File.ReadAllText(glassPath).Trim() : "";
                string init = "if (location.origin === '" + core.Origin + "' && window === top) {\n";
                // A page reload should keep changes made since this WebView started.
                init += "if (!sessionStorage.getItem('tnd.restored')) {\n";
                if (theme == "dark" || theme == "light") init += "localStorage.setItem('tnd.theme','" + theme + "');\n";
                if (glass == "airy" || glass == "frosted") init += "localStorage.setItem('tnd.glass','" + glass + "');\n";
                init += "sessionStorage.setItem('tnd.restored','1');\n}\n";
                string script = Resource("bridge.js") + "\n" + Resource("desktop.js").Replace("/*STYLES*/", Resource("desktop.css"))
                    + "\n" + Resource("other.js");
                await browser.AddScriptToExecuteOnDocumentCreatedAsync(init + script + "\n}");
                if (closing) return;
                browser.NavigationCompleted += Loaded;
                browser.Navigate(core.Origin + "/#search");
            }
            catch (Exception e) { Fail(e); }
        }

        bool Local(string url)
        {
            return url != null && url.StartsWith(core.Origin + "/", StringComparison.Ordinal);
        }

        void External(string url)
        {
            Uri uri;
            if (Uri.TryCreate(url, UriKind.Absolute, out uri) && uri.Scheme == "https" && uri.Host == "github.com")
                Launch(uri.AbsoluteUri);
        }

        async void Loaded(object sender, CoreWebView2NavigationCompletedEventArgs args)
        {
            if (closing || args.WebErrorStatus == CoreWebView2WebErrorStatus.OperationCanceled) return;
            try
            {
                if (!args.IsSuccess) throw new Exception("无法加载书库界面：" + args.WebErrorStatus);
                if (ready) return;
                ready = true;
                loading.Hide();
                web.Show();
                web.Focus();
                if (testDir != null) await RunTests();
            }
            catch (Exception e) { Fail(e); }
        }

        void NativeCommand(object sender, CoreWebView2WebMessageReceivedEventArgs args)
        {
            if (!Local(args.Source) || closing || !core.Alive) return;
            string cmd;
            try { cmd = args.TryGetWebMessageAsString(); } catch { return; }
            if (cmd.StartsWith("so:", StringComparison.Ordinal)) { HandleOther(cmd.Substring(3)); return; }
            if (cmd == "books") OpenBooks();
            if (cmd == "logs") OpenFolder(core.Home);
            if (cmd == "theme:dark" || cmd == "theme:light")
            {
                try { File.WriteAllText(themePath, cmd.Substring(6)); } catch (IOException) { }
            }
            if (cmd == "glass:airy" || cmd == "glass:frosted")
            {
                try { File.WriteAllText(glassPath, cmd.Substring(6)); } catch (IOException) { }
            }
            if (cmd == "pick") BeginInvoke(new Action(PickFolder));
        }

        void PickFolder()
        {
            using (var dlg = new FolderBrowserDialog { Description = "选择番茄小说保存文件夹，保存配置后重启桌面版以刷新下载库。", SelectedPath = core.Books })
            {
                if (dlg.ShowDialog(this) == DialogResult.OK && !closing)
                    web.CoreWebView2.PostWebMessageAsString(dlg.SelectedPath);
            }
        }

        void SaveAs(object sender, CoreWebView2DownloadStartingEventArgs args)
        {
            var deferral = args.GetDeferral();
            args.Handled = true;
            BeginInvoke(new Action(() => {
                try
                {
                    args.Cancel = true;
                    using (var dialog = new SaveFileDialog { FileName = Path.GetFileName(args.ResultFilePath), OverwritePrompt = true })
                    {
                        if (dialog.ShowDialog(this) == DialogResult.OK)
                        {
                            args.ResultFilePath = dialog.FileName;
                            args.Cancel = false;
                        }
                    }
                }
                finally { deferral.Complete(); }
            }));
        }

        async void OpenBooks()
        {
            try
            {
                var cfg = await core.Get<Core.Config>("/api/config/full");
                OpenFolder(core.ResolveBooks(cfg.save_path));
            }
            catch (Exception e) { if (!closing) MessageBox.Show(this, e.Message, Title); }
        }

        void OpenFolder(string path)
        {
            if (Directory.Exists(path)) Launch(path);
            else MessageBox.Show(this, "文件夹尚未创建，请检查保存路径。\n" + path, Title);
        }

        void Launch(string target)
        {
            try { Process.Start(new ProcessStartInfo(target) { UseShellExecute = true }); }
            catch (Exception e) { MessageBox.Show(this, e.Message, Title); }
        }

        async void ConfirmExit(object sender, FormClosingEventArgs e)
        {
            if (closing || !ready || e.CloseReason != CloseReason.UserClosing || !core.Alive) return;
            e.Cancel = true;
            if (checking) return;
            checking = true;
            string warning = null;
            web.Enabled = false;
            try
            {
                var jobs = await core.Get<Core.Jobs>("/api/jobs");
                if (OtherBusy || jobs.items.Any(j => j.state == "running" || j.state == "queued"))
                    warning = "退出会中断当前下载，是否继续退出？\n" +
                        (OtherBusy ? "重启后可在“其他小说”的下载任务中继续未完成的下载。\n" : "") +
                        "选择“否”可最小化到托盘并继续下载。";
            }
            catch { warning = "无法确认下载状态，仍要退出吗？"; }
            if (closing) return;
            checking = false;
            web.Enabled = true;
            if (warning != null && MessageBox.Show(this, warning, Title, MessageBoxButtons.YesNo,
                MessageBoxIcon.Warning, MessageBoxDefaultButton.Button2) != DialogResult.Yes)
            {
                WindowState = FormWindowState.Minimized;
                return;
            }
            closing = true;
            BeginInvoke(new Action(Close));
        }

        void Fail(Exception e)
        {
            if (closing) return;
            closing = true;
            monitor.Stop();
            Environment.ExitCode = 1;
            if (testDir != null) File.WriteAllText(Path.Combine(testDir, "error.txt"), e.ToString());
            else if (e is WebView2RuntimeNotFoundException)
            {
                if (MessageBox.Show("缺少 Microsoft Edge WebView2 运行时，是否打开微软下载页？", Title, MessageBoxButtons.YesNo) == DialogResult.Yes)
                    Launch(RuntimeUrl);
            }
            else if (MessageBox.Show(e.Message + "\n\n是否打开配置与日志文件夹？", Title, MessageBoxButtons.YesNo, MessageBoxIcon.Error) == DialogResult.Yes)
                OpenFolder(core.Home);
            Close();
        }
    }
}
