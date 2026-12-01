using System.Security.Cryptography;
using System.Security.Principal;
using System.Text;
using System.Windows;

namespace Roch.Desktop;

public partial class App : Application
{
    private Mutex? instance;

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
            instance = new Mutex(true, name, out var firstInstance);
            if (!firstInstance)
            {
                MessageBox.Show("Roch 已经在运行。", "Roch");
                Shutdown();
                return;
            }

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
        instance?.Dispose();
        base.OnExit(e);
    }
}
