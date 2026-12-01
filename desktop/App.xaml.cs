using System.Security.Cryptography;
using System.Security.Principal;
using System.Text;
using System.Windows;

namespace Roch.Desktop;

public partial class App : Application
{
    private static readonly TimeSpan RelaunchWait = TimeSpan.FromSeconds(2);
    private Mutex? instance;
    private bool ownsInstance;
    private string? dataRoot;

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);
        try
        {
            var root = LocalData.ResolveRoot();
            using var identity = WindowsIdentity.GetCurrent();
            var name = DesktopEdition.MutexPrefix + identity.User?.Value;
            if (!string.Equals(root, LocalData.DefaultRoot, StringComparison.OrdinalIgnoreCase))
                name += "-" + Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(root.ToUpperInvariant())));
            instance = new Mutex(false, name);
            try { ownsInstance = instance.WaitOne(RelaunchWait); }
            catch (AbandonedMutexException) { ownsInstance = true; }
            if (!ownsInstance)
            {
                MessageBox.Show("Roch 已经在运行。", "Roch");
                Shutdown();
                return;
            }
            dataRoot = root;

#if ROCH_NATIVE_BUILD
            if (e.Args.Contains("--prepare-native-install", StringComparer.Ordinal))
            {
                var setup = new NativeInstallWindow(new LocalData(root), initializeStorage: true);
                setup.Closed += (_, _) => Shutdown(setup.Completed ? 0 : 1);
                MainWindow = setup;
                MainWindow.Show();
                return;
            }
#endif
            MainWindow = new MainWindow(root, e.Args.Contains("--startup-settings", StringComparer.Ordinal),
                DesktopEdition.Native && e.Args.Contains("--setup-models", StringComparer.Ordinal));
            MainWindow.Show();
        }
        catch (Exception error)
        {
            MessageBox.Show("无法打开 Roch。" + Environment.NewLine + error.Message, "Roch");
            Shutdown(1);
        }
    }

    protected override void OnExit(ExitEventArgs e)
    {
        try
        {
            if (ownsInstance)
            {
                LocalProcesses.LogShutdown(dataRoot!, "application.exit");
                instance!.ReleaseMutex();
                LocalProcesses.LogShutdown(dataRoot!, "instance.released");
            }
        }
        finally
        {
            instance?.Dispose();
            base.OnExit(e);
        }
    }
}
