# Start the BJ_LED BLE bridge when SignalRGB starts.
#
# Registered as the scheduled task "BJLED Bridge (SignalRGB)" at logon.
# Waits until the SignalRGB service/app is running, then starts the
# bridge (hold mode) if nothing is already listening on port 8765.
# Safe to run repeatedly: exits immediately if the bridge is up.

$ErrorActionPreference = 'SilentlyContinue'
$BridgeScript = Join-Path $PSScriptRoot 'bjled_bridge.py'

function Test-BridgeListening {
    return [bool](Get-NetTCPConnection -LocalPort 8765 -State Listen -ErrorAction SilentlyContinue)
}

function Test-SignalRgbRunning {
    if (Get-Process -Name 'SignalRgb' -ErrorAction SilentlyContinue) { return $true }
    $svc = Get-Service -Name 'SignalRgb.Service' -ErrorAction SilentlyContinue
    return ($svc -and $svc.Status -eq 'Running')
}

# Wait for SignalRGB (service starts at boot, app whenever user opens it).
while (-not (Test-SignalRgbRunning)) {
    Start-Sleep -Seconds 5
}

if (Test-BridgeListening) {
    exit 0
}

# Ensure bleak is available, mirroring run_bridge.bat.
python -c "import bleak" 2>$null
if ($LASTEXITCODE -ne 0) {
    python -m pip install -r (Join-Path $PSScriptRoot 'requirements.txt')
}

Start-Process -FilePath 'python' `
    -ArgumentList @('-u', $BridgeScript, '--host', '0.0.0.0', '--hold') `
    -WorkingDirectory $PSScriptRoot `
    -WindowStyle Hidden
