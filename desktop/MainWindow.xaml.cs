using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Text.Json;
using System.Text.RegularExpressions;
using System.Windows;
using System.Windows.Threading;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.Wpf;
using Microsoft.Win32;

namespace Roch.Desktop;

public partial class MainWindow : Window
{
    private static readonly TimeSpan StartupCancellationTimeout = TimeSpan.FromSeconds(30);
    private static readonly TimeSpan ShutdownCleanupTimeout = TimeSpan.FromSeconds(30);
    private static readonly Regex FileRoute = new(
        @"^/api/(documents/[^/]+/(file|pdf-pages/[0-9]+)|document-tasks/[^/]+/(file|artifacts/[^/]+))$",
        RegexOptions.CultureInvariant, TimeSpan.FromMilliseconds(100));
    private static readonly HashSet<string> AppRoutes = new(StringComparer.Ordinal)
    {
        "/", "/dashboard", "/chat", "/conversation", "/search", "/import", "/documents", "/reports", "/webpage", "/settings"
    };

    private readonly LocalData data;
    private readonly LocalProcesses processes;
    private readonly CancellationTokenSource lifetime = new();
    private readonly DispatcherTimer backendMonitor = new() { Interval = TimeSpan.FromSeconds(1) };
    private CoreWebView2Environment? environment;
    private WebView2? workbench;
    private WebView2? preview;
    private TaskCompletionSource? busyOperation;
    private Task? shutdownCleanup;
    private bool busy => busyOperation is not null;
    private bool closing, backendStoppedForExit, allowClose, importPickerOpen;
    private ulong workbenchNavigation;

    public MainWindow(string dataRoot, bool showStartupSettings, bool setupModels = false)
    {
        InitializeComponent();
        manualStartup = showStartupSettings;
        this.setupModels = setupModels;
        data = new(dataRoot);
        processes = new(data);
        PostgresPort.Text = data.Storage.PostgresPort.ToString();
        MilvusPort.Text = data.Storage.MilvusPort.ToString();
        OcrEnabled.IsChecked = data.Storage.OcrEnabled;
        OcrPort.Text = data.Storage.OcrPort.ToString();
        if (DesktopEdition.Native)
        {
            MilvusOptions.Visibility = Visibility.Collapsed;
            OcrPortOptions.Visibility = Visibility.Collapsed;
        }
        backendMonitor.Tick += (_, _) =>
        {
            if (busy || closing || !processes.BackendExited) return;
            processes.ClearExitedBackend();
            ResetAfterBackendExit();
        };
        backendMonitor.Start();
        if (showStartupSettings)
        {
            AdvancedOptions.IsExpanded = true;
            PresentStartup(StartupGuide.Options);
        }
        else
            Loaded += async (_, _) => await StartAsync(startStorage: false);
        Closing += OnClosing;
        Closed += (_, _) => processes.LogShutdown("window.closed");
    }

    private async Task OpenWorkbenchAsync(string startPage, CancellationToken token)
    {
        var origin = processes.Origin!;
        var view = new WebView2();
        workbench = view;
        Workspace.Content = view;
        Workspace.Visibility = Visibility.Visible;
        await view.EnsureCoreWebView2Async(environment).WaitAsync(token);
        token.ThrowIfCancellationRequested();
        var core = view.CoreWebView2;
        ConfigureBrowser(core, origin, mainView: true);
        core.NavigationStarting += (_, args) =>
        {
            if (!args.Cancel) workbenchNavigation = args.NavigationId;
        };
        var cookie = core.CookieManager.CreateCookie("roch_desktop", processes.Token, "127.0.0.1", "/");
        cookie.IsHttpOnly = true;
        cookie.SameSite = CoreWebView2CookieSameSiteKind.Strict;
        core.CookieManager.AddOrUpdateCookie(cookie);
        core.WebMessageReceived += ReceiveMessage;
        core.NewWindowRequested += OpenWorkbenchLink;
        await core.AddScriptToExecuteOnDocumentCreatedAsync(
            "if (window === window.top) { Object.defineProperty(window, 'rochDesktop', { value: true }); "
            + (DesktopEdition.Native ? "Object.defineProperty(window, 'rochNative', { value: true }); " : "") + "}")
            .WaitAsync(token);
        token.ThrowIfCancellationRequested();
        core.Navigate(new Uri(origin, startPage).AbsoluteUri);
        StartupPanel.Visibility = Visibility.Collapsed;
    }

