using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.Http.Json;
using System.Security.Cryptography;
using System.Text.Json;

namespace Roch.Desktop;

internal sealed class LocalProcesses(LocalData data)
{
    private const string DockerCliMessage = "无法运行 Docker CLI。请修复 Docker Desktop 安装，或确认 Docker CLI 已加入 PATH。";
    private const string DockerEngineMessage = "Docker Desktop 的 Linux 容器引擎未就绪。请启动 Docker Desktop 并确认正在使用 Linux 容器。";
    private const string DockerComposeMessage = "Docker Compose 不可用或版本过旧。请更新 Docker Desktop。";
    private const string OcrComposeFile = "compose.ocr.yaml";
    private const string OcrBuildManifest = "ocr-build.sha256";
    private static readonly TimeSpan DockerCheckTimeout = TimeSpan.FromSeconds(10);
    private static readonly TimeSpan BackendShutdownTimeout = TimeSpan.FromSeconds(35);
    private static readonly TimeSpan ForcedBackendShutdownTimeout = TimeSpan.FromSeconds(5);
    private static readonly string[] RequiredInstallationFiles =
        ["roch-server.jar", "java/bin/java.exe", "java/lib/modules", "compose.yaml"];
    private static readonly string[] OcrInstallationFiles =
    [
        OcrComposeFile, OcrBuildManifest, "ocr/Dockerfile", "ocr/requirements.txt", "ocr/models.py",
        "ocr/provision.py", "ocr/adapter.py", "ocr/network_guard.py", "ocr/server.py"
    ];
    private readonly HttpClient http = new(new SocketsHttpHandler { UseProxy = false, AllowAutoRedirect = false })
    {
        Timeout = TimeSpan.FromSeconds(15)
    };
    private readonly ChildJob javaJob = new();
    private string? dockerExecutable;
    private Process? java;
#if ROCH_NATIVE_BUILD
    private NativePostgres? nativePostgres;
    private NativeOcr? nativeOcr;
    private readonly NativeModelService nativeModels = new(data);
    internal NativeModelService NativeModels => nativeModels;
#endif
    internal Uri? Origin { get; private set; }
    internal string Token { get; private set; } = "";
    internal bool BackendExited => java?.HasExited == true;

    internal void CheckInstallation()
    {
#if ROCH_NATIVE_BUILD
        var missingCore = FindMissingInstallationFile(["java/bin/java.exe", "roch-server.jar", "native-components.json"]);
        if (missingCore is not null)
            throw new StartupDiagnosticException(StartupIssue.InstallationIncomplete, $"Roch 安装文件缺失 {missingCore}。");
        (nativePostgres ??= new NativePostgres(data)).CheckInstallation();
        return;
#else
        var missing = FindMissingInstallationFile(RequiredInstallationFiles);
        if (missing is not null)
            throw new StartupDiagnosticException(StartupIssue.InstallationIncomplete,
                $"Roch 安装目录缺少 {missing}。请重新运行完整安装包。");
    #endif
    }

    private static string? FindMissingInstallationFile(string[] relativePaths) =>
        relativePaths.FirstOrDefault(relativePath => !File.Exists(Path.Combine(AppContext.BaseDirectory, relativePath)));

    internal async Task CheckDockerAsync(CancellationToken token)
    {
        token.ThrowIfCancellationRequested();
        var (executable, desktopInstalled) = FindDocker();
        dockerExecutable = executable;
        if (executable is null)
        {
            if (desktopInstalled)
                throw new StartupDiagnosticException(StartupIssue.DockerCliUnavailable, DockerCliMessage);
            throw new StartupDiagnosticException(StartupIssue.DockerMissing, "未找到 Docker Desktop。请安装 Docker Desktop。");
        }
        await RunDockerAsync(["--version"], DockerCheckTimeout, token, StartupIssue.DockerCliUnavailable, DockerCliMessage);
        await RunDockerAsync(["info", "--format", "{{.OSType}}"], DockerCheckTimeout, token,
            StartupIssue.DockerEngineUnavailable, DockerEngineMessage, expected: "linux");
        // Query help to check whether Compose supports the readiness options used by this launcher.
        var composeHelp = await RunDockerAsync(["compose", "up", "--help"], DockerCheckTimeout, token,
            StartupIssue.DockerComposeUnavailable, DockerComposeMessage);
        if (!composeHelp.Contains("--wait-timeout", StringComparison.Ordinal))
            throw new StartupDiagnosticException(StartupIssue.DockerComposeUnavailable, DockerComposeMessage);
    }

