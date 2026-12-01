using System.Diagnostics;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using Microsoft.Web.WebView2.Core;

namespace Roch.Desktop;

internal sealed class NativeInstallWindow : Window
{
    private readonly LocalData data;
    private readonly NativeModelService modelService;
    private readonly bool initializeStorage;
    private readonly CancellationTokenSource lifetime = new();
    private readonly TextBlock summary = new() { TextWrapping = TextWrapping.Wrap, FontSize = 14 };
    private readonly TextBlock status = new() { TextWrapping = TextWrapping.Wrap, FontSize = 14 };
    private readonly CheckBox ocr = new() { Content = "启用扫描 PDF 识别并准备 OCR 权重", Margin = new(0, 12, 0, 9) };
    private readonly CheckBox installModel = new() { Content = "缺少模型服务时安装并启动官方 llmster", Margin = new(0, 1, 0, 12) };
    private readonly TextBox origin = new() { MinWidth = 250, Padding = new(8, 5, 8, 5) };
    private readonly PasswordBox password = new() { MinWidth = 250, Padding = new(8, 5, 8, 5) };
    private readonly ProgressBar progress = new() { Height = 7, Margin = new(0, 16, 0, 8), Visibility = Visibility.Collapsed };
    private readonly Button start = new() { Content = "安装所选组件", Padding = new(15, 7, 15, 7), IsDefault = true };
    private readonly Button cancel = new() { Content = "取消", Padding = new(15, 7, 15, 7), Margin = new(8, 0, 0, 0), IsCancel = true };
    private bool working;
    private bool closeRequested;

    internal bool Completed { get; private set; }
    internal string? ConnectedOrigin { get; private set; }

