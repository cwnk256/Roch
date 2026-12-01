using System.Buffers.Binary;
using System.IO;
using System.Net;
using System.Security.Cryptography;
using System.Text;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Server.Kestrel.Core;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.Logging;

namespace Roch.Desktop;

internal sealed class NativeOcr(string modelRoot) : IAsyncDisposable
{
    private const int MaxPageBytes = 32 * 1024 * 1024;
    private const int MaxResultBytes = 8 * 1024 * 1024;
    private readonly SemaphoreSlim inference = new(1, 1);
    private readonly CancellationTokenSource lifetime = new();
    private NativeOcrSandbox? worker;
    private WebApplication? bridge;
    private byte[] expectedAuthorization = [];
    private int disposed;

    internal string BaseUrl { get; private set; } = "";
    internal string Token { get; private set; } = "";

    internal async Task StartAsync(CancellationToken cancellationToken)
    {
        ObjectDisposedException.ThrowIf(Volatile.Read(ref disposed) != 0, this);
        if (worker is not null) throw new InvalidOperationException("OCR 已启动。");
        using var readiness = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token, cancellationToken);
        readiness.CancelAfter(TimeSpan.FromMinutes(4));

        var installation = AppContext.BaseDirectory;
        var models = Path.TrimEndingDirectorySeparator(Path.GetFullPath(modelRoot));
        // pythonw uses the same interpreter without console initialization inside AppContainer.
        var python = Path.Combine(installation, "native", "python", "pythonw.exe");
        var script = Path.Combine(installation, "ocr", "native_worker.py");
        try
        {
            worker = await Task.Run(() => NativeOcrSandbox.Start(python, script, models), readiness.Token)
                .ConfigureAwait(false);
            var greeting = await ExchangeAsync(worker, null, readiness.Token).ConfigureAwait(false);
            if (greeting.Status != 200 || !greeting.Body.AsSpan().SequenceEqual("{\"status\":\"ready\"}"u8))
                throw new InvalidOperationException("OCR 模型未能初始化。请检查已校验的模型和识别运行库。");

            Token = Convert.ToHexString(RandomNumberGenerator.GetBytes(32));
            expectedAuthorization = Encoding.ASCII.GetBytes("Bearer " + Token);
            var builder = WebApplication.CreateSlimBuilder(new WebApplicationOptions
            {
                Args = [], ContentRootPath = installation, EnvironmentName = "Production"
            });
            builder.Configuration.Sources.Clear();
            builder.Logging.ClearProviders();
            builder.WebHost.ConfigureKestrel(options =>
            {
                options.AddServerHeader = false;
                options.Limits.MaxConcurrentConnections = 8;
                options.Limits.MaxRequestBodySize = MaxPageBytes;
                options.Limits.RequestHeadersTimeout = TimeSpan.FromSeconds(5);
                options.Limits.KeepAliveTimeout = TimeSpan.FromSeconds(10);
                options.Limits.MaxRequestHeadersTotalSize = 4096;
                options.Listen(IPAddress.Loopback, 0, endpoint => endpoint.Protocols = HttpProtocols.Http1);
            });
            var app = builder.Build();
            bridge = app;
            app.MapGet("/health", HealthAsync);
            app.MapPost("/v1/recognize", RecognizeAsync);
            await app.StartAsync(readiness.Token).ConfigureAwait(false);
            BaseUrl = app.Urls.Single();
        }
        catch (OperationCanceledException error) when (!cancellationToken.IsCancellationRequested && !lifetime.IsCancellationRequested)
        {
            await DisposeAsync().ConfigureAwait(false);
            throw new TimeoutException("OCR 模型启动超时。", error);
        }
        catch
        {
            await DisposeAsync().ConfigureAwait(false);
            throw;
        }
    }

    private Task HealthAsync(HttpContext context)
    {
        if (!IsAuthorized(context)) return RejectAsync(context, 401, "unauthorized");
        return worker is { Running: true }
            ? context.Response.WriteAsJsonAsync(new { status = "ready" }, context.RequestAborted)
            : RejectAsync(context, 503, "ocr_unavailable");
    }

    private async Task RecognizeAsync(HttpContext context)
    {
        if (!IsAuthorized(context)) { await RejectAsync(context, 401, "unauthorized"); return; }
        var request = context.Request;
        if (!string.Equals(request.ContentType, "image/png", StringComparison.OrdinalIgnoreCase))
        {
            await RejectAsync(context, 415, "expected_png");
            return;
        }
        var length = request.ContentLength;
        if (request.Headers.ContainsKey("Transfer-Encoding") || length is null or < 1)
        {
            await RejectAsync(context, 400, "invalid_content_length");
            return;
        }
        if (length > MaxPageBytes)
        {
            await RejectAsync(context, 413, "request_exceeds_limit");
            return;
        }
        if (worker is not { Running: true } isolated)
        {
            await RejectAsync(context, 503, "ocr_unavailable");
            return;
        }
        if (!inference.Wait(0))
        {
            await RejectAsync(context, 429, "ocr_busy");
            return;
        }

        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(context.RequestAborted, lifetime.Token);
        try
        {
            deadline.CancelAfter(TimeSpan.FromSeconds(15));
            var page = new byte[(int)length.Value];
            await request.Body.ReadExactlyAsync(page, deadline.Token).ConfigureAwait(false);
            deadline.CancelAfter(TimeSpan.FromSeconds(170));
            var reply = await ExchangeAsync(isolated, page, deadline.Token).ConfigureAwait(false);
            context.Response.StatusCode = reply.Status;
            context.Response.ContentType = "application/json; charset=utf-8";
            context.Response.ContentLength = reply.Body.Length;
            context.Response.Headers.CacheControl = "no-store";
            await context.Response.Body.WriteAsync(reply.Body, deadline.Token).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (context.RequestAborted.IsCancellationRequested || lifetime.IsCancellationRequested) { }
        catch (OperationCanceledException)
        {
            await RejectAsync(context, 408, "ocr_timeout").ConfigureAwait(false);
        }
        catch (Microsoft.AspNetCore.Http.BadHttpRequestException error)
        {
            await RejectAsync(context, error.StatusCode, "invalid_http_request").ConfigureAwait(false);
        }
        catch (IOException)
        {
            await RejectAsync(context, 503, "ocr_unavailable").ConfigureAwait(false);
        }
        finally { inference.Release(); }
    }

    private bool IsAuthorized(HttpContext context)
    {
        if (context.Request.Host.Host != "127.0.0.1" || context.Request.Host.Port != context.Connection.LocalPort)
            return false;
        var authorization = context.Request.Headers.Authorization;
        return authorization.Count == 1 && authorization[0] is { } value && value.Length == expectedAuthorization.Length
            && CryptographicOperations.FixedTimeEquals(Encoding.ASCII.GetBytes(value), expectedAuthorization);
    }

    private static Task RejectAsync(HttpContext context, int status, string error)
    {
        if (context.RequestAborted.IsCancellationRequested || context.Response.HasStarted) return Task.CompletedTask;
        context.Response.StatusCode = status;
        context.Response.Headers.CacheControl = "no-store";
        return context.Response.WriteAsJsonAsync(new { error }, context.RequestAborted);
    }

    private static async Task<(int Status, byte[] Body)> ExchangeAsync(NativeOcrSandbox isolated, byte[]? request,
        CancellationToken token)
    {
        // Anonymous pipe reads are released by stopping the child on timeout. Never reuse a partial exchange.
        var operation = TransferAsync(isolated, request);
        try { return await operation.WaitAsync(token).ConfigureAwait(false); }
        catch (Exception error) when (error is IOException or OperationCanceledException or ObjectDisposedException)
        {
            isolated.Dispose();
            _ = operation.ContinueWith(task => _ = task.Exception, CancellationToken.None,
                TaskContinuationOptions.OnlyOnFaulted | TaskContinuationOptions.ExecuteSynchronously, TaskScheduler.Default);
            if (error is ObjectDisposedException && !token.IsCancellationRequested)
                throw new IOException("OCR 识别进程已关闭。", error);
            throw;
        }
    }

    private static async Task<(int Status, byte[] Body)> TransferAsync(NativeOcrSandbox isolated, byte[]? request)
    {
        if (request is not null)
        {
            var requestHeader = new byte[4];
            BinaryPrimitives.WriteUInt32LittleEndian(requestHeader, (uint)request.Length);
            await isolated.Requests.WriteAsync(requestHeader).ConfigureAwait(false);
            await isolated.Requests.WriteAsync(request).ConfigureAwait(false);
        }

        var responseHeader = new byte[6];
        await isolated.Responses.ReadExactlyAsync(responseHeader).ConfigureAwait(false);
        var status = BinaryPrimitives.ReadUInt16LittleEndian(responseHeader);
        var length = BinaryPrimitives.ReadUInt32LittleEndian(responseHeader.AsSpan(2));
        if (status is not (200 or 400 or 413 or 500 or 503) || length is 0 or > MaxResultBytes)
            throw new InvalidDataException("OCR 进程返回了无效的数据帧。");

        var body = new byte[(int)length];
        await isolated.Responses.ReadExactlyAsync(body).ConfigureAwait(false);
        return (status, body);
    }

    public async ValueTask DisposeAsync()
    {
        if (Interlocked.Exchange(ref disposed, 1) != 0) return;
        try
        {
            try
            {
                lifetime.Cancel();
                if (worker is not null) await Task.Run(worker.Dispose).ConfigureAwait(false);
            }
            finally
            {
                if (bridge is not null)
                {
                    using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(3));
                    try { await bridge.StopAsync(deadline.Token).ConfigureAwait(false); }
                    catch (OperationCanceledException) when (deadline.IsCancellationRequested) { }
                    finally { await bridge.DisposeAsync().ConfigureAwait(false); }
                }
            }
        }
        finally
        {
            Token = "";
            BaseUrl = "";
            CryptographicOperations.ZeroMemory(expectedAuthorization);
            lifetime.Dispose();
        }
    }
}
