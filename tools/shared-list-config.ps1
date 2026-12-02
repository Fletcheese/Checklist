<#
.SYNOPSIS
Turns shared-list sync on (or off) in a debug build of Checklist++ over adb, without the token ever appearing on a command line.

.DESCRIPTION
Reads URL= and APP_TOKEN= from a local env file, builds files/shared-list/config.json and streams it into the app's private storage through `adb exec-in run-as` (so it needs a debuggable build). Then asks the app to sync once and prints the status (never the token).

.EXAMPLE
.\tools\shared-list-config.ps1 -Serial HA1WKSZK -EnvFile C:\path\to\checklist-shared-list.env -ListId list-groceries

.EXAMPLE
.\tools\shared-list-config.ps1 -Serial 43740442 -EnvFile C:\path\to\checklist-shared-list.env -Disable
#>
param(
    [Parameter(Mandatory)] [string] $Serial,
    [string] $EnvFile,
    [string] $ListId,
    [switch] $Disable,
    [string] $Adb = "C:\Users\Fletcher\AppData\Local\Android\Sdk\platform-tools\adb.exe"
)

$pkg = "com.fletcheese.checklist"

if ($Disable) {
    & $Adb -s $Serial shell run-as $pkg rm -f files/shared-list/config.json
    Write-Output "Config removed: sync is off (the state file stays, so turning it back on resumes)."
    exit $LASTEXITCODE
}

if (-not $EnvFile) { throw "-EnvFile is required unless -Disable" }
$envVals = @{}
foreach ($line in Get-Content -LiteralPath $EnvFile) {
    $i = $line.IndexOf("=")
    if ($i -gt 0) { $envVals[$line.Substring(0, $i)] = $line.Substring($i + 1).Trim() }
}
if (-not $envVals["URL"] -or -not $envVals["APP_TOKEN"]) { throw "$EnvFile needs URL= and APP_TOKEN=" }

$config = [ordered]@{ url = $envVals["URL"]; token = $envVals["APP_TOKEN"] }
if ($ListId) { $config["listId"] = $ListId }
$json = $config | ConvertTo-Json -Compress

# Stream the JSON over stdin: Windows PowerShell 5.1 has no `<` redirect, and a token must not go on a command line.
$psi = New-Object System.Diagnostics.ProcessStartInfo
$psi.FileName = $Adb
$psi.Arguments = "-s $Serial exec-in run-as $pkg sh -c `"mkdir -p files/shared-list && cat > files/shared-list/config.json`""
$psi.UseShellExecute = $false
$psi.RedirectStandardInput = $true
$psi.RedirectStandardOutput = $true
$psi.RedirectStandardError = $true
# Process.Start wraps stdin in a writer using the console input encoding, and a UTF-8 one with a BOM writes the BOM at once.
$savedEncoding = [Console]::InputEncoding
[Console]::InputEncoding = New-Object System.Text.UTF8Encoding($false)
try { $p = [System.Diagnostics.Process]::Start($psi) } finally { [Console]::InputEncoding = $savedEncoding }
$bytes = [System.Text.Encoding]::UTF8.GetBytes($json)
$p.StandardInput.BaseStream.Write($bytes, 0, $bytes.Length)
# Close the raw stream, not the StreamWriter, which would add a UTF-8 BOM on its final flush.
$p.StandardInput.BaseStream.Close()
$p.WaitForExit()
if ($p.ExitCode -ne 0) { throw "adb exec-in failed ($($p.ExitCode)): $($p.StandardError.ReadToEnd())" }

$size = & $Adb -s $Serial shell run-as $pkg stat -c %s files/shared-list/config.json 2>$null
Write-Output "Config written ($size bytes, expected $($bytes.Length)). Syncing once..."
& $Adb -s $Serial shell content call --uri content://com.fletcheese.checklist.provider --method shared_list_sync
