# Installs a downloaded DuesDesk update once the app has closed. Started by UpdateService.
param([int]$ProcessId, [string]$Installer, [string]$App)
function Test-Running {
    [bool](Get-Process -Id $ProcessId -ErrorAction SilentlyContinue) -or
        [bool](Get-Process DuesDesk -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq $App })
}
for ($i = 0; $i -lt 60 -and (Test-Running); $i++) { Start-Sleep 1 }
if (Test-Running) { exit 1 } # Still open, for example because it was opened again. It offers the update again.
$setup = Start-Process $Installer -ArgumentList '/qn', '/norestart' -PassThru -Wait
Set-Content (Join-Path $PSScriptRoot 'last-install.txt') "$(Split-Path $Installer -Leaf) ended with $($setup.ExitCode)"
if (Test-Path $App) { Start-Process $App }
