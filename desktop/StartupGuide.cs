namespace Roch.Desktop;

internal enum StartupAction
{
    Retry, StartStorage, Advanced, DisableOcr, Continue, ConfigureModels, RefreshModels, ReopenWorkbench,
    DockerWebsite, DockerInstall, DockerWsl, WebViewDownload, ModelDownload, ModelTutorial, RochGuide, PrepareComponents
}

internal sealed record StartupLink(string Label, StartupAction Action);
internal sealed record StartupNotice(string Title, string Detail, StartupLink? Primary = null, StartupLink[]? Links = null);

internal static class StartupGuide
{
    private static readonly StartupLink Retry = new("重新检查", StartupAction.Retry);
    private static readonly StartupLink Storage = new("启动存储服务", StartupAction.StartStorage);
    private static readonly StartupLink Advanced = new("打开高级选项", StartupAction.Advanced);
    private static readonly StartupLink Continue = new("进入工作台", StartupAction.Continue);
    private static readonly StartupLink DockerGuide = new("Windows 安装教程", StartupAction.DockerInstall);
    private static readonly StartupLink RochGuide = new("查看 Roch 安装说明", StartupAction.RochGuide);
    private static readonly StartupLink ConfigureModels = new("去配置模型", StartupAction.ConfigureModels);
    private static readonly StartupLink RefreshModels = new("重新检测模型", StartupAction.RefreshModels);

    internal static StartupNotice Options { get; } = new("检查启动环境",
        "需要调整本机端口或扫描 PDF 识别时，可以展开高级选项。", new("检查并启动", StartupAction.Retry));

    internal static StartupNotice WebViewMissing { get; } = new("需要安装 WebView2 Runtime",
        "从 Microsoft 下载并安装 Evergreen Runtime。安装完成后，回到 Roch 重新检查。",
        new("下载 WebView2 Runtime", StartupAction.WebViewDownload), [Retry]);

    internal static StartupNotice NativeWebViewMissing { get; } = new("需要安装 WebView2 Runtime",
        "使用本机组件向导下载和校验 Microsoft WebView2 Runtime。",
        new("准备本机组件", StartupAction.PrepareComponents), [Retry]);

    internal static StartupNotice NativeFailure(StartupIssue issue) => issue switch
    {
        StartupIssue.OcrFailed => new("扫描 PDF 识别未能启动",
            "准备已校验的 OCR 权重后重试，也可以先关闭 OCR 进入工作台。",
            new("准备 OCR 组件", StartupAction.PrepareComponents), [new("关闭 OCR 后继续", StartupAction.DisableOcr), Retry]),
        StartupIssue.StoragePortConflict => new("PostgreSQL 端口被占用",
            "在高级选项中为 Roch 的 PostgreSQL 选择一个空闲的本机端口。", Advanced, [Retry]),
        StartupIssue.PostgresInstallPathUnsupported => new("需要更换安装目录",
            "请重新运行安装包，选择纯英文路径，例如 D:\\RochNative。Roch Native 将继续使用现有数据目录。"),
        StartupIssue.StorageFailed or StartupIssue.StorageNotReady => new("本机存储未就绪",
            "打开日志检查 Roch PostgreSQL 的启动状态，再重新检查。", Retry),
        _ => Failure(issue)
    };

    internal static StartupNotice UpgradePaused { get; } = new("已暂停数据库升级",
        "完成本机文件和存储卷的备份后，重新检查并确认升级。", Retry, [RochGuide]);

    internal static StartupNotice BackendFailed { get; } = new("Roch 后端未能就绪",
        "打开日志查看启动失败的原因，再重新检查。", Retry);

    internal static StartupNotice WebViewFailed { get; } = new("工作台窗口未能打开",
        "检查 WebView2 Runtime 是否可用，或打开日志查看详情。", Retry,
        [new("下载 WebView2 Runtime", StartupAction.WebViewDownload)]);

    internal static StartupNotice WorkbenchOpenFailed(bool runtimeMissing) =>
        runtimeMissing
            ? WebViewMissing with { Links = [new("重试打开工作台", StartupAction.ReopenWorkbench)] }
            : WebViewFailed with { Primary = new("重试打开工作台", StartupAction.ReopenWorkbench) };

    internal static StartupNotice SettingsInvalid(string detail) =>
        new("需要检查启动选项", detail, Advanced, [Retry]);