    internal async Task CheckStorageAsync(CancellationToken token)
    {
#if ROCH_NATIVE_BUILD
        await (nativePostgres ??= new NativePostgres(data)).StartAsync(token);
#else
        foreach (var (service, internalPort, hostPort) in new[]
        {
            ("postgres", 5432, data.Storage.PostgresPort), ("standalone", 19530, data.Storage.MilvusPort)
        })
        {
            var label = service == "postgres" ? "PostgreSQL" : "Milvus";
            var notReady = $"Roch 的 {label} 尚未就绪。请启动存储服务。";
            var checkFailed = $"无法检查 Roch 的 {label}。请查看 Docker 日志后重试。";
            var id = (await RunComposeAsync(["ps", "-q", service], DockerCheckTimeout, token,
                StartupIssue.StorageFailed, checkFailed)).Trim();
            if (id.Length == 0) throw new StartupDiagnosticException(StartupIssue.StorageNotReady, notReady);
            var health = await RunDockerAsync(["inspect", "--format", "{{.State.Health.Status}}", id],
                DockerCheckTimeout, token, StartupIssue.StorageFailed, checkFailed);
            if (health.Trim() != "healthy") throw new StartupDiagnosticException(StartupIssue.StorageNotReady, notReady);
            var binding = await RunComposeAsync(["port", service, internalPort.ToString()], DockerCheckTimeout, token,
                StartupIssue.StorageNotReady, notReady);
            if (binding.Trim() != $"127.0.0.1:{hostPort}")
                throw new StartupDiagnosticException(StartupIssue.StorageNotReady, notReady);
        }
    #endif
    }

    internal Task StartStorageAsync(CancellationToken token)
#if ROCH_NATIVE_BUILD
        => CheckStorageAsync(token);
#else
        => RunComposeAsync(["up", "-d", "--wait", "--wait-timeout", "180"], TimeSpan.FromMinutes(20), token,
            StartupIssue.StorageFailed, "存储服务启动失败。请查看 Docker 日志后重试。");
#endif

