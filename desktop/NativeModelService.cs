using System.Diagnostics;
using System.IO;
using System.IO.Compression;
using System.Net;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text.Json;

namespace Roch.Desktop;

internal enum LocalModelProbe { Missing, AuthenticationRequired, Ready }

internal sealed class NativeModelService(LocalData data) : IDisposable
{
    internal const string DefaultOrigin = "http://127.0.0.1:1234";
    private static readonly HttpClient Http = new(new SocketsHttpHandler { UseProxy = false, AllowAutoRedirect = false })
    {
        Timeout = TimeSpan.FromSeconds(4),
        MaxResponseContentBufferSize = 1024 * 1024
    };
    private static readonly JsonSerializerOptions JsonOptions = new(JsonSerializerDefaults.Web);
    private readonly string statePath = Path.Combine(data.Root, "model-service.json");
    private readonly string tokensPath = Path.Combine(data.Root, "model-credentials.bin");
    private readonly CancellationTokenSource lifetime = new();
    private readonly SemaphoreSlim setupGate = new(1);

    private sealed record ServiceState(string Origin, bool Managed);
    internal sealed record CatalogEntry(string Key, string Type);

    internal string CurrentOrigin
    {
        get
        {
            var settings = Path.Combine(data.Root, "settings.json");
            if (File.Exists(settings))
            {
                using var json = JsonDocument.Parse(File.ReadAllBytes(settings));
                if (json.RootElement.TryGetProperty("modelOrigin", out var address))
                    return Normalize(address.GetString());
            }
            return ReadState()?.Origin ?? DefaultOrigin;
        }
    }

    internal static string Normalize(string? text)
    {
        if (Uri.TryCreate(text?.Trim(), UriKind.Absolute, out var address)
            && address.Scheme == Uri.UriSchemeHttp && address.Host is "localhost" or "127.0.0.1"
            && address.Port is > 0 and <= 65535 && address.UserInfo.Length == 0
            && address.Query.Length == 0 && address.Fragment.Length == 0
            && address.AbsolutePath is "/" or "/v1" or "/v1/")
            return $"http://127.0.0.1:{address.Port}";
        throw new ArgumentException("请输入有效的本机模型服务地址，例如 http://127.0.0.1:1234。");
    }

    internal Dictionary<string, string> ReadTokens()
    {
        if (!File.Exists(tokensPath)) return new(StringComparer.Ordinal);
        var decoded = ProtectedData.Unprotect(File.ReadAllBytes(tokensPath), null, DataProtectionScope.CurrentUser);
        try { return JsonSerializer.Deserialize<Dictionary<string, string>>(decoded) ?? new(StringComparer.Ordinal); }
        finally { CryptographicOperations.ZeroMemory(decoded); }
    }

    private void SaveToken(string address, string token)
    {
        var tokens = ReadTokens();
        if (token.Length == 0) tokens.Remove(address);
        else tokens[address] = token;
        var clear = JsonSerializer.SerializeToUtf8Bytes(tokens);
        try { LocalData.WriteAtomic(tokensPath, ProtectedData.Protect(clear, null, DataProtectionScope.CurrentUser)); }
        finally { CryptographicOperations.ZeroMemory(clear); }
    }

    internal async Task<LocalModelProbe> ProbeAsync(string origin, string? inputToken, CancellationToken token)
        => (await ReadCatalogAsync(origin, inputToken, token)).State;

