using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text.Json;
using System.Threading.Tasks;
using System.Windows.Forms;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;
using Timer = System.Windows.Forms.Timer;

namespace MetroWv2Helper
{
    static class Program
    {
        private static string? _outputPath;
        private static string _provider = "youtube";
        private static string? _loginUrl;
        private static string? _profile;
        private static bool _refresh;

        [STAThread]
        static void Main(string[] args)
        {
            // Parse arguments
            for (int i = 0; i < args.Length; i++)
            {
                if (args[i] == "--output" && i + 1 < args.Length)
                {
                    _outputPath = args[i + 1];
                }
                else if (args[i] == "--login-url" && i + 1 < args.Length)
                {
                    var uri = new Uri(args[i + 1]);
                    if (uri.Scheme != "https" || (uri.Host != "music.youtube.com" && uri.Host != "www.youtube.com" && uri.Host != "accounts.google.com"))
                        throw new ArgumentException("Unsupported login URL");
                    _loginUrl = uri.AbsoluteUri;
                }
                else if (args[i] == "--provider" && i + 1 < args.Length)
                {
                    _provider = args[i + 1].ToLowerInvariant();
                }
                else if (args[i] == "--profile" && i + 1 < args.Length)
                {
                    _profile = Path.GetFullPath(args[i + 1]);
                }
                else if (args[i] == "--refresh")
                {
                    _refresh = true;
                }
            }
            if (_refresh && _profile == null) throw new ArgumentException("--refresh needs --profile");

            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            Application.Run(new LoginForm(_outputPath, _provider, _loginUrl, _profile, _refresh));
        }
    }

    public class LoginForm : Form
    {
        private WebView2 _webView;
        private readonly string? _outputPath;
        private string _provider;
        private readonly string? _loginUrl;
        private readonly LoginCompletion _completion = new();
        private readonly Timer _extractionTimer = new() { Interval = 500 };
        private bool _extracting;

        // YouTube only renews a sign-in that holds one of these, and issues them shortly after the account cookies.
        private static readonly string[] RenewableCookies = { "__Secure-1PSIDTS", "__Secure-3PSIDTS" };
        private static readonly TimeSpan RenewableCookieTimeout = TimeSpan.FromSeconds(30);
        private readonly System.Diagnostics.Stopwatch _signedIn = new();
        private string? _userDataFolder;

        // Google binds some sign-ins to the browser profile they were made in, and only that profile can renew them.
        private readonly string? _profile;
        private readonly bool _refresh;
        private readonly System.Diagnostics.Stopwatch _started = System.Diagnostics.Stopwatch.StartNew();
        private bool _reloaded;
        private static readonly TimeSpan ProfileSettleTime = TimeSpan.FromSeconds(6);
        private static readonly TimeSpan RefreshReloadAfter = TimeSpan.FromSeconds(15);
        private static readonly TimeSpan RefreshTimeout = TimeSpan.FromSeconds(45);

        // Metrolist logs this exit code when the kept profile is no longer signed in.
        private const int RefreshFailedExitCode = 4;

        // Metrolist reads this exit code to point the user to Token login.
        private const int WebView2UnavailableExitCode = 3;

        public LoginForm(string? outputPath, string provider, string? loginUrl, string? profile, bool refresh)
        {
            _profile = profile;
            _refresh = refresh;
            _outputPath = outputPath;
            _provider = provider;
            _loginUrl = loginUrl;
            Text = provider == "spotify" ? "Metrolist login for Spotify" : "Metrolist login for YouTube Music";
            Size = new System.Drawing.Size(800, 800);
            StartPosition = FormStartPosition.CenterScreen;
            if (refresh)
            {
                StartPosition = FormStartPosition.Manual;
                Location = new System.Drawing.Point(-32000, -32000);
                ShowInTaskbar = false;
                Opacity = 0;
            }

            _webView = new WebView2 { Dock = DockStyle.Fill };
            Controls.Add(_webView);

            InitializeAsync();
        }

        protected override bool ShowWithoutActivation => _refresh;

        protected override CreateParams CreateParams
        {
            get
            {
                const int toolWindow = 0x80, noActivate = 0x08000000;
                var parameters = base.CreateParams;
                if (_refresh) parameters.ExStyle |= toolWindow | noActivate;
                return parameters;
            }
        }

        private async void InitializeAsync()
        {
            try
            {
                string localAppData = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
                TryDeleteDirectory(Path.Combine(localAppData, "Metrolist", "spotify-login-helper"));
                TryDeleteDirectory(Path.Combine(localAppData, "Metrolist", "login-helper"));
                _userDataFolder = _profile ?? Path.Combine(Path.GetTempPath(), "Metrolist-login-" + Guid.NewGuid().ToString("N"));

                try
                {
                    var env = await CoreWebView2Environment.CreateAsync(null, _userDataFolder);
                    var controllerOptions = env.CreateCoreWebView2ControllerOptions();
                    controllerOptions.IsInPrivateModeEnabled = _profile == null;
                    await _webView.EnsureCoreWebView2Async(env, controllerOptions);
                }
                catch (Exception ex)
                {
                    Console.Error.WriteLine("WebView2 is unavailable: " + ex.Message);
                    Environment.ExitCode = WebView2UnavailableExitCode;
                    Close();
                    return;
                }

                if (_profile != null)
                {
                    _webView.CoreWebView2.Settings.IsGeneralAutofillEnabled = false;
                    _webView.CoreWebView2.Settings.IsPasswordAutosaveEnabled = false;
                }
                if (_refresh) _webView.CoreWebView2.IsMuted = true;
                _webView.CoreWebView2.SourceChanged += OnSourceChanged;
                _extractionTimer.Tick += async (_, _) => await ExtractForCurrentSourceAsync();
                _extractionTimer.Start();
                if (_refresh)
                {
                    _webView.CoreWebView2.Navigate("https://music.youtube.com/");
                    return;
                }
                string loginUrl = _provider == "spotify"
                    ? "https://accounts.spotify.com/login?continue=https%3A%2F%2Fopen.spotify.com%2F"
                    : _loginUrl ?? "https://accounts.google.com/ServiceLogin?continue=https://music.youtube.com";
                _webView.CoreWebView2.Navigate(loginUrl);
            }
            catch (Exception ex)
            {
                Console.Error.WriteLine("Login initialization failed: " + ex.Message);
                Close();
            }
        }