    internal async Task ConfigureOcrAsync(CancellationToken token)
    {
#if ROCH_NATIVE_BUILD
        if (nativeOcr is not null) await nativeOcr.DisposeAsync();
        nativeOcr = null;
        if (!data.Storage.OcrEnabled) return;
        try
        {
            await NativeComponents.VerifyOcrAsync(data.Root, token);
            var worker = new NativeOcr(NativeComponents.OcrRoot(data.Root));
            try { await worker.StartAsync(token); }
            catch { await worker.DisposeAsync(); throw; }
            nativeOcr = worker;
        }
        catch (Exception error) when (!token.IsCancellationRequested)
        {
            throw new StartupDiagnosticException(StartupIssue.OcrFailed, "Windows OCR 未就绪，请修复组件后重试。", error);
        }
#else
        token.ThrowIfCancellationRequested();
        var project = data.Storage.Project + "-ocr";
        if (!data.Storage.OcrEnabled)
        {
            await StopOcrIfRunningAsync(project, token);
            return;
        }

        var missing = FindMissingInstallationFile(OcrInstallationFiles);
        if (missing is not null)
            throw new StartupDiagnosticException(StartupIssue.OcrFailed,
                $"Roch 安装目录缺少 OCR 文件 {missing}。请修复安装，或关闭 OCR 后继续。");

        const string failure = "扫描 PDF 识别服务启动失败。请检查 OCR 端口与 Docker 构建网络，或取消勾选后重试。";
        try
        {
            var runtime = Directory.CreateDirectory(Path.Combine(data.Root, "runtime")).FullName;
            var buildStamp = Path.Combine(runtime, OcrBuildManifest);
            var packageHash = await File.ReadAllTextAsync(Path.Combine(AppContext.BaseDirectory, OcrBuildManifest), token);
            var needsBuild = !File.Exists(buildStamp) || await File.ReadAllTextAsync(buildStamp, token) != packageHash;
            string[] up = needsBuild ? ["up", "--build", "-d", "--wait", "--wait-timeout", "180"]
                : ["up", "-d", "--wait", "--wait-timeout", "180"];
            await RunComposeAsync(up, TimeSpan.FromMinutes(30), token, StartupIssue.OcrFailed, failure, project, OcrComposeFile);
            var binding = await RunComposeAsync(["port", "ocr", "8080"], DockerCheckTimeout, token,
                StartupIssue.OcrFailed, failure, project, OcrComposeFile);
            if (binding.Trim() != $"127.0.0.1:{data.Storage.OcrPort}")
                throw new StartupDiagnosticException(StartupIssue.OcrFailed, failure);

            using var response = await http.GetAsync(new Uri(OcrBaseUrl + "/health"), token);
            response.EnsureSuccessStatusCode();
            if (needsBuild) await File.WriteAllTextAsync(buildStamp, packageHash, token);
        }
        catch (Exception error) when (error is HttpRequestException or IOException or UnauthorizedAccessException)
        {
            throw new StartupDiagnosticException(StartupIssue.OcrFailed, failure, error);
        }
        catch (OperationCanceledException error) when (!token.IsCancellationRequested)
        {
            throw new StartupDiagnosticException(StartupIssue.OcrFailed, failure, error);
        }
    #endif
    }

    private async Task StopOcrIfRunningAsync(string project, CancellationToken token)
    {
        const string projectLabel = "com.docker.compose.project";
        const string listing = "{{.ID}} {{.Label \"com.docker.compose.project\"}} {{.Label \"com.docker.compose.service\"}}";
        try
        {
            var running = await RunDockerAsync(["ps", "--no-trunc", "--filter", $"label={projectLabel}={project}",
                    "--format", listing], DockerCheckTimeout, token,
                StartupIssue.OcrFailed, "无法查询 Roch 的 OCR 容器。");
            var identity = $" {project} ocr";
            var ids = running.Split(['\r', '\n'], StringSplitOptions.RemoveEmptyEntries)
                .Where(row => row.EndsWith(identity, StringComparison.Ordinal))
                .Select(row => row[..^identity.Length])
                .Where(id => id.Length == 64 && id.All(char.IsAsciiHexDigitLower))
                .ToArray();
            if (ids.Length > 0)
                await RunDockerAsync(["stop", ..ids], TimeSpan.FromSeconds(30), token,
                    StartupIssue.OcrFailed, "无法停止 Roch 的 OCR 容器。");
        }
        catch (StartupDiagnosticException error)
        {
            token.ThrowIfCancellationRequested();
            Log("launcher.log", $"{DateTimeOffset.Now:O} OCR 已关闭，未能确认其专用容器已停止。{error.Message}");
        }
    }

    private string OcrBaseUrl => $"http://127.0.0.1:{data.Storage.OcrPort}";

    private Task<string> RunComposeAsync(string[] args, TimeSpan timeout, CancellationToken token,
        StartupIssue issue, string message, string? project = null, string composeFile = "compose.yaml")
        => RunDockerAsync(["compose", "--project-name", project ?? data.Storage.Project, "-f",
            Path.Combine(AppContext.BaseDirectory, composeFile), ..args], timeout, token, issue, message);

