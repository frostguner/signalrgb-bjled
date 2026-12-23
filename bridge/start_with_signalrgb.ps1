# Start/stop the BJ_LED BLE bridge together with SignalRGB.
#
# Registered as the scheduled task "BJLED Bridge (SignalRGB)" at logon.
# Behaviour:
#   - SignalRGB app running  -> bridge running (started if needed)
#   - SignalRGB app closed   -> bridge stopped (only if this script
#                               started it; a manually started bridge
#                               is left alone)
# Safe to run repeatedly: exits are handled by the task restarting it,
# and a bridge that is already up is never duplicated.

$ErrorActionPreference = 'SilentlyContinue'
$BridgeScript = Join-Path $PSScriptRoot 'bjled_bridge.py'
$SupLog = Join-Path $PSScriptRoot 'supervisor.log'

function Write-SupLog($msg) {
    try { Add-Content -Path $SupLog -Value "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $msg" } catch {}
}

Write-SupLog "supervisor started (pid $PID)"

function Test-BridgeListening {
    return [bool](Get-NetTCPConnection -LocalPort 8765 -State Listen -ErrorAction SilentlyContinue)
}

function Test-SignalRgbAppRunning {
    return [bool](Get-Process -Name 'SignalRgb' -ErrorAction SilentlyContinue)
}

function Start-Bridge {
    # Ensure bleak is available, mirroring run_bridge.bat.
    python -c "import bleak" 2>$null
    if ($LASTEXITCODE -ne 0) {
        python -m pip install -r (Join-Path $PSScriptRoot 'requirements.txt')
    }
    return Start-Process -FilePath 'python' `
        -ArgumentList "-u `"$BridgeScript`" --host 0.0.0.0 --hold" `
        -WorkingDirectory $PSScriptRoot `
        -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $PSScriptRoot 'bridge.log') `
        -RedirectStandardError (Join-Path $PSScriptRoot 'bridge.err.log') `
        -PassThru
}

$bridgeProc = $null

while ($true) {
    # Wait for the SignalRGB app.
    while (-not (Test-SignalRgbAppRunning)) {
        Start-Sleep -Seconds 5
    }

    # SignalRGB is up: start the bridge unless one is already running.
    if (-not (Test-BridgeListening)) {
        $bridgeProc = Start-Bridge
        Write-SupLog "SignalRGB running; bridge started pid $($bridgeProc.Id)"
    } else {
        $bridgeProc = $null  # pre-existing bridge: not ours to stop
        Write-SupLog "SignalRGB running; bridge already listening (not managed)"
    }

    # While SignalRGB runs, keep the bridge alive (restart if ours died).
    while (Test-SignalRgbAppRunning) {
        if ($bridgeProc -and $bridgeProc.HasExited) {
            $bridgeProc = $null
            if (-not (Test-BridgeListening)) {
                $bridgeProc = Start-Bridge
            }
        }
        Start-Sleep -Seconds 5
    }

    # SignalRGB app closed: stop the bridge if we started it.
    if ($bridgeProc) {
        Write-SupLog "SignalRGB app gone; stopping bridge pid $($bridgeProc.Id)"
        Stop-Process -Id $bridgeProc.Id -Force -ErrorAction SilentlyContinue
        $bridgeProc = $null
    }

    Start-Sleep -Seconds 2
}
