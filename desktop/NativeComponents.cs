using System.Formats.Tar;
using System.IO;
using System.IO.Compression;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text.Json;

namespace Roch.Desktop;

internal sealed record NativeArtifact(string Name, string Url, string Hash, long Size, string File, string? Repo = null);
internal sealed record NativeManifest(NativeArtifact WebView, NativeArtifact Llmster, NativeArtifact Generation, NativeArtifact Embedding);
internal sealed record NativeOcrFile(string ArchivePath, string Destination);
internal sealed record NativeOcrArchive(string Name, string Url, string Sha256, NativeOcrFile[] Files, long Size = 0);
internal sealed record NativeOcrManifest(NativeOcrArchive[] Archives);
internal sealed record NativeProgress(string Component, long Bytes, long? Total);

internal static class NativeComponents
{
    private static readonly JsonSerializerOptions JsonOptions = new(JsonSerializerDefaults.Web);
    private static readonly HttpClient Http = new() { Timeout = Timeout.InfiniteTimeSpan };
    private static readonly SemaphoreSlim DownloadGate = new(1);
    private sealed record OcrReceipt(string SourceHash, Dictionary<string, string> Files);

    internal static NativeManifest Manifest() => Read<NativeManifest>("native-components.json");
    internal static NativeOcrManifest OcrManifest() => Read<NativeOcrManifest>("ocr/ocr-models.json");
    internal static string OcrRoot(string root) => Path.Combine(root, "components", "ocr-models");

    private static T Read<T>(string relativeFile) =>
        JsonSerializer.Deserialize<T>(File.ReadAllBytes(Path.Combine(AppContext.BaseDirectory, relativeFile)), JsonOptions)
        ?? throw new InvalidDataException($"组件清单无效：{relativeFile}。");

    internal static async Task<string> DownloadAsync(string root, NativeArtifact artifact,
        IProgress<NativeProgress>? progress, CancellationToken token)
    {
        ValidateArtifact(artifact);
        await DownloadGate.WaitAsync(token);
        try
        {
            var destination = Path.Combine(root, "components", "cache", artifact.Hash.ToLowerInvariant(), artifact.File);
            Directory.CreateDirectory(Path.GetDirectoryName(destination)!);
            if (File.Exists(destination) && await MatchesAsync(destination, artifact.Hash, token))
            {
                var length = new FileInfo(destination).Length;
                progress?.Report(new(artifact.Name, length, length));
                return destination;
            }
            if (artifact.Size > 0 && new DriveInfo(Path.GetPathRoot(destination)!).AvailableFreeSpace < artifact.Size)
                throw new IOException($"磁盘空间不足，无法下载 {artifact.Name}。");

            var pending = destination + "." + Guid.NewGuid().ToString("N") + ".part";
            try
            {
                using var headers = CancellationTokenSource.CreateLinkedTokenSource(token);
                headers.CancelAfter(TimeSpan.FromSeconds(30));
                using var response = await Http.GetAsync(new Uri(artifact.Url), HttpCompletionOption.ResponseHeadersRead, headers.Token);
                headers.CancelAfter(Timeout.InfiniteTimeSpan);
                response.EnsureSuccessStatusCode();
                if (response.RequestMessage?.RequestUri?.Scheme != Uri.UriSchemeHttps)
                    throw new InvalidDataException("组件下载来源必须使用 HTTPS。");
                var declared = response.Content.Headers.ContentLength;
                var expected = artifact.Size > 0 ? artifact.Size : declared;
                if (expected > new DriveInfo(Path.GetPathRoot(destination)!).AvailableFreeSpace)
                    throw new IOException($"磁盘空间不足，无法下载 {artifact.Name}。");

                using var hash = IncrementalHash.CreateHash(Algorithm(artifact.Hash));
                long bytes = 0;
                await using (var target = new FileStream(pending, FileMode.CreateNew, FileAccess.Write, FileShare.None, 131072, true))
                await using (var input = await response.Content.ReadAsStreamAsync(token))
                {
                    var buffer = new byte[131072];
                    var nextReport = DateTime.UtcNow;
                    while (true)
                    {
                        using var idle = CancellationTokenSource.CreateLinkedTokenSource(token);
                        idle.CancelAfter(TimeSpan.FromSeconds(45));
                        var read = await input.ReadAsync(buffer, idle.Token);
                        if (read == 0) break;
                        bytes += read;
                        if (bytes > (expected ?? 4L * 1024 * 1024 * 1024))
                            throw new InvalidDataException($"下载的 {artifact.Name} 大小与清单不符。");
                        hash.AppendData(buffer, 0, read);
                        await target.WriteAsync(buffer.AsMemory(0, read), token);
                        if (DateTime.UtcNow >= nextReport)
                        {
                            progress?.Report(new(artifact.Name, bytes, expected));
                            nextReport = DateTime.UtcNow.AddMilliseconds(200);
                        }
                    }
                    await target.FlushAsync(token);
                }
                if ((expected is long size && bytes != size)
                    || !Convert.ToHexString(hash.GetHashAndReset()).Equals(artifact.Hash, StringComparison.OrdinalIgnoreCase))
                    throw new InvalidDataException($"{artifact.Name} 完整性校验失败，请重试。");
                File.Move(pending, destination, overwrite: true);
                progress?.Report(new(artifact.Name, bytes, expected ?? bytes));
                return destination;
            }
            catch (OperationCanceledException) when (!token.IsCancellationRequested)
            {
                throw new IOException($"下载 {artifact.Name} 超时，请检查网络后重试。");
            }
            finally { File.Delete(pending); }
        }
        finally { DownloadGate.Release(); }
    }

