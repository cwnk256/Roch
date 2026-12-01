[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [string]$Executable
)

$ErrorActionPreference = 'Stop'
$executablePath = (Resolve-Path -LiteralPath $Executable).Path
$dataVariable = switch ([IO.Path]::GetFileName($executablePath)) {
    'Roch.exe' { 'ROCH_DESKTOP_DATA_HOME' }
    'RochNative.exe' { 'ROCH_NATIVE_DATA_HOME' }
    default { throw 'Specify the installed Roch.exe or RochNative.exe.' }
}
$dataRoot = Join-Path ([IO.Path]::GetTempPath()) ('roch-shutdown-' + [Guid]::NewGuid().ToString('N'))
$instances = [Collections.Generic.List[Diagnostics.Process]]::new()

function Start-Roch {
    $start = [Diagnostics.ProcessStartInfo]::new($executablePath, '--startup-settings')
    $start.UseShellExecute = $false
    $start.Environment[$dataVariable] = $dataRoot
    $instance = [Diagnostics.Process]::Start($start)
    $instances.Add($instance)
    $instance
}

function Wait-ForWindow($instance) {
    $deadline = [DateTime]::UtcNow.AddSeconds(20)
    do {
        $instance.Refresh()
        if ($instance.HasExited) { throw 'Roch exited before showing Startup Options.' }
        if ($instance.MainWindowHandle -ne 0) { return }
        Start-Sleep -Milliseconds 50
    } while ([DateTime]::UtcNow -lt $deadline)
    throw 'Roch did not show Startup Options.'
}

try {
    $first = Start-Roch
    Wait-ForWindow $first
    if (!$first.CloseMainWindow()) { throw 'Could not close the first Roch window.' }
    $deadline = [DateTime]::UtcNow.AddSeconds(8)
    do {
        $first.Refresh()
        if ($first.HasExited -or $first.MainWindowHandle -eq 0) { break }
        Start-Sleep -Milliseconds 50
    } while ([DateTime]::UtcNow -lt $deadline)
    if (!$first.HasExited -and $first.MainWindowHandle -ne 0) {
        throw 'The first Roch window did not close.'
    }

    $second = Start-Roch
    if (!$first.WaitForExit(8000) -or $first.ExitCode -ne 0) {
        throw "The first Roch process failed to exit normally. Logs: $dataRoot"
    }
    Wait-ForWindow $second

    $duplicate = Start-Roch
    Wait-ForWindow $duplicate
    if ($duplicate.MainWindowTitle -ne 'Roch') { throw 'The second launch opened a duplicate workspace.' }
    if (!$duplicate.CloseMainWindow() -or !$duplicate.WaitForExit(8000)) {
        throw 'The duplicate launch did not exit after its notice was dismissed.'
    }
    if ($second.HasExited) { throw 'Dismissing the duplicate closed the running instance.' }
    if (!$second.CloseMainWindow() -or !$second.WaitForExit(8000) -or $second.ExitCode -ne 0) {
        throw 'The reopened instance failed to exit normally.'
    }
    Write-Output "Shutdown, immediate relaunch, and single-instance checks passed: $dataRoot"
}
finally {
    foreach ($instance in $instances) {
        if (!$instance.HasExited) { $instance.Kill($true) }
        $instance.Dispose()
    }
}