    private async Task<string> RunDockerAsync(string[] args, TimeSpan timeout, CancellationToken token,
        StartupIssue issue, string message, string? expected = null)
    {
        token.ThrowIfCancellationRequested();
        var executable = dockerExecutable ?? throw new StartupDiagnosticException(StartupIssue.DockerCliUnavailable, DockerCliMessage);
        var start = HiddenProcess(executable, ["--host", "npipe:////./pipe/dockerDesktopLinuxEngine", ..args]);
        start.Environment.Remove("DOCKER_CONTEXT");
        start.Environment.Remove("DOCKER_HOST");
        start.WorkingDirectory = AppContext.BaseDirectory;
        start.Environment["ROCH_POSTGRES_PORT"] = data.Storage.PostgresPort.ToString();
        start.Environment["ROCH_MILVUS_PORT"] = data.Storage.MilvusPort.ToString();
        start.Environment["ROCH_OCR_PORT"] = data.Storage.OcrPort.ToString();
        start.Environment["POSTGRES_PASSWORD"] = data.Storage.PostgresPassword;
        start.Environment["MINIO_SECRET_KEY"] = data.Storage.MinioPassword;
        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(token);
        deadline.CancelAfter(timeout);
        using var process = new Process { StartInfo = start };
        try
        {
            if (!process.Start()) throw new StartupDiagnosticException(StartupIssue.DockerCliUnavailable, DockerCliMessage);
        }
        catch (Win32Exception error)
        {
            throw new StartupDiagnosticException(StartupIssue.DockerCliUnavailable, DockerCliMessage, error);
        }
        var output = process.StandardOutput.ReadToEndAsync(deadline.Token);
        var errors = process.StandardError.ReadToEndAsync(deadline.Token);
        try
        {
            await Task.WhenAll(process.WaitForExitAsync(deadline.Token), output, errors);
            var text = await output;
            var details = await errors;
            if (process.ExitCode != 0 || (expected is not null && text.Trim() != expected))
            {
                var diagnosticOutput = text + Environment.NewLine + details;
                Log("docker.log", diagnosticOutput);
                if (issue == StartupIssue.StorageFailed && args.Contains("up"))
                {
                    issue = IdentifyStorageStartFailure(diagnosticOutput);
                    message = issue switch
                    {
                        StartupIssue.StoragePortConflict => "存储端口无法绑定。请在启动页更改冲突的端口后重试。",
                        StartupIssue.StoragePullFailed => "拉取存储镜像失败。请检查 Docker 的镜像仓库访问和网络连接。",
                        _ => message
                    };
                }
                throw new StartupDiagnosticException(issue, message);
            }
            if (args.Contains("up") && !args.Contains("--help")) Log("docker.log", details);
            return text;
        }
        catch (OperationCanceledException error)
        {
            try
            {
                if (!process.HasExited) process.Kill(entireProcessTree: true);
            }
            catch (InvalidOperationException) when (process.HasExited) { }
            token.ThrowIfCancellationRequested();
            throw new StartupDiagnosticException(issue, message, new TimeoutException("Docker 命令超时。", error));
        }
    }

    internal static StartupIssue IdentifyStorageStartFailure(string output)
    {
        string[] portErrors =
        {
            "port is already allocated", "ports are not available", "bind: address already in use",
            "only one usage of each socket address"
        };
        if (portErrors.Any(error => output.Contains(error, StringComparison.OrdinalIgnoreCase))
            || (output.Contains("failed to bind host port", StringComparison.OrdinalIgnoreCase)
                && output.Contains("address already in use", StringComparison.OrdinalIgnoreCase)))
            return StartupIssue.StoragePortConflict;

        string[] pullErrors =
        {
            "pull access denied", "failed to pull", "error pulling image", "failed to resolve reference",
            "failed to fetch anonymous token", "manifest unknown", "toomanyrequests"
        };
        return pullErrors.Any(error => output.Contains(error, StringComparison.OrdinalIgnoreCase))
            ? StartupIssue.StoragePullFailed
            : StartupIssue.StorageFailed;
    }

