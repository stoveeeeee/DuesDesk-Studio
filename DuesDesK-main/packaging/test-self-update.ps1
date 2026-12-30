# Proves on a real Windows machine that an installed DuesDesk replaces itself. Offers the installed app a release that is
# only on this computer, presses the update button, and waits for the new version to open with the same data.
# Meant for a build machine, after test-windows-update.ps1, which leaves the new version installed.
param([Parameter(Mandatory)][string]$Update)
$ErrorActionPreference = 'Stop'
$app = Join-Path $env:LOCALAPPDATA 'DuesDesk\DuesDesk.exe'
$data = Join-Path $env:LOCALAPPDATA 'DuesDesk Data'
if (-not (Test-Path $app)) { throw 'DuesDesk is not installed.' }

# From the installed program's own files, so it only changes once they have really been replaced.
function Get-InstalledVersion {
    $settings = Get-Content (Join-Path (Split-Path $app) 'app\DuesDesk.cfg') -Raw -ErrorAction SilentlyContinue
    if ($settings -match 'jpackage\.app-version=([0-9.]+)') { $Matches[1] } else { '' }
}
function Test-Open { [bool](Get-Process DuesDesk -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq $app }) }

$site = Join-Path $env:RUNNER_TEMP 'release'
New-Item -ItemType Directory -Force $site | Out-Null
Copy-Item $Update $site
$name = Split-Path $Update -Leaf
@{ tag_name = 'v99.0.0'; assets = @(@{ name = $name; browser_download_url = "http://127.0.0.1:8799/$name"
    digest = 'sha256:' + (Get-FileHash $Update).Hash.ToLower() }) } | ConvertTo-Json -Depth 5 | Set-Content (Join-Path $site 'latest.json')
$server = Start-Process "$env:JAVA_HOME\bin\jwebserver.exe" -ArgumentList '-b', '127.0.0.1', '-p', '8799', '-d', "`"$site`"" -PassThru -NoNewWindow

$before = Get-InstalledVersion
if (-not $before -or $before -eq '99.0.0') { throw "Expected an older installed version, found '$before'." }
$env:DUESDESK_PORT = '8798'
$env:DUESDESK_UPDATE_FEED = 'http://127.0.0.1:8799/latest.json'
try {
    Start-Process $app
    $status = $null
    for ($i = 0; $i -lt 90; $i++) {
        try { $status = Invoke-RestMethod http://127.0.0.1:8798/updates/status } catch { }
        if ($status -and $status.state -in 'READY', 'MANUAL', 'FAILED') { break }
        Start-Sleep 1
    }
    $status | Format-List
    if ($status.state -ne 'READY') { throw 'The update was not downloaded.' }
    Invoke-RestMethod -Method Post http://127.0.0.1:8798/updates/install | Format-List

    for ($i = 0; $i -lt 150 -and -not ((Get-InstalledVersion) -eq '99.0.0' -and (Test-Open)); $i++) { Start-Sleep 1 }
    Get-Content (Join-Path $data 'updates\install.log'), (Join-Path $data 'updates\last-install.txt') -ErrorAction SilentlyContinue
    if ((Get-InstalledVersion) -ne '99.0.0') { throw "Still version $(Get-InstalledVersion) after the update." }
    Start-Sleep 12
    if (-not (Test-Open)) { throw 'The new version did not open.' }
    $kept = (Get-Content (Join-Path $data 'store_data.json') -Raw | ConvertFrom-Json).members | Where-Object { $_.id -eq 'update-test' }
    if (-not $kept) { throw 'The saved member is gone after the update.' }
    Write-Host "DuesDesk $before updated itself to $(Get-InstalledVersion), kept its data and opened again."
} finally {
    Stop-Process $server -ErrorAction SilentlyContinue
    Get-Process DuesDesk -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
}
