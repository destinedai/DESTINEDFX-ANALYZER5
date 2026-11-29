#requires -Version 5.1
#requires -RunAsAdministrator
[CmdletBinding()]
param(
    [Parameter(Mandatory=$true)][string]$ProjectRoot,
    [Parameter(Mandatory=$true)][ValidatePattern('^https://[A-Za-z0-9.-]+(?::[0-9]+)?$')][string]$TailnetOrigin,
    [switch]$AddBroker
)
$ErrorActionPreference = 'Stop'
if ($env:OS -ne 'Windows_NT') { throw 'This installer only runs on Windows.' }
$project = (Resolve-Path $ProjectRoot).Path
$bridgeDir = Join-Path $project 'bridge'
$workerDir = Join-Path $project 'managed-worker'
foreach ($required in @((Join-Path $bridgeDir 'app.py'), (Join-Path $workerDir 'worker.py'), (Join-Path $bridgeDir 'requirements.txt'))) {
    if (-not (Test-Path $required -PathType Leaf)) { throw "Required project file missing: $required" }
}
$base = Join-Path $env:ProgramData 'DestinedFX'
$dataDir = Join-Path $base 'data'
$backupDir = Join-Path $base 'backups'
$configDir = Join-Path $base 'config'
$secretsPath = Join-Path $configDir 'owner-secrets.dpapi'
$logDir = Join-Path $base 'logs'
$workerData = Join-Path $base 'accounts'
$venvDir = Join-Path $base 'venv'
$resume = Test-Path $secretsPath
$workerConfig = Join-Path $configDir 'worker.toml'
$identityPath = Join-Path $configDir 'worker-id.txt'
$secretNeedsWrite = $false
if ($AddBroker -and (-not $resume -or -not (Test-Path $workerConfig) -or -not (Test-Path $identityPath))) { throw '-AddBroker requires a complete existing owner stack.' }
if ((Test-Path $workerConfig) -and -not $AddBroker) { throw 'Existing config found. Use -AddBroker; reinstall will not replace worker config or identity.' }
New-Item -ItemType Directory -Force -Path $dataDir,$backupDir,$configDir,$logDir,$workerData | Out-Null
# Keep persistent files readable only by the interactive owner, SYSTEM, and local Administrators.
$owner = "$env:USERDOMAIN\$env:USERNAME"
foreach ($path in @($base,$dataDir,$backupDir,$configDir,$logDir,$workerData)) {
    & icacls $path /inheritance:r /grant:r "$owner`:(OI)(CI)F" '*S-1-5-18:(OI)(CI)F' '*S-1-5-32-544:(OI)(CI)F' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Could not restrict ACLs on $path" }
}
$pythonLauncher = Get-Command py.exe -ErrorAction SilentlyContinue
if (-not $pythonLauncher) { throw 'Install Python 3.11+ from python.org first; the installer will not download software.' }
$python = $pythonLauncher.Source
$pythonVersion = & $python -3 -c 'import sys; print(f"{sys.version_info.major}.{sys.version_info.minor}")'
if ($LASTEXITCODE -ne 0 -or [version]$pythonVersion -lt [version]'3.11') { throw 'Python 3.11 or later is required.' }
if (-not (Test-Path (Join-Path $venvDir 'Scripts\python.exe'))) {
    & $python -3 -m venv $venvDir
    if ($LASTEXITCODE -ne 0) { throw 'Could not create persistent Python environment.' }
}
$venvPython = Join-Path $venvDir 'Scripts\python.exe'
& $venvPython -m pip install --disable-pip-version-check -r (Join-Path $bridgeDir 'requirements.txt')
if ($LASTEXITCODE -ne 0) { throw 'Bridge dependency installation failed.' }
if ($AddBroker) {
    $eaSource = (& $venvPython -c 'import sys,tomllib; print(tomllib.load(open(sys.argv[1],"rb"))["ea_source"])' $workerConfig).Trim()
} else {
    $eaSource = (Resolve-Path (Read-Host 'Path to DestinedFXTraderEA.mq5')).Path
    if (-not $eaSource.EndsWith('.mq5',[StringComparison]::OrdinalIgnoreCase)) { throw 'EA source must be the genuine .mq5 file.' }
}
$brokerInput = (Read-Host 'Broker label for this MT5 install (any broker name, e.g. FTMO, XM, IC Markets)').Trim().ToUpperInvariant()
$broker = [regex]::Replace($brokerInput, '[^A-Z0-9]+', '_').Trim('_')
if ($broker -notmatch '^[A-Z0-9][A-Z0-9_]{0,39}$') { throw 'Enter a broker label containing 1-40 letters, digits, or underscores.' }
$terminalInstall = (Resolve-Path (Read-Host "Exact genuine $broker MT5 installation directory")).Path
$terminalExe = Join-Path $terminalInstall 'terminal64.exe'
$metaEditor = Join-Path $terminalInstall 'metaeditor64.exe'
if (-not (Test-Path $terminalExe -PathType Leaf) -or -not (Test-Path $metaEditor -PathType Leaf)) { throw "Both terminal64.exe and metaeditor64.exe must exist in the supplied genuine $broker installation." }
$brokerTerminals = @{ $broker = @{ mt5_install=$terminalInstall; terminal_exe=$terminalExe; metaeditor_exe=$metaEditor } }
$brokerAlreadyConfigured = $false
if ($AddBroker) {
    $existingTerminal = (& $venvPython -c 'import sys,tomllib; print(tomllib.load(open(sys.argv[1],"rb")).get("broker_terminals",{}).get(sys.argv[2],{}).get("mt5_install",""))' $workerConfig $broker).Trim()
    if ($existingTerminal) {
        if ([IO.Path]::GetFullPath($existingTerminal) -ne [IO.Path]::GetFullPath($terminalInstall)) { throw "$broker already maps to a different terminal; refusing to change its terminal or data." }
        $brokerAlreadyConfigured = $true
        Write-Host "$broker already has this exact terminal mapping; add-broker operation is an idempotent no-op."
    }
}
$capacityText = (Read-Host 'Measured safe simultaneous DEMO terminal capacity on this PC (1-4)').Trim()
[int]$measuredCapacity = 0
if (-not [int]::TryParse($capacityText,[ref]$measuredCapacity) -or $measuredCapacity -lt 1 -or $measuredCapacity -gt 4) { throw 'Enter a measured safe capacity from 1 through 4; do not claim capacity from account-slot count.' }
if ($resume -and (Test-Path $identityPath)) { $workerId = [IO.File]::ReadAllText($identityPath).Trim(); Write-Host 'Preserving installed worker identity.' } else { $workerId = (Read-Host 'Stable worker ID (letters, digits, underscore, hyphen)').Trim() }
if ($workerId -notmatch '^[A-Za-z0-9_-]{1,128}$') { throw 'Invalid stable worker ID.' }
$origin = $TailnetOrigin.TrimEnd('/')
if ($AddBroker) { $installedOrigin = (& $venvPython -c 'import sys,tomllib; print(tomllib.load(open(sys.argv[1],"rb"))["control_plane_url"].rstrip("/"))' $workerConfig).Trim(); if ($installedOrigin -ne $origin) { throw 'Add-broker must use the exact existing tailnet origin; refusing Serve/config changes.' } }
$parsed = [uri]$origin
if ($parsed.Host -notmatch '\.ts\.net$' -or $parsed.UserInfo -or $parsed.AbsolutePath -ne '/' -or $parsed.Query -or $parsed.Fragment) { throw 'Use the exact HTTPS *.ts.net hostname shown by tailscale serve status; no path, user-info, query, or fragment.' }
$tailscale = Get-Command tailscale.exe -ErrorAction SilentlyContinue
if (-not $tailscale) { throw 'Install and authenticate Tailscale on this PC first.' }
$tsStatus = & $tailscale.Source status 2>&1 | Out-String
if ($LASTEXITCODE -ne 0) { throw 'Tailscale is not connected. Connect this PC to the owner-authorized tailnet first.' }
if (-not $AddBroker) {
    Write-Host 'Configuring private tailnet HTTPS proxy to the loopback-only bridge (Serve, not Funnel)...'
    & $tailscale.Source serve --bg --https=443 http://127.0.0.1:8000
    if ($LASTEXITCODE -ne 0) { throw 'Tailscale Serve setup failed. Complete HTTPS/certificate consent in the Tailscale admin console, then rerun.' }
} else { Write-Host 'Add-broker mode verifies but does not reconfigure existing Tailscale Serve.' }
$serveStatus = & $tailscale.Source serve status 2>&1 | Out-String
if ($LASTEXITCODE -ne 0 -or $serveStatus -notmatch [regex]::Escape($parsed.Host)) { throw 'Serve status did not confirm the supplied tailnet host. Check the URL and rerun.' }
# Reuse a valid DPAPI secret bundle on repair; only first install generates secrets.
if ($resume) {
    try {
        $encryptedExisting = [IO.File]::ReadAllText($secretsPath)
        $secureExisting = ConvertTo-SecureString $encryptedExisting
        $ptr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secureExisting)
        try { $secretJson = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr) } finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr) }
        $secretObject = $secretJson | ConvertFrom-Json
        if ([string]::IsNullOrWhiteSpace($secretObject.fernet_key)) { throw 'Secret bundle Fernet key is missing.' }
        if ($null -eq $secretObject.PSObject.Properties['worker_token']) {
            $secretObject | Add-Member -NotePropertyName worker_token -NotePropertyValue ''
            $secretNeedsWrite = $true
        }
        if ($null -eq $secretObject.PSObject.Properties['worker_bootstrap_token'] -or [string]::IsNullOrWhiteSpace($secretObject.worker_bootstrap_token)) {
            $secretObject | Add-Member -NotePropertyName worker_bootstrap_token -NotePropertyValue (& $venvPython -c 'import secrets; print(secrets.token_urlsafe(48))')
            $secretNeedsWrite = $true
        }
        if ($null -eq $secretObject.PSObject.Properties['cf_access_client_id']) { $secretObject | Add-Member -NotePropertyName cf_access_client_id -NotePropertyValue ''; $secretNeedsWrite = $true }
        if ($null -eq $secretObject.PSObject.Properties['cf_access_client_secret']) { $secretObject | Add-Member -NotePropertyName cf_access_client_secret -NotePropertyValue ''; $secretNeedsWrite = $true }
    } catch { throw 'Existing owner-secrets.dpapi could not be decrypted or validated under this Windows user; stop and perform manual recovery without deleting state.' }
} else {
    $generated = & $venvPython -c 'import json,secrets; from cryptography.fernet import Fernet; print(json.dumps({"fernet_key":Fernet.generate_key().decode(),"worker_bootstrap_token":secrets.token_urlsafe(48),"worker_token":secrets.token_urlsafe(48),"cf_access_client_id":"","cf_access_client_secret":""}))'
    if ($LASTEXITCODE -ne 0) { throw 'Secret generation failed.' }
    $secretObject = $generated | ConvertFrom-Json
    $secretJson = $generated
}
function TomlString([string]$Value) { '"' + $Value.Replace('\','\\').Replace('"','\"') + '"' }
function Write-DpapiSecretBundle([object]$Bundle) {
    if($null -eq $Bundle.PSObject.Properties['worker_id']){$Bundle|Add-Member -NotePropertyName worker_id -NotePropertyValue $workerId}
    if($Bundle.worker_id -ne $workerId){throw 'Refusing to persist a different worker identity.'}
    $json = $Bundle | ConvertTo-Json -Compress
    $secure = ConvertTo-SecureString $json -AsPlainText -Force
    $encrypted = ConvertFrom-SecureString $secure
    $temporary = "$secretsPath.$([guid]::NewGuid().ToString('N')).tmp"
    try {
        # Fresh installs formerly used [IO.File]::WriteAllText($secretsPath,...); stage first so
        # existing valid bundles remain recoverable until validation succeeds.
        [IO.File]::WriteAllText($temporary,$encrypted,[Text.UTF8Encoding]::new($false))
        $check = ConvertTo-SecureString ([IO.File]::ReadAllText($temporary))
        $checkPtr=[Runtime.InteropServices.Marshal]::SecureStringToBSTR($check)
        try {
            $checkJson=[Runtime.InteropServices.Marshal]::PtrToStringBSTR($checkPtr)
            $checkBundle=$checkJson|ConvertFrom-Json
        } finally {
            [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($checkPtr)
            $check.Dispose()
            $checkJson=$null
        }
        if (-not $checkBundle.fernet_key -or -not $checkBundle.worker_bootstrap_token -or $checkBundle.worker_id -ne $workerId) { throw 'DPAPI semantic validation failed.' }
        Move-Item -LiteralPath $temporary -Destination $secretsPath -Force
    } catch {
        Remove-Item -LiteralPath $temporary -Force -ErrorAction SilentlyContinue
        throw
    } finally {
        $secure.Dispose()
    }
}
if ($AddBroker -and -not $brokerAlreadyConfigured) {
    $existingConfig = [IO.File]::ReadAllText($workerConfig)
    $currentCapacity = [int]((& $venvPython -c 'import sys,tomllib; print(tomllib.load(open(sys.argv[1],"rb"))["max_terminals"])' $workerConfig).Trim())
    $newCapacity = [Math]::Max($currentCapacity, $measuredCapacity)
    $existingConfig = [regex]::Replace($existingConfig, '(?m)^max_terminals\s*=\s*\d+\s*$', "max_terminals = $newCapacity", 1)
    $brandConfig = @"

[broker_terminals.$broker]
mt5_install = $(TomlString $brokerTerminals[$broker].mt5_install)
terminal_exe = $(TomlString $brokerTerminals[$broker].terminal_exe)
metaeditor_exe = $(TomlString $brokerTerminals[$broker].metaeditor_exe)
"@
    if ($existingConfig -notmatch '(?m)^max_terminals\s*=') { throw 'Could not update max_terminals; config left unchanged.' }
    [IO.File]::WriteAllText($workerConfig, $existingConfig.TrimEnd() + "`n" + $brandConfig + "`n", [Text.UTF8Encoding]::new($false))
} elseif ($AddBroker) {
    # An exact repeat is a true no-op: preserve every existing broker mapping.
} else {
    $toml = @"
control_plane_url = $(TomlString $origin)
data_root = $(TomlString $workerData)
max_terminals = $measuredCapacity
mt5_install = $(TomlString $brokerTerminals[$broker].mt5_install)
terminal_exe = $(TomlString $brokerTerminals[$broker].terminal_exe)
metaeditor_exe = $(TomlString $brokerTerminals[$broker].metaeditor_exe)
ea_source = $(TomlString $eaSource)
compiled_ea = ""
symbol = "EURUSD"
poll_seconds = 5
auth_timeout_seconds = 300
max_restart_retries = 3
restart_backoff_seconds = 30

[broker_terminals.$broker]
mt5_install = $(TomlString $brokerTerminals[$broker].mt5_install)
terminal_exe = $(TomlString $brokerTerminals[$broker].terminal_exe)
metaeditor_exe = $(TomlString $brokerTerminals[$broker].metaeditor_exe)
"@
    [IO.File]::WriteAllText($workerConfig,$toml,[Text.UTF8Encoding]::new($false))
    [IO.File]::WriteAllText($identityPath,$workerId,[Text.UTF8Encoding]::new($false))
}
# Equivalent to the original fresh-install branch `if (-not $resume)`, with
# migration persistence added for older DPAPI bundles.
if (-not $resume -or $secretNeedsWrite) {
    Write-DpapiSecretBundle $secretObject
}
$secretJson=$null; $secretObject=$null; $generated=$null
$supervisor = Join-Path $PSScriptRoot 'run-owner-stack.ps1'
$backupScript = Join-Path $PSScriptRoot 'backup-bridge.ps1'
$healthScript = Join-Path $PSScriptRoot 'health-monitor.py'
if (-not (Test-Path $supervisor) -or -not (Test-Path $backupScript) -or -not (Test-Path $healthScript)) { throw 'Owner stack support scripts are missing.' }
if (-not $AddBroker) {
$action = New-ScheduledTaskAction -Execute "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" -Argument "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$supervisor`" -ProjectRoot `"$project`""
$startupTrigger = New-ScheduledTaskTrigger -AtStartup
$logonTrigger = New-ScheduledTaskTrigger -AtLogOn -User $owner
$trigger = @($startupTrigger, $logonTrigger)
# Password logon lets Task Scheduler run as the same Windows owner when no
# interactive desktop is signed in. This preserves CurrentUser DPAPI access;
# S4U is deliberately not used because Windows documents that it cannot access
# network resources or encrypted files.
$settings = New-ScheduledTaskSettingsSet -RestartCount 20 -RestartInterval (New-TimeSpan -Minutes 1) -ExecutionTimeLimit ([TimeSpan]::Zero) -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -StartWhenAvailable -MultipleInstances IgnoreNew
$taskPasswordSecure = Read-Host "Windows password for $owner (Task Scheduler stores it protected; it is not written to DestinedFX files)" -AsSecureString
if ($null -eq $taskPasswordSecure -or $taskPasswordSecure.Length -eq 0) { throw 'A Windows account password is required for unattended owner-stack startup.' }
$taskPasswordPtr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($taskPasswordSecure)
$taskPassword = $null
try {
    $taskPassword = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($taskPasswordPtr)
    Register-ScheduledTask -TaskName 'DestinedFX Owner Bridge and Worker' -User $owner -Password $taskPassword -Action $action -Trigger $trigger -Settings $settings -RunLevel Limited -Force | Out-Null
    $backupAction = New-ScheduledTaskAction -Execute "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" -Argument "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$backupScript`""
    $backupTrigger = New-ScheduledTaskTrigger -Daily -At '3:00AM'
    Register-ScheduledTask -TaskName 'DestinedFX Bridge SQLite Backup' -User $owner -Password $taskPassword -Action $backupAction -Trigger $backupTrigger -Settings $settings -RunLevel Limited -Force | Out-Null
    $healthAction = New-ScheduledTaskAction -Execute $venvPython -Argument "`"$healthScript`" --url http://127.0.0.1:8000 --state-file `"$base\logs\health.json`" --data-root `"$workerData`" --backup-root `"$backupDir`""
    $healthTrigger = New-ScheduledTaskTrigger -Once -At (Get-Date).AddMinutes(1) -RepetitionInterval (New-TimeSpan -Minutes 5) -RepetitionDuration (New-TimeSpan -Days 3650)
    Register-ScheduledTask -TaskName 'DestinedFX Owner Bridge Health Monitor' -User $owner -Password $taskPassword -Action $healthAction -Trigger $healthTrigger -Settings $settings -RunLevel Limited -Force | Out-Null
} finally {
    if ($taskPasswordPtr -ne [IntPtr]::Zero) { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($taskPasswordPtr) }
    if ($taskPasswordSecure) { $taskPasswordSecure.Dispose() }
    $taskPassword = $null
}
Start-ScheduledTask -TaskName 'DestinedFX Owner Bridge and Worker'
} else { Write-Host 'Existing scheduled tasks and running worker are left untouched; the new broker mapping takes effect on the next normal stack start.' }
$env:DESTINEDFX_HEALTH_URL="$origin/health/ready"
$healthCode = @'
import json,os,sys,urllib.error,urllib.request
try:
 r=urllib.request.urlopen(os.environ["DESTINEDFX_HEALTH_URL"],timeout=8); code=r.status; body=r.read()
except urllib.error.HTTPError as e:
 code=e.code; body=e.read()
try: result=json.loads(body)
except Exception: result={"response":"unreadable"}
print(json.dumps({"http_status":code,**result},separators=(",",":")))
detail=result.get("detail") if isinstance(result,dict) else {}
code_name=detail.get("code") if isinstance(detail,dict) else ""
# Installation is complete when durable configuration is live. The bridge must
# remain 503 until a real terminal pairing has supplied a fresh EA heartbeat.
sys.exit(0 if ((code==200 and result.get("status")=="ready" and result.get("database")=="ok" and result.get("managed_execution")=="configured") or code_name=="NO_VERIFIED_TERMINAL_PAIRING") else 2)
'@
$ready=$false
for($attempt=0;$attempt -lt 12;$attempt++){
    & $venvPython -c $healthCode
    if($LASTEXITCODE -eq 0){$ready=$true;break}
    Start-Sleep -Seconds 5
}
Remove-Item Env:DESTINEDFX_HEALTH_URL -ErrorAction SilentlyContinue
if(-not $ready){if (-not $AddBroker) { Stop-ScheduledTask -TaskName 'DestinedFX Owner Bridge and Worker' -ErrorAction SilentlyContinue };throw 'Owner bridge did not pass the private HTTPS configuration check. Do not submit broker credentials; inspect Tailscale Serve status and local logs.'}
& powershell.exe -NoProfile -ExecutionPolicy Bypass -File $backupScript
if($LASTEXITCODE -ne 0){Write-Warning 'Initial database backup failed; check ProgramData\DestinedFX\backups before using this setup.'}
Write-Host "$(if($AddBroker){'Added broker'}elseif($resume){'Resumed/repaired'}else{'Installed'}) for $owner. Durable bridge configuration is live. /health/ready remains blocked until a real terminal pairing has a fresh authenticated EA heartbeat."
Write-Host "Bridge binds only to 127.0.0.1:8000; private HTTPS origin: $origin"
Write-Host "Durable SQLite path: $(Join-Path $dataDir 'bridge.sqlite3'); rolling backups: $backupDir"
Write-Host "Worker config: $workerConfig; worker ID: $workerId"
Write-Host 'Add the exact HTTPS tailnet origin to each isolated MT5 terminal WebRequest allowlist. Begin with DEMO only.'
Write-Host 'Background password-logon scheduled tasks start at Windows boot and owner sign-in, including when the owner is signed out. Keep the PC powered, awake, and network-connected; update the stored Task Scheduler credentials if the Windows password changes.'
) { throw 'Enter a broker name using letters and numbers (maximum 40 characters).' }
$terminalInstall = (Resolve-Path (Read-Host "Exact genuine $broker MT5 installation directory")).Path
$terminalExe = Join-Path $terminalInstall 'terminal64.exe'
$metaEditor = Join-Path $terminalInstall 'metaeditor64.exe'
if (-not (Test-Path $terminalExe -PathType Leaf) -or -not (Test-Path $metaEditor -PathType Leaf)) { throw "Both terminal64.exe and metaeditor64.exe must exist in the supplied genuine $broker installation." }
$brokerTerminals = @{ $broker = @{ mt5_install=$terminalInstall; terminal_exe=$terminalExe; metaeditor_exe=$metaEditor } }
$brokerAlreadyConfigured = $false
if ($AddBroker) {
    $existingTerminal = (& $venvPython -c 'import sys,tomllib; print(tomllib.load(open(sys.argv[1],"rb")).get("broker_terminals",{}).get(sys.argv[2],{}).get("mt5_install",""))' $workerConfig $broker).Trim()
    if ($existingTerminal) {
        if ([IO.Path]::GetFullPath($existingTerminal) -ne [IO.Path]::GetFullPath($terminalInstall)) { throw "$broker already maps to a different terminal; refusing to change its terminal or data." }
        $brokerAlreadyConfigured = $true
        Write-Host "$broker already has this exact terminal mapping; add-broker operation is an idempotent no-op."
    }
}
$capacityText = (Read-Host 'Measured safe simultaneous DEMO terminal capacity on this PC (1-4)').Trim()
[int]$measuredCapacity = 0
if (-not [int]::TryParse($capacityText,[ref]$measuredCapacity) -or $measuredCapacity -lt 1 -or $measuredCapacity -gt 4) { throw 'Enter a measured safe capacity from 1 through 4; do not claim capacity from account-slot count.' }
if ($resume -and (Test-Path $identityPath)) { $workerId = [IO.File]::ReadAllText($identityPath).Trim(); Write-Host 'Preserving installed worker identity.' } else { $workerId = (Read-Host 'Stable worker ID (letters, digits, underscore, hyphen)').Trim() }
if ($workerId -notmatch '^[A-Za-z0-9_-]{1,128}$') { throw 'Invalid stable worker ID.' }
$origin = $TailnetOrigin.TrimEnd('/')
if ($AddBroker) { $installedOrigin = (& $venvPython -c 'import sys,tomllib; print(tomllib.load(open(sys.argv[1],"rb"))["control_plane_url"].rstrip("/"))' $workerConfig).Trim(); if ($installedOrigin -ne $origin) { throw 'Add-broker must use the exact existing tailnet origin; refusing Serve/config changes.' } }
$parsed = [uri]$origin
if ($parsed.Host -notmatch '\.ts\.net$' -or $parsed.UserInfo -or $parsed.AbsolutePath -ne '/' -or $parsed.Query -or $parsed.Fragment) { throw 'Use the exact HTTPS *.ts.net hostname shown by tailscale serve status; no path, user-info, query, or fragment.' }
$tailscale = Get-Command tailscale.exe -ErrorAction SilentlyContinue
if (-not $tailscale) { throw 'Install and authenticate Tailscale on this PC first.' }
$tsStatus = & $tailscale.Source status 2>&1 | Out-String
if ($LASTEXITCODE -ne 0) { throw 'Tailscale is not connected. Connect this PC to the owner-authorized tailnet first.' }
if (-not $AddBroker) {
    Write-Host 'Configuring private tailnet HTTPS proxy to the loopback-only bridge (Serve, not Funnel)...'
    & $tailscale.Source serve --bg --https=443 http://127.0.0.1:8000
    if ($LASTEXITCODE -ne 0) { throw 'Tailscale Serve setup failed. Complete HTTPS/certificate consent in the Tailscale admin console, then rerun.' }
} else { Write-Host 'Add-broker mode verifies but does not reconfigure existing Tailscale Serve.' }
$serveStatus = & $tailscale.Source serve status 2>&1 | Out-String
if ($LASTEXITCODE -ne 0 -or $serveStatus -notmatch [regex]::Escape($parsed.Host)) { throw 'Serve status did not confirm the supplied tailnet host. Check the URL and rerun.' }
# Reuse a valid DPAPI secret bundle on repair; only first install generates secrets.
if ($resume) {
    try {
        $encryptedExisting = [IO.File]::ReadAllText($secretsPath)
        $secureExisting = ConvertTo-SecureString $encryptedExisting
        $ptr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secureExisting)
        try { $secretJson = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr) } finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr) }
        $secretObject = $secretJson | ConvertFrom-Json
        if ([string]::IsNullOrWhiteSpace($secretObject.fernet_key)) { throw 'Secret bundle Fernet key is missing.' }
        if ($null -eq $secretObject.PSObject.Properties['worker_token']) {
            $secretObject | Add-Member -NotePropertyName worker_token -NotePropertyValue ''
            $secretNeedsWrite = $true
        }
        if ($null -eq $secretObject.PSObject.Properties['worker_bootstrap_token'] -or [string]::IsNullOrWhiteSpace($secretObject.worker_bootstrap_token)) {
            $secretObject | Add-Member -NotePropertyName worker_bootstrap_token -NotePropertyValue (& $venvPython -c 'import secrets; print(secrets.token_urlsafe(48))')
            $secretNeedsWrite = $true
        }
        if ($null -eq $secretObject.PSObject.Properties['cf_access_client_id']) { $secretObject | Add-Member -NotePropertyName cf_access_client_id -NotePropertyValue ''; $secretNeedsWrite = $true }
        if ($null -eq $secretObject.PSObject.Properties['cf_access_client_secret']) { $secretObject | Add-Member -NotePropertyName cf_access_client_secret -NotePropertyValue ''; $secretNeedsWrite = $true }
    } catch { throw 'Existing owner-secrets.dpapi could not be decrypted or validated under this Windows user; stop and perform manual recovery without deleting state.' }
} else {
    $generated = & $venvPython -c 'import json,secrets; from cryptography.fernet import Fernet; print(json.dumps({"fernet_key":Fernet.generate_key().decode(),"worker_bootstrap_token":secrets.token_urlsafe(48),"worker_token":secrets.token_urlsafe(48),"cf_access_client_id":"","cf_access_client_secret":""}))'
    if ($LASTEXITCODE -ne 0) { throw 'Secret generation failed.' }
    $secretObject = $generated | ConvertFrom-Json
    $secretJson = $generated
}
function TomlString([string]$Value) { '"' + $Value.Replace('\','\\').Replace('"','\"') + '"' }
function Write-DpapiSecretBundle([object]$Bundle) {
    if($null -eq $Bundle.PSObject.Properties['worker_id']){$Bundle|Add-Member -NotePropertyName worker_id -NotePropertyValue $workerId}
    if($Bundle.worker_id -ne $workerId){throw 'Refusing to persist a different worker identity.'}
    $json = $Bundle | ConvertTo-Json -Compress
    $secure = ConvertTo-SecureString $json -AsPlainText -Force
    $encrypted = ConvertFrom-SecureString $secure
    $temporary = "$secretsPath.$([guid]::NewGuid().ToString('N')).tmp"
    try {
        # Fresh installs formerly used [IO.File]::WriteAllText($secretsPath,...); stage first so
        # existing valid bundles remain recoverable until validation succeeds.
        [IO.File]::WriteAllText($temporary,$encrypted,[Text.UTF8Encoding]::new($false))
        $check = ConvertTo-SecureString ([IO.File]::ReadAllText($temporary))
        $checkPtr=[Runtime.InteropServices.Marshal]::SecureStringToBSTR($check)
        try {
            $checkJson=[Runtime.InteropServices.Marshal]::PtrToStringBSTR($checkPtr)
            $checkBundle=$checkJson|ConvertFrom-Json
        } finally {
            [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($checkPtr)
            $check.Dispose()
            $checkJson=$null
        }
        if (-not $checkBundle.fernet_key -or -not $checkBundle.worker_bootstrap_token -or $checkBundle.worker_id -ne $workerId) { throw 'DPAPI semantic validation failed.' }
        Move-Item -LiteralPath $temporary -Destination $secretsPath -Force
    } catch {
        Remove-Item -LiteralPath $temporary -Force -ErrorAction SilentlyContinue
        throw
    } finally {
        $secure.Dispose()
    }
}
if ($AddBroker -and -not $brokerAlreadyConfigured) {
    $existingConfig = [IO.File]::ReadAllText($workerConfig)
    $currentCapacity = [int]((& $venvPython -c 'import sys,tomllib; print(tomllib.load(open(sys.argv[1],"rb"))["max_terminals"])' $workerConfig).Trim())
    $newCapacity = [Math]::Max($currentCapacity, $measuredCapacity)
    $existingConfig = [regex]::Replace($existingConfig, '(?m)^max_terminals\s*=\s*\d+\s*$', "max_terminals = $newCapacity", 1)
    $brandConfig = @"

[broker_terminals.$broker]
mt5_install = $(TomlString $brokerTerminals[$broker].mt5_install)
terminal_exe = $(TomlString $brokerTerminals[$broker].terminal_exe)
metaeditor_exe = $(TomlString $brokerTerminals[$broker].metaeditor_exe)
"@
    if ($existingConfig -notmatch '(?m)^max_terminals\s*=') { throw 'Could not update max_terminals; config left unchanged.' }
    [IO.File]::WriteAllText($workerConfig, $existingConfig.TrimEnd() + "`n" + $brandConfig + "`n", [Text.UTF8Encoding]::new($false))
} elseif ($AddBroker) {
    # An exact repeat is a true no-op: preserve every existing broker mapping.
} else {
    $toml = @"
control_plane_url = $(TomlString $origin)
data_root = $(TomlString $workerData)
max_terminals = $measuredCapacity
ea_source = $(TomlString $eaSource)
compiled_ea = ""
symbol = "EURUSD"
poll_seconds = 5
auth_timeout_seconds = 300
max_restart_retries = 3
restart_backoff_seconds = 30

[broker_terminals.$broker]
mt5_install = $(TomlString $brokerTerminals[$broker].mt5_install)
terminal_exe = $(TomlString $brokerTerminals[$broker].terminal_exe)
metaeditor_exe = $(TomlString $brokerTerminals[$broker].metaeditor_exe)
"@
    [IO.File]::WriteAllText($workerConfig,$toml,[Text.UTF8Encoding]::new($false))
    [IO.File]::WriteAllText($identityPath,$workerId,[Text.UTF8Encoding]::new($false))
}
# Equivalent to the original fresh-install branch `if (-not $resume)`, with
# migration persistence added for older DPAPI bundles.
if (-not $resume -or $secretNeedsWrite) {
    Write-DpapiSecretBundle $secretObject
}
$secretJson=$null; $secretObject=$null; $generated=$null
$supervisor = Join-Path $PSScriptRoot 'run-owner-stack.ps1'
$backupScript = Join-Path $PSScriptRoot 'backup-bridge.ps1'
$healthScript = Join-Path $PSScriptRoot 'health-monitor.py'
if (-not (Test-Path $supervisor) -or -not (Test-Path $backupScript) -or -not (Test-Path $healthScript)) { throw 'Owner stack support scripts are missing.' }
if (-not $AddBroker) {
$action = New-ScheduledTaskAction -Execute "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" -Argument "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$supervisor`" -ProjectRoot `"$project`""
$startupTrigger = New-ScheduledTaskTrigger -AtStartup
$logonTrigger = New-ScheduledTaskTrigger -AtLogOn -User $owner
$trigger = @($startupTrigger, $logonTrigger)
# Password logon lets Task Scheduler run as the same Windows owner when no
# interactive desktop is signed in. This preserves CurrentUser DPAPI access;
# S4U is deliberately not used because Windows documents that it cannot access
# network resources or encrypted files.
$settings = New-ScheduledTaskSettingsSet -RestartCount 20 -RestartInterval (New-TimeSpan -Minutes 1) -ExecutionTimeLimit ([TimeSpan]::Zero) -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -StartWhenAvailable -MultipleInstances IgnoreNew
$taskPasswordSecure = Read-Host "Windows password for $owner (Task Scheduler stores it protected; it is not written to DestinedFX files)" -AsSecureString
if ($null -eq $taskPasswordSecure -or $taskPasswordSecure.Length -eq 0) { throw 'A Windows account password is required for unattended owner-stack startup.' }
$taskPasswordPtr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($taskPasswordSecure)
$taskPassword = $null
try {
    $taskPassword = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($taskPasswordPtr)
    Register-ScheduledTask -TaskName 'DestinedFX Owner Bridge and Worker' -User $owner -Password $taskPassword -Action $action -Trigger $trigger -Settings $settings -RunLevel Limited -Force | Out-Null
    $backupAction = New-ScheduledTaskAction -Execute "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" -Argument "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$backupScript`""
    $backupTrigger = New-ScheduledTaskTrigger -Daily -At '3:00AM'
    Register-ScheduledTask -TaskName 'DestinedFX Bridge SQLite Backup' -User $owner -Password $taskPassword -Action $backupAction -Trigger $backupTrigger -Settings $settings -RunLevel Limited -Force | Out-Null
    $healthAction = New-ScheduledTaskAction -Execute $venvPython -Argument "`"$healthScript`" --url http://127.0.0.1:8000 --state-file `"$base\logs\health.json`" --data-root `"$workerData`" --backup-root `"$backupDir`""
    $healthTrigger = New-ScheduledTaskTrigger -Once -At (Get-Date).AddMinutes(1) -RepetitionInterval (New-TimeSpan -Minutes 5) -RepetitionDuration (New-TimeSpan -Days 3650)
    Register-ScheduledTask -TaskName 'DestinedFX Owner Bridge Health Monitor' -User $owner -Password $taskPassword -Action $healthAction -Trigger $healthTrigger -Settings $settings -RunLevel Limited -Force | Out-Null
} finally {
    if ($taskPasswordPtr -ne [IntPtr]::Zero) { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($taskPasswordPtr) }
    if ($taskPasswordSecure) { $taskPasswordSecure.Dispose() }
    $taskPassword = $null
}
Start-ScheduledTask -TaskName 'DestinedFX Owner Bridge and Worker'
} else { Write-Host 'Existing scheduled tasks and running worker are left untouched; the new broker mapping takes effect on the next normal stack start.' }
$env:DESTINEDFX_HEALTH_URL="$origin/health/ready"
$healthCode = @'
import json,os,sys,urllib.error,urllib.request
try:
 r=urllib.request.urlopen(os.environ["DESTINEDFX_HEALTH_URL"],timeout=8); code=r.status; body=r.read()
except urllib.error.HTTPError as e:
 code=e.code; body=e.read()
try: result=json.loads(body)
except Exception: result={"response":"unreadable"}
print(json.dumps({"http_status":code,**result},separators=(",",":")))
detail=result.get("detail") if isinstance(result,dict) else {}
code_name=detail.get("code") if isinstance(detail,dict) else ""
# Installation is complete when durable configuration is live. The bridge must
# remain 503 until a real terminal pairing has supplied a fresh EA heartbeat.
sys.exit(0 if ((code==200 and result.get("status")=="ready" and result.get("database")=="ok" and result.get("managed_execution")=="configured") or code_name=="NO_VERIFIED_TERMINAL_PAIRING") else 2)
'@
$ready=$false
for($attempt=0;$attempt -lt 12;$attempt++){
    & $venvPython -c $healthCode
    if($LASTEXITCODE -eq 0){$ready=$true;break}
    Start-Sleep -Seconds 5
}
Remove-Item Env:DESTINEDFX_HEALTH_URL -ErrorAction SilentlyContinue
if(-not $ready){if (-not $AddBroker) { Stop-ScheduledTask -TaskName 'DestinedFX Owner Bridge and Worker' -ErrorAction SilentlyContinue };throw 'Owner bridge did not pass the private HTTPS configuration check. Do not submit broker credentials; inspect Tailscale Serve status and local logs.'}
& powershell.exe -NoProfile -ExecutionPolicy Bypass -File $backupScript
if($LASTEXITCODE -ne 0){Write-Warning 'Initial database backup failed; check ProgramData\DestinedFX\backups before using this setup.'}
Write-Host "$(if($AddBroker){'Added broker'}elseif($resume){'Resumed/repaired'}else{'Installed'}) for $owner. Durable bridge configuration is live. /health/ready remains blocked until a real terminal pairing has a fresh authenticated EA heartbeat."
Write-Host "Bridge binds only to 127.0.0.1:8000; private HTTPS origin: $origin"
Write-Host "Durable SQLite path: $(Join-Path $dataDir 'bridge.sqlite3'); rolling backups: $backupDir"
Write-Host "Worker config: $workerConfig; worker ID: $workerId"
Write-Host 'Add the exact HTTPS tailnet origin to each isolated MT5 terminal WebRequest allowlist. Begin with DEMO only.'
Write-Host 'Background password-logon scheduled tasks start at Windows boot and owner sign-in, including when the owner is signed out. Keep the PC powered, awake, and network-connected; update the stored Task Scheduler credentials if the Windows password changes.'
) { throw 'Enter a broker label containing 1-40 letters, digits, or underscores.' }
$terminalInstall = (Resolve-Path (Read-Host "Exact genuine $broker MT5 installation directory")).Path
$terminalExe = Join-Path $terminalInstall 'terminal64.exe'
$metaEditor = Join-Path $terminalInstall 'metaeditor64.exe'
if (-not (Test-Path $terminalExe -PathType Leaf) -or -not (Test-Path $metaEditor -PathType Leaf)) { throw "Both terminal64.exe and metaeditor64.exe must exist in the supplied genuine $broker installation." }
$brokerTerminals = @{ $broker = @{ mt5_install=$terminalInstall; terminal_exe=$terminalExe; metaeditor_exe=$metaEditor } }
$brokerAlreadyConfigured = $false
if ($AddBroker) {
    $existingTerminal = (& $venvPython -c 'import sys,tomllib; print(tomllib.load(open(sys.argv[1],"rb")).get("broker_terminals",{}).get(sys.argv[2],{}).get("mt5_install",""))' $workerConfig $broker).Trim()
    if ($existingTerminal) {
        if ([IO.Path]::GetFullPath($existingTerminal) -ne [IO.Path]::GetFullPath($terminalInstall)) { throw "$broker already maps to a different terminal; refusing to change its terminal or data." }
        $brokerAlreadyConfigured = $true
        Write-Host "$broker already has this exact terminal mapping; add-broker operation is an idempotent no-op."
    }
}
$capacityText = (Read-Host 'Measured safe simultaneous DEMO terminal capacity on this PC (1-4)').Trim()
[int]$measuredCapacity = 0
if (-not [int]::TryParse($capacityText,[ref]$measuredCapacity) -or $measuredCapacity -lt 1 -or $measuredCapacity -gt 4) { throw 'Enter a measured safe capacity from 1 through 4; do not claim capacity from account-slot count.' }
if ($resume -and (Test-Path $identityPath)) { $workerId = [IO.File]::ReadAllText($identityPath).Trim(); Write-Host 'Preserving installed worker identity.' } else { $workerId = (Read-Host 'Stable worker ID (letters, digits, underscore, hyphen)').Trim() }
if ($workerId -notmatch '^[A-Za-z0-9_-]{1,128}$') { throw 'Invalid stable worker ID.' }
$origin = $TailnetOrigin.TrimEnd('/')
if ($AddBroker) { $installedOrigin = (& $venvPython -c 'import sys,tomllib; print(tomllib.load(open(sys.argv[1],"rb"))["control_plane_url"].rstrip("/"))' $workerConfig).Trim(); if ($installedOrigin -ne $origin) { throw 'Add-broker must use the exact existing tailnet origin; refusing Serve/config changes.' } }
$parsed = [uri]$origin
if ($parsed.Host -notmatch '\.ts\.net$' -or $parsed.UserInfo -or $parsed.AbsolutePath -ne '/' -or $parsed.Query -or $parsed.Fragment) { throw 'Use the exact HTTPS *.ts.net hostname shown by tailscale serve status; no path, user-info, query, or fragment.' }
$tailscale = Get-Command tailscale.exe -ErrorAction SilentlyContinue
if (-not $tailscale) { throw 'Install and authenticate Tailscale on this PC first.' }
$tsStatus = & $tailscale.Source status 2>&1 | Out-String
if ($LASTEXITCODE -ne 0) { throw 'Tailscale is not connected. Connect this PC to the owner-authorized tailnet first.' }
if (-not $AddBroker) {
    Write-Host 'Configuring private tailnet HTTPS proxy to the loopback-only bridge (Serve, not Funnel)...'
    & $tailscale.Source serve --bg --https=443 http://127.0.0.1:8000
    if ($LASTEXITCODE -ne 0) { throw 'Tailscale Serve setup failed. Complete HTTPS/certificate consent in the Tailscale admin console, then rerun.' }
} else { Write-Host 'Add-broker mode verifies but does not reconfigure existing Tailscale Serve.' }
$serveStatus = & $tailscale.Source serve status 2>&1 | Out-String
if ($LASTEXITCODE -ne 0 -or $serveStatus -notmatch [regex]::Escape($parsed.Host)) { throw 'Serve status did not confirm the supplied tailnet host. Check the URL and rerun.' }
# Reuse a valid DPAPI secret bundle on repair; only first install generates secrets.
if ($resume) {
    try {
        $encryptedExisting = [IO.File]::ReadAllText($secretsPath)
        $secureExisting = ConvertTo-SecureString $encryptedExisting
        $ptr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secureExisting)
        try { $secretJson = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr) } finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr) }
        $secretObject = $secretJson | ConvertFrom-Json
        if ([string]::IsNullOrWhiteSpace($secretObject.fernet_key)) { throw 'Secret bundle Fernet key is missing.' }
        if ($null -eq $secretObject.PSObject.Properties['worker_token']) {
            $secretObject | Add-Member -NotePropertyName worker_token -NotePropertyValue ''
            $secretNeedsWrite = $true
        }
        if ($null -eq $secretObject.PSObject.Properties['worker_bootstrap_token'] -or [string]::IsNullOrWhiteSpace($secretObject.worker_bootstrap_token)) {
            $secretObject | Add-Member -NotePropertyName worker_bootstrap_token -NotePropertyValue (& $venvPython -c 'import secrets; print(secrets.token_urlsafe(48))')
            $secretNeedsWrite = $true
        }
        if ($null -eq $secretObject.PSObject.Properties['cf_access_client_id']) { $secretObject | Add-Member -NotePropertyName cf_access_client_id -NotePropertyValue ''; $secretNeedsWrite = $true }
        if ($null -eq $secretObject.PSObject.Properties['cf_access_client_secret']) { $secretObject | Add-Member -NotePropertyName cf_access_client_secret -NotePropertyValue ''; $secretNeedsWrite = $true }
    } catch { throw 'Existing owner-secrets.dpapi could not be decrypted or validated under this Windows user; stop and perform manual recovery without deleting state.' }
} else {
    $generated = & $venvPython -c 'import json,secrets; from cryptography.fernet import Fernet; print(json.dumps({"fernet_key":Fernet.generate_key().decode(),"worker_bootstrap_token":secrets.token_urlsafe(48),"worker_token":secrets.token_urlsafe(48),"cf_access_client_id":"","cf_access_client_secret":""}))'
    if ($LASTEXITCODE -ne 0) { throw 'Secret generation failed.' }
    $secretObject = $generated | ConvertFrom-Json
    $secretJson = $generated
}
function TomlString([string]$Value) { '"' + $Value.Replace('\','\\').Replace('"','\"') + '"' }
function Write-DpapiSecretBundle([object]$Bundle) {
    if($null -eq $Bundle.PSObject.Properties['worker_id']){$Bundle|Add-Member -NotePropertyName worker_id -NotePropertyValue $workerId}
    if($Bundle.worker_id -ne $workerId){throw 'Refusing to persist a different worker identity.'}
    $json = $Bundle | ConvertTo-Json -Compress
    $secure = ConvertTo-SecureString $json -AsPlainText -Force
    $encrypted = ConvertFrom-SecureString $secure
    $temporary = "$secretsPath.$([guid]::NewGuid().ToString('N')).tmp"
    try {
        # Fresh installs formerly used [IO.File]::WriteAllText($secretsPath,...); stage first so
        # existing valid bundles remain recoverable until validation succeeds.
        [IO.File]::WriteAllText($temporary,$encrypted,[Text.UTF8Encoding]::new($false))
        $check = ConvertTo-SecureString ([IO.File]::ReadAllText($temporary))
        $checkPtr=[Runtime.InteropServices.Marshal]::SecureStringToBSTR($check)
        try {
            $checkJson=[Runtime.InteropServices.Marshal]::PtrToStringBSTR($checkPtr)
            $checkBundle=$checkJson|ConvertFrom-Json
        } finally {
            [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($checkPtr)
            $check.Dispose()
            $checkJson=$null
        }
        if (-not $checkBundle.fernet_key -or -not $checkBundle.worker_bootstrap_token -or $checkBundle.worker_id -ne $workerId) { throw 'DPAPI semantic validation failed.' }
        Move-Item -LiteralPath $temporary -Destination $secretsPath -Force
    } catch {
        Remove-Item -LiteralPath $temporary -Force -ErrorAction SilentlyContinue
        throw
    } finally {
        $secure.Dispose()
    }
}
if ($AddBroker -and -not $brokerAlreadyConfigured) {
    $existingConfig = [IO.File]::ReadAllText($workerConfig)
    $currentCapacity = [int]((& $venvPython -c 'import sys,tomllib; print(tomllib.load(open(sys.argv[1],"rb"))["max_terminals"])' $workerConfig).Trim())
    $newCapacity = [Math]::Max($currentCapacity, $measuredCapacity)
    $existingConfig = [regex]::Replace($existingConfig, '(?m)^max_terminals\s*=\s*\d+\s*$', "max_terminals = $newCapacity", 1)
    $brandConfig = @"

[broker_terminals.$broker]
mt5_install = $(TomlString $brokerTerminals[$broker].mt5_install)
terminal_exe = $(TomlString $brokerTerminals[$broker].terminal_exe)
metaeditor_exe = $(TomlString $brokerTerminals[$broker].metaeditor_exe)
"@
    if ($existingConfig -notmatch '(?m)^max_terminals\s*=') { throw 'Could not update max_terminals; config left unchanged.' }
    [IO.File]::WriteAllText($workerConfig, $existingConfig.TrimEnd() + "`n" + $brandConfig + "`n", [Text.UTF8Encoding]::new($false))
} elseif ($AddBroker) {
    # An exact repeat is a true no-op: preserve every existing broker mapping.
} else {
    $toml = @"
control_plane_url = $(TomlString $origin)
data_root = $(TomlString $workerData)
max_terminals = $measuredCapacity
mt5_install = $(TomlString $brokerTerminals[$broker].mt5_install)
terminal_exe = $(TomlString $brokerTerminals[$broker].terminal_exe)
metaeditor_exe = $(TomlString $brokerTerminals[$broker].metaeditor_exe)
ea_source = $(TomlString $eaSource)
compiled_ea = ""
symbol = "EURUSD"
poll_seconds = 5
auth_timeout_seconds = 300
max_restart_retries = 3
restart_backoff_seconds = 30

[broker_terminals.$broker]
mt5_install = $(TomlString $brokerTerminals[$broker].mt5_install)
terminal_exe = $(TomlString $brokerTerminals[$broker].terminal_exe)
metaeditor_exe = $(TomlString $brokerTerminals[$broker].metaeditor_exe)
"@
    [IO.File]::WriteAllText($workerConfig,$toml,[Text.UTF8Encoding]::new($false))
    [IO.File]::WriteAllText($identityPath,$workerId,[Text.UTF8Encoding]::new($false))
}
# Equivalent to the original fresh-install branch `if (-not $resume)`, with
# migration persistence added for older DPAPI bundles.
if (-not $resume -or $secretNeedsWrite) {
    Write-DpapiSecretBundle $secretObject
}
$secretJson=$null; $secretObject=$null; $generated=$null
$supervisor = Join-Path $PSScriptRoot 'run-owner-stack.ps1'
$backupScript = Join-Path $PSScriptRoot 'backup-bridge.ps1'
$healthScript = Join-Path $PSScriptRoot 'health-monitor.py'
if (-not (Test-Path $supervisor) -or -not (Test-Path $backupScript) -or -not (Test-Path $healthScript)) { throw 'Owner stack support scripts are missing.' }
if (-not $AddBroker) {
$action = New-ScheduledTaskAction -Execute "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" -Argument "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$supervisor`" -ProjectRoot `"$project`""
$startupTrigger = New-ScheduledTaskTrigger -AtStartup
$logonTrigger = New-ScheduledTaskTrigger -AtLogOn -User $owner
$trigger = @($startupTrigger, $logonTrigger)
# Password logon lets Task Scheduler run as the same Windows owner when no
# interactive desktop is signed in. This preserves CurrentUser DPAPI access;
# S4U is deliberately not used because Windows documents that it cannot access
# network resources or encrypted files.
$settings = New-ScheduledTaskSettingsSet -RestartCount 20 -RestartInterval (New-TimeSpan -Minutes 1) -ExecutionTimeLimit ([TimeSpan]::Zero) -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -StartWhenAvailable -MultipleInstances IgnoreNew
$taskPasswordSecure = Read-Host "Windows password for $owner (Task Scheduler stores it protected; it is not written to DestinedFX files)" -AsSecureString
if ($null -eq $taskPasswordSecure -or $taskPasswordSecure.Length -eq 0) { throw 'A Windows account password is required for unattended owner-stack startup.' }
$taskPasswordPtr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($taskPasswordSecure)
$taskPassword = $null
try {
    $taskPassword = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($taskPasswordPtr)
    Register-ScheduledTask -TaskName 'DestinedFX Owner Bridge and Worker' -User $owner -Password $taskPassword -Action $action -Trigger $trigger -Settings $settings -RunLevel Limited -Force | Out-Null
    $backupAction = New-ScheduledTaskAction -Execute "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" -Argument "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$backupScript`""
    $backupTrigger = New-ScheduledTaskTrigger -Daily -At '3:00AM'
    Register-ScheduledTask -TaskName 'DestinedFX Bridge SQLite Backup' -User $owner -Password $taskPassword -Action $backupAction -Trigger $backupTrigger -Settings $settings -RunLevel Limited -Force | Out-Null
    $healthAction = New-ScheduledTaskAction -Execute $venvPython -Argument "`"$healthScript`" --url http://127.0.0.1:8000 --state-file `"$base\logs\health.json`" --data-root `"$workerData`" --backup-root `"$backupDir`""
    $healthTrigger = New-ScheduledTaskTrigger -Once -At (Get-Date).AddMinutes(1) -RepetitionInterval (New-TimeSpan -Minutes 5) -RepetitionDuration (New-TimeSpan -Days 3650)
    Register-ScheduledTask -TaskName 'DestinedFX Owner Bridge Health Monitor' -User $owner -Password $taskPassword -Action $healthAction -Trigger $healthTrigger -Settings $settings -RunLevel Limited -Force | Out-Null
} finally {
    if ($taskPasswordPtr -ne [IntPtr]::Zero) { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($taskPasswordPtr) }
    if ($taskPasswordSecure) { $taskPasswordSecure.Dispose() }
    $taskPassword = $null
}
Start-ScheduledTask -TaskName 'DestinedFX Owner Bridge and Worker'
} else { Write-Host 'Existing scheduled tasks and running worker are left untouched; the new broker mapping takes effect on the next normal stack start.' }
$env:DESTINEDFX_HEALTH_URL="$origin/health/ready"
$healthCode = @'
import json,os,sys,urllib.error,urllib.request
try:
 r=urllib.request.urlopen(os.environ["DESTINEDFX_HEALTH_URL"],timeout=8); code=r.status; body=r.read()
except urllib.error.HTTPError as e:
 code=e.code; body=e.read()
try: result=json.loads(body)
except Exception: result={"response":"unreadable"}
print(json.dumps({"http_status":code,**result},separators=(",",":")))
detail=result.get("detail") if isinstance(result,dict) else {}
code_name=detail.get("code") if isinstance(detail,dict) else ""
# Installation is complete when durable configuration is live. The bridge must
# remain 503 until a real terminal pairing has supplied a fresh EA heartbeat.
sys.exit(0 if ((code==200 and result.get("status")=="ready" and result.get("database")=="ok" and result.get("managed_execution")=="configured") or code_name=="NO_VERIFIED_TERMINAL_PAIRING") else 2)
'@
$ready=$false
for($attempt=0;$attempt -lt 12;$attempt++){
    & $venvPython -c $healthCode
    if($LASTEXITCODE -eq 0){$ready=$true;break}
    Start-Sleep -Seconds 5
}
Remove-Item Env:DESTINEDFX_HEALTH_URL -ErrorAction SilentlyContinue
if(-not $ready){if (-not $AddBroker) { Stop-ScheduledTask -TaskName 'DestinedFX Owner Bridge and Worker' -ErrorAction SilentlyContinue };throw 'Owner bridge did not pass the private HTTPS configuration check. Do not submit broker credentials; inspect Tailscale Serve status and local logs.'}
& powershell.exe -NoProfile -ExecutionPolicy Bypass -File $backupScript
if($LASTEXITCODE -ne 0){Write-Warning 'Initial database backup failed; check ProgramData\DestinedFX\backups before using this setup.'}
Write-Host "$(if($AddBroker){'Added broker'}elseif($resume){'Resumed/repaired'}else{'Installed'}) for $owner. Durable bridge configuration is live. /health/ready remains blocked until a real terminal pairing has a fresh authenticated EA heartbeat."
Write-Host "Bridge binds only to 127.0.0.1:8000; private HTTPS origin: $origin"
Write-Host "Durable SQLite path: $(Join-Path $dataDir 'bridge.sqlite3'); rolling backups: $backupDir"
Write-Host "Worker config: $workerConfig; worker ID: $workerId"
Write-Host 'Add the exact HTTPS tailnet origin to each isolated MT5 terminal WebRequest allowlist. Begin with DEMO only.'
Write-Host 'Background password-logon scheduled tasks start at Windows boot and owner sign-in, including when the owner is signed out. Keep the PC powered, awake, and network-connected; update the stored Task Scheduler credentials if the Windows password changes.'
) { throw 'Enter a broker name using letters and numbers (maximum 40 characters).' }
$terminalInstall = (Resolve-Path (Read-Host "Exact genuine $broker MT5 installation directory")).Path
$terminalExe = Join-Path $terminalInstall 'terminal64.exe'
$metaEditor = Join-Path $terminalInstall 'metaeditor64.exe'
if (-not (Test-Path $terminalExe -PathType Leaf) -or -not (Test-Path $metaEditor -PathType Leaf)) { throw "Both terminal64.exe and metaeditor64.exe must exist in the supplied genuine $broker installation." }
$brokerTerminals = @{ $broker = @{ mt5_install=$terminalInstall; terminal_exe=$terminalExe; metaeditor_exe=$metaEditor } }
$brokerAlreadyConfigured = $false
if ($AddBroker) {
    $existingTerminal = (& $venvPython -c 'import sys,tomllib; print(tomllib.load(open(sys.argv[1],"rb")).get("broker_terminals",{}).get(sys.argv[2],{}).get("mt5_install",""))' $workerConfig $broker).Trim()
    if ($existingTerminal) {
        if ([IO.Path]::GetFullPath($existingTerminal) -ne [IO.Path]::GetFullPath($terminalInstall)) { throw "$broker already maps to a different terminal; refusing to change its terminal or data." }
        $brokerAlreadyConfigured = $true
        Write-Host "$broker already has this exact terminal mapping; add-broker operation is an idempotent no-op."
    }
}
$capacityText = (Read-Host 'Measured safe simultaneous DEMO terminal capacity on this PC (1-4)').Trim()
[int]$measuredCapacity = 0
if (-not [int]::TryParse($capacityText,[ref]$measuredCapacity) -or $measuredCapacity -lt 1 -or $measuredCapacity -gt 4) { throw 'Enter a measured safe capacity from 1 through 4; do not claim capacity from account-slot count.' }
if ($resume -and (Test-Path $identityPath)) { $workerId = [IO.File]::ReadAllText($identityPath).Trim(); Write-Host 'Preserving installed worker identity.' } else { $workerId = (Read-Host 'Stable worker ID (letters, digits, underscore, hyphen)').Trim() }
if ($workerId -notmatch '^[A-Za-z0-9_-]{1,128}$') { throw 'Invalid stable worker ID.' }
$origin = $TailnetOrigin.TrimEnd('/')
if ($AddBroker) { $installedOrigin = (& $venvPython -c 'import sys,tomllib; print(tomllib.load(open(sys.argv[1],"rb"))["control_plane_url"].rstrip("/"))' $workerConfig).Trim(); if ($installedOrigin -ne $origin) { throw 'Add-broker must use the exact existing tailnet origin; refusing Serve/config changes.' } }
$parsed = [uri]$origin
if ($parsed.Host -notmatch '\.ts\.net$' -or $parsed.UserInfo -or $parsed.AbsolutePath -ne '/' -or $parsed.Query -or $parsed.Fragment) { throw 'Use the exact HTTPS *.ts.net hostname shown by tailscale serve status; no path, user-info, query, or fragment.' }
$tailscale = Get-Command tailscale.exe -ErrorAction SilentlyContinue
if (-not $tailscale) { throw 'Install and authenticate Tailscale on this PC first.' }
$tsStatus = & $tailscale.Source status 2>&1 | Out-String
if ($LASTEXITCODE -ne 0) { throw 'Tailscale is not connected. Connect this PC to the owner-authorized tailnet first.' }
if (-not $AddBroker) {
    Write-Host 'Configuring private tailnet HTTPS proxy to the loopback-only bridge (Serve, not Funnel)...'
    & $tailscale.Source serve --bg --https=443 http://127.0.0.1:8000
    if ($LASTEXITCODE -ne 0) { throw 'Tailscale Serve setup failed. Complete HTTPS/certificate consent in the Tailscale admin console, then rerun.' }
} else { Write-Host 'Add-broker mode verifies but does not reconfigure existing Tailscale Serve.' }
$serveStatus = & $tailscale.Source serve status 2>&1 | Out-String
if ($LASTEXITCODE -ne 0 -or $serveStatus -notmatch [regex]::Escape($parsed.Host)) { throw 'Serve status did not confirm the supplied tailnet host. Check the URL and rerun.' }
# Reuse a valid DPAPI secret bundle on repair; only first install generates secrets.
if ($resume) {
    try {
        $encryptedExisting = [IO.File]::ReadAllText($secretsPath)
        $secureExisting = ConvertTo-SecureString $encryptedExisting
        $ptr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secureExisting)
        try { $secretJson = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr) } finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr) }
        $secretObject = $secretJson | ConvertFrom-Json
        if ([string]::IsNullOrWhiteSpace($secretObject.fernet_key)) { throw 'Secret bundle Fernet key is missing.' }
        if ($null -eq $secretObject.PSObject.Properties['worker_token']) {
            $secretObject | Add-Member -NotePropertyName worker_token -NotePropertyValue ''
            $secretNeedsWrite = $true
        }
        if ($null -eq $secretObject.PSObject.Properties['worker_bootstrap_token'] -or [string]::IsNullOrWhiteSpace($secretObject.worker_bootstrap_token)) {
            $secretObject | Add-Member -NotePropertyName worker_bootstrap_token -NotePropertyValue (& $venvPython -c 'import secrets; print(secrets.token_urlsafe(48))')
            $secretNeedsWrite = $true
        }
        if ($null -eq $secretObject.PSObject.Properties['cf_access_client_id']) { $secretObject | Add-Member -NotePropertyName cf_access_client_id -NotePropertyValue ''; $secretNeedsWrite = $true }
        if ($null -eq $secretObject.PSObject.Properties['cf_access_client_secret']) { $secretObject | Add-Member -NotePropertyName cf_access_client_secret -NotePropertyValue ''; $secretNeedsWrite = $true }
    } catch { throw 'Existing owner-secrets.dpapi could not be decrypted or validated under this Windows user; stop and perform manual recovery without deleting state.' }
} else {
    $generated = & $venvPython -c 'import json,secrets; from cryptography.fernet import Fernet; print(json.dumps({"fernet_key":Fernet.generate_key().decode(),"worker_bootstrap_token":secrets.token_urlsafe(48),"worker_token":secrets.token_urlsafe(48),"cf_access_client_id":"","cf_access_client_secret":""}))'
    if ($LASTEXITCODE -ne 0) { throw 'Secret generation failed.' }
    $secretObject = $generated | ConvertFrom-Json
    $secretJson = $generated
}
function TomlString([string]$Value) { '"' + $Value.Replace('\','\\').Replace('"','\"') + '"' }
function Write-DpapiSecretBundle([object]$Bundle) {
    if($null -eq $Bundle.PSObject.Properties['worker_id']){$Bundle|Add-Member -NotePropertyName worker_id -NotePropertyValue $workerId}
    if($Bundle.worker_id -ne $workerId){throw 'Refusing to persist a different worker identity.'}
    $json = $Bundle | ConvertTo-Json -Compress
    $secure = ConvertTo-SecureString $json -AsPlainText -Force
    $encrypted = ConvertFrom-SecureString $secure
    $temporary = "$secretsPath.$([guid]::NewGuid().ToString('N')).tmp"
    try {
        # Fresh installs formerly used [IO.File]::WriteAllText($secretsPath,...); stage first so
        # existing valid bundles remain recoverable until validation succeeds.
        [IO.File]::WriteAllText($temporary,$encrypted,[Text.UTF8Encoding]::new($false))
        $check = ConvertTo-SecureString ([IO.File]::ReadAllText($temporary))
        $checkPtr=[Runtime.InteropServices.Marshal]::SecureStringToBSTR($check)
        try {
            $checkJson=[Runtime.InteropServices.Marshal]::PtrToStringBSTR($checkPtr)
            $checkBundle=$checkJson|ConvertFrom-Json
        } finally {
            [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($checkPtr)
            $check.Dispose()
            $checkJson=$null
        }
        if (-not $checkBundle.fernet_key -or -not $checkBundle.worker_bootstrap_token -or $checkBundle.worker_id -ne $workerId) { throw 'DPAPI semantic validation failed.' }
        Move-Item -LiteralPath $temporary -Destination $secretsPath -Force
    } catch {
        Remove-Item -LiteralPath $temporary -Force -ErrorAction SilentlyContinue
        throw
    } finally {
        $secure.Dispose()
    }
}
if ($AddBroker -and -not $brokerAlreadyConfigured) {
    $existingConfig = [IO.File]::ReadAllText($workerConfig)
    $currentCapacity = [int]((& $venvPython -c 'import sys,tomllib; print(tomllib.load(open(sys.argv[1],"rb"))["max_terminals"])' $workerConfig).Trim())
    $newCapacity = [Math]::Max($currentCapacity, $measuredCapacity)
    $existingConfig = [regex]::Replace($existingConfig, '(?m)^max_terminals\s*=\s*\d+\s*$', "max_terminals = $newCapacity", 1)
    $brandConfig = @"

[broker_terminals.$broker]
mt5_install = $(TomlString $brokerTerminals[$broker].mt5_install)
terminal_exe = $(TomlString $brokerTerminals[$broker].terminal_exe)
metaeditor_exe = $(TomlString $brokerTerminals[$broker].metaeditor_exe)
"@
    if ($existingConfig -notmatch '(?m)^max_terminals\s*=') { throw 'Could not update max_terminals; config left unchanged.' }
    [IO.File]::WriteAllText($workerConfig, $existingConfig.TrimEnd() + "`n" + $brandConfig + "`n", [Text.UTF8Encoding]::new($false))
} elseif ($AddBroker) {
    # An exact repeat is a true no-op: preserve every existing broker mapping.
} else {
    $toml = @"
control_plane_url = $(TomlString $origin)
data_root = $(TomlString $workerData)
max_terminals = $measuredCapacity
ea_source = $(TomlString $eaSource)
compiled_ea = ""
symbol = "EURUSD"
poll_seconds = 5
auth_timeout_seconds = 300
max_restart_retries = 3
restart_backoff_seconds = 30

[broker_terminals.$broker]
mt5_install = $(TomlString $brokerTerminals[$broker].mt5_install)
terminal_exe = $(TomlString $brokerTerminals[$broker].terminal_exe)
metaeditor_exe = $(TomlString $brokerTerminals[$broker].metaeditor_exe)
"@
    [IO.File]::WriteAllText($workerConfig,$toml,[Text.UTF8Encoding]::new($false))
    [IO.File]::WriteAllText($identityPath,$workerId,[Text.UTF8Encoding]::new($false))
}
# Equivalent to the original fresh-install branch `if (-not $resume)`, with
# migration persistence added for older DPAPI bundles.
if (-not $resume -or $secretNeedsWrite) {
    Write-DpapiSecretBundle $secretObject
}
$secretJson=$null; $secretObject=$null; $generated=$null
$supervisor = Join-Path $PSScriptRoot 'run-owner-stack.ps1'
$backupScript = Join-Path $PSScriptRoot 'backup-bridge.ps1'
$healthScript = Join-Path $PSScriptRoot 'health-monitor.py'
if (-not (Test-Path $supervisor) -or -not (Test-Path $backupScript) -or -not (Test-Path $healthScript)) { throw 'Owner stack support scripts are missing.' }
if (-not $AddBroker) {
$action = New-ScheduledTaskAction -Execute "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" -Argument "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$supervisor`" -ProjectRoot `"$project`""
$startupTrigger = New-ScheduledTaskTrigger -AtStartup
$logonTrigger = New-ScheduledTaskTrigger -AtLogOn -User $owner
$trigger = @($startupTrigger, $logonTrigger)
# Password logon lets Task Scheduler run as the same Windows owner when no
# interactive desktop is signed in. This preserves CurrentUser DPAPI access;
# S4U is deliberately not used because Windows documents that it cannot access
# network resources or encrypted files.
$settings = New-ScheduledTaskSettingsSet -RestartCount 20 -RestartInterval (New-TimeSpan -Minutes 1) -ExecutionTimeLimit ([TimeSpan]::Zero) -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -StartWhenAvailable -MultipleInstances IgnoreNew
$taskPasswordSecure = Read-Host "Windows password for $owner (Task Scheduler stores it protected; it is not written to DestinedFX files)" -AsSecureString
if ($null -eq $taskPasswordSecure -or $taskPasswordSecure.Length -eq 0) { throw 'A Windows account password is required for unattended owner-stack startup.' }
$taskPasswordPtr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($taskPasswordSecure)
$taskPassword = $null
try {
    $taskPassword = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($taskPasswordPtr)
    Register-ScheduledTask -TaskName 'DestinedFX Owner Bridge and Worker' -User $owner -Password $taskPassword -Action $action -Trigger $trigger -Settings $settings -RunLevel Limited -Force | Out-Null
    $backupAction = New-ScheduledTaskAction -Execute "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" -Argument "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$backupScript`""
    $backupTrigger = New-ScheduledTaskTrigger -Daily -At '3:00AM'
    Register-ScheduledTask -TaskName 'DestinedFX Bridge SQLite Backup' -User $owner -Password $taskPassword -Action $backupAction -Trigger $backupTrigger -Settings $settings -RunLevel Limited -Force | Out-Null
    $healthAction = New-ScheduledTaskAction -Execute $venvPython -Argument "`"$healthScript`" --url http://127.0.0.1:8000 --state-file `"$base\logs\health.json`" --data-root `"$workerData`" --backup-root `"$backupDir`""
    $healthTrigger = New-ScheduledTaskTrigger -Once -At (Get-Date).AddMinutes(1) -RepetitionInterval (New-TimeSpan -Minutes 5) -RepetitionDuration (New-TimeSpan -Days 3650)
    Register-ScheduledTask -TaskName 'DestinedFX Owner Bridge Health Monitor' -User $owner -Password $taskPassword -Action $healthAction -Trigger $healthTrigger -Settings $settings -RunLevel Limited -Force | Out-Null
} finally {
    if ($taskPasswordPtr -ne [IntPtr]::Zero) { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($taskPasswordPtr) }
    if ($taskPasswordSecure) { $taskPasswordSecure.Dispose() }
    $taskPassword = $null
}
Start-ScheduledTask -TaskName 'DestinedFX Owner Bridge and Worker'
} else { Write-Host 'Existing scheduled tasks and running worker are left untouched; the new broker mapping takes effect on the next normal stack start.' }
$env:DESTINEDFX_HEALTH_URL="$origin/health/ready"
$healthCode = @'
import json,os,sys,urllib.error,urllib.request
try:
 r=urllib.request.urlopen(os.environ["DESTINEDFX_HEALTH_URL"],timeout=8); code=r.status; body=r.read()
except urllib.error.HTTPError as e:
 code=e.code; body=e.read()
try: result=json.loads(body)
except Exception: result={"response":"unreadable"}
print(json.dumps({"http_status":code,**result},separators=(",",":")))
detail=result.get("detail") if isinstance(result,dict) else {}
code_name=detail.get("code") if isinstance(detail,dict) else ""
# Installation is complete when durable configuration is live. The bridge must
# remain 503 until a real terminal pairing has supplied a fresh EA heartbeat.
sys.exit(0 if ((code==200 and result.get("status")=="ready" and result.get("database")=="ok" and result.get("managed_execution")=="configured") or code_name=="NO_VERIFIED_TERMINAL_PAIRING") else 2)
'@
$ready=$false
for($attempt=0;$attempt -lt 12;$attempt++){
    & $venvPython -c $healthCode
    if($LASTEXITCODE -eq 0){$ready=$true;break}
    Start-Sleep -Seconds 5
}
Remove-Item Env:DESTINEDFX_HEALTH_URL -ErrorAction SilentlyContinue
if(-not $ready){if (-not $AddBroker) { Stop-ScheduledTask -TaskName 'DestinedFX Owner Bridge and Worker' -ErrorAction SilentlyContinue };throw 'Owner bridge did not pass the private HTTPS configuration check. Do not submit broker credentials; inspect Tailscale Serve status and local logs.'}
& powershell.exe -NoProfile -ExecutionPolicy Bypass -File $backupScript
if($LASTEXITCODE -ne 0){Write-Warning 'Initial database backup failed; check ProgramData\DestinedFX\backups before using this setup.'}
Write-Host "$(if($AddBroker){'Added broker'}elseif($resume){'Resumed/repaired'}else{'Installed'}) for $owner. Durable bridge configuration is live. /health/ready remains blocked until a real terminal pairing has a fresh authenticated EA heartbeat."
Write-Host "Bridge binds only to 127.0.0.1:8000; private HTTPS origin: $origin"
Write-Host "Durable SQLite path: $(Join-Path $dataDir 'bridge.sqlite3'); rolling backups: $backupDir"
Write-Host "Worker config: $workerConfig; worker ID: $workerId"
Write-Host 'Add the exact HTTPS tailnet origin to each isolated MT5 terminal WebRequest allowlist. Begin with DEMO only.'
Write-Host 'Background password-logon scheduled tasks start at Windows boot and owner sign-in, including when the owner is signed out. Keep the PC powered, awake, and network-connected; update the stored Task Scheduler credentials if the Windows password changes.'
