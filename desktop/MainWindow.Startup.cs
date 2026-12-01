using System.ComponentModel;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using Microsoft.Web.WebView2.Core;

namespace Roch.Desktop;

public partial class MainWindow
{
    private enum StartupStep { WebView, Docker, Storage, Ocr, Backend, Models }

    private sealed record StartupRow(string Name, string Status);

    private static readonly (StartupStep Step, string Name)[] StartupSteps =
    [
        (StartupStep.WebView, "WebView2"),
        (StartupStep.Docker, "Docker Desktop"),
        (StartupStep.Storage, "Roch 存储服务"),
        (StartupStep.Ocr, "扫描 PDF 识别"),
        (StartupStep.Backend, "Roch 后端"),
        (StartupStep.Models, "LM Studio")
    ];

    private readonly bool manualStartup;
    private bool setupModels;
    private readonly Dictionary<StartupStep, string> startupChecks = new();
    private StartupStep activeStartupStep;
    private StartupAction? primaryStartupAction;
    private string? readyRoute;
    private string? openingRoute;
    private CancellationTokenSource? startupOperation;

    private async Task StartAsync(bool startStorage)
    {
        if (busy || closing || backendStoppedForExit) return;
        using var operation = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
        startupOperation = operation;
        var token = operation.Token;
        SetBusy(true);
        readyRoute = openingRoute = null;
        startupChecks.Clear();
        try
        {
            DisposeViews();
            CheckStep(StartupStep.WebView, "正在检查本机依赖", "正在确认工作台所需的组件。");
            CoreWebView2Environment.GetAvailableBrowserVersionString();
            MarkReady(StartupStep.WebView);

            CheckStep(StartupStep.Backend, "正在检查 Roch 安装文件", "确认随包的运行文件就绪后，将检查本机存储服务。");
            processes.CheckInstallation();
            startupChecks.Remove(StartupStep.Backend);

            if (!DesktopEdition.Native)
            {
                CheckStep(StartupStep.Docker, "正在检查 Docker Desktop", "正在检查 Linux 容器引擎和 Compose。");
                await processes.CheckDockerAsync(token);
                MarkReady(StartupStep.Docker);
            }

            if (!ApplyStartupOptions()) return;

            CheckStep(StartupStep.Storage,
                DesktopEdition.Native ? "正在启动本机 PostgreSQL" :
                startStorage ? "正在启动存储服务" : "正在检查存储服务",
                DesktopEdition.Native ? "正在准备 Roch 专用数据库和向量扩展。" :
                startStorage ? "首次启动可能需要下载镜像，请等待服务健康检查完成。" : "正在检查本机 PostgreSQL 和 Milvus。");
            if (startStorage || DesktopEdition.Native) await processes.StartStorageAsync(token);
            await processes.CheckStorageAsync(token);
            MarkReady(StartupStep.Storage);

            if (data.Storage.OcrEnabled)
                CheckStep(StartupStep.Ocr, "正在启动扫描 PDF 识别", DesktopEdition.Native ? "正在加载已校验的本地 OCR 模型。" : "首次构建可能需要下载依赖和模型。");
            await processes.ConfigureOcrAsync(token);
            startupChecks[StartupStep.Ocr] = data.Storage.OcrEnabled ? "已就绪" : "未启用";

            CheckStep(StartupStep.Backend, "正在启动 Roch 后端", "存储已就绪，正在连接本地工作台。");
            readyRoute = await StartBackendWithConfirmationAsync(token);
            if (readyRoute is null) return;
            MarkReady(StartupStep.Backend);

            var modelStatus = await ReportModelStatusAsync(token);
            if (setupModels || modelStatus == StartupModelStatus.Ready && !manualStartup)
            {
                CheckStep(StartupStep.WebView, "正在打开工作台", "正在打开 Roch 窗口。");
                await OpenReadyWorkbenchAsync(setupModels ? "/settings" : readyRoute, token);
                setupModels = false;
            }
        }
        catch (OperationCanceledException) when (token.IsCancellationRequested) { }
        catch (Exception error)
        {
            if (!token.IsCancellationRequested) await FailStartupAsync(error);
        }
        finally
        {
            startupOperation = null;
            SetBusy(false);
            RestoreAfterInterruptedStartup(token);
        }
    }