    internal static StartupNotice Failure(StartupIssue issue) => issue switch
    {
        StartupIssue.DockerMissing => new("未检测到 Docker Desktop",
            "按 Windows 安装教程安装 Docker Desktop。打开它，等待 Linux 容器引擎就绪，再回到 Roch。",
            new("Docker Desktop 官网", StartupAction.DockerWebsite), [DockerGuide, Retry]),
        StartupIssue.DockerCliUnavailable => new("Docker 命令行不可用",
            "检查 Docker Desktop 安装是否完整。修复后重新打开 Docker Desktop，再回到 Roch。",
            DockerGuide, [Retry]),
        StartupIssue.DockerEngineUnavailable => new("Docker Linux 引擎未就绪",
            "请打开 Docker Desktop 并等待引擎就绪。如果正在使用 Windows 容器，请切换到 Linux 容器。",
            Retry, [new("Docker 启动指引", StartupAction.DockerInstall), new("WSL 后端指南", StartupAction.DockerWsl)]),
        StartupIssue.DockerComposeUnavailable => new("Docker Compose 不可用",
            "请按官方教程更新 Docker Desktop，使附带的 Compose 支持等待容器健康检查。",
            new("Docker 更新教程", StartupAction.DockerInstall), [Retry]),
        StartupIssue.StorageNotReady => new("Roch 存储服务未就绪",
            "启动后，Roch 会拉取缺少的镜像并等待 PostgreSQL 和 Milvus 就绪。首次下载需要联网。",
            Storage, [Retry]),
        StartupIssue.StoragePullFailed => new("存储镜像下载失败",
            "检查 Docker Desktop 的网络、代理或镜像访问权限。确认后再次启动存储服务。",
            Storage),
        StartupIssue.StoragePortConflict => new("存储服务端口被占用",
            "在高级选项中改用空闲的 PostgreSQL 或 Milvus 端口，再启动存储服务。",
            new("修改端口", StartupAction.Advanced), [Storage]),
        StartupIssue.StorageFailed => new("Roch 存储服务未能启动",
            "打开日志检查容器启动或健康检查失败的原因，然后再次启动。",
            Storage),
        StartupIssue.OcrFailed => new("扫描 PDF 识别未能启动",
            "检查 OCR 端口、Docker 构建网络和日志。需要先使用工作台时，可以关闭 OCR。",
            Retry, [new("关闭 OCR 后继续", StartupAction.DisableOcr), Advanced]),
        StartupIssue.InstallationIncomplete => new("Roch 安装文件缺失",
            "请用 Roch 安装包重新安装到当前目录，再打开 Roch。Java 和后端程序随安装包提供。",
            RochGuide, [Retry]),
        _ => BackendFailed
    };

    internal static StartupNotice ModelCheckInterrupted { get; } = new("模型检测已暂停",
        "可以先进入工作台、重新检测本地模型，或进入设置配置模型。", Continue, [ConfigureModels, RefreshModels]);

    internal static StartupNotice Models(StartupModelStatus status) => status switch
    {
        StartupModelStatus.Ready => new("启动检查已完成", "本机依赖和已配置的 LM Studio 模型均已检测到。", Continue,
            [RefreshModels]),
        StartupModelStatus.ServiceUnavailable => new("暂未连接到 LM Studio",
            "请在 LM Studio 的 Developer 页面启动本地服务。你可以先进入工作台，稍后配置模型。",
            Continue, [ConfigureModels, RefreshModels, new("下载 LM Studio", StartupAction.ModelDownload),
                new("启动服务教程", StartupAction.ModelTutorial)]),
        StartupModelStatus.ModelsMissing => new("LM Studio 缺少所需模型",
            "在 LM Studio 下载一个生成模型和一个嵌入模型，再到 Roch 设置页选择模型。",
            Continue, [ConfigureModels, RefreshModels, new("LM Studio 使用教程", StartupAction.ModelTutorial)]),
        StartupModelStatus.ConfiguredModelsUnavailable => new("配置中的模型当前不可用",
            "按设置页显示的模型恢复下载，或选择可用的生成模型。已有索引需要保留原嵌入模型。",
            Continue, [ConfigureModels, RefreshModels]),
        StartupModelStatus.RestartRequired => new("模型设置待重启",
            "你可以先进入工作台，在设置里查看待生效的模型连接并重启 Roch。",
            Continue, [ConfigureModels]),
        _ => new("可以先进入工作台",
            "LM Studio 已连接。到设置页选择生成与嵌入模型，然后点击一键配置。",
            Continue, [ConfigureModels, RefreshModels])
    };

    internal static string? OfficialUrl(StartupAction action) => action switch
    {
        StartupAction.DockerWebsite => "https://www.docker.com/products/docker-desktop/",
        StartupAction.DockerInstall => "https://docs.docker.com/desktop/setup/install/windows-install/",
        StartupAction.DockerWsl => "https://docs.docker.com/desktop/features/wsl/",
        StartupAction.WebViewDownload => "https://developer.microsoft.com/microsoft-edge/webview2/#download-section",
        StartupAction.ModelDownload => "https://lmstudio.ai/download",
        StartupAction.ModelTutorial => "https://lmstudio.ai/docs/developer/core/server",
        _ => null
    };
}
