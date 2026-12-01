[CmdletBinding()]
param(
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$Maven = 'mvn.cmd',
    [string]$NpmCli,
    [string]$Dotnet = 'dotnet.exe',
    [string]$InnoCompiler = 'ISCC.exe',
    [string]$OutputDirectory,
    [string]$PayloadOutputDirectory,
    [string]$Version,
    [string]$SigningThumbprint,
    [string]$SignTool = 'signtool.exe',
    [switch]$Native,
    [string]$NativeCacheDirectory,
    [string]$NativeVcVars,
    [switch]$NativeOffline
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$repo = Split-Path -Parent $PSScriptRoot
$desktop = Join-Path $repo 'desktop'
$web = Join-Path $repo 'web'
$installerName = 'Roch-Setup.exe'
$installerScript = 'Roch.iss'
$guideName = 'WINDOWS.md'
$defaultOutput = 'dist/windows'
$nativeProperties = @()
$restoreProperties = @('--locked-mode')
if ($Native) {
    $installerName = 'Roch-Native-Setup.exe'
    $installerScript = 'Roch.Native.iss'
    $guideName = 'WINDOWS-NATIVE.md'
    $defaultOutput = 'dist/windows-native'
    $nativeProperties = @('-p:RochNative=true')
    $restoreProperties = @()
    if (!$NativeCacheDirectory) { $NativeCacheDirectory = Join-Path $repo '.tools/windows-native' }
} elseif ($NativeCacheDirectory -or $NativeVcVars -or $NativeOffline) {
    throw '原生依赖的构建参数需要同时使用 -Native。'
}
if (!$OutputDirectory) { $OutputDirectory = Join-Path $repo $defaultOutput }
$OutputDirectory = [IO.Path]::GetFullPath($OutputDirectory)
if ($PayloadOutputDirectory) {
    $PayloadOutputDirectory = [IO.Path]::GetFullPath($PayloadOutputDirectory)
    if (Test-Path -LiteralPath $PayloadOutputDirectory) { throw '请为验收文件指定尚未存在的目录。' }
}
$Dotnet = (Get-Command $Dotnet -ErrorAction Stop).Source
if (!$Version -and $Native) {
    Push-Location $desktop
    try {
        $versionOutput = & $Dotnet msbuild 'Roch.Desktop.csproj' -nologo '-getProperty:VersionPrefix' @nativeProperties
        if ($LASTEXITCODE -ne 0) { throw '无法读取 Roch Native 的项目版本。' }
        $nativeVersions = @($versionOutput | ForEach-Object { $_.Trim() } | Where-Object { $_ -match '^\d+\.\d+\.\d+(\.\d+)?$' })
        if ($nativeVersions.Count -ne 1) { throw '需要且只允许一个 Roch Native 项目版本。' }
        $Version = $nativeVersions[0]
    } finally { Pop-Location }
} elseif (!$Version) {
    $project = [xml](Get-Content -Raw -LiteralPath (Join-Path $desktop 'Roch.Desktop.csproj'))
    $Version = $project.SelectSingleNode('/Project/PropertyGroup/VersionPrefix').InnerText
}
if ($Version -notmatch '^\d+\.\d+\.\d+(\.\d+)?$') { throw '请使用数字版本号，例如 0.1.0。' }
if (!$JavaHome) { throw '请通过 JAVA_HOME 或 -JavaHome 指定 Windows x64 Java 21 JDK。' }
$java = Join-Path $JavaHome 'bin/java.exe'
$jlink = Join-Path $JavaHome 'bin/jlink.exe'
if (!(Test-Path -LiteralPath $java) -or !(Test-Path -LiteralPath $jlink)) { throw '未找到指定 JDK 的 java.exe 或 jlink.exe。' }
$Maven = (Get-Command $Maven -ErrorAction Stop).Source
$InnoCompiler = (Get-Command $InnoCompiler -ErrorAction Stop).Source
$npmPrefix = @()
if ($NpmCli) {
    $npm = (Get-Command node.exe -ErrorAction Stop).Source
    $npmPrefix = @((Resolve-Path -LiteralPath $NpmCli).Path)
} else {
    $npm = (Get-Command npm.cmd -ErrorAction Stop).Source
}

function Invoke-BuildStep {
    param([string]$Executable, [string[]]$Arguments)
    & $Executable @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$(Split-Path -Leaf $Executable) 失败，退出码 $LASTEXITCODE。" }
}

# Python wheels can contain deeply nested paths on machines without Win32 long paths enabled.
$stageRoot = if ($Native) { Join-Path ([IO.Path]::GetTempPath()) 'rn' }
    else { Join-Path $desktop 'obj/package' }
$stageRoot = [IO.Path]::GetFullPath($stageRoot)
$stageName = [guid]::NewGuid().ToString('N')
$stage = Join-Path $stageRoot $(if ($Native) { $stageName.Substring(0, 12) } else { $stageName })
$compileOutput = Join-Path $stage 'installer'
$payload = Join-Path $stage 'payload'
$savedJavaHome = $env:JAVA_HOME
$env:JAVA_HOME = $JavaHome
try {
    New-Item -ItemType Directory -Force -Path $payload, $compileOutput | Out-Null
    Push-Location $web
    try {
        Invoke-BuildStep $npm ($npmPrefix + @('ci', '--cache', (Join-Path $repo '.tools/npm-cache')))
        Invoke-BuildStep $npm ($npmPrefix + @('run', 'build'))
    } finally { Pop-Location }

    Invoke-BuildStep $Maven @('-f', (Join-Path $repo 'rag/pom.xml'), '-Pdesktop', '-DskipTests', 'clean', 'package')
    $server = @(Get-ChildItem -File -LiteralPath (Join-Path $repo 'rag/target') -Filter 'rag-*.jar')
    if ($server.Count -ne 1) { throw '需要且只允许一个 Spring Boot JAR。' }

    Push-Location $desktop
    try {
        Invoke-BuildStep $Dotnet (@('restore', 'Roch.Desktop.csproj', '-r', 'win-x64') + $restoreProperties + $nativeProperties)
        Invoke-BuildStep $Dotnet (@('publish', 'Roch.Desktop.csproj', '-c', 'Release', '-r', 'win-x64',
            '--self-contained', '--no-restore', '-o', $payload, "-p:Version=$Version") + $nativeProperties)
    } finally { Pop-Location }

    Copy-Item -LiteralPath $server[0].FullName -Destination (Join-Path $payload 'roch-server.jar')
    Copy-Item -LiteralPath (Join-Path $repo $guideName) -Destination (Join-Path $payload 'WINDOWS.md')
    if ($Native) {
        $nativeStage = @{
            PayloadDirectory = $payload
            WorkDirectory = (Join-Path $stage 'native-build')
            CacheDirectory = $NativeCacheDirectory
            VcVars = $NativeVcVars
            Offline = $NativeOffline
        }
        & (Join-Path $PSScriptRoot 'stage-windows-native.ps1') @nativeStage
    } else {
        Copy-Item -LiteralPath (Join-Path $desktop 'compose.yaml'), (Join-Path $repo 'compose.ocr.yaml') -Destination $payload
        $ocrPayload = Join-Path $payload 'ocr'
        New-Item -ItemType Directory -Path $ocrPayload | Out-Null
        $ocrSources = @('Dockerfile', 'requirements.txt', 'models.py', 'provision.py', 'adapter.py',
            'recognition.py', 'network_guard.py', 'server.py')
        foreach ($source in $ocrSources) {
            Copy-Item -LiteralPath (Join-Path $repo "ocr/$source") -Destination $ocrPayload
        }
        Copy-Item -LiteralPath (Join-Path $repo 'ocr/README.md') -Destination $ocrPayload
        $ocrBuildInputs = @('compose.ocr.yaml') + @($ocrSources | ForEach-Object { "ocr/$_" })
        $ocrBuildManifest = foreach ($inputPath in $ocrBuildInputs) {
            $inputHash = (Get-FileHash -LiteralPath (Join-Path $payload $inputPath) -Algorithm SHA256).Hash.ToLowerInvariant()
            "$inputHash  $inputPath"
        }
        Set-Content -LiteralPath (Join-Path $payload 'ocr-build.sha256') -Value $ocrBuildManifest -Encoding ascii
    }
    $modules = 'java.se,jdk.charsets,jdk.crypto.ec,jdk.crypto.mscapi,jdk.httpserver,jdk.jfr,jdk.localedata,jdk.management,jdk.naming.dns,jdk.naming.rmi,jdk.net,jdk.security.auth,jdk.security.jgss,jdk.unsupported,jdk.zipfs'
    Invoke-BuildStep $jlink @('--module-path', (Join-Path $JavaHome 'jmods'), '--add-modules', $modules,
        '--strip-debug', '--no-header-files', '--no-man-pages', '--output', (Join-Path $payload 'java'))
    if ($Native) {
        foreach ($required in @('RochNative.exe', 'java/bin/java.exe', 'roch-server.jar', 'native-components.json', 'ocr/ocr-models.json')) {
            if (!(Test-Path -LiteralPath (Join-Path $payload $required) -PathType Leaf)) {
                throw "原生安装包缺少 $required。"
            }
        }
        $payloadChecksums = Get-ChildItem -LiteralPath $payload -Recurse -File |
            Where-Object Extension -ne '.pdb' | Sort-Object FullName | ForEach-Object {
                $relative = $_.FullName.Substring($payload.Length + 1).Replace([IO.Path]::DirectorySeparatorChar, [char]'/')
                $hash = (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
                "$hash  $relative"
            }
        [IO.File]::WriteAllLines((Join-Path $payload 'bundled-payload.sha256'), [string[]]$payloadChecksums)
    }

    $innoArgs = @("/DStageDir=$payload", "/DPackageVersion=$Version", "/O$compileOutput")
    if ($Native) {
        $online = Get-Content -LiteralPath (Join-Path $payload 'native-components.json') -Raw | ConvertFrom-Json
        $ocrModels = Get-Content -LiteralPath (Join-Path $payload 'ocr/ocr-models.json') -Raw | ConvertFrom-Json
        $ocrBytes = ($ocrModels.archives | Measure-Object -Property size -Sum).Sum
        if ($online.llmster.size -le 0 -or $ocrBytes -le 0) { throw '联网组件清单缺少有效的预计下载大小。' }
        $innoArgs += "/DNativeLlmsterMiB=$([math]::Ceiling($online.llmster.size / 1MB))"
        $innoArgs += "/DNativeOcrMiB=$([math]::Ceiling($ocrBytes / 1MB))"
    }
    if ($SigningThumbprint) {
        if ($SigningThumbprint -notmatch '^[0-9A-Fa-f]{40}$') { throw '签名证书指纹格式无效。' }
        $SignTool = (Get-Command $SignTool -ErrorAction Stop).Source
        $innoArgs += '/DSignedPackage'
        $innoArgs += ('/SRochSign=$q' + $SignTool + '$q sign /sha1 ' + $SigningThumbprint +
            ' /fd SHA256 /tr https://timestamp.digicert.com /td SHA256 $f')
    }
    $innoArgs += (Join-Path $desktop $installerScript)
    Invoke-BuildStep $InnoCompiler $innoArgs

    New-Item -ItemType Directory -Force -Path $OutputDirectory | Out-Null
    $installer = Join-Path $OutputDirectory $installerName
    Copy-Item -Force -LiteralPath (Join-Path $compileOutput $installerName) -Destination $installer
    Copy-Item -Force -LiteralPath (Join-Path $repo $guideName) -Destination $OutputDirectory
    $checksum = (Get-FileHash -LiteralPath $installer -Algorithm SHA256).Hash.ToLowerInvariant()
    Set-Content -LiteralPath "$installer.sha256" -Value "$checksum  $installerName" -Encoding ascii
    if ($PayloadOutputDirectory) {
        New-Item -ItemType Directory -Force -Path (Split-Path -Parent $PayloadOutputDirectory) | Out-Null
        Copy-Item -LiteralPath $payload -Destination $PayloadOutputDirectory -Recurse
    }
    Get-Item -LiteralPath $installer, "$installer.sha256", (Join-Path $OutputDirectory $guideName)
} finally {
    $env:JAVA_HOME = $savedJavaHome
    $resolvedStage = [IO.Path]::GetFullPath($stage)
    if ($resolvedStage.StartsWith($stageRoot + [IO.Path]::DirectorySeparatorChar, [StringComparison]::OrdinalIgnoreCase) -and
        (Test-Path -LiteralPath $resolvedStage)) {
        Remove-Item -LiteralPath $resolvedStage -Recurse -Force
    }
}