    private async Task<(LocalModelProbe State, CatalogEntry[] Entries)> ReadCatalogAsync(string address, string? inputToken,
        CancellationToken token)
    {
        var origin = Normalize(address);
        var bearer = inputToken ?? ReadTokens().GetValueOrDefault(origin);
        using var request = new HttpRequestMessage(HttpMethod.Get, origin + "/api/v1/models");
        request.Headers.Accept.ParseAdd("application/json");
        if (!string.IsNullOrEmpty(bearer))
        {
            if (bearer.Length > 4096 || bearer.Any(ch => ch < '!' || ch > '~'))
                throw new ArgumentException("模型服务令牌格式无效。");
            request.Headers.Authorization = new("Bearer", bearer);
        }
        try
        {
            using var response = await Http.SendAsync(request, HttpCompletionOption.ResponseContentRead, token);
            if (response.StatusCode is HttpStatusCode.Unauthorized or HttpStatusCode.Forbidden)
                return (LocalModelProbe.AuthenticationRequired, []);
            if (!response.IsSuccessStatusCode || response.Content.Headers.ContentLength > 1024 * 1024)
                return (LocalModelProbe.Missing, []);
            using var json = JsonDocument.Parse(await response.Content.ReadAsByteArrayAsync(token));
            if (json.RootElement.ValueKind != JsonValueKind.Object
                || !json.RootElement.TryGetProperty("models", out var models) || models.ValueKind != JsonValueKind.Array)
                return (LocalModelProbe.Missing, []);
            var entries = new List<CatalogEntry>();
            foreach (var item in models.EnumerateArray())
            {
                if (item.ValueKind != JsonValueKind.Object || !item.TryGetProperty("key", out var key)
                    || !item.TryGetProperty("type", out var type) || !item.TryGetProperty("loaded_instances", out var instances)
                    || key.ValueKind != JsonValueKind.String || type.ValueKind != JsonValueKind.String
                    || instances.ValueKind != JsonValueKind.Array)
                    return (LocalModelProbe.Missing, []);
                entries.Add(new(key.GetString()!, type.GetString()!));
            }
            return (LocalModelProbe.Ready, entries.ToArray());
        }
        catch (Exception error) when (error is HttpRequestException or JsonException
                                      || error is OperationCanceledException && !token.IsCancellationRequested)
        {
            return (LocalModelProbe.Missing, []);
        }
    }

    internal async Task<string?> DiscoverAsync(CancellationToken token)
    {
        foreach (var origin in new[] { CurrentOrigin, DefaultOrigin }.Distinct())
            if (await ProbeAsync(origin, null, token) == LocalModelProbe.Ready) return origin;
        return null;
    }

    internal bool HasLocalCli => ResolveCli() is not null;