    internal async Task<string> StartBackendAsync(bool upgradeConfirmed, CancellationToken token)
    {
        await ForceStopAsync();
        Token = Convert.ToHexString(RandomNumberGenerator.GetBytes(32));
        var startDirectory = Directory.CreateDirectory(Path.Combine(data.Root, "runtime")).FullName;
        var attempt = Path.Combine(startDirectory, Guid.NewGuid().ToString("N"));
        var readyFile = attempt + ".ready";
        var upgradeMarker = attempt + ".upgrade";
        var info = HiddenProcess(Path.Combine(AppContext.BaseDirectory, "java", "bin", "java.exe"),
            ["-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-jar",
            Path.Combine(AppContext.BaseDirectory, "roch-server.jar"), DesktopEdition.Native
                ? "--spring.profiles.active=desktop,native-desktop" : "--spring.profiles.active=desktop",
            "--spring.config.location=classpath:/application.properties"]);
        info.StandardOutputEncoding = System.Text.Encoding.UTF8;
        info.StandardErrorEncoding = System.Text.Encoding.UTF8;
        info.WorkingDirectory = data.Root;
        // Desktop storage and Spring configuration are selected by the launcher.
        foreach (var variable in info.Environment.Keys.Where(name =>
                     name.StartsWith("SPRING_", StringComparison.OrdinalIgnoreCase)
                     || name.StartsWith("RAG_", StringComparison.OrdinalIgnoreCase)
                     || name.StartsWith("ROCH_", StringComparison.OrdinalIgnoreCase)).ToArray())
            info.Environment.Remove(variable);
        foreach (var variable in new[] { "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS" })
            info.Environment.Remove(variable);
        info.Environment["ROCH_DESKTOP_TOKEN"] = Token;
        info.Environment["ROCH_DESKTOP_SETTINGS_FILE"] = Path.Combine(data.Root, "settings.json");
        info.Environment["ROCH_DESKTOP_READY_FILE"] = readyFile;
        info.Environment["ROCH_DESKTOP_UPGRADE_MARKER"] = upgradeMarker;
        if (upgradeConfirmed) info.Environment["ROCH_DESKTOP_UPGRADE_CONFIRMED"] = "true";
        info.Environment["SPRING_DATASOURCE_URL"] = $"jdbc:postgresql://127.0.0.1:{data.Storage.PostgresPort}/roch";
        info.Environment["SPRING_DATASOURCE_USERNAME"] = "roch";
        info.Environment["SPRING_DATASOURCE_PASSWORD"] = data.Storage.PostgresPassword;
        info.Environment["POSTGRES_PASSWORD"] = data.Storage.PostgresPassword;
        info.Environment["RAG_OCR_ENABLED"] = data.Storage.OcrEnabled ? "true" : "false";
#if ROCH_NATIVE_BUILD
        var modelService = await nativeModels.EnsureAsync(token);
        if (modelService is not null) info.Environment["ROCH_NATIVE_MODEL_ORIGIN"] = modelService;
        info.Environment["ROCH_NATIVE_MODEL_TOKENS"] = JsonSerializer.Serialize(nativeModels.ReadTokens());
        if (nativeOcr is not null)
        {
            info.Environment["RAG_OCR_BASE_URL"] = nativeOcr.BaseUrl;
            info.Environment["RAG_OCR_TOKEN"] = nativeOcr.Token;
        }
#else
        info.Environment["SPRING_AI_VECTORSTORE_MILVUS_CLIENT_HOST"] = "127.0.0.1";
        info.Environment["SPRING_AI_VECTORSTORE_MILVUS_CLIENT_PORT"] = data.Storage.MilvusPort.ToString();
        info.Environment["RAG_OCR_BASE_URL"] = OcrBaseUrl;
#endif
        var credentials = data.ReadCredentials();
        info.Environment["FIRECRAWL_API_KEY"] = credentials.GetValueOrDefault("firecrawl", "");
        info.Environment["AMAP_GEO_KEY"] = credentials.GetValueOrDefault("amapGeo", "");
        info.Environment["AMAP_WEATHER_KEY"] = credentials.GetValueOrDefault("amapWeather", "");

        token.ThrowIfCancellationRequested();
        var process = new Process { StartInfo = info };
        try
        {
            if (!process.Start()) throw new InvalidOperationException("无法启动 Roch 后端。");
            java = process;
            javaJob.Add(process);
            process.OutputDataReceived += (_, line) => Log("server.log", line.Data);
            process.ErrorDataReceived += (_, line) => Log("server.log", line.Data);
            process.BeginOutputReadLine();
            process.BeginErrorReadLine();

            var deadline = DateTime.UtcNow + TimeSpan.FromMinutes(2);
            while (DateTime.UtcNow < deadline)
            {
                token.ThrowIfCancellationRequested();
                var exited = process.HasExited;
                if (File.Exists(upgradeMarker))
                {
                    if (!upgradeConfirmed) throw new LegacyUpgradeRequiredException();
                    throw new InvalidOperationException("Roch 未能启动升级，请打开日志查看原因。");
                }
                if (exited) throw new InvalidOperationException("Roch 后端启动失败，请打开日志查看原因。");
                if (File.Exists(readyFile) && int.TryParse(await File.ReadAllTextAsync(readyFile, token), out var port)
                    && port is > 0 and <= 65535)
                {
                    Origin = new Uri($"http://127.0.0.1:{port}/");
                    using var request = AuthenticatedRequest(HttpMethod.Get, new Uri(Origin, "api/desktop/settings"));
                    using var response = await http.SendAsync(request, token);
                    response.EnsureSuccessStatusCode();
                    using var settings = JsonDocument.Parse(await response.Content.ReadAsStreamAsync(token));
                    return string.IsNullOrEmpty(settings.RootElement.GetProperty("settings").GetProperty("model").GetString())
                        ? "/settings" : "/";
                }
                await Task.Delay(250, token);
            }
            throw new TimeoutException("Roch 后端启动超时。请检查存储服务并打开日志查看。");
        }
        catch
        {
            if (java == process) await ForceStopAsync();
            else process.Dispose();
            throw;
        }
        finally
        {
            File.Delete(readyFile);
            File.Delete(upgradeMarker);
        }
    }