    private static void ValidateArtifact(NativeArtifact artifact)
    {
        _ = Algorithm(artifact.Hash);
        if (!artifact.Hash.All(char.IsAsciiHexDigit) || !Uri.TryCreate(artifact.Url, UriKind.Absolute, out var url)
            || url.Scheme != Uri.UriSchemeHttps || url.UserInfo.Length != 0 || artifact.Size < 0
            || !IsSimpleName(artifact.File) || url.Fragment.Length != 0)
            throw new InvalidDataException($"无效的组件清单条目：{artifact.Name}。");
    }

    private static HashAlgorithmName Algorithm(string hash) => hash.Length switch
    {
        64 => HashAlgorithmName.SHA256,
        128 => HashAlgorithmName.SHA512,
        _ => throw new InvalidDataException("组件哈希无效。")
    };

    private static bool IsSimpleName(string value) => value.Length > 0 && value is not "." and not ".."
        && !value.EndsWith('.') && !value.EndsWith(' ')
        && value.IndexOfAny(Path.GetInvalidFileNameChars()) < 0;

    private static async Task<bool> MatchesAsync(string file, string hash, CancellationToken token)
    {
        await using var input = File.OpenRead(file);
        var digest = Algorithm(hash) == HashAlgorithmName.SHA512
            ? await SHA512.HashDataAsync(input, token) : await SHA256.HashDataAsync(input, token);
        return Convert.ToHexString(digest).Equals(hash, StringComparison.OrdinalIgnoreCase);
    }

    internal static async Task VerifyOcrAsync(string root, CancellationToken token)
    {
        foreach (var archive in OcrManifest().Archives)
            if (!await IsOcrReadyAsync(root, archive, token))
                throw new InvalidDataException($"OCR 模型 {archive.Name} 未安装或完整性校验失败。");
    }

    private static async Task<bool> IsOcrReadyAsync(string root, NativeOcrArchive archive, CancellationToken token)
    {
        var directory = OcrDirectory(root, archive);
        var receipt = Path.Combine(directory, "verified.json");
        if (!File.Exists(receipt)) return false;
        try
        {
            var verified = JsonSerializer.Deserialize<OcrReceipt>(await File.ReadAllBytesAsync(receipt, token), JsonOptions);
            if (verified is null || verified.SourceHash != archive.Sha256) return false;
            foreach (var expected in archive.Files)
            {
                var name = OcrFileName(archive, expected);
                var path = Path.Combine(directory, name);
                if (!verified.Files.TryGetValue(name, out var hash) || !File.Exists(path)
                    || !await MatchesAsync(path, hash, token)) return false;
            }
            return true;
        }
        catch (JsonException) { return false; }
        catch (InvalidDataException) { return false; }
    }