    internal async Task<string?> EnsureAsync(CancellationToken token)
    {
        var discovered = await DiscoverAsync(token);
        if (discovered is not null) return discovered;
        var state = ReadState();
        if (state?.Managed != true || ResolveCli() is not { } cli) return null;
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token);
        timeout.CancelAfter(TimeSpan.FromSeconds(35));
        try
        {
            await StartAsync(cli, state.Origin, timeout.Token);
            return state.Origin;
        }
        catch (Exception error) when (!token.IsCancellationRequested)
        {
            File.AppendAllText(Path.Combine(data.Logs, "models.log"), $"{DateTimeOffset.Now:O} {error.Message}\n");
            return null;
        }
    }

    internal async Task ConnectAsync(string address, string? tokenOverride, CancellationToken token)
    {
        var origin = Normalize(address);
        var status = await ProbeAsync(origin, tokenOverride, token);
        if (status != LocalModelProbe.Ready)
            throw new InvalidOperationException(status == LocalModelProbe.AuthenticationRequired
                ? "模型服务需要有效令牌。" : "该本机地址未返回兼容的模型列表。");
        if (tokenOverride is not null) SaveToken(origin, tokenOverride);
        var previous = ReadState();
        SaveState(new(origin, previous?.Managed == true && previous.Origin == origin));
    }

    internal async Task<string> InstallOrStartAsync(IProgress<NativeProgress> progress, CancellationToken token)
    {
        await setupGate.WaitAsync(token);
        try
        {
            if (await DiscoverAsync(token) is { } reusable)
            {
                await ConnectAsync(reusable, null, token);
                return reusable;
            }

            var cli = ResolveCli();
            if (cli is null)
            {
                var artifact = NativeComponents.Manifest().Llmster;
                var archive = await NativeComponents.DownloadAsync(data.Root, artifact, progress, token);
                var staged = Path.Combine(data.Root, "components", ".llmster-" + Guid.NewGuid().ToString("N"));
                try
                {
                    await Task.Run(() => ZipFile.ExtractToDirectory(archive, staged), token);
                    var bootstrap = Path.Combine(staged, "llmster.exe");
                    if (!File.Exists(bootstrap)) throw new InvalidDataException("官方 llmster 安装文件不完整。");
                    await RunAsync(bootstrap, ["bootstrap"], token, bootstrap: true);
                }
                finally { if (Directory.Exists(staged)) Directory.Delete(staged, recursive: true); }
                cli = ResolveCli() ?? throw new InvalidOperationException("安装完成后未找到官方 lms 命令。");
            }

            var state = ReadState();
            var origin = state?.Managed == true ? state.Origin : ChooseFreeOrigin();
            SaveState(new(origin, true));
            await StartAsync(cli, origin, token);
            return origin;
        }
        finally { setupGate.Release(); }
    }

    private async Task StartAsync(string cli, string origin, CancellationToken token)
    {
        if (await ProbeAsync(origin, null, token) == LocalModelProbe.Ready) return;
        var port = new Uri(origin).Port;
        if (!IsPortFree(port)) throw new InvalidOperationException($"本机模型服务端口 {port} 已被占用。");
        await RunAsync(cli, ["daemon", "up"], token);
        await RunAsync(cli, ["server", "start", "--bind", "127.0.0.1", "--port", port.ToString()], token);
        for (var attempt = 0; attempt < 10; attempt++)
        {
            var status = await ProbeAsync(origin, null, token);
            if (status == LocalModelProbe.Ready) return;
            if (status == LocalModelProbe.AuthenticationRequired) throw new InvalidOperationException("后台模型服务需要令牌。");
            await Task.Delay(500, token);
        }
        throw new InvalidOperationException("启动模型服务后未能读取模型列表。");
    }

    internal async Task<CatalogEntry[]> DownloadRecommendedAsync(string origin, string[] kinds, IProgress<NativeProgress> progress,
        CancellationToken token)
    {
        using var operation = CancellationTokenSource.CreateLinkedTokenSource(token, lifetime.Token);
        token = operation.Token;
        var actualOrigin = Normalize(origin);
        var cli = ResolveCli() ?? throw new InvalidOperationException("此模型服务没有可用的官方 lms 命令。可在已有模型服务中下载模型后重新检测。");
        var loaded = await ReadCatalogAsync(actualOrigin, null, token);
        if (loaded.State != LocalModelProbe.Ready) throw new InvalidOperationException("请先连接可用的本机模型服务。");
        await setupGate.WaitAsync(token);
        try
        {
            var manifest = NativeComponents.Manifest();
            var result = new List<CatalogEntry>();
            foreach (var (kind, artifact) in new[] { ("llm", manifest.Generation), ("embedding", manifest.Embedding) })
            {
                if (!kinds.Contains(kind, StringComparer.Ordinal)) continue;
                if (artifact.Repo is null) throw new InvalidDataException("推荐模型清单缺少模型仓库。");
                var entry = FindModel(loaded.Entries, kind, artifact);
                if (entry is null)
                {
                    var file = await NativeComponents.DownloadAsync(data.Root, artifact, progress, token);
                    await RunAsync(cli, ["import", file, "--user-repo", artifact.Repo, "--yes", "--copy"], token);
                    loaded = await ReadCatalogAsync(actualOrigin, null, token);
                    entry = FindModel(loaded.Entries, kind, artifact) ??
                        throw new InvalidOperationException($"{artifact.Name} 已下载，当前模型服务尚未列出它。请确认 Roch 使用同一个本地模型目录。");
                }
                result.Add(entry);
            }
            return result.ToArray();
        }
        finally { setupGate.Release(); }
    }

    private static CatalogEntry? FindModel(CatalogEntry[] entries, string kind, NativeArtifact artifact)
    {
        var file = Path.GetFileNameWithoutExtension(artifact.File);
        return entries.FirstOrDefault(entry => entry.Type == kind &&
            (entry.Key.Equals(artifact.Repo, StringComparison.OrdinalIgnoreCase)
             || entry.Key.StartsWith(artifact.Repo + "/", StringComparison.OrdinalIgnoreCase)
             || entry.Key.EndsWith("/" + file, StringComparison.OrdinalIgnoreCase)
             || entry.Key.Equals(file, StringComparison.OrdinalIgnoreCase)));
    }

    private ServiceState? ReadState() => File.Exists(statePath)
        ? JsonSerializer.Deserialize<ServiceState>(File.ReadAllBytes(statePath), JsonOptions) : null;

    private void SaveState(ServiceState state) => LocalData.WriteAtomic(statePath, JsonSerializer.SerializeToUtf8Bytes(state, JsonOptions));

    private static string? ResolveCli()
    {
        var home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        var local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        var pointer = Path.Combine(home, ".lmstudio-home-pointer");
        var locations = new List<string>
        {
            Path.Combine(home, ".lmstudio", "bin", "lms.exe"),
            Path.Combine(local, "lm-studio", "bin", "lms.exe"),
            Path.Combine(local, "Programs", "LM Studio", "resources", "app", ".webpack", "lms.exe")
        };
        if (File.Exists(pointer))
        {
            var officialPath = File.ReadAllText(pointer).Trim();
            if (Path.IsPathFullyQualified(officialPath)) locations.Insert(0, Path.Combine(officialPath, "bin", "lms.exe"));
        }
        return locations.FirstOrDefault(File.Exists);
    }

    private static string ChooseFreeOrigin()
    {
        foreach (var candidate in new[] { 1234, 22345 })
            if (IsPortFree(candidate)) return $"http://127.0.0.1:{candidate}";
        throw new InvalidOperationException("模型服务端口已被占用，请在设置中连接本机已有服务。");
    }

    private static bool IsPortFree(int port)
    {
        var listener = new System.Net.Sockets.TcpListener(IPAddress.Loopback, port);
        listener.ExclusiveAddressUse = true;
        try { listener.Start(); return true; }
        catch (System.Net.Sockets.SocketException) { return false; }
        finally { listener.Stop(); }
    }

    private static async Task RunAsync(string executable, string[] args, CancellationToken token, bool bootstrap = false)
    {
        var info = new ProcessStartInfo(executable)
        {
            UseShellExecute = false, CreateNoWindow = true,
            RedirectStandardOutput = true, RedirectStandardError = true, RedirectStandardInput = true
        };
        if (bootstrap) info.Environment["LMS_BOOTSTRAP_INSTALL_SH"] = "1";
        foreach (var arg in args) info.ArgumentList.Add(arg);
        using var process = Process.Start(info) ?? throw new InvalidOperationException("无法启动本地模型管理命令。");
        process.StandardInput.Close();
        var output = process.StandardOutput.ReadToEndAsync(token);
        var error = process.StandardError.ReadToEndAsync(token);
        try
        {
            await process.WaitForExitAsync(token);
            await Task.WhenAll(output, error);
            if (process.ExitCode != 0)
                throw new InvalidOperationException($"本地模型管理命令 {args[0]} 失败（退出码 {process.ExitCode}）。");
        }
        catch (OperationCanceledException)
        {
            if (!process.HasExited) process.Kill(entireProcessTree: true);
            throw;
        }
    }

    public void Dispose()
    {
        lifetime.Cancel();
        lifetime.Dispose();
    }
}