    internal async Task<StartupModelStatus> CheckModelsAsync(CancellationToken token)
    {
        token.ThrowIfCancellationRequested();
        if (Origin is not { } origin) return StartupModelStatus.ServiceUnavailable;
        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(token);
        deadline.CancelAfter(TimeSpan.FromSeconds(5));
        try
        {
            using var settingsRequest = AuthenticatedRequest(HttpMethod.Get, new Uri(origin, "api/desktop/settings"));
            using var document = await ReadJsonAsync(settingsRequest, deadline.Token);
            var state = document.RootElement;
            if (state.GetProperty("restartRequired").GetBoolean()) return StartupModelStatus.RestartRequired;

            var settings = state.GetProperty("settings");
            var modelOrigin = settings.GetProperty("modelOrigin").GetString();
            var generationModel = settings.GetProperty("model").GetString();
            var embeddingModel = settings.GetProperty("embeddingModel").GetString();
            var configured = state.GetProperty("configured").GetBoolean() && !string.IsNullOrWhiteSpace(generationModel);

            using var modelsRequest = AuthenticatedRequest(HttpMethod.Post, new Uri(origin, "api/desktop/settings/models"));
            modelsRequest.Headers.Add("Origin", origin.GetLeftPart(UriPartial.Authority));
            modelsRequest.Content = JsonContent.Create(new { modelOrigin });
            using var catalog = await ReadJsonAsync(modelsRequest, deadline.Token);
            var models = catalog.RootElement.GetProperty("models").EnumerateArray()
                .Select(entry => (Id: entry.GetProperty("id").GetString(), Key: entry.GetProperty("key").GetString(),
                    Type: entry.GetProperty("type").GetString())).ToArray();

            // The catalog includes downloaded models that LM Studio can load on demand.
            bool HasConfiguredModel(string type, string? model)
                => !string.IsNullOrWhiteSpace(model)
                && (models.Any(entry => entry.Type == type && entry.Id == model)
                    || models.Count(entry => entry.Type == type && entry.Key == model) == 1);

            if (configured)
                return HasConfiguredModel("llm", generationModel) && HasConfiguredModel("embedding", embeddingModel)
                    ? StartupModelStatus.Ready
                    : StartupModelStatus.ConfiguredModelsUnavailable;
            return models.Any(entry => entry.Type == "llm") && models.Any(entry => entry.Type == "embedding")
                ? StartupModelStatus.ConfigurationRequired
                : StartupModelStatus.ModelsMissing;
        }
        catch (OperationCanceledException) when (!token.IsCancellationRequested)
        {
            return StartupModelStatus.ServiceUnavailable;
        }
        catch (Exception error) when (error is HttpRequestException or IOException or JsonException
                                      or InvalidOperationException or KeyNotFoundException)
        {
            token.ThrowIfCancellationRequested();
            return StartupModelStatus.ServiceUnavailable;
        }
    }