    private void ConfigureBrowser(CoreWebView2 browser, Uri origin, bool mainView)
    {
        browser.Settings.AreHostObjectsAllowed = false;
        browser.Settings.IsWebMessageEnabled = mainView;
        browser.Settings.AreDevToolsEnabled = false;
        browser.Settings.AreDefaultContextMenusEnabled = false;
        browser.Settings.IsStatusBarEnabled = false;
        browser.NavigationStarting += (_, args) =>
        {
            args.Cancel = !TrySameOrigin(args.Uri, origin, out var uri)
                || (mainView ? !AppRoutes.Contains(uri.AbsolutePath) : !FileRoute.IsMatch(uri.AbsolutePath));
        };
        browser.FrameNavigationStarting += (sender, args) =>
        {
            args.Cancel = !TrySameOrigin(args.Uri, origin, out _)
                && (mainView || !args.Uri.StartsWith("chrome-extension://", StringComparison.Ordinal));
        };
        browser.AddWebResourceRequestedFilter("*", CoreWebView2WebResourceContext.All,
            CoreWebView2WebResourceRequestSourceKinds.All);
        browser.WebResourceRequested += (sender, args) =>
        {
            if (TrySameOrigin(args.Request.Uri, origin, out _)) return;
            if (!Uri.TryCreate(args.Request.Uri, UriKind.Absolute, out var uri)
                || uri.Scheme is "http" or "https" or "file")
            {
                args.Response = environment!.CreateWebResourceResponse(Stream.Null, 403, "Forbidden", "");
            }
        };
        browser.PermissionRequested += (_, args) => args.State = CoreWebView2PermissionState.Deny;
        browser.DownloadStarting += (_, args) =>
        {
            var target = args.DownloadOperation.Uri;
            var isFile = TrySameOrigin(target, origin, out var uri) && FileRoute.IsMatch(uri.AbsolutePath);
            var isLocalBlob = target.StartsWith("blob:" + origin.AbsoluteUri, StringComparison.Ordinal);
            args.Handled = true;
            args.Cancel = true;
            if (!isFile && !isLocalBlob) return;
            using var deferral = args.GetDeferral();
            var suggestedName = Path.GetFileName(args.ResultFilePath);
            var dialog = new SaveFileDialog
            {
                Title = "保存文件",
                FileName = suggestedName,
                DefaultExt = Path.GetExtension(suggestedName),
                OverwritePrompt = true,
                AddExtension = true
            };
            if (dialog.ShowDialog(this) == true)
            {
                args.ResultFilePath = dialog.FileName;
                args.Cancel = false;
            }
        };
        if (!mainView) browser.NewWindowRequested += (_, args) => args.Handled = true;
    }

    private async void OpenWorkbenchLink(object? sender, CoreWebView2NewWindowRequestedEventArgs args)
    {
        args.Handled = true;
        if (closing || backendStoppedForExit || processes.Origin is not { } origin) return;
        var token = lifetime.Token;
        try
        {
            if (!TrySameOrigin(args.Uri, origin, out var file))
            {
                if (args.IsUserInitiated && sender is CoreWebView2 sourceBrowser
                    && TrySameOrigin(sourceBrowser.Source, origin, out var source)
                    && source.AbsolutePath == "/conversation"
                    && Uri.TryCreate(args.Uri, UriKind.Absolute, out var external)
                    && ((external.Scheme is "http" or "https" && !external.IsLoopback && external.UserInfo.Length == 0)
                        || external.Scheme == "mailto"))
                    OpenWithShell(external.AbsoluteUri);
                return;
            }
            if (!FileRoute.IsMatch(file.AbsolutePath)) return;

            using var response = await processes.ReadFileAsync(file, token);
            if (closing || token.IsCancellationRequested) return;
            response.EnsureSuccessStatusCode();
            var disposition = response.Content.Headers.ContentDisposition;
            var mediaType = response.Content.Headers.ContentType?.MediaType;
            if (disposition?.DispositionType == "attachment"
                || mediaType is not ("application/pdf" or "image/png"))
            {
                var fileName = disposition?.FileNameStar ?? disposition?.FileName?.Trim('"') ?? "Roch.pdf";
                await SaveFileAsync(response, Path.GetFileName(fileName));
                return;
            }

            preview?.Dispose();
            var view = new WebView2();
            preview = view;
            PreviewContent.Content = view;
            Workspace.Visibility = Visibility.Collapsed;
            Preview.Visibility = Visibility.Visible;
            await view.EnsureCoreWebView2Async(environment).WaitAsync(token);
            if (closing || token.IsCancellationRequested || preview != view) return;
            var browser = view.CoreWebView2;
            ConfigureBrowser(browser, origin, mainView: false);
            browser.Navigate(file.AbsoluteUri);
        }
        catch (Exception error)
        {
            if (closing || token.IsCancellationRequested) return;
            ClosePreview(this, new RoutedEventArgs());
            MessageBox.Show(this, error.Message, "无法打开文件");
        }
    }

