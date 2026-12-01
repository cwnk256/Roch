using System.Diagnostics;
using System.IO;

namespace Roch.Desktop;

internal sealed class NativePostgres(LocalData data) : IAsyncDisposable
{
    private readonly string bin = Path.Combine(AppContext.BaseDirectory, "native", "postgres", "bin");
    private readonly string cluster = Path.Combine(data.Root, "postgres");
    private readonly string log = Path.Combine(data.Logs, "postgres.log");
    private readonly ChildJob job = new();
    private Process? server;
    private int serverPort;

    internal void CheckInstallation()
    {
        // Windows initdb emits the installation path in SQL during UTF-8 cluster bootstrap.
        if (bin.Any(character => character > '\x7f'))
            throw new StartupDiagnosticException(StartupIssue.PostgresInstallPathUnsupported,
                "随包 PostgreSQL 无法从包含中文或其他非 ASCII 字符的安装路径初始化。请运行安装包并选择纯英文路径，例如 D:\\RochNative。应用数据目录无需更改。");
        foreach (var name in new[] { "postgres.exe", "initdb.exe", "pg_ctl.exe", "psql.exe", "createdb.exe" })
            if (!File.Exists(Path.Combine(bin, name)))
                throw new StartupDiagnosticException(StartupIssue.InstallationIncomplete, $"缺少 PostgreSQL 安装文件 {name}。");
    }

    internal async Task StartAsync(CancellationToken cancellationToken)
    {
        try
        {
            if (server is { HasExited: false })
            {
                if (serverPort == data.Storage.PostgresPort) return;
                await StopAsync(force: true);
            }
            server?.Dispose();
            server = null;
            lastServerMessage = null;
            if (!Directory.Exists(cluster)) await InitializeAsync(cancellationToken);
            var version = await File.ReadAllTextAsync(Path.Combine(cluster, "PG_VERSION"), cancellationToken);
            if (version.Trim() != "17")
                throw new InvalidOperationException("Roch 数据目录不是 PostgreSQL 17 格式。");

            cancellationToken.ThrowIfCancellationRequested();
            var info = Command("postgres", ["-D", cluster, "-h", "127.0.0.1", "-p", data.Storage.PostgresPort.ToString()]);
            server = Process.Start(info) ?? throw new InvalidOperationException("无法启动 PostgreSQL。");
            serverPort = data.Storage.PostgresPort;
            job.Add(server);
            server.OutputDataReceived += (_, line) => AppendLog(line.Data);
            server.ErrorDataReceived += (_, line) => AppendLog(line.Data);
            server.BeginOutputReadLine();
            server.BeginErrorReadLine();

            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
            timeout.CancelAfter(TimeSpan.FromSeconds(35));
            var probe = await WaitUntilReadyAsync(timeout.Token);
            if (probe != "1")
                await RunCheckedAsync("createdb", [.. ConnectionArgs(), "roch"], timeout.Token);
            await RunCheckedAsync("psql", [.. ConnectionArgs(), "-d", "roch", "-X", "-v", "ON_ERROR_STOP=1", "-c",
                "CREATE EXTENSION IF NOT EXISTS vector; CREATE EXTENSION IF NOT EXISTS hstore; CREATE EXTENSION IF NOT EXISTS \"uuid-ossp\";"], timeout.Token);
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            await StopAsync(force: true);
            throw;
        }
        catch (Exception error)
        {
            await StopAsync(force: true);
            var issue = lastServerMessage?.Contains("Address already in use", StringComparison.OrdinalIgnoreCase) == true
                || lastServerMessage?.Contains("could not bind", StringComparison.OrdinalIgnoreCase) == true
                ? StartupIssue.StoragePortConflict : StartupIssue.StorageFailed;
            throw new StartupDiagnosticException(issue, "本机 PostgreSQL 未能启动。请检查端口和 PostgreSQL 日志。", error);
        }
    }

    private async Task InitializeAsync(CancellationToken token)
    {
        var staged = Path.Combine(data.Root, ".postgres-" + Guid.NewGuid().ToString("N"));
        var password = staged + ".pw";
        try
        {
            await File.WriteAllTextAsync(password, data.Storage.PostgresPassword + "\n", token);
            await RunCheckedAsync("initdb", ["-D", staged, "-U", "roch", "--pwfile=" + password,
                "--auth=scram-sha-256", "--encoding=UTF8", "--locale=C"], token);
            Directory.Move(staged, cluster);
        }
        finally
        {
            File.Delete(password);
            if (Directory.Exists(staged)) Directory.Delete(staged, recursive: true);
        }
    }

