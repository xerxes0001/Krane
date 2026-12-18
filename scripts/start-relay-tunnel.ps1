# Starts the Krane relay and a free Cloudflare Quick Tunnel, prints the
# temporary wss:// address to enter on every phone, and stops both on Ctrl+C.
param(
    [int]$Port = 5210,
    [string]$Cloudflared = ""
)

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot
$serverDir = Join-Path $repoRoot "server"

function Test-Tcp([int]$p) {
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $client.Connect("127.0.0.1", $p)
        return $true
    } catch {
        return $false
    } finally {
        $client.Close()
    }
}

function Wait-ForHealth([int]$p, [int]$seconds) {
    $deadline = (Get-Date).AddSeconds($seconds)
    while ((Get-Date) -lt $deadline) {
        try {
            $r = Invoke-WebRequest -Uri "http://127.0.0.1:$p/health" -UseBasicParsing -TimeoutSec 2
            if ($r.StatusCode -eq 200) { return $true }
        } catch { }
        Start-Sleep -Milliseconds 300
    }
    return $false
}

if (-not $Cloudflared) {
    $found = Get-Command cloudflared -ErrorAction SilentlyContinue
    if ($found) {
        $Cloudflared = $found.Source
    } else {
        $Cloudflared = Join-Path $env:LOCALAPPDATA "Krane\cloudflared.exe"
        if (-not (Test-Path $Cloudflared)) {
            Write-Host "Downloading cloudflared (one time)..."
            New-Item -ItemType Directory -Force -Path (Split-Path $Cloudflared) | Out-Null
            Invoke-WebRequest -Uri "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-windows-amd64.exe" -OutFile $Cloudflared
        }
    }
}

$relay = $null
if (Test-Tcp $Port) {
    if (-not (Wait-ForHealth $Port 3)) {
        throw "Port $Port is already in use by something that is not the Krane relay."
    }
    Write-Host "Using the relay already running on port $Port."
} else {
    if (-not (Test-Path (Join-Path $serverDir "node_modules"))) {
        Write-Host "Installing relay dependencies..."
        Push-Location $serverDir
        try { npm install } finally { Pop-Location }
    }
    $relayOut = Join-Path $env:TEMP "krane-relay.log"
    $relayErr = Join-Path $env:TEMP "krane-relay.err.log"
    Remove-Item $relayOut, $relayErr -ErrorAction SilentlyContinue
    $relay = Start-Process -FilePath "node" -ArgumentList "server.js" -WorkingDirectory $serverDir -WindowStyle Hidden -RedirectStandardOutput $relayOut -RedirectStandardError $relayErr -PassThru
    if (-not (Wait-ForHealth $Port 10)) {
        if ($relay -and -not $relay.HasExited) { Stop-Process -Id $relay.Id -Force }
        throw "The relay did not start. Check $relayErr."
    }
    Write-Host "Relay started on port $Port."
}

$tunnelOut = Join-Path $env:TEMP "krane-tunnel.log"
$tunnelErr = Join-Path $env:TEMP "krane-tunnel.err.log"
Remove-Item $tunnelOut, $tunnelErr -ErrorAction SilentlyContinue
$tunnel = Start-Process -FilePath $Cloudflared -ArgumentList @("tunnel", "--url", "http://127.0.0.1:$Port", "--no-autoupdate") -WindowStyle Hidden -RedirectStandardOutput $tunnelOut -RedirectStandardError $tunnelErr -PassThru

$publicUrl = $null
for ($i = 0; $i -lt 60; $i++) {
    Start-Sleep -Milliseconds 500
    foreach ($file in @($tunnelOut, $tunnelErr)) {
        if (Test-Path $file) {
            $match = Select-String -Path $file -Pattern "https://[a-z0-9-]+\.trycloudflare\.com" | Select-Object -First 1
            if ($match) { $publicUrl = $match.Matches[0].Value; break }
        }
    }
    if ($publicUrl) { break }
    if ($tunnel.HasExited) { break }
}

if (-not $publicUrl) {
    if ($tunnel -and -not $tunnel.HasExited) { Stop-Process -Id $tunnel.Id -Force }
    if ($relay -and -not $relay.HasExited) { Stop-Process -Id $relay.Id -Force }
    throw "Cloudflare did not return a tunnel address. Check $tunnelErr."
}

$wss = "wss://" + $publicUrl.Substring("https://".Length)
Write-Host ""
Write-Host "Krane relay is online." -ForegroundColor Green
Write-Host "Server address for both phones:" -ForegroundColor White
Write-Host "  $wss" -ForegroundColor Yellow
Write-Host ""
Write-Host "On each phone: Friends > Go online > paste the server address above,"
Write-Host "leave the pair code empty, and tap Connect."
Write-Host ""
Write-Host "This address is temporary. Press Ctrl+C here to stop the relay and tunnel."
Write-Host ""

try {
    while ($true) {
        Start-Sleep -Seconds 1
        if ($tunnel.HasExited) {
            Write-Host "The tunnel stopped." -ForegroundColor Red
            break
        }
    }
} finally {
    if ($tunnel -and -not $tunnel.HasExited) { Stop-Process -Id $tunnel.Id -Force }
    if ($relay -and -not $relay.HasExited) { Stop-Process -Id $relay.Id -Force }
    Write-Host "Relay and tunnel stopped."
}