    private async Task<JsonDocument> ReadJsonAsync(HttpRequestMessage request, CancellationToken token)
    {
        using var response = await http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, token);
        response.EnsureSuccessStatusCode();
        await using var content = await response.Content.ReadAsStreamAsync(token);
        return await JsonDocument.ParseAsync(content, cancellationToken: token);
    }

    internal async Task StopAsync(bool restart)
    {
        var process = java;
        if (process?.HasExited != false)
        {
            ClearExitedBackend();
            if (!restart) LogShutdown("backend.already-stopped");
            return;
        }
        if (Origin is not { } backend)
        {
            if (!restart) throw new InvalidOperationException("Roch 后端尚未就绪，无法请求正常退出。");
            await ForceStopAsync();
            return;
        }

        try
        {
            if (!restart) LogShutdown("backend.shutdown-request");
            using var request = AuthenticatedRequest(HttpMethod.Post, new Uri(backend,
                "api/desktop/shutdown?restart=" + (restart ? "true" : "false")));
            request.Headers.Add("Origin", backend.GetLeftPart(UriPartial.Authority));
            using var response = await http.SendAsync(request);
            if (response.StatusCode == HttpStatusCode.Conflict)
            {
                if (!restart) LogShutdown("backend.shutdown-rejected");
                using var details = JsonDocument.Parse(await response.Content.ReadAsStreamAsync());
                throw new InvalidOperationException(details.RootElement.GetProperty("error").GetString());
            }
            response.EnsureSuccessStatusCode();
            if (!restart) LogShutdown("backend.shutdown-accepted");
            using var timeout = new CancellationTokenSource(BackendShutdownTimeout);
            try { await process.WaitForExitAsync(timeout.Token); }
            catch (OperationCanceledException) when (timeout.IsCancellationRequested && !process.HasExited)
            {
                if (!restart) throw new TimeoutException("等待 Roch 后端正常退出超时。");
                await ForceStopAsync();
                return;
            }
        }
        catch (HttpRequestException) when (process.HasExited) { }
        catch (OperationCanceledException) when (process.HasExited) { }
        ClearExitedBackend();
        if (!restart) LogShutdown("backend.exited");
    }

    private HttpRequestMessage AuthenticatedRequest(HttpMethod method, Uri target)
    {
        var request = new HttpRequestMessage(method, target);
        request.Headers.Add("Cookie", "roch_desktop=" + Token);
        return request;
    }

#if ROCH_NATIVE_BUILD
    internal async Task SyncModelCredentialAsync(string address, CancellationToken token)
    {
        if (Origin is not { } backend) return;
        var saved = nativeModels.ReadTokens().GetValueOrDefault(address, "");
        using var request = AuthenticatedRequest(HttpMethod.Post, new Uri(backend, "api/desktop/settings/model-token"));
        request.Headers.Add("Origin", backend.GetLeftPart(UriPartial.Authority));
        request.Content = JsonContent.Create(new { modelOrigin = address, token = saved });
        using var response = await http.SendAsync(request, token);
        if (!response.IsSuccessStatusCode)
            throw new InvalidOperationException("已保存模型服务令牌，请重启 Roch 后重试连接。");
    }