        protected override void OnFormClosed(FormClosedEventArgs e)
        {
            _extractionTimer.Dispose();
            _webView.Dispose();
            if (_userDataFolder != null && _profile == null) TryDeleteDirectory(_userDataFolder);
            base.OnFormClosed(e);
        }

        private static void TryDeleteDirectory(string path)
        {
            for (int attempt = 0; attempt < 5 && Directory.Exists(path); attempt++)
            {
                try
                {
                    Directory.Delete(path, true);
                }
                catch
                {
                    System.Threading.Thread.Sleep(200);
                }
            }
        }

        private async void OnSourceChanged(object? sender, CoreWebView2SourceChangedEventArgs e)
        {
            await ExtractForCurrentSourceAsync();
        }

        private async Task ExtractForCurrentSourceAsync()
        {
            if (_completion.IsCompleted || _extracting || IsDisposed) return;
            if (_refresh && _started.Elapsed > RefreshTimeout)
            {
                Environment.ExitCode = RefreshFailedExitCode;
                Close();
                return;
            }
            if (_refresh && !_reloaded && !_signedIn.IsRunning && _started.Elapsed > RefreshReloadAfter)
            {
                _reloaded = true;
                _webView.CoreWebView2.Navigate("https://music.youtube.com/");
                return;
            }
            _extracting = true;
            try
            {
                var uri = new Uri(_webView.CoreWebView2.Source);
                if (uri.Scheme != "https") return;
                if (_provider == "spotify" && uri.Host == "open.spotify.com") await TryExtractSpotifyAsync();
                else if (_provider != "spotify" && uri.Host == "music.youtube.com") await TryExtractAsync();
            }
            finally
            {
                _extracting = false;
            }
        }

        private async Task TryExtractSpotifyAsync()
        {
            try
            {
                var cookies = await _webView.CoreWebView2.CookieManager.GetCookiesAsync("https://open.spotify.com");
                var sessionCookie = cookies.FirstOrDefault(cookie => cookie.Name == "sp_dc")?.Value;
                if (string.IsNullOrWhiteSpace(sessionCookie)) return;

                var result = new { spotifyCookie = sessionCookie };
                if (WriteResult(result))
                {
                    _webView.CoreWebView2.CookieManager.DeleteAllCookies();
                    Close();
                }
            }
            catch (Exception ex)
            {
                Console.Error.WriteLine("Spotify extraction failed: " + ex.Message);
            }
        }

        private async Task TryExtractAsync()
        {
            try
            {
                var cookieManager = _webView.CoreWebView2.CookieManager;

                var musicCookies = await cookieManager.GetCookiesAsync("https://music.youtube.com");
                var youtubeCookies = await cookieManager.GetCookiesAsync("https://www.youtube.com");

                var allCookies = new Dictionary<string, string>();
                foreach (var c in youtubeCookies) allCookies[c.Name] = c.Value;
                foreach (var c in musicCookies) allCookies[c.Name] = c.Value;

                // Read one page snapshot; cookies can arrive before ytcfg is populated.
                string snapshot = await _webView.CoreWebView2.ExecuteScriptAsync(@"(() => {
                    const yt = window.yt?.config_;
                    const cfg = window.ytcfg?.data_;
                    const index = yt?.SESSION_INDEX ?? cfg?.SESSION_INDEX;
                    return {
                        visitorData: yt?.VISITOR_DATA || cfg?.VISITOR_DATA,
                        dataSyncId: yt?.DATASYNC_ID || cfg?.DATASYNC_ID,
                        loggedIn: yt?.LOGGED_IN ?? cfg?.LOGGED_IN,
                        authUser: index == null ? null : String(index)
                    };
                })()");
                var result = LoginCompletion.ReadYouTubeCredentials(allCookies, snapshot);
                if (result == null) return;
                if (_refresh && !LoginCompletion.IsLoggedIn(snapshot)) return;
                _signedIn.Start();
                // Chromium renews and saves bound cookies while the page is open, so give it a moment.
                if (_profile != null && _signedIn.Elapsed < ProfileSettleTime) return;
                if (!RenewableCookies.Any(allCookies.ContainsKey) && _signedIn.Elapsed < RenewableCookieTimeout) return;
                if (WriteResult(result))
                {
                    if (_profile == null) cookieManager.DeleteAllCookies();
                    Close();
                }
            }
            catch (Exception ex)
            {
                Console.Error.WriteLine("Extraction failed: " + ex.Message);
            }
        }

        private bool WriteResult<T>(T result) => _completion.TryWrite(result, payload =>
        {
            string json = JsonSerializer.Serialize(payload);
            if (_outputPath == null)
            {
                Console.Out.Write(json);
                Console.Out.Flush();
            }
            else
            {
                File.WriteAllText(_outputPath, json);
            }
        });
    }
}