    internal NativeInstallWindow(LocalData data, bool initializeStorage = false)
    {
        this.data = data;
        this.initializeStorage = initializeStorage;
        modelService = new(data);
        Title = "Roch Native · 本机组件";
        Width = 680;
        Height = 570;
        MinWidth = 470;
        MinHeight = 420;
        WindowStartupLocation = WindowStartupLocation.CenterScreen;
        Background = SystemColors.WindowBrush;
        Foreground = SystemColors.WindowTextBrush;
        var panel = new StackPanel { Margin = new(32, 26, 32, 26) };
        Content = new ScrollViewer { Content = panel, VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
        panel.Children.Add(new TextBlock
        {
            Text = "准备本机组件", FontSize = 28, FontWeight = FontWeights.SemiBold, Margin = new(0, 0, 0, 10)
        });
        panel.Children.Add(summary);
        panel.Children.Add(ocr);
        panel.Children.Add(installModel);
        var advanced = new Expander { Header = "已有模型服务的地址与令牌", Margin = new(0, 2, 0, 9) };
        var connection = new StackPanel { Margin = new(0, 8, 0, 0) };
        connection.Children.Add(new Label { Content = "本机地址", Target = origin });
        connection.Children.Add(origin);
        connection.Children.Add(new Label { Content = "API 令牌（服务启用认证时填写）", Target = password });
        connection.Children.Add(password);
        advanced.Content = connection;
        panel.Children.Add(advanced);
        panel.Children.Add(progress);
        panel.Children.Add(status);
        var actions = new StackPanel { Orientation = Orientation.Horizontal, Margin = new(0, 16, 0, 0) };
        actions.Children.Add(start);
        actions.Children.Add(cancel);
        panel.Children.Add(actions);
        ocr.IsChecked = data.Storage.OcrEnabled;
        origin.Text = modelService.CurrentOrigin;
        installModel.Checked += (_, _) => ShowPlan();
        installModel.Unchecked += (_, _) => ShowPlan();
        ocr.Checked += (_, _) => ShowPlan();
        ocr.Unchecked += (_, _) => ShowPlan();
        start.Click += async (_, _) => await PrepareAsync();
        cancel.Click += (_, _) => Close();
        Loaded += async (_, _) => await DetectAsync(advanced);
        Closing += (_, args) =>
        {
            if (!working) return;
            args.Cancel = true;
            closeRequested = true;
            lifetime.Cancel();
        };
        Closed += (_, _) =>
        {
            modelService.Dispose();
            lifetime.Dispose();
        };
        ShowPlan();
    }

    private bool webViewReady = HasWebView();
    private bool ocrReady;
    private bool checking = true;

    private async Task DetectAsync(Expander advanced)
    {
        working = true;
        start.IsEnabled = false;
        try
        {
            if (ocr.IsChecked == true)
            {
                try { await NativeComponents.VerifyOcrAsync(data.Root, lifetime.Token); ocrReady = true; }
                catch (Exception error) when (error is IOException or InvalidDataException) { }
            }
            var probe = await modelService.ProbeAsync(origin.Text, null, lifetime.Token);
            if (probe == LocalModelProbe.Missing && await modelService.DiscoverAsync(lifetime.Token) is { } existing)
            {
                origin.Text = existing;
                probe = LocalModelProbe.Ready;
            }
            if (probe == LocalModelProbe.Ready)
            {
                ConnectedOrigin = NativeModelService.Normalize(origin.Text);
                status.Text = "检测到可用的本机模型服务，会复用已有模型。";
            }
            else if (probe == LocalModelProbe.AuthenticationRequired)
            {
                advanced.IsExpanded = true;
                status.Text = "检测到需要令牌的模型服务。填写后可直接复用。";
            }
            else
            {
                status.Text = modelService.HasLocalCli ? "检测到本机模型命令。勾选上方选项可以尝试启动。" :
                    "当前没有可用的本机模型服务。可勾选在线安装，也可稍后设置。";
            }
        }
        catch (OperationCanceledException) when (closeRequested) { }
        catch (Exception error) { status.Text = error.Message; }
        finally
        {
            working = checking = false;
            start.IsEnabled = true;
            if (closeRequested) Close();
            else ShowPlan();
        }
    }

    private void ShowPlan()
    {
        try
        {
            var manifest = NativeComponents.Manifest();
            var lines = new List<string>
            {
                "随包提供 Java、.NET、PostgreSQL、pgvector 和 Windows OCR 运行环境。",
                webViewReady ? "WebView2 Runtime 已就绪。" : $"将下载 WebView2 Runtime（{FormatSize(manifest.WebView.Size)}）。"
            };
            if (ocr.IsChecked == true)
                lines.Add(ocrReady ? "已校验的 OCR 权重可复用。" : $"将准备 OCR 权重（最多 {FormatSize(NativeComponents.OcrManifest().Archives.Sum(archive => archive.Size))}）。");
            if (installModel.IsChecked == true && ConnectedOrigin is null && !modelService.HasLocalCli)
                lines.Add($"将下载官方 llmster（{FormatSize(manifest.Llmster.Size)}）。");
            if (!checking && ConnectedOrigin is not null) lines.Add("模型服务可复用。");
            summary.Text = string.Join(Environment.NewLine, lines);
        }
        catch (Exception error) { summary.Text = $"组件清单读取失败。{error.Message}"; }
    }

    private async Task PrepareAsync()
    {
        if (working) return;
        working = true;
        start.IsEnabled = false;
        ocr.IsEnabled = installModel.IsEnabled = origin.IsEnabled = password.IsEnabled = false;
        progress.Visibility = Visibility.Visible;
        progress.IsIndeterminate = true;
        var token = lifetime.Token;
        var reporter = new Progress<NativeProgress>(value =>
        {
            if (!working) return;
            progress.IsIndeterminate = value.Total is not > 0;
            if (value.Total is > 0) progress.Value = Math.Clamp(value.Bytes * 100d / value.Total.Value, 0, 100);
            status.Text = $"{value.Component} · {FormatSize(value.Bytes)}"
                + (value.Total is > 0 ? $" / {FormatSize(value.Total.Value)}" : "");
        });
        try
        {
            if (!HasWebView())
            {
                var setup = await NativeComponents.DownloadAsync(data.Root, NativeComponents.Manifest().WebView, reporter, token);
                status.Text = "正在安装 Microsoft WebView2 Runtime…";
                await RunWebViewSetupAsync(setup, token);
                if (!HasWebView()) throw new InvalidOperationException("WebView2 安装后尚未可用，请重试。");
            }
            webViewReady = true;
            if (initializeStorage)
            {
                status.Text = "正在初始化并检查 Roch 专用 PostgreSQL…";
                await using var postgres = new NativePostgres(data);
                postgres.CheckInstallation();
                await postgres.StartAsync(token);
            }
            var enabled = ocr.IsChecked == true;
            if (enabled)
            {
                await NativeComponents.PrepareOcrAsync(data.Root, reporter, token);
                ocrReady = true;
            }
            if (data.Storage.OcrEnabled != enabled)
                data.SaveStorage(data.Storage.PostgresPort, data.Storage.MilvusPort, enabled, data.Storage.OcrPort);

            var address = NativeModelService.Normalize(origin.Text);
            var supplied = password.Password.Length == 0 ? null : password.Password.Trim();
            var probe = await modelService.ProbeAsync(address, supplied, token);
            if (probe == LocalModelProbe.Ready)
            {
                await modelService.ConnectAsync(address, supplied, token);
                ConnectedOrigin = address;
            }
            else if (supplied is not null || address != NativeModelService.DefaultOrigin && address != modelService.CurrentOrigin)
            {
                await modelService.ConnectAsync(address, supplied, token);
            }
            else if (installModel.IsChecked == true)
            {
                status.Text = "正在准备本机 llmster…";
                ConnectedOrigin = await modelService.InstallOrStartAsync(reporter, token);
            }

            Completed = true;
        }
        catch (OperationCanceledException) when (closeRequested) { }
        catch (Exception error)
        {
            status.Text = $"{error.Message} 已校验的下载会保留。可重试，或取消对应可选组件。";
            start.Content = "重试";
        }
        finally
        {
            working = false;
            if (Completed || closeRequested) Close();
            else
            {
                progress.Visibility = Visibility.Collapsed;
                start.IsEnabled = true;
                ocr.IsEnabled = installModel.IsEnabled = origin.IsEnabled = password.IsEnabled = true;
                ShowPlan();
            }
        }
    }

    private static bool HasWebView()
    {
        try { return !string.IsNullOrWhiteSpace(CoreWebView2Environment.GetAvailableBrowserVersionString()); }
        catch (WebView2RuntimeNotFoundException) { return false; }
    }

    private static async Task RunWebViewSetupAsync(string installer, CancellationToken token)
    {
        var info = new ProcessStartInfo(installer) { UseShellExecute = false, CreateNoWindow = true };
        info.ArgumentList.Add("/silent");
        info.ArgumentList.Add("/install");
        using var process = Process.Start(info) ?? throw new InvalidOperationException("无法启动 WebView2 安装程序。");
        try { await process.WaitForExitAsync(token); }
        catch (OperationCanceledException)
        {
            if (!process.HasExited) process.Kill(entireProcessTree: true);
            throw;
        }
        if (!HasWebView() && process.ExitCode != 0)
            throw new InvalidOperationException($"Microsoft WebView2 安装失败（退出码 {process.ExitCode}）。");
    }

    internal static string FormatSize(long bytes) => bytes >= 1024L * 1024
        ? $"{bytes / (1024d * 1024):N1} MB" : $"{bytes / 1024d:N1} KB";
}