    internal static async Task PrepareOcrAsync(string root, IProgress<NativeProgress> progress, CancellationToken token)
    {
        foreach (var archive in OcrManifest().Archives)
        {
            token.ThrowIfCancellationRequested();
            if (await IsOcrReadyAsync(root, archive, token)) continue;
            var directory = OcrDirectory(root, archive);
            Directory.CreateDirectory(OcrRoot(root));
            var artifact = new NativeArtifact("OCR " + archive.Name, archive.Url, archive.Sha256, archive.Size, archive.Name + ".tar");
            var downloaded = await DownloadAsync(root, artifact, progress, token);
            var staged = directory + ".partial-" + Guid.NewGuid().ToString("N");
            Directory.CreateDirectory(staged);
            try
            {
                await ExtractOcrAsync(downloaded, staged, archive, token);
                var retired = directory + ".old-" + Guid.NewGuid().ToString("N");
                if (Directory.Exists(directory)) Directory.Move(directory, retired);
                try { Directory.Move(staged, directory); }
                catch
                {
                    if (Directory.Exists(retired)) Directory.Move(retired, directory);
                    throw;
                }
                if (Directory.Exists(retired)) Directory.Delete(retired, recursive: true);
                try { File.Delete(downloaded); }
                catch (IOException) { }
            }
            finally { if (Directory.Exists(staged)) Directory.Delete(staged, recursive: true); }
        }
    }

    private static async Task ExtractOcrAsync(string downloaded, string staged, NativeOcrArchive archive,
        CancellationToken token)
    {
        var paths = archive.Files.ToDictionary(file => file.ArchivePath, file => OcrFileName(archive, file), StringComparer.Ordinal);
        var found = new Dictionary<string, string>(StringComparer.Ordinal);
        await using var input = File.OpenRead(downloaded);
        var header = new byte[2];
        await input.ReadExactlyAsync(header, token);
        input.Position = 0;
        using var compression = header[0] == 0x1f && header[1] == 0x8b
            ? new GZipStream(input, CompressionMode.Decompress, leaveOpen: true) : null;
        using var reader = new TarReader(compression is null ? input : compression, leaveOpen: true);
        while (await reader.GetNextEntryAsync(copyData: false, token) is { } entry)
        {
            var path = entry.Name.StartsWith("./", StringComparison.Ordinal) ? entry.Name[2..] : entry.Name;
            if (!paths.TryGetValue(path, out var name)) continue;
            if (entry.EntryType is not (TarEntryType.RegularFile or TarEntryType.V7RegularFile)
                || entry.DataStream is null || found.ContainsKey(name))
                throw new InvalidDataException($"OCR 模型 {archive.Name} 中有无效文件。");
            var file = Path.Combine(staged, name);
            await using (var target = File.Open(file, FileMode.CreateNew))
                await entry.DataStream.CopyToAsync(target, token);
            await using var saved = File.OpenRead(file);
            found.Add(name, Convert.ToHexString(await SHA256.HashDataAsync(saved, token)));
        }
        if (found.Count != paths.Count) throw new InvalidDataException($"OCR 模型 {archive.Name} 文件不完整。");
        await File.WriteAllBytesAsync(Path.Combine(staged, "verified.json"),
            JsonSerializer.SerializeToUtf8Bytes(new OcrReceipt(archive.Sha256, found), JsonOptions), token);
    }

    private static string OcrDirectory(string root, NativeOcrArchive archive) => IsSimpleName(archive.Name)
        ? Path.Combine(OcrRoot(root), archive.Name) : throw new InvalidDataException("OCR 模型名无效。");

    private static string OcrFileName(NativeOcrArchive archive, NativeOcrFile file)
    {
        var split = file.Destination.Split('/');
        if (split.Length != 2 || split[0] != archive.Name
            || split[1] is not ("inference.json" or "inference.pdiparams" or "inference.yml"))
            throw new InvalidDataException("OCR 组件解包清单无效。");
        return split[1];
    }
}
