# Proves on a real Windows machine that updating DuesDesk keeps the data. Installs an older release, saves data with it,
# installs the new version over it, and compares every data file. Then it reinstalls and uninstalls the new version.
# Meant for a build machine: it writes to this account's own DuesDesk folders.
param([Parameter(Mandatory)][string]$Installer, [string]$From = 'v1.1.0')
$ErrorActionPreference = 'Stop'
$old = Join-Path $env:LOCALAPPDATA 'DuesDesk'
$new = Join-Path $env:LOCALAPPDATA 'DuesDesk Data'
if ((Test-Path $old) -or (Test-Path $new)) { throw 'DuesDesk already has a folder on this computer. This test needs a clean account.' }

function Install([string]$exe) {
    $log = Join-Path $env:RUNNER_TEMP ('install-' + [guid]::NewGuid() + '.log')
    $setup = Start-Process $exe -ArgumentList '/qn', '/norestart', '/l*v', $log -PassThru -Wait
    if ($setup.ExitCode -ne 0) { Get-Content $log | Select-Object -Last 80; throw "$exe ended with $($setup.ExitCode)." }
    Select-String -Path $log -Pattern 'DuesDeskKeepData|WixQuietExec' | Select-Object -First 12 | ForEach-Object { $_.Line }
}
function Open-App([string]$waitFor) {
    $app = Start-Process (Join-Path $old 'DuesDesk.exe') -PassThru
    for ($i = 0; $i -lt 60 -and -not (Test-Path $waitFor); $i++) { Start-Sleep 1 }
    Start-Sleep 12
    $failed = $app.HasExited
    if (-not $failed) { taskkill /PID $app.Id /T /F | Out-Null }
    Start-Sleep 2
    if ($failed -or -not (Test-Path $waitFor)) { throw "DuesDesk did not open or did not save to $waitFor." }
}

Remove-Item Env:STORE_FILE_PATH -ErrorAction SilentlyContinue
$downloads = Join-Path $env:RUNNER_TEMP 'older'
gh release download $From --repo $env:GITHUB_REPOSITORY --pattern '*.exe' --dir $downloads
Write-Host "Installing $From"
Install (Get-ChildItem $downloads\*.exe | Select-Object -First 1).FullName
Open-App (Join-Path $old 'store_data.json')

# One made-up member, so an empty roster can't pass for the saved one.
$file = Join-Path $old 'store_data.json'
$data = Get-Content $file -Raw | ConvertFrom-Json
$data.members = @(@{ id = 'update-test'; name = 'Update Test'; phoneNumber = '5552340000'; totalOwed = 125.5; pastDueBalance = 25.5; status = 'Past Due' })
$data | ConvertTo-Json -Depth 50 | Set-Content $file -Encoding utf8NoBOM
New-Item -ItemType Directory -Force (Join-Path $old 'receipts') | Out-Null
Set-Content (Join-Path $old 'receipts\photo.jpg') 'receipt photo'
$before = Get-ChildItem $old -Recurse -File | Where-Object { $_.FullName -notmatch '\\DuesDesk\\(app|runtime)\\|DuesDesk\.(exe|ico)$' } |
    ForEach-Object { [pscustomobject]@{ Name = $_.FullName.Substring($old.Length + 1); Hash = (Get-FileHash $_.FullName).Hash } }
$before | Format-Table

function Assert-Kept([string]$when) {
    foreach ($item in $before) {
        $kept = Join-Path $new $item.Name
        if (-not (Test-Path $kept)) { throw "$when lost $($item.Name)." }
        if ((Get-FileHash $kept).Hash -ne $item.Hash) { throw "$when changed $($item.Name)." }
    }
    Write-Host "$when kept all $(@($before).Count) data files."
}

Write-Host 'Installing the new version over it'
Install $Installer
Write-Host "Data left in the program folder: $(Test-Path $file) (False means the old version's removal deleted it)"
Assert-Kept 'The update'

Open-App (Join-Path $new 'store_data.json')
$member = (Get-Content (Join-Path $new 'store_data.json') -Raw | ConvertFrom-Json).members | Where-Object { $_.id -eq 'update-test' }
if (-not $member -or $member.totalOwed -ne 125.5) { throw 'The new version opened without the saved member.' }
if (-not (Get-ChildItem $new -Filter 'store_data.json.before-*')) { throw 'The new version did not keep a copy from before the update.' }
Write-Host 'The new version opened with the saved member.'

# Its own later updates and removal must leave the data alone too.
$saved = (Get-FileHash (Join-Path $new 'store_data.json')).Hash
$remove = Start-Process $Installer -ArgumentList 'uninstall' -PassThru -Wait
if ($remove.ExitCode -ne 0) { throw "Uninstalling ended with $($remove.ExitCode)." }
if (Test-Path (Join-Path $old 'DuesDesk.exe')) { throw 'Uninstalling left the program behind.' }
if ((Get-FileHash (Join-Path $new 'store_data.json')).Hash -ne $saved) { throw 'Uninstalling touched the data.' }
Install $Installer
if ((Get-FileHash (Join-Path $new 'store_data.json')).Hash -ne $saved) { throw 'Installing again touched the data.' }
Write-Host 'Uninstalling and installing again kept the data.'