    private bool ApplyStartupOptions()
    {
        try
        {
            int postgres = ReadPort(PostgresPort.Text);
            int milvus = ReadPort(MilvusPort.Text);
            var ocrEnabled = OcrEnabled.IsChecked == true;
            var ocrPort = ocrEnabled ? ReadPort(OcrPort.Text) : data.Storage.OcrPort;
            if (postgres != data.Storage.PostgresPort || milvus != data.Storage.MilvusPort
                || ocrEnabled != data.Storage.OcrEnabled || ocrPort != data.Storage.OcrPort)
                data.SaveStorage(postgres, milvus, ocrEnabled, ocrPort);
            return true;
        }
        catch (ArgumentException error)
        {
            PresentStartup(StartupGuide.SettingsInvalid(error.Message));
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException)
        {
            processes.LogStartupFailure(error);
            PresentStartup(StartupGuide.SettingsInvalid("无法保存启动选项。检查当前 Windows 用户对 Roch 数据目录的写入权限。"));
        }
        return false;
    }

    private async Task<string?> StartBackendWithConfirmationAsync(CancellationToken token)
    {
        try
        {
            return await processes.StartBackendAsync(upgradeConfirmed: false, token);
        }
        catch (LegacyUpgradeRequiredException) { }

        const string message = "检测到旧版 Roch 数据，需要升级数据库。请先按 Windows 使用说明备份本机数据、自选报告目录、已停止的 Roch 存储卷，并保留旧安装包。\n\n是否已完成备份并继续升级？";
        if (closing || MessageBox.Show(this, message, "升级 Roch 数据", MessageBoxButton.YesNo,
                MessageBoxImage.Warning, MessageBoxResult.No) != MessageBoxResult.Yes)
        {
            startupChecks[StartupStep.Backend] = "等待备份";
            PresentStartup(StartupGuide.UpgradePaused);
            return null;
        }

        CheckStep(StartupStep.Storage, "正在复查存储服务", "确认存储就绪后，将启动已批准的升级。");
        await processes.CheckStorageAsync(token);
        MarkReady(StartupStep.Storage);
        CheckStep(StartupStep.Backend, "正在升级并启动 Roch 后端", "请等待数据库升级完成。");
        return await processes.StartBackendAsync(upgradeConfirmed: true, token);
    }

    private async Task<StartupModelStatus> ReportModelStatusAsync(CancellationToken token)
    {
        CheckStep(StartupStep.Models, "正在检测 LM Studio", "正在读取本地模型列表。");
        var status = await processes.CheckModelsAsync(token);
        startupChecks[StartupStep.Models] = status switch
        {
            StartupModelStatus.Ready => "已检测到模型",
            StartupModelStatus.ServiceUnavailable => "服务未连接",
            StartupModelStatus.ModelsMissing => "缺少模型",
            StartupModelStatus.ConfiguredModelsUnavailable => "模型不可用",
            StartupModelStatus.RestartRequired => "待重启",
            _ => "待配置"
        };
        PresentStartup(StartupGuide.Models(status));
        return status;
    }

    private async Task OpenReadyWorkbenchAsync(string route, CancellationToken token)
    {
        openingRoute = route;
        token.ThrowIfCancellationRequested();
        environment ??= await CoreWebView2Environment.CreateAsync(userDataFolder: Path.Combine(data.Root, "webview")).WaitAsync(token);
        token.ThrowIfCancellationRequested();
        await OpenWorkbenchAsync(route, token);
        MarkReady(StartupStep.WebView);
        openingRoute = null;
    }

