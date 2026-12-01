using System.Buffers.Binary;
using System.ComponentModel;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.IO.Pipes;
using System.Runtime.InteropServices;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Text;
using Microsoft.Win32.SafeHandles;

namespace Roch.Desktop;

internal sealed class NativeOcrSandbox : IDisposable
{
    private const int CreateSuspended = 0x00000004;
    private const int UnicodeEnvironment = 0x00000400;
    private const int ExtendedStartupInfo = 0x00080000;
    private const int NoWindow = 0x08000000;
    private const int UseStandardHandles = 0x00000100;

    private readonly string profileName = "Roch.NativeOcr." + Guid.NewGuid().ToString("N");
    private readonly List<(DirectoryInfo Directory, FileSystemAccessRule Rule)> grants = [];
    private IntPtr profileSid;
    private ChildJob? job;
    private Process? process;
    private int disposed;

    internal AnonymousPipeServerStream Requests { get; } = new(PipeDirection.Out, HandleInheritability.Inheritable);
    internal AnonymousPipeServerStream Responses { get; } = new(PipeDirection.In, HandleInheritability.Inheritable);
    internal bool Running
    {
        get
        {
            try { return Volatile.Read(ref disposed) == 0 && process is { HasExited: false }; }
            catch (InvalidOperationException) { return false; }
        }
    }

    internal static NativeOcrSandbox Start(string pythonExecutable, string workerScript, string modelRoot)
    {
        var sandbox = new NativeOcrSandbox();
        try
        {
            sandbox.Launch(pythonExecutable, workerScript, modelRoot);
            return sandbox;
        }
        catch
        {
            sandbox.Dispose();
            throw;
        }
    }

    private void Launch(string pythonExecutable, string workerScript, string modelRoot)
    {
        if (!File.Exists(pythonExecutable) || !File.Exists(workerScript) || !Directory.Exists(modelRoot))
            throw new FileNotFoundException("缺少 OCR 解释器、识别脚本或已校验的模型文件。");

        Marshal.ThrowExceptionForHR(CreateAppContainerProfile(profileName, "Roch OCR", "Isolated OCR worker",
            IntPtr.Zero, 0, out profileSid));
        var identity = new SecurityIdentifier(profileSid);
        var pythonDirectory = Path.GetDirectoryName(pythonExecutable)!;
        GrantReadOnly(pythonDirectory, identity);
        GrantReadOnly(Path.GetDirectoryName(workerScript)!, identity);
        GrantReadOnly(modelRoot, identity);

        Marshal.ThrowExceptionForHR(GetAppContainerFolderPath(identity.Value, out var profileFolder));
        string localData;
        try { localData = Marshal.PtrToStringUni(profileFolder) ?? throw new IOException("无法打开 OCR 隔离目录。"); }
        finally { Marshal.FreeCoTaskMem(profileFolder); }
        var scratch = Directory.CreateDirectory(Path.Combine(localData, "Temp")).FullName;

        using var nullHandle = File.OpenHandle(@"\\.\NUL", FileMode.Open, FileAccess.ReadWrite, FileShare.ReadWrite);
        if (!SetHandleInformation(nullHandle, 1, 1))
            throw new Win32Exception();
        var readHandle = Requests.ClientSafePipeHandle.DangerousGetHandle();
        var writeHandle = Responses.ClientSafePipeHandle.DangerousGetHandle();
        var standardHandle = nullHandle.DangerousGetHandle();

        using var attributes = new ProcessAttributes(3);
        // Only the protocol endpoints and NUL are inherited. The workload has no network capability.
        attributes.AddHandles([readHandle, writeHandle, standardHandle]);
        attributes.Add(0x00020009, new SecurityCapabilities { AppContainerSid = profileSid });
        attributes.Add(0x0002000E, 1); // PROCESS_CREATION_CHILD_PROCESS_RESTRICTED
        var startup = new StartupInfoEx
        {
            Startup = new StartupInfo
            {
                Size = Marshal.SizeOf<StartupInfoEx>(), Flags = UseStandardHandles,
                Input = standardHandle, Output = standardHandle, Error = standardHandle
            },
            Attributes = attributes.Pointer
        };

        string[] command = [pythonExecutable, "-I", "-B", "-X", "utf8", workerScript,
            readHandle.ToInt64().ToString(CultureInfo.InvariantCulture),
            writeHandle.ToInt64().ToString(CultureInfo.InvariantCulture), modelRoot, scratch];
        var commandLine = new StringBuilder(string.Join(" ", command.Select(QuoteArgument)));
        var environment = Marshal.StringToHGlobalUni(WorkerEnvironment(pythonDirectory, localData, scratch));
        try
        {
            if (!CreateProcessW(pythonExecutable, commandLine, IntPtr.Zero, IntPtr.Zero, true,
                    CreateSuspended | UnicodeEnvironment | ExtendedStartupInfo | NoWindow, environment,
                    scratch, ref startup, out var result))
                throw new Win32Exception();

            using var handle = new SafeFileHandle(result.Process, ownsHandle: true);
            using var thread = new SafeFileHandle(result.Thread, ownsHandle: true);
            try
            {
                RequireAppContainer(handle);
                process = Process.GetProcessById(result.ProcessId);
                job = new ChildJob();
                job.Add(process);
                Requests.DisposeLocalCopyOfClientHandle();
                Responses.DisposeLocalCopyOfClientHandle();
                if (ResumeThread(thread) == uint.MaxValue) throw new Win32Exception();
            }
            catch
            {
                TerminateProcess(handle, 1);
                throw;
            }
        }
        finally
        {
            Marshal.FreeHGlobal(environment);
        }
    }

