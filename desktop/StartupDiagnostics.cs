namespace Roch.Desktop;

internal enum StartupIssue
{
    DockerMissing,
    DockerCliUnavailable,
    DockerEngineUnavailable,
    DockerComposeUnavailable,
    StorageNotReady,
    StoragePullFailed,
    StoragePortConflict,
    StorageFailed,
    PostgresInstallPathUnsupported,
    OcrFailed,
    InstallationIncomplete
}

internal sealed class StartupDiagnosticException(StartupIssue issue, string message, Exception? cause = null)
    : Exception(message, cause)
{
    internal StartupIssue Issue { get; } = issue;
}

internal enum StartupModelStatus
{
    Ready,
    ServiceUnavailable,
    ModelsMissing,
    ConfigurationRequired,
    ConfiguredModelsUnavailable,
    RestartRequired
}