    private async Task UseReadyWorkbenchAsync(StartupAction action)
    {
        if (readyRoute is null || busy || closing || backendStoppedForExit) return;
        using var operation = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
        startupOperation = operation;
        var token = operation.Token;
        SetBusy(true);
        try
        {
            if (action == StartupAction.RefreshModels)
            {
                // Refresh against the running backend so rechecking the optional service cannot restart Roch.
                await ReportModelStatusAsync(token);
            }
            else
            {
                CheckStep(StartupStep.WebView, "正在打开工作台", "正在打开 Roch 窗口。");
                var route = action switch
                {
                    StartupAction.ConfigureModels => "/settings",
                    StartupAction.ReopenWorkbench => openingRoute ?? readyRoute,
                    _ => "/dashboard"
                };
                await OpenReadyWorkbenchAsync(route, token);
            }
        }
        catch (OperationCanceledException) when (token.IsCancellationRequested) { }
        catch (Exception error)
        {
            if (!token.IsCancellationRequested) await FailStartupAsync(error);
        }
        finally
        {
            startupOperation = null;
            SetBusy(false);
            RestoreAfterInterruptedStartup(token);
        }
    }

    private async Task FailStartupAsync(Exception error)
    {
        processes.LogStartupFailure(error);
        DisposeViews();
        if (openingRoute is not null && readyRoute is not null && !processes.BackendExited)
        {
            environment = null;
            startupChecks[StartupStep.WebView] = "需处理";
            PresentStartup(StartupGuide.WorkbenchOpenFailed(error is WebView2RuntimeNotFoundException));
            return;
        }

        readyRoute = openingRoute = null;
        try { await processes.ForceStopAsync(); }
        catch (Exception stopError) { processes.LogStartupFailure(stopError); }
        var notice = StartupGuide.BackendFailed;
        var step = activeStartupStep;
        if (error is WebView2RuntimeNotFoundException)
        {
            step = StartupStep.WebView;
            notice = DesktopEdition.Native ? StartupGuide.NativeWebViewMissing : StartupGuide.WebViewMissing;
        }
        else if (error is StartupDiagnosticException dependency)
        {
            step = dependency.Issue switch
            {
                StartupIssue.DockerMissing or StartupIssue.DockerCliUnavailable or StartupIssue.DockerEngineUnavailable
                    or StartupIssue.DockerComposeUnavailable => StartupStep.Docker,
                StartupIssue.OcrFailed => StartupStep.Ocr,
                StartupIssue.InstallationIncomplete => StartupStep.Backend,
                _ => StartupStep.Storage
            };
            notice = DesktopEdition.Native ? StartupGuide.NativeFailure(dependency.Issue) : StartupGuide.Failure(dependency.Issue);
        }
        else if (step == StartupStep.WebView)
        {
            notice = StartupGuide.WebViewFailed;
        }
        if (step != activeStartupStep && startupChecks.GetValueOrDefault(activeStartupStep) == "检查中")
            startupChecks.Remove(activeStartupStep);
        startupChecks[step] = "需处理";
        PresentStartup(notice);
    }

    private void RestoreStartupAfterCancelledClose()
    {
        openingRoute = null;
        DisposeViews();
        if (readyRoute is null)
        {
            startupChecks.Clear();
            PresentStartup(StartupGuide.Options);
            return;
        }

        MarkReady(StartupStep.WebView);
        startupChecks[StartupStep.Models] = "待检查";
        PresentStartup(StartupGuide.ModelCheckInterrupted);
    }

    private void RestoreAfterInterruptedStartup(CancellationToken token)
    {
        if (token.IsCancellationRequested && !closing && !backendStoppedForExit && StartupPanel.Visibility == Visibility.Visible)
            RestoreStartupAfterCancelledClose();
    }

    private void ResetAfterBackendExit()
    {
        readyRoute = openingRoute = null;
        DisposeViews();
        startupChecks[StartupStep.Backend] = "已退出";
        startupChecks.Remove(StartupStep.Models);
        PresentStartup(StartupGuide.BackendFailed);
    }

    private static int ReadPort(string value) => int.TryParse(value, out var port)
        ? port : throw new ArgumentException("请输入有效的本机端口。");

    private void CheckStep(StartupStep step, string title, string detail)
    {
        activeStartupStep = step;
        startupChecks[step] = "检查中";
        PresentStartup(new(title, detail), checking: true);
    }

