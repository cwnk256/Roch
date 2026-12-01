namespace Roch.Desktop;

internal static class DesktopEdition
{
#if ROCH_NATIVE_BUILD
    internal const string DirectoryName = "RochNative";
    internal const string MutexPrefix = @"Global\RochNative-";
    internal static bool Native => true;
#else
    internal const string DirectoryName = "Roch";
    internal const string MutexPrefix = @"Global\RochDesktop-";
    internal static bool Native => false;
#endif
}