    private async Task SaveFileAsync(System.Net.Http.HttpResponseMessage response, string fileName)
    {
        var dialog = new SaveFileDialog { Title = "保存文件", FileName = fileName, OverwritePrompt = true };
        if (dialog.ShowDialog(this) != true) return;
        var temporary = Path.Combine(Path.GetDirectoryName(dialog.FileName)!, ".roch-" + Guid.NewGuid().ToString("N") + ".tmp");
        try
        {
            await using (var output = new FileStream(temporary, FileMode.CreateNew, FileAccess.Write, FileShare.None))
                await response.Content.CopyToAsync(output, lifetime.Token);
            File.Move(temporary, dialog.FileName, overwrite: true);
        }
        finally { File.Delete(temporary); }
    }

    private async void ReceiveMessage(object? sender, CoreWebView2WebMessageReceivedEventArgs args)
    {
        if (workbench?.CoreWebView2 is not { } core || processes.Origin is not { } origin
            || !TrySameOrigin(args.Source, origin, out var source) || !AppRoutes.Contains(source.AbsolutePath)
            || !TrySameOrigin(core.Source, origin, out var current) || !AppRoutes.Contains(current.AbsolutePath)) return;

        string? id = null;
        var restart = false;
        try
        {
            if (args.WebMessageAsJson.Length > 16_384) return;
            using var message = JsonDocument.Parse(args.WebMessageAsJson);
            var root = message.RootElement;
            id = root.GetProperty("id").GetString();
            if (id is null || id.Length is < 1 or > 24 || !id.All(char.IsAsciiDigit)) return;
            if (busy || closing || backendStoppedForExit) throw new InvalidOperationException("Roch 正在启动或退出，请稍后再试。");
            object? value;
            switch (root.GetProperty("action").GetString())
            {
                case "chooseDirectory":
                    var dialog = new OpenFolderDialog { Title = "选择报告输出目录" };
                    value = dialog.ShowDialog(this) == true ? dialog.FolderName : null;
                    break;
                case "chooseImportFiles":
                    if (source.AbsolutePath != "/import" || current.AbsolutePath != "/import")
                        throw new InvalidOperationException("请在导入文档页选择文件。");
                    await ChooseImportFilesAsync(core, origin, id);
                    return;
                case "credentialStatus":
                    value = data.CredentialStatus();
                    break;
                case "saveCredentials":
                    var updates = root.GetProperty("credentials").Deserialize<Dictionary<string, string>>()
                        ?? throw new ArgumentException("密钥格式无效。");
                    data.UpdateCredentials(updates);
                    value = null;
                    break;
                case "openLmStudioDownload":
                    if (source.AbsolutePath != "/settings" || current.AbsolutePath != "/settings")
                        throw new InvalidOperationException("请从 Roch 设置页打开 LM Studio 下载。");
                    OpenWithShell(StartupGuide.OfficialUrl(StartupAction.ModelDownload)!);
                    value = null;
                    break;
#if ROCH_NATIVE_BUILD
                case "nativeModelStatus":
                case "prepareNativeModels":
                case "downloadNativeModels":
                case "nativeModelDownloadStatus":
                case "cancelNativeModelDownload":
                    if (source.AbsolutePath != "/settings" || current.AbsolutePath != "/settings")
                        throw new InvalidOperationException("请从 Roch 设置页管理本机模型。");
                    value = await HandleNativeModelMessageAsync(root);
                    break;
#endif
                case "restart":
                    SetBusy(true);
                    try { await processes.StopAsync(restart: true); }
                    finally { SetBusy(false); }
                    restart = true;
                    value = null;
                    break;
                default:
                    throw new ArgumentException("不支持的桌面操作。");
            }
            if (!closing && workbench?.CoreWebView2 == core)
                core.PostWebMessageAsJson(JsonSerializer.Serialize(new { id, ok = true, value }));
        }
        catch (Exception error)
        {
            if (!closing && id is not null && workbench?.CoreWebView2 == core)
                core.PostWebMessageAsJson(JsonSerializer.Serialize(new { id, ok = false, error = error.Message }));
        }
        if (restart) await StartAsync(startStorage: false);
    }

    private async Task ChooseImportFilesAsync(CoreWebView2 core, Uri origin, string id)
    {
        if (importPickerOpen) throw new InvalidOperationException("文件选择窗口已打开。");
        importPickerOpen = true;
        var navigation = workbenchNavigation;
        try
        {
            var files = await ImportFilePicker.ShowAsync();
            if (closing || workbench?.CoreWebView2 != core || navigation != workbenchNavigation) return;

            var reply = JsonSerializer.Serialize(new { id, ok = true });
            if (files.Length == 0 || !TrySameOrigin(core.Source, origin, out var current) || current.AbsolutePath != "/import")
            {
                core.PostWebMessageAsJson(reply);
                return;
            }

            var handles = new List<object>(files.Length);
            foreach (var file in files)
                handles.Add(environment!.CreateWebFileSystemFileHandle(file, CoreWebView2FileSystemHandlePermission.ReadOnly));
            core.PostWebMessageAsJson(reply, handles);
        }
        finally { importPickerOpen = false; }
    }