    private void GrantReadOnly(string path, SecurityIdentifier identity)
    {
        var directory = new DirectoryInfo(path);
        RejectReparsePoints(directory);
        var access = directory.GetAccessControl(AccessControlSections.Access);
        var rule = new FileSystemAccessRule(identity, FileSystemRights.ReadAndExecute,
            InheritanceFlags.ContainerInherit | InheritanceFlags.ObjectInherit, PropagationFlags.None, AccessControlType.Allow);
        access.AddAccessRule(rule);
        directory.SetAccessControl(access);
        grants.Add((directory, rule));
    }

    private static void RejectReparsePoints(DirectoryInfo directory)
    {
        if ((directory.Attributes & FileAttributes.ReparsePoint) != 0)
            throw new IOException("OCR 文件目录包含不支持的链接。");
        foreach (var entry in directory.EnumerateFileSystemInfos())
        {
            if ((entry.Attributes & FileAttributes.ReparsePoint) != 0)
                throw new IOException("OCR 文件目录包含不支持的链接。");
            if (entry is DirectoryInfo child) RejectReparsePoints(child);
        }
    }

    private static void RequireAppContainer(SafeFileHandle processHandle)
    {
        const uint tokenQuery = 0x0008;
        const int tokenIsAppContainer = 29;
        const int tokenCapabilities = 30;
        const int insufficientBuffer = 122;
        if (!OpenProcessToken(processHandle, tokenQuery, out var token))
            throw new Win32Exception();
        using (token)
        {
            if (!GetTokenInformation(token, tokenIsAppContainer, out var contained, sizeof(int), out _))
                throw new Win32Exception();
            if (contained == 0) throw new InvalidOperationException("无法确认 OCR 进程已进入隔离环境。");

            if (GetTokenInformation(token, tokenCapabilities, null, 0, out var required)
                || Marshal.GetLastWin32Error() != insufficientBuffer || required < sizeof(int))
                throw new InvalidOperationException("无法确认 OCR 隔离进程的权限。");
            var groups = new byte[required];
            if (!GetTokenInformation(token, tokenCapabilities, groups, groups.Length, out _))
                throw new Win32Exception();
            if (BinaryPrimitives.ReadUInt32LittleEndian(groups) != 0)
                throw new InvalidOperationException("OCR 隔离进程获得了未配置的权限。");
        }
    }

    private static string QuoteArgument(string argument)
    {
        if (argument.Contains('"') || argument.EndsWith('\\'))
            throw new ArgumentException("OCR 文件路径格式无效。");
        return "\"" + argument + "\"";
    }

    private static string WorkerEnvironment(string pythonDirectory, string localData, string scratch)
    {
        var windows = Environment.GetFolderPath(Environment.SpecialFolder.Windows);
        var values = new SortedDictionary<string, string>(StringComparer.OrdinalIgnoreCase)
        {
            ["APPDATA"] = localData, ["LOCALAPPDATA"] = localData, ["USERPROFILE"] = localData,
            ["HOME"] = scratch, ["TEMP"] = scratch, ["TMP"] = scratch, ["XDG_CACHE_HOME"] = scratch,
            ["HF_HOME"] = scratch, ["HF_HUB_OFFLINE"] = "1", ["PADDLE_PDX_DISABLE_MODEL_SOURCE_CHECK"] = "True",
            ["OPENBLAS_NUM_THREADS"] = "1", ["OMP_NUM_THREADS"] = "1",
            ["PATH"] = pythonDirectory + ";" + Path.Combine(windows, "System32"),
            ["SystemRoot"] = windows, ["WINDIR"] = windows
        };
        return string.Join('\0', values.Select(entry => entry.Key + "=" + entry.Value)) + "\0\0";
    }

