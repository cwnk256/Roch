using System.Text.Json;

namespace Roch.Desktop;

public partial class MainWindow
{
    private sealed record DownloadState(string? Origin, string Status, string Component, long Bytes, long? Total,
        NativeModelService.CatalogEntry[] Models, string? Error);

    private DownloadState downloadState = new(null, "idle", "", 0, null, [], null);
    private CancellationTokenSource? modelDownload;

    private async Task<object?> HandleNativeModelMessageAsync(JsonElement message)
    {
        switch (message.GetProperty("action").GetString())
        {
            case "nativeModelStatus":
                var manifest = NativeComponents.Manifest();
                return new
                {
                    origin = processes.NativeModels.CurrentOrigin,
                    hasCli = processes.NativeModels.HasLocalCli,
                    generationBytes = manifest.Generation.Size,
                    embeddingBytes = manifest.Embedding.Size
                };
            case "prepareNativeModels":
                if (modelDownload is not null) throw new InvalidOperationException("请等待模型下载完成。");
                var setup = new NativeInstallWindow(data) { Owner = this };
                setup.ShowDialog();
                OcrEnabled.IsChecked = data.Storage.OcrEnabled;
                if (!setup.Completed || setup.ConnectedOrigin is not { } connected) return null;
                await processes.SyncModelCredentialAsync(connected, lifetime.Token);
                return connected;
            case "downloadNativeModels":
                if (modelDownload is not null) throw new InvalidOperationException("已有模型下载在运行。");
                var origin = NativeModelService.Normalize(message.GetProperty("modelOrigin").GetString());
                var kinds = message.GetProperty("kinds").Deserialize<string[]>();
                if (kinds is null || kinds.Length is < 1 or > 2 || kinds.Any(kind => kind is not ("llm" or "embedding")))
                    throw new ArgumentException("请选择需要下载的模型类型。");
                downloadState = new(origin, "downloading", "准备模型下载", 0, null, [], null);
                modelDownload = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
                _ = RunModelDownloadAsync(origin, kinds, modelDownload);
                return null;
            case "cancelNativeModelDownload":
                modelDownload?.Cancel();
                return null;
            default:
                return new
                {
                    origin = downloadState.Origin, status = downloadState.Status, component = downloadState.Component,
                    bytes = downloadState.Bytes, total = downloadState.Total, error = downloadState.Error,
                    models = downloadState.Models.Select(model => new { key = model.Key, type = model.Type }).ToArray()
                };
        }
    }

    private async Task RunModelDownloadAsync(string origin, string[] kinds, CancellationTokenSource operation)
    {
        var progress = new Progress<NativeProgress>(snapshot =>
        {
            if (modelDownload == operation && downloadState.Status == "downloading")
                downloadState = downloadState with { Component = snapshot.Component, Bytes = snapshot.Bytes, Total = snapshot.Total };
        });
        try
        {
            var models = await processes.NativeModels.DownloadRecommendedAsync(origin, kinds, progress, operation.Token);
            downloadState = downloadState with { Status = "completed", Models = models };
        }
        catch (OperationCanceledException) when (operation.IsCancellationRequested)
        {
            downloadState = downloadState with { Status = "canceled" };
        }
        catch (Exception error)
        {
            downloadState = downloadState with { Status = "failed", Error = error.Message };
        }
        finally
        {
            modelDownload = null;
            operation.Dispose();
        }
    }
}