    private static bool TrySameOrigin(string source, Uri origin, out Uri result)
    {
        if (Uri.TryCreate(source, UriKind.Absolute, out var uri) && uri.Scheme == origin.Scheme
            && uri.Host == origin.Host && uri.Port == origin.Port && uri.UserInfo.Length == 0)
        {
            result = uri;
            return true;
        }

        result = null!;
        return false;
    }

    private void ClosePreview(object sender, RoutedEventArgs e)
    {
        Preview.Visibility = Visibility.Collapsed;
        if (workbench is not null) Workspace.Visibility = Visibility.Visible;
    }

    private void DisposeViews()
    {
        Preview.Visibility = Workspace.Visibility = Visibility.Collapsed;
        var previewToDispose = preview;
        var workbenchToDispose = workbench;
        preview = workbench = null;
        try { previewToDispose?.Dispose(); }
        finally
        {
            try { workbenchToDispose?.Dispose(); }
            finally { PreviewContent.Content = Workspace.Content = null; }
        }
    }

    private void RetryShutdown(object sender, RoutedEventArgs e) => Close();

    private async void OnClosing(object? sender, CancelEventArgs e)
    {
        if (allowClose) return;
        e.Cancel = true;
        if (closing) return;
        closing = true;
        ShutdownStatus.Visibility = Visibility.Visible;
        ShutdownRetry.Visibility = Visibility.Collapsed;
        ShutdownMessage.Text = "正在退出 Roch…";
        StartupPanel.IsEnabled = Workspace.IsEnabled = Preview.IsEnabled = false;
        var interruptedStartup = false;
        var stage = "window.close-request";

        // A fast close must still return to WPF before calling Close again.
        await Dispatcher.Yield(DispatcherPriority.Background);
        try
        {
            processes.LogShutdown(stage);
            if (!backendStoppedForExit)
            {
                stage = "startup.cancel";
                interruptedStartup = startupOperation is not null;
                var pendingOperation = busyOperation?.Task;
                if (pendingOperation is not null)
                {
                    processes.LogShutdown(stage);
                    startupOperation?.Cancel();
                    await pendingOperation.WaitAsync(StartupCancellationTimeout);
                }

                stage = "backend.stop";
                if (!await StopBackendForExitAsync()) return;
                backendStoppedForExit = true;
                backendMonitor.Stop();
                lifetime.Cancel();
            }

            stage = "services.cleanup";
            if (shutdownCleanup is { IsCompletedSuccessfully: false, IsCompleted: true }) shutdownCleanup = null;
            shutdownCleanup ??= Task.Run(processes.DisposeOwnedServicesAsync);
            await shutdownCleanup.WaitAsync(ShutdownCleanupTimeout);

            stage = "webview.dispose";
            processes.LogShutdown(stage);
            DisposeViews();
            processes.LogShutdown("webview.disposed");
            lifetime.Dispose();
            allowClose = true;
            Close();
        }
        catch (Exception error)
        {
            processes.LogShutdown(stage, error);
            if (backendStoppedForExit)
            {
                ShutdownMessage.Text = "退出清理尚未完成。请重试退出，或查看启动器日志。";
                ShutdownRetry.Visibility = Visibility.Visible;
            }
            else
                MessageBox.Show(this, "尚未完成退出。请稍后重试，或查看启动器日志。", "退出 Roch",
                    MessageBoxButton.OK, MessageBoxImage.Warning);
        }
        finally
        {
            closing = false;
            if (!backendStoppedForExit)
            {
                ShutdownStatus.Visibility = Visibility.Collapsed;
                StartupPanel.IsEnabled = Workspace.IsEnabled = Preview.IsEnabled = true;
                if (interruptedStartup && !busy && StartupPanel.Visibility == Visibility.Visible)
                    RestoreStartupAfterCancelledClose();
            }
        }
    }

    private async Task<bool> StopBackendForExitAsync()
    {
        try { await processes.StopAsync(restart: false); }
        catch (Exception error)
        {
            processes.LogShutdown("backend.stop", error);
            var answer = MessageBox.Show(this, error.Message + "\n\n是否强制结束本次 Roch 后端？未完成的任务可能中断。",
                "退出 Roch", MessageBoxButton.YesNo, MessageBoxImage.Warning, MessageBoxResult.No);
            if (answer != MessageBoxResult.Yes) return false;
            processes.LogShutdown("backend.force-confirmed");
            await processes.ForceStopAsync();
            processes.LogShutdown("backend.exited");
        }
        return true;
    }

    private static void OpenWithShell(string target)
    {
        using var shellProcess = Process.Start(new ProcessStartInfo(target) { UseShellExecute = true });
    }
}