#endif

    internal async Task<HttpResponseMessage> ReadFileAsync(Uri target, CancellationToken token)
    {
        using var request = AuthenticatedRequest(HttpMethod.Get, target);
        return await http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, token);
    }

    internal async Task ForceStopAsync()
    {
        var process = java;
        if (process?.HasExited == false)
        {
            try { process.Kill(entireProcessTree: true); }
            catch (InvalidOperationException) when (process.HasExited) { }
            using var timeout = new CancellationTokenSource(ForcedBackendShutdownTimeout);
            await process.WaitForExitAsync(timeout.Token);
        }
        ClearExitedBackend();
    }

    internal void ClearExitedBackend()
    {
        if (java?.HasExited == false) return;
        java?.Dispose();
        java = null;
        Origin = null;
        Token = "";
    }

    private static ProcessStartInfo HiddenProcess(string executable, IEnumerable<string> args)
    {
        var start = new ProcessStartInfo(executable)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true
        };
        foreach (var arg in args) start.ArgumentList.Add(arg);
        return start;
    }

    private static (string? Executable, bool DesktopInstalled) FindDocker()
    {
        var desktopInstalled = false;
        foreach (var root in new[]
        {
            Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles),
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Programs")
        })
        {
            foreach (var relative in new[] { @"Docker\Docker", "DockerDesktop" })
            {
                var installDirectory = Path.Combine(root, relative);
                var executable = Path.Combine(installDirectory, "resources", "bin", "docker.exe");
                if (File.Exists(executable)) return (executable, true);
                desktopInstalled |= File.Exists(Path.Combine(installDirectory, "Docker Desktop.exe"));
            }
        }

        foreach (var item in (Environment.GetEnvironmentVariable("PATH") ?? "").Split(Path.PathSeparator))
        {
            var directory = item.Trim().Trim('"');
            if (!Path.IsPathFullyQualified(directory)) continue;
            var executable = Path.Combine(directory, "docker.exe");
            if (File.Exists(executable)) return (executable, desktopInstalled);
        }
        return (null, desktopInstalled);
    }

    private readonly object logLock = new();

    internal void LogStartupFailure(Exception error)
    {
        var cause = error.GetBaseException();
        var detail = cause == error ? "" : $" ({cause.GetType().Name}: {cause.Message})";
        Log("launcher.log", $"{DateTimeOffset.Now:O} {error.GetType().Name}: {error.Message}{detail}");
    }

    internal void LogShutdown(string stage, Exception? error = null) =>
        Log("launcher.log", ShutdownLogEntry(stage, error));

    internal static void LogShutdown(string root, string stage) =>
        AppendLog(Path.Combine(root, "logs", "launcher.log"), ShutdownLogEntry(stage, null));

    private static string ShutdownLogEntry(string stage, Exception? error) =>
        $"{DateTimeOffset.Now:O} shutdown {stage}" + (error is null ? "" : $" {error.GetType().Name}");

    private void Log(string file, string? line)
    {
        if (string.IsNullOrWhiteSpace(line)) return;
        lock (logLock)
        {
            AppendLog(Path.Combine(data.Logs, file), line);
        }
    }

    private static void AppendLog(string path, string line)
    {
        try { File.AppendAllText(path, line + Environment.NewLine); }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
    }

    internal async Task DisposeOwnedServicesAsync()
    {
#if ROCH_NATIVE_BUILD
        if (nativeOcr is not null)
        {
            LogShutdown("ocr.stop");
            await nativeOcr.DisposeAsync().ConfigureAwait(false);
            nativeOcr = null;
            LogShutdown("ocr.stopped");
        }
        if (nativePostgres is not null)
        {
            LogShutdown("postgres.stop");
            await nativePostgres.DisposeAsync().ConfigureAwait(false);
            nativePostgres = null;
            LogShutdown("postgres.stopped");
        }
        nativeModels.Dispose();
#else
        await Task.CompletedTask;
#endif
        javaJob.Dispose();
        http.Dispose();
        LogShutdown("services.cleaned");
    }
}

internal sealed class LegacyUpgradeRequiredException : InvalidOperationException;