    public void Dispose()
    {
        if (Interlocked.Exchange(ref disposed, 1) != 0) return;
        job?.Dispose();
        try { process?.WaitForExit(2000); }
        catch (InvalidOperationException) { }
        process?.Dispose();
        Requests.Dispose();
        Responses.Dispose();
        foreach (var (directory, rule) in grants)
        {
            try
            {
                var access = directory.GetAccessControl(AccessControlSections.Access);
                access.RemoveAccessRuleSpecific(rule);
                directory.SetAccessControl(access);
            }
            catch (IOException) { }
            catch (UnauthorizedAccessException) { }
        }
        if (profileSid != IntPtr.Zero)
        {
            FreeSid(profileSid);
            DeleteAppContainerProfile(profileName);
        }
    }

    private sealed class ProcessAttributes : IDisposable
    {
        internal IntPtr Pointer { get; }
        private readonly List<IntPtr> values = [];

        internal ProcessAttributes(int count)
        {
            nuint required = 0;
            InitializeProcThreadAttributeList(IntPtr.Zero, count, 0, ref required);
            if (required == 0) throw new Win32Exception();
            Pointer = Marshal.AllocHGlobal(checked((int)required));
            if (!InitializeProcThreadAttributeList(Pointer, count, 0, ref required))
            {
                var error = new Win32Exception();
                Marshal.FreeHGlobal(Pointer);
                throw error;
            }
        }

        internal void Add<T>(nuint attribute, T value) where T : struct
        {
            var length = Marshal.SizeOf<T>();
            var buffer = Allocate(length);
            Marshal.StructureToPtr(value, buffer, false);
            Update(attribute, buffer, length);
        }

        internal void AddHandles(IntPtr[] handles)
        {
            var length = handles.Length * IntPtr.Size;
            var buffer = Allocate(length);
            Marshal.Copy(handles, 0, buffer, handles.Length);
            Update(0x00020002, buffer, length);
        }

        private IntPtr Allocate(int length)
        {
            var value = Marshal.AllocHGlobal(length);
            values.Add(value);
            return value;
        }

        private void Update(nuint attribute, IntPtr value, int length)
        {
            if (!UpdateProcThreadAttribute(Pointer, 0, attribute, value, (nuint)length, IntPtr.Zero, IntPtr.Zero))
                throw new Win32Exception();
        }

        public void Dispose()
        {
            DeleteProcThreadAttributeList(Pointer);
            foreach (var value in values) Marshal.FreeHGlobal(value);
            Marshal.FreeHGlobal(Pointer);
        }
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct SecurityCapabilities
    {
        internal IntPtr AppContainerSid, Capabilities;
        internal uint Count, Reserved;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct StartupInfo
    {
        internal int Size;
        internal IntPtr Reserved, Desktop, Title;
        internal uint X, Y, XSize, YSize, XChars, YChars, Fill, Flags;
        internal ushort Show, ReservedSize;
        internal IntPtr ReservedBytes, Input, Output, Error;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct StartupInfoEx
    {
        internal StartupInfo Startup;
        internal IntPtr Attributes;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct ProcessInformation
    {
        internal IntPtr Process, Thread;
        internal int ProcessId, ThreadId;
    }

    [DllImport("userenv.dll", CharSet = CharSet.Unicode)]
    private static extern int CreateAppContainerProfile(string name, string displayName, string description,
        IntPtr capabilities, int capabilityCount, out IntPtr sid);

    [DllImport("userenv.dll", CharSet = CharSet.Unicode)]
    private static extern int GetAppContainerFolderPath(string sid, out IntPtr path);

    [DllImport("userenv.dll", CharSet = CharSet.Unicode)]
    private static extern int DeleteAppContainerProfile(string name);

    [DllImport("advapi32.dll")]
    private static extern IntPtr FreeSid(IntPtr sid);

    [DllImport("advapi32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool OpenProcessToken(SafeFileHandle process, uint access, out SafeAccessTokenHandle token);

    [DllImport("advapi32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetTokenInformation(SafeAccessTokenHandle token, int information,
        out int value, int length, out int required);

    [DllImport("advapi32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetTokenInformation(SafeAccessTokenHandle token, int information,
        [Out] byte[]? buffer, int length, out int required);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetHandleInformation(SafeFileHandle handle, uint mask, uint flags);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool InitializeProcThreadAttributeList(IntPtr list, int count, int flags, ref nuint size);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool UpdateProcThreadAttribute(IntPtr list, uint flags, nuint attribute,
        IntPtr value, nuint size, IntPtr previous, IntPtr previousSize);

    [DllImport("kernel32.dll")]
    private static extern void DeleteProcThreadAttributeList(IntPtr list);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, ExactSpelling = true, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool CreateProcessW(string application, StringBuilder commandLine, IntPtr processAttributes,
        IntPtr threadAttributes, [MarshalAs(UnmanagedType.Bool)] bool inheritHandles, int flags, IntPtr environment,
        string directory, ref StartupInfoEx startup, out ProcessInformation process);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern uint ResumeThread(SafeFileHandle thread);

    [DllImport("kernel32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool TerminateProcess(SafeFileHandle process, uint exitCode);
}