    private void MarkReady(StartupStep step) => startupChecks[step] = "已就绪";

    private void PresentStartup(StartupNotice notice, bool checking = false)
    {
        StartupStatus.Text = notice.Title;
        StartupDetail.Text = notice.Detail;
        StartupProgress.Visibility = checking ? Visibility.Visible : Visibility.Collapsed;
        primaryStartupAction = notice.Primary?.Action;
        StartupPrimary.Content = notice.Primary?.Label;
        StartupPrimary.Visibility = notice.Primary is null ? Visibility.Collapsed : Visibility.Visible;
        StartupSecondary.ItemsSource = notice.Links;
        StartupStatusRows.ItemsSource = StartupSteps
            .Where(item => !DesktopEdition.Native || item.Step != StartupStep.Docker)
            .Where(item => item.Step != StartupStep.Ocr || data.Storage.OcrEnabled || startupChecks.ContainsKey(item.Step))
            .Select(item => new StartupRow(item.Name, startupChecks.GetValueOrDefault(item.Step, "待检查")))
            .ToArray();
        StartupPanel.Visibility = Visibility.Visible;
    }

    private void SetBusy(bool value)
    {
        if (value)
            busyOperation = new(TaskCreationOptions.RunContinuationsAsynchronously);
        else
        {
            var completed = busyOperation;
            busyOperation = null;
            completed?.SetResult();
        }
        StartupPrimary.IsEnabled = !value;
        StartupSecondary.IsEnabled = !value;
        StartupOptionsFields.IsEnabled = !value && readyRoute is null;
    }

    private async void StartupPrimaryClicked(object sender, RoutedEventArgs e)
    {
        if (primaryStartupAction is { } action)
            await RunStartupActionAsync(action);
    }

    private async void StartupSecondaryClicked(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: StartupLink link })
            await RunStartupActionAsync(link.Action);
    }

    private async Task RunStartupActionAsync(StartupAction action)
    {
        if (busy || closing || backendStoppedForExit) return;
        switch (action)
        {
            case StartupAction.Retry:
            case StartupAction.StartStorage:
            case StartupAction.DisableOcr:
                if (action == StartupAction.DisableOcr) OcrEnabled.IsChecked = false;
                await StartAsync(startStorage: action == StartupAction.StartStorage);
                break;
            case StartupAction.Continue:
            case StartupAction.ConfigureModels:
            case StartupAction.ReopenWorkbench:
            case StartupAction.RefreshModels:
                await UseReadyWorkbenchAsync(action);
                break;
            case StartupAction.Advanced:
                AdvancedOptions.IsExpanded = true;
                AdvancedOptions.BringIntoView();
                PostgresPort.Focus();
                break;
            case StartupAction.RochGuide:
                var guide = Path.Combine(AppContext.BaseDirectory, "WINDOWS.md");
                if (File.Exists(guide))
                    TryOpenStartupTarget(guide);
                else
                    MessageBox.Show(this, "请重新运行最初下载的 Roch 安装包，并使用当前安装目录。", "修复 Roch 安装");
                break;
#if ROCH_NATIVE_BUILD
            case StartupAction.PrepareComponents:
                var installer = new NativeInstallWindow(data) { Owner = this };
                installer.ShowDialog();
                OcrEnabled.IsChecked = data.Storage.OcrEnabled;
                if (installer.Completed) await StartAsync(startStorage: false);
                break;
#endif
            default:
                if (StartupGuide.OfficialUrl(action) is { } url)
                    TryOpenStartupTarget(url);
                break;
        }
    }

    private void OpenLogs(object sender, RoutedEventArgs e) => TryOpenStartupTarget(data.Logs);

    private void TryOpenStartupTarget(string target)
    {
        try { OpenWithShell(target); }
        catch (Exception error) when (error is Win32Exception or InvalidOperationException)
        {
            processes.LogStartupFailure(error);
            MessageBox.Show(this, target, "未能自动打开，可复制此地址");
        }
    }
}
