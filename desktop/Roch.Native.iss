#define NativeDesktopShortcut "{userdesktop}\Roch Native.lnk"

[Setup]
AppId={{968A6173-ACAD-49D7-9632-1565CDF296BC}
AppName=Roch
AppVersion={#PackageVersion}
VersionInfoProductName=Roch
DefaultDirName={localappdata}\Programs\Roch Native
DisableDirPage=no
DefaultGroupName=Roch Native
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
SetupArchitecture=x64
ArchitecturesAllowed=x64os
ArchitecturesInstallIn64BitMode=x64os
MinVersion=10.0.17763
OutputBaseFilename=Roch-Native-Setup
SetupIconFile=Assets\Roch.ico
Compression=lzma2
SolidCompression=yes
CloseApplications=yes
CloseApplicationsFilter=*.exe,*.dll,roch-server.jar
RestartApplications=no
AppMutex={code:RochNativeMutex}
UninstallDisplayName=Roch
UninstallDisplayIcon={app}\RochNative.exe
#ifdef SignedPackage
SignTool=RochSign
SignedUninstaller=yes
#endif

[Files]
Source: "{#StageDir}\*"; DestDir: "{app}"; Excludes: "*.pdb"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\Roch Native"; Filename: "{app}\RochNative.exe"
Name: "{group}\Roch Native Startup Options"; Filename: "{app}\RochNative.exe"; Parameters: "--startup-settings"

[UninstallDelete]
Type: files; Name: "{#NativeDesktopShortcut}"

[Run]
Filename: "{app}\RochNative.exe"; Parameters: "--setup-models"; Description: "打开 Roch 并配置模型"; Flags: nowait postinstall skipifsilent unchecked; Check: NativeSetupReady

[Code]
var
  NativePreparationCompleted: Boolean;
  DesktopShortcutCheck: TNewCheckBox;

function RochNativeMutex(Param: String): String;
var
  ExitCode, Separator: Integer;
  Output: TExecOutput;
  Account, Sid: String;
begin
  Result := '';
  if ExecAndCaptureOutput(ExpandConstant('{sys}\whoami.exe'), '/user /fo csv /nh',
      '', SW_HIDE, ewWaitUntilTerminated, ExitCode, Output)
      and (ExitCode = 0) and (GetArrayLength(Output.StdOut) > 0) then
  begin
    Account := Trim(Output.StdOut[0]);
    Separator := Pos('","', Account);
    if Separator > 0 then
    begin
      Sid := Copy(Account, Separator + 3, Length(Account) - Separator - 3);
      if Pos('S-1-', Sid) = 1 then
        Result := 'Global\RochNative-' + Sid;
    end;
  end;
end;

function ReadWebViewVersion(Root: Integer; var Version: String): Boolean;
begin
  Result := RegQueryStringValue(Root,
    'SOFTWARE\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}', 'pv', Version)
    and (Version <> '') and (Version <> '0.0.0.0');
end;

procedure InitializeWizard;
var
  WebViewVersion, WebViewStatus: String;
begin
  if ReadWebViewVersion(HKLM32, WebViewVersion) or ReadWebViewVersion(HKCU, WebViewVersion) then
    WebViewStatus := 'WebView2 安装记录已找到，版本 ' + WebViewVersion + '。'
  else
    WebViewStatus := '未找到 WebView2 安装记录。准备窗口将重新检测，缺少时下载。';
  DesktopShortcutCheck := TNewCheckBox.Create(WizardForm);
  DesktopShortcutCheck.Parent := WizardForm.FinishedPage;
  DesktopShortcutCheck.Caption := '在桌面创建快捷方式';
  DesktopShortcutCheck.Visible := False;

  CreateOutputMsgPage(wpSelectDir,
    'Roch 安装内容', '本机组件与联网准备',
    '安装包内含 Roch 工作台、Java、PostgreSQL 与 pgvector，以及 Python 与 PaddleOCR。' + #13#10 + #13#10 +
    WebViewStatus + #13#10 +
    '启用扫描 PDF 识别时，OCR 权重预计下载 {#NativeOcrMiB} MiB。' + #13#10 +
    '未能复用本机模型服务时，可选下载 llmster，预计 {#NativeLlmsterMiB} MiB。' + #13#10 + #13#10 +
    '复制文件后，可在准备窗口确认实际下载项。生成与嵌入模型可以在打开工作台后配置。');
end;

function PostgresInstallPathError(Path: String): String;
var
  Index: Integer;
begin
  Result := '';
  for Index := 1 to Length(Path) do
    if Ord(Path[Index]) > 127 then
    begin
      Result := '随包 PostgreSQL 无法从包含中文或其他非 ASCII 字符的安装路径初始化。' + #13#10 +
        '请选择仅使用英文字母、数字或普通空格等字符的路径，例如 D:\RochNative。应用数据目录无需更改。';
      Exit;
    end;
end;

function NextButtonClick(CurPageID: Integer): Boolean;
var
  PathError: String;
begin
  Result := True;
  if CurPageID = wpFinished then
  begin
    if not WizardSilent and DesktopShortcutCheck.Visible and DesktopShortcutCheck.Checked then
    begin
      try
        CreateShellLink(ExpandConstant('{#NativeDesktopShortcut}'), 'Roch',
          ExpandConstant('{app}\RochNative.exe'), '', ExpandConstant('{app}'), '', 0, SW_SHOWNORMAL);
      except
        MsgBox('无法创建桌面快捷方式。请重试，或取消勾选后完成安装。' + #13#10 +
          GetExceptionMessage, mbError, MB_OK);
        Result := False;
      end;
    end;
    Exit;
  end;
  if CurPageID <> wpSelectDir then
    Exit;
  PathError := PostgresInstallPathError(WizardDirValue);
  if PathError <> '' then
  begin
    SuppressibleMsgBox(PathError, mbError, MB_OK, IDOK);
    Result := False;
  end;
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  Result := PostgresInstallPathError(WizardDirValue);
  if Result <> '' then
    Exit;
  if FileExists(AddBackslash(WizardDirValue) + 'Roch.exe') then
    Result := '该文件夹包含 Roch 原桌面版。请选择另一个安装位置，以便同时保留两个版本。';
end;

function NativeSetupReady(): Boolean;
begin
  Result := NativePreparationCompleted;
end;

procedure CurStepChanged(CurStep: TSetupStep);
var
  ExitCode: Integer;
begin
  if (CurStep <> ssPostInstall) or WizardSilent then
    Exit;

  WizardForm.StatusLabel.Caption := '正在准备 Roch 的本机依赖…';
  ExitCode := -1;
  NativePreparationCompleted := Exec(ExpandConstant('{app}\RochNative.exe'),
    '--prepare-native-install', ExpandConstant('{app}'), SW_SHOW, ewWaitUntilTerminated, ExitCode)
    and (ExitCode = 0);
  Log(Format('Roch dependency preparation exit code: %d', [ExitCode]));
end;

procedure CurPageChanged(CurPageID: Integer);
begin
  if (CurPageID <> wpFinished) or WizardSilent then
    Exit;

  if not NativePreparationCompleted then
  begin
    WizardForm.FinishedHeadingLabel.Caption := 'Roch 联网准备未完成';
    WizardForm.FinishedLabel.Caption := '程序文件已复制。可以从开始菜单的 Roch Native 快捷方式打开 Roch，继续检查和准备本机依赖。';
  end;

  if WizardForm.YesRadio.Visible then
    Exit;

  DesktopShortcutCheck.SetBounds(WizardForm.RunList.Left, WizardForm.RunList.Top,
    WizardForm.RunList.Width, ScaleY(18));
  WizardForm.RunList.Top := WizardForm.RunList.Top + DesktopShortcutCheck.Height;
  WizardForm.RunList.Height := WizardForm.RunList.Height - DesktopShortcutCheck.Height;
  DesktopShortcutCheck.Visible := True;
end;
