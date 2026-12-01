[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$PayloadDirectory,
    [Parameter(Mandatory)][string]$WorkDirectory,
    [Parameter(Mandatory)][string]$CacheDirectory,
    [string]$VcVars,
    [switch]$Offline
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$repo = Split-Path -Parent $PSScriptRoot
$PayloadDirectory = [IO.Path]::GetFullPath($PayloadDirectory)
$WorkDirectory = [IO.Path]::GetFullPath($WorkDirectory)
$CacheDirectory = [IO.Path]::GetFullPath($CacheDirectory)
$sourceManifest = Join-Path $PSScriptRoot 'windows-native-build-inputs.json'
$wheelLock = Join-Path $PSScriptRoot 'windows-native-ocr.lock'
$sources = Get-Content -LiteralPath $sourceManifest -Raw | ConvertFrom-Json
if (Test-Path -LiteralPath $WorkDirectory) { throw '请使用尚未存在的原生构建临时目录。' }
New-Item -ItemType Directory -Force -Path $WorkDirectory, $CacheDirectory | Out-Null

function Invoke-NativeStep {
    param([string]$Executable, [string[]]$Arguments)
    & $Executable @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$(Split-Path -Leaf $Executable) 失败，退出码 $LASTEXITCODE。" }
}

function Get-VerifiedBuildInput {
    param($Source)
    $archive = Join-Path $CacheDirectory $Source.file
    if ((Test-Path -LiteralPath $archive -PathType Leaf) -and
        ((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash -eq $Source.sha256)) {
        return $archive
    }
    if ($Offline) { throw "离线缓存缺少通过 SHA-256 校验的文件 $($Source.file)。" }
    $temporary = "$archive.$([guid]::NewGuid().ToString('N')).part"
    try {
        Write-Host "下载并校验 $($Source.file)"
        Invoke-WebRequest -Uri $Source.url -OutFile $temporary -UseBasicParsing
        if ((Get-FileHash -LiteralPath $temporary -Algorithm SHA256).Hash -ne $Source.sha256) {
            throw "SHA-256 校验失败，未使用 $($Source.file)。"
        }
        Move-Item -Force -LiteralPath $temporary -Destination $archive
    } finally {
        if (Test-Path -LiteralPath $temporary) { Remove-Item -LiteralPath $temporary -Force }
    }
    return $archive
}

if (!$VcVars -and $env:VSCMD_ARG_TGT_ARCH -ne 'x64') {
    $vswhere = Join-Path ([Environment]::GetEnvironmentVariable('ProgramFiles(x86)')) 'Microsoft Visual Studio/Installer/vswhere.exe'
    if (Test-Path -LiteralPath $vswhere -PathType Leaf) {
        $installation = & $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
        if ($installation) { $VcVars = Join-Path $installation 'VC/Auxiliary/Build/vcvars64.bat' }
    }
    if (!$VcVars) { throw '请使用 x64 Native Tools 命令提示符，或通过 -NativeVcVars 指定 vcvars64.bat。' }
}
if ($VcVars) { $VcVars = (Resolve-Path -LiteralPath $VcVars).Path }
$tar = (Get-Command tar.exe -ErrorAction Stop).Source
$pgArchive = Get-VerifiedBuildInput $sources.postgresql
$vectorArchive = Get-VerifiedBuildInput $sources.pgvector
$pythonArchive = Get-VerifiedBuildInput $sources.python
$pipWheel = Get-VerifiedBuildInput $sources.pip

Invoke-NativeStep $tar @('-xf', $pgArchive, '-C', $WorkDirectory, 'pgsql/bin', 'pgsql/lib', 'pgsql/share',
    'pgsql/include', 'pgsql/server_license.txt', 'pgsql/commandlinetools_3rd_party_licenses.txt')
Invoke-NativeStep $tar @('-xf', $vectorArchive, '-C', $WorkDirectory)
$pgRoot = Join-Path $WorkDirectory 'pgsql'
$vectorRoot = Join-Path $WorkDirectory $sources.pgvector.sourceDirectory
$redistPath = Join-Path $WorkDirectory 'msvc-redist.txt'
# pgvector uses the Windows server headers and import library from the exact staged PostgreSQL archive.
$compile = @'
@echo off
if defined ROCH_NATIVE_VCVARS call "%ROCH_NATIVE_VCVARS%"
if errorlevel 1 exit /b 1
if /i not "%VSCMD_ARG_TGT_ARCH%"=="x64" exit /b 1
if not defined VCToolsRedistDir exit /b 1
set "PGROOT=%ROCH_NATIVE_PGROOT%"
nmake /NOLOGO /F Makefile.win && nmake /NOLOGO /F Makefile.win install
if errorlevel 1 exit /b 1
> "%ROCH_NATIVE_REDIST_FILE%" echo %VCToolsRedistDir%
'@
$environment = @{
    ROCH_NATIVE_VCVARS = $VcVars
    ROCH_NATIVE_PGROOT = $pgRoot
    ROCH_NATIVE_REDIST_FILE = $redistPath
}
$savedEnvironment = @{}
foreach ($name in $environment.Keys) {
    $savedEnvironment[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
    [Environment]::SetEnvironmentVariable($name, $environment[$name], 'Process')
}
try {
    Push-Location $vectorRoot
    try {
        Set-Content -LiteralPath 'roch-build-vector.cmd' -Value $compile -Encoding ascii
        Invoke-NativeStep $env:ComSpec @('/d', '/u', '/c', 'roch-build-vector.cmd')
    } finally { Pop-Location }
} finally {
    foreach ($name in $environment.Keys) {
        [Environment]::SetEnvironmentVariable($name, $savedEnvironment[$name], 'Process')
    }
}

$native = Join-Path $PayloadDirectory 'native'
$postgres = Join-Path $native 'postgres'
$pythonRoot = Join-Path $native 'python'
$ocr = Join-Path $PayloadDirectory 'ocr'
New-Item -ItemType Directory -Path $postgres, $ocr -Force | Out-Null
foreach ($item in @('bin', 'lib', 'share', 'server_license.txt', 'commandlinetools_3rd_party_licenses.txt')) {
    Copy-Item -LiteralPath (Join-Path $pgRoot $item) -Destination $postgres -Recurse
}
Copy-Item -LiteralPath (Join-Path $vectorRoot 'LICENSE') -Destination (Join-Path $postgres 'pgvector-LICENSE.txt')
Invoke-NativeStep $tar @('-xf', $pythonArchive, '-C', $native)
$python = Join-Path $pythonRoot 'python.exe'
if (!(Test-Path -LiteralPath (Join-Path $pythonRoot 'pythonw.exe') -PathType Leaf)) {
    throw '原生 OCR 沙盒的 Python 运行时缺少 pythonw.exe。'
}
$sitePackages = Join-Path $pythonRoot 'Lib/site-packages'
New-Item -ItemType Directory -Path $sitePackages -Force | Out-Null
$modulePaths = @('.', 'DLLs', 'Lib', 'Lib/site-packages', 'import site')
Set-Content -LiteralPath (Join-Path $pythonRoot 'python311._pth') -Value $modulePaths -Encoding ascii

# Stage the redistributable DLLs beside each runtime without replacing a newer copy shipped with it.
$redist = Join-Path (Get-Content -LiteralPath $redistPath -Raw -Encoding Unicode).Trim() 'x64'
$crt = @(Get-ChildItem -LiteralPath $redist -Directory -Filter 'Microsoft.VC*.CRT')
$openmp = @(Get-ChildItem -LiteralPath $redist -Directory -Filter 'Microsoft.VC*.OpenMP')
if ($crt.Count -ne 1 -or $openmp.Count -ne 1) { throw '未找到成套的 Visual C++ x64 CRT 和 OpenMP 可再发行文件。' }
$redistFiles = @(Get-ChildItem -LiteralPath $crt[0].FullName -File -Filter '*.dll')
$redistFiles += Get-Item -LiteralPath (Join-Path $openmp[0].FullName 'vcomp140.dll')
foreach ($runtimeDirectory in @((Join-Path $postgres 'bin'), $pythonRoot)) {
    foreach ($dll in $redistFiles) {
        $target = Join-Path $runtimeDirectory $dll.Name
        if (!(Test-Path -LiteralPath $target)) { Copy-Item -LiteralPath $dll.FullName -Destination $target }
    }
}

$wheelhouse = Join-Path $CacheDirectory 'wheels'
$pipTemporary = Join-Path $WorkDirectory 'pip-temporary'
New-Item -ItemType Directory -Path $wheelhouse, $pipTemporary -Force | Out-Null
$pipBootstrap = "import runpy,sys,tempfile; tempfile.tempdir=sys.argv.pop(1); sys.path.insert(0,sys.argv.pop(1)); runpy.run_module('pip',run_name='__main__')"
$pipOptions = @('-I', '-B', '-c', $pipBootstrap, $pipTemporary, $pipWheel, '--isolated', '--disable-pip-version-check',
    '--cache-dir', (Join-Path $CacheDirectory 'pip'))
$requirements = @('--only-binary=:all:', '--require-hashes', '-r', $wheelLock)
if (!$Offline) {
    Invoke-NativeStep $python ($pipOptions + @('download', '--index-url', 'https://pypi.org/simple',
            '--dest', $wheelhouse) + $requirements)
}
Invoke-NativeStep $python ($pipOptions + @('install', '--no-index', '--find-links', $wheelhouse,
        '--no-compile', '--upgrade', '--target', $sitePackages) + $requirements)

foreach ($source in @('native_worker.py', 'models.py', 'adapter.py', 'recognition.py')) {
    Copy-Item -LiteralPath (Join-Path $repo "ocr/$source") -Destination $ocr
}
$provision = Join-Path $repo 'ocr/provision.py'
$manifestBootstrap = "import pathlib,runpy,sys; sys.path.insert(0,str(pathlib.Path(sys.argv[1]).parent)); sys.argv.pop(0); runpy.run_path(sys.argv[0],run_name='__main__')"
$ocrManifest = Invoke-NativeStep $python @('-I', '-B', '-c', $manifestBootstrap, $provision, '--manifest') | Out-String
$modelArchives = ($ocrManifest | ConvertFrom-Json).archives
if (!$modelArchives) { throw 'OCR 模型文件清单为空。' }
[IO.File]::WriteAllText((Join-Path $ocr 'ocr-models.json'), $ocrManifest)
$runtimeManifest = Join-Path $repo 'desktop/native-components.json'
$null = Get-Content -LiteralPath $runtimeManifest -Raw | ConvertFrom-Json
Copy-Item -LiteralPath $runtimeManifest -Destination $PayloadDirectory
Copy-Item -LiteralPath $sourceManifest, $wheelLock -Destination $native

foreach ($required in @('bin/postgres.exe', 'bin/initdb.exe', 'bin/pg_ctl.exe', 'bin/psql.exe', 'bin/pg_isready.exe',
        'lib/vector.dll', 'share/extension/vector.control', "share/extension/vector--$($sources.pgvector.version).sql")) {
    if (!(Test-Path -LiteralPath (Join-Path $postgres $required) -PathType Leaf)) {
        throw "原生 PostgreSQL 缺少 $required。"
    }
}
Invoke-NativeStep (Join-Path $postgres 'bin/postgres.exe') @('--version')
$ocrCheck = @'
import os, platform, sys
assert platform.python_version() == sys.argv[1] and platform.machine() == 'AMD64'
os.environ['PADDLE_PDX_DISABLE_MODEL_SOURCE_CHECK'] = 'True'
os.environ['PADDLE_PDX_CACHE_HOME'] = sys.argv[2]
from paddle.inference import Config
from paddleocr import PaddleOCR
print('PaddleOCR dependencies imported successfully')
'@
Invoke-NativeStep $python @('-I', '-B', '-c', $ocrCheck, $sources.python.version, (Join-Path $WorkDirectory 'paddle-cache'))
