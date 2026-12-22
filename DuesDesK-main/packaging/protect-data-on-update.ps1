# Writes the jpackage resource folder that makes the Windows installer safe for data saved by DuesDesk 1.1 and earlier.
#
# Those versions saved to %LOCALAPPDATA%\DuesDesk, which is also where the installer puts the program. An update removes
# the old version first, and that removal deletes the whole folder. The step added here runs before it and copies
# everything except the program to "%LOCALAPPDATA%\DuesDesk Data", where the app keeps its data from 1.2 on. If the copy
# fails, the installer stops, with the old version and its data untouched.
param([Parameter(Mandatory)][string]$OutputFolder)
$ErrorActionPreference = 'Stop'

New-Item -ItemType Directory -Force $OutputFolder | Out-Null
$extracted = Join-Path ([IO.Path]::GetTempPath()) 'duesdesk-jpackage-wxs'
Remove-Item -Recurse -Force $extracted -ErrorAction SilentlyContinue
& "$env:JAVA_HOME\bin\jimage.exe" extract --dir $extracted --include 'glob:/jdk.jpackage/jdk/jpackage/internal/resources/main.wxs' "$env:JAVA_HOME\lib\modules"
$template = Get-ChildItem $extracted -Recurse -Filter main.wxs | Select-Object -First 1
if (-not $template) { throw "jpackage's installer template (main.wxs) was not found in $env:JAVA_HOME." }
$wxs = Get-Content $template.FullName -Raw

# robocopy: exit codes below 8 mean success. /XO never puts an older file over a newer one.
$old = '[LocalAppDataFolder]DuesDesk'
$new = '[LocalAppDataFolder]DuesDesk Data'
$copy = "robocopy &quot;$old&quot; &quot;$new&quot; /E /XO /R:2 /W:1 /XD &quot;$old\app&quot; &quot;$old\runtime&quot; /XF DuesDesk.exe DuesDesk.ico"
$command = "&quot;[SystemFolder]cmd.exe&quot; /d /s /c &quot;if exist &quot;$old\&quot; ($copy &amp; if errorlevel 8 exit 1) &amp; exit /b 0&quot;"
$actions = @"
    <CustomAction Id="DuesDeskKeepDataCommand" Property="WixQuietExecCmdLine" Value="$command" />
    <CustomAction Id="DuesDeskKeepData" BinaryKey="WixCA" DllEntry="WixQuietExec" Execute="immediate" Return="check" />

"@
$sequence = @"
      <Custom Action="DuesDeskKeepDataCommand" Before="DuesDeskKeepData">NOT REMOVE</Custom>
      <Custom Action="DuesDeskKeepData" Before="RemoveExistingProducts">NOT REMOVE</Custom>

"@

function Add-Before([string]$text, [string]$marker, [string]$addition) {
    $at = $text.IndexOf($marker)
    if ($at -lt 0) { throw "jpackage's installer template has changed: '$marker' was not found." }
    $lineStart = $text.LastIndexOf("`n", $at) + 1
    return $text.Insert($lineStart, $addition)
}
$wxs = Add-Before $wxs '<Binary Id="JpCaDll"' $actions
$wxs = Add-Before $wxs '<RemoveExistingProducts ' $sequence
Set-Content -Path (Join-Path $OutputFolder 'main.wxs') -Value $wxs -Encoding utf8
Write-Host $sequence