    private async Task<string> WaitUntilReadyAsync(CancellationToken token)
    {
        while (true)
        {
            token.ThrowIfCancellationRequested();
            if (server?.HasExited != false) throw new InvalidOperationException("PostgreSQL 已退出。");
            var result = await RunAsync("psql", [.. ConnectionArgs(), "-d", "postgres", "-X", "-Atq",
                "-v", "cluster=" + cluster], token,
                "SELECT CASE WHEN lower(replace(current_setting('data_directory'), chr(92), '/')) = lower(replace(:'cluster', chr(92), '/')) THEN COALESCE((SELECT '1' FROM pg_database WHERE datname = 'roch'), '0') ELSE 'wrong' END;");
            if (result.Exit == 0 && server.HasExited == false)
            {
                var value = result.Output.Trim();
                if (value is "0" or "1") return value;
                throw new InvalidOperationException("端口上的数据库不属于 Roch。");
            }
            await Task.Delay(400, token);
        }
    }

    private string[] ConnectionArgs() => ["-h", "127.0.0.1", "-p", data.Storage.PostgresPort.ToString(), "-U", "roch", "-w"];

    private async Task RunCheckedAsync(string name, string[] args, CancellationToken token)
    {
        var result = await RunAsync(name, args, token);
        if (result.Exit != 0) throw new InvalidOperationException($"{name} 失败，退出码 {result.Exit}。");
    }

    private async Task<(int Exit, string Output)> RunAsync(string name, string[] args, CancellationToken token, string? standardInput = null)
    {
        var info = Command(name, args);
        if (standardInput is not null) info.RedirectStandardInput = true;
        using var process = Process.Start(info) ?? throw new InvalidOperationException($"无法运行 {name}。");
        var output = process.StandardOutput.ReadToEndAsync(token);
        var error = process.StandardError.ReadToEndAsync(token);
        try
        {
            if (standardInput is not null)
            {
                await process.StandardInput.WriteLineAsync(standardInput.AsMemory(), token);
                process.StandardInput.Close();
            }
            await process.WaitForExitAsync(token);
            var stderr = await error;
            if (stderr.Length > 0 && standardInput is null) AppendLog(stderr);
            return (process.ExitCode, await output);
        }
        catch (OperationCanceledException)
        {
            if (!process.HasExited) process.Kill(entireProcessTree: true);
            throw;
        }
    }

    private ProcessStartInfo Command(string name, IEnumerable<string> args)
    {
        var result = new ProcessStartInfo(Path.Combine(bin, name + ".exe"))
        {
            WorkingDirectory = data.Root, UseShellExecute = false, CreateNoWindow = true,
            RedirectStandardOutput = true, RedirectStandardError = true
        };
        foreach (var key in result.Environment.Keys.Where(key => key.StartsWith("PG", StringComparison.OrdinalIgnoreCase)).ToArray())
            result.Environment.Remove(key);
        if (name is "psql" or "createdb")
        {
            result.Environment["PGPASSWORD"] = data.Storage.PostgresPassword;
            result.Environment["PGCONNECT_TIMEOUT"] = "3";
        }
        foreach (var arg in args) result.ArgumentList.Add(arg);
        return result;
    }

    private string? lastServerMessage;
    private readonly object logLock = new();
    private void AppendLog(string? line)
    {
        if (string.IsNullOrWhiteSpace(line)) return;
        if (line.Contains("could not bind", StringComparison.OrdinalIgnoreCase)) lastServerMessage = line;
        lock (logLock)
        {
            try { File.AppendAllText(log, line + Environment.NewLine); }
            catch (IOException) { }
            catch (UnauthorizedAccessException) { }
        }
    }

    private async Task StopAsync(bool force)
    {
        if (server is not { } process) return;
        if (!process.HasExited)
        {
            using var controlTimeout = new CancellationTokenSource(TimeSpan.FromSeconds(9));
            try
            {
                await RunAsync("pg_ctl", ["-D", cluster, "-m", "fast", "-w", "-t", "8", "stop"], controlTimeout.Token)
                    .ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (controlTimeout.IsCancellationRequested) { }

            using var exitTimeout = new CancellationTokenSource(TimeSpan.FromSeconds(1));
            try { await process.WaitForExitAsync(exitTimeout.Token).ConfigureAwait(false); }
            catch (OperationCanceledException) when (exitTimeout.IsCancellationRequested && !process.HasExited)
            {
                if (!force) throw new TimeoutException("等待 Roch 本机 PostgreSQL 退出超时。");
                try { process.Kill(entireProcessTree: true); }
                catch (InvalidOperationException) when (process.HasExited) { }
                using var forcedExitTimeout = new CancellationTokenSource(TimeSpan.FromSeconds(5));
                await process.WaitForExitAsync(forcedExitTimeout.Token).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (process.HasExited) { }
        }
        process.Dispose();
        server = null;
    }

    public async ValueTask DisposeAsync()
    {
        await StopAsync(force: false).ConfigureAwait(false);
        job.Dispose();
    }
}
