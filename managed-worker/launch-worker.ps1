$ErrorActionPreference = "Stop"
function TomlString([string]$v) { '"' + $v.Replace('\','\\').Replace('"','\"') + '"' }
function HttpStatus($e) { try { return [int]$e.Exception.Response.StatusCode } catch { return 0 } }
function Hidden([string]$label) {
    $s=Read-Host $label -AsSecureString
    $p=[Runtime.InteropServices.Marshal]::SecureStringToBSTR($s)
    try { [Runtime.InteropServices.Marshal]::PtrToStringBSTR($p) }
    finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($p); $s.Dispose() }
}
function SaveCredential([string]$path,[string]$id,[string]$token) {
    $json=@{worker_id=$id;worker_token=$token}|ConvertTo-Json -Compress
    $secure=ConvertTo-SecureString $json -AsPlainText -Force
    $cipher=ConvertFrom-SecureString $secure
    $tmp="$path.$([guid]::NewGuid().ToString('N')).tmp"
    try {
        [IO.File]::WriteAllText($tmp,$cipher,[Text.UTF8Encoding]::new($false))
        $check=ConvertTo-SecureString ([IO.File]::ReadAllText($tmp))
        $ptr=[Runtime.InteropServices.Marshal]::SecureStringToBSTR($check)
        try {
            $decoded=[Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr)|ConvertFrom-Json
        } finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr);$check.Dispose() }
        if($decoded.worker_id -ne $id -or $decoded.worker_token -ne $token){throw "DPAPI credential verification failed."}
        Move-Item -LiteralPath $tmp -Destination $path -Force
    } catch { Remove-Item $tmp -Force -ErrorAction SilentlyContinue;throw }
    finally { $secure.Dispose();$json=$null;$cipher=$null }
}

$workerPath=Join-Path $PSScriptRoot "worker.py"
$journalPath=Join-Path $PSScriptRoot "mt5_journal.py"
$eaPath=Join-Path $PSScriptRoot "DestinedFXTraderEA.mq5"
if(-not(Test-Path $eaPath -PathType Leaf)){$eaPath=Join-Path (Split-Path $PSScriptRoot -Parent) "mt5-ea\DestinedFXTraderEA.mq5"}
if(-not(Test-Path $workerPath -PathType Leaf) -or -not(Test-Path $journalPath -PathType Leaf) -or -not(Test-Path $eaPath -PathType Leaf)){throw "Worker kit missing worker.py, mt5_journal.py or the EA source."}
$py=Get-Command py.exe -ErrorAction SilentlyContinue
if(-not $py){throw "Install Python 3.11+ first."}
& $py.Source -3 -c "import sys;raise SystemExit(0 if sys.version_info >= (3,11) else 1)"
if($LASTEXITCODE -ne 0){throw "Python 3.11+ is required."}

# Render is only the discovery/support origin. The Main URL is discovered and health-verified; no URL prompt exists.
$supportBase=([string]$env:DESTINEDFX_RENDER_SUPPORT_URL).Trim().TrimEnd('/')
if([string]::IsNullOrWhiteSpace($supportBase)){$supportBase="https://destinedfx-managed-bridge.onrender.com"}
try{$supportUri=[uri]::new($supportBase,[UriKind]::Absolute)}catch{throw "Built-in Render Support origin is invalid."}
if($supportUri.Scheme -ne "https" -or -not $supportUri.Host -or $supportUri.UserInfo -or $supportUri.Query -or $supportUri.Fragment -or $supportUri.AbsolutePath -notin @("","/")){throw "Render Support must be a bare HTTPS origin."}
$supportBase="$($supportUri.Scheme)://$($supportUri.Authority)"
try{$supportHealth=Invoke-RestMethod -Uri "$supportBase/health/config" -TimeoutSec 15}catch{throw "Render Support health/config is unavailable."}
if($supportHealth.bridge_role -ne "SUPPORT" -or $supportHealth.live_execution_enabled -ne $false){throw "Render must be configured as SUPPORT with LIVE_EXECUTION_ENABLED=false."}
try{$discovery=Invoke-RestMethod -Uri "$supportBase/bridge/discovery" -TimeoutSec 15}catch{throw "Render Support discovery is unavailable."}
if($discovery.status -ne "ONLINE" -or [string]::IsNullOrWhiteSpace([string]$discovery.main_bridge_url) -or [string]::IsNullOrWhiteSpace([string]$discovery.codespace_name)){
    throw "Codespaces Main is offline. Auto-wake is in progress; worker enrollment is paused."
}
$mainUri=[uri]::new([string]$discovery.main_bridge_url,[UriKind]::Absolute)
$expectedHost=("$($discovery.codespace_name)-8000.")
if($mainUri.Scheme -ne "https" -or $mainUri.UserInfo -or $mainUri.Query -or $mainUri.Fragment -or $mainUri.AbsolutePath -notin @("","/") -or -not $mainUri.Host.StartsWith($expectedHost,[StringComparison]::OrdinalIgnoreCase) -or $mainUri.Host -notmatch '\.app\.github\.dev$|\.preview\.app\.github\.dev$|\.githubpreview\.dev

$brand=(Read-Host "MT5 broker brand (FBS, EXNESS, HFM, DERIV)").Trim().ToUpperInvariant()
if($brand -notin @("FBS","EXNESS","HFM","DERIV")){throw "Unsupported broker brand."}
$install=(Read-Host "Genuine $brand MT5 installation folder").Trim().Trim('"')
$terminal=Join-Path $install "terminal64.exe"
$metaeditor=Join-Path $install "metaeditor64.exe"
if(-not(Test-Path $terminal -PathType Leaf) -or -not(Test-Path $metaeditor -PathType Leaf)){throw "terminal64.exe and metaeditor64.exe are required."}

$state=Join-Path $env:LOCALAPPDATA "DestinedFX\RenderWorker"
New-Item -ItemType Directory -Force -Path $state|Out-Null
$credentialFile=Join-Path $state "worker-credential.dpapi"
$idFile=Join-Path $state "worker-id.txt"
$config=Join-Path $PSScriptRoot "worker.toml"
if(Test-Path $idFile){$workerId=[IO.File]::ReadAllText($idFile).Trim();Write-Host "Reusing saved worker identity $workerId"}else{
    $workerId=(Read-Host "Stable worker ID (letters/digits/_/-)").Trim()
    if($workerId -notmatch '^[A-Za-z0-9_-]{1,128}$'){throw "Invalid worker ID."}
    [IO.File]::WriteAllText($idFile,$workerId,[Text.UTF8Encoding]::new($false))
}
$dataDefault=Join-Path $env:LOCALAPPDATA "DestinedFX\accounts"
$dataRoot=Read-Host "Private terminal data folder [$dataDefault]"
if([string]::IsNullOrWhiteSpace($dataRoot)){$dataRoot=$dataDefault}
$dataRoot=[IO.Path]::GetFullPath($dataRoot.Trim().Trim('"'))
New-Item -ItemType Directory -Force -Path $dataRoot|Out-Null

$workerToken=""
if(Test-Path $credentialFile){
    try{
        $savedSecure=ConvertTo-SecureString ([IO.File]::ReadAllText($credentialFile))
        $ptr=[Runtime.InteropServices.Marshal]::SecureStringToBSTR($savedSecure)
        try{$saved=[Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr)|ConvertFrom-Json}
        finally{[Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr);$savedSecure.Dispose()}
        if($saved.worker_id -ne $workerId){throw "Saved worker ID differs; preserve the DPAPI file and recover deliberately."}
        try{
            $identity=Invoke-RestMethod -Uri "$base/v1/worker/identity" -Headers @{Authorization="Bearer $($saved.worker_token)"} -TimeoutSec 12
            $now=[DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
            if($identity.worker_id -eq $workerId -and $identity.status -eq "ACTIVE" -and [double]$identity.expires_at -gt ($now+21600)){$workerToken=[string]$saved.worker_token}
        }catch{}
    }catch{throw "Could not read saved DPAPI worker credential. Do not delete it; recover using the same Windows user."}
}
if(-not $workerToken){
    $bootstrap=Hidden "Codespaces Main WORKER_BOOTSTRAP_TOKEN (hidden; used only to issue this named worker credential)"
    if($bootstrap.Length -lt 32 -or $bootstrap.Length -gt 512){throw "Invalid Render worker bootstrap token."}
    $operatorHeaders=@{Authorization="Bearer $bootstrap";Accept="application/json"}
    $known=$null
    try{$known=Invoke-RestMethod -Uri "$base/v1/operator/workers/$workerId" -Headers $operatorHeaders -TimeoutSec 12}catch{
        if((HttpStatus $_) -ne 404){$bootstrap=$null;throw "Worker registry access failed; bootstrap token may be wrong."}
    }
    if($known -and $known.status -eq "REVOKED"){$bootstrap=$null;throw "Worker identity is revoked. Use a new stable ID or operator recovery."}
    if($known){
        $issued=Invoke-RestMethod -Method Post -Uri "$base/v1/operator/workers/$workerId/rotate" -Headers $operatorHeaders -ContentType "application/json" -Body '{"expires_in_seconds":7776000}' -TimeoutSec 12
    }else{
        $body=@{worker_id=$workerId;expires_in_seconds=7776000}|ConvertTo-Json -Compress
        $issued=Invoke-RestMethod -Method Post -Uri "$base/v1/operator/workers" -Headers $operatorHeaders -ContentType "application/json" -Body $body -TimeoutSec 12
    }
    $bootstrap=$null
    if(-not $issued.credential -or $issued.worker_id -ne $workerId){throw "Render did not issue a named worker credential."}
    $workerToken=[string]$issued.credential
    SaveCredential $credentialFile $workerId $workerToken
    $verify=Invoke-RestMethod -Uri "$base/v1/worker/identity" -Headers @{Authorization="Bearer $workerToken"} -TimeoutSec 12
    if($verify.worker_id -ne $workerId -or $verify.status -ne "ACTIVE"){throw "Named worker identity handshake failed."}
}

$toml=@"
control_plane_url = $(TomlString $supportBase)
support_discovery_url = $(TomlString $supportBase)
data_root = $(TomlString $dataRoot)
single_broker_brand = $(TomlString $brand)
max_terminals = 1
mt5_install = $(TomlString $install)
terminal_exe = $(TomlString $terminal)
metaeditor_exe = $(TomlString $metaeditor)
ea_source = $(TomlString $eaPath)
compiled_ea = ""
symbol = "EURUSD"
poll_seconds = 5
auth_timeout_seconds = 300
max_restart_retries = 3
restart_backoff_seconds = 30
"@
[IO.File]::WriteAllText($config,$toml,[Text.UTF8Encoding]::new($false))
Write-Host "Codespaces Main worker identity verified. Token is DPAPI-protected; no Bridge URL is stored in worker.toml."
Write-Host "The EA connects through the fixed local adapter at http://127.0.0.1:8000; it never stores a public URL."
Write-Host "Start with a broker DEMO account. Android submits the broker login; the worker provisions the terminal; the EA reports the actual balance."
Write-Host "Starting worker; it automatically rediscovers Codespaces Main every poll."

$env:DESTINEDFX_WORKER_TOKEN=$workerToken
$env:DESTINEDFX_WORKER_ID=$workerId
try{
    Write-Host "Codespaces Main-connected worker is running. Keep this window open; Ctrl+C stops it."
    & $py.Source -3 $workerPath --config $config
    if($LASTEXITCODE -ne 0){throw "Worker exited with code $LASTEXITCODE."}
}finally{
    Remove-Item Env:DESTINEDFX_WORKER_TOKEN -ErrorAction SilentlyContinue
    Remove-Item Env:DESTINEDFX_WORKER_ID -ErrorAction SilentlyContinue
    $workerToken=$null
}
){
    throw "Render returned an invalid Codespaces Main URL."
}
$base="$($mainUri.Scheme)://$($mainUri.Authority)"
try{$health=Invoke-RestMethod -Uri "$base/health/config" -TimeoutSec 15}catch{throw "Codespaces Main /health/config unavailable."}
if($health.bridge_role -ne "MAIN" -or $health.live_execution_configured -ne $true -or $health.automatic_pairing_ready -ne $true -or $health.worker_bootstrap_configured -ne $true -or $health.management_identity_configured -ne $true){
    throw ("Codespaces Main is not ready. Pairing blockers: "+(@($health.automatic_pairing_blockers) -join ", "))
}

$brand=(Read-Host "MT5 broker brand (FBS, EXNESS, HFM, DERIV)").Trim().ToUpperInvariant()
if($brand -notin @("FBS","EXNESS","HFM","DERIV")){throw "Unsupported broker brand."}
$install=(Read-Host "Genuine $brand MT5 installation folder").Trim().Trim('"')
$terminal=Join-Path $install "terminal64.exe"
$metaeditor=Join-Path $install "metaeditor64.exe"
if(-not(Test-Path $terminal -PathType Leaf) -or -not(Test-Path $metaeditor -PathType Leaf)){throw "terminal64.exe and metaeditor64.exe are required."}

$state=Join-Path $env:LOCALAPPDATA "DestinedFX\RenderWorker"
New-Item -ItemType Directory -Force -Path $state|Out-Null
$credentialFile=Join-Path $state "worker-credential.dpapi"
$idFile=Join-Path $state "worker-id.txt"
$config=Join-Path $PSScriptRoot "worker.toml"
if(Test-Path $idFile){$workerId=[IO.File]::ReadAllText($idFile).Trim();Write-Host "Reusing saved worker identity $workerId"}else{
    $workerId=(Read-Host "Stable worker ID (letters/digits/_/-)").Trim()
    if($workerId -notmatch '^[A-Za-z0-9_-]{1,128}$'){throw "Invalid worker ID."}
    [IO.File]::WriteAllText($idFile,$workerId,[Text.UTF8Encoding]::new($false))
}
$dataDefault=Join-Path $env:LOCALAPPDATA "DestinedFX\accounts"
$dataRoot=Read-Host "Private terminal data folder [$dataDefault]"
if([string]::IsNullOrWhiteSpace($dataRoot)){$dataRoot=$dataDefault}
$dataRoot=[IO.Path]::GetFullPath($dataRoot.Trim().Trim('"'))
New-Item -ItemType Directory -Force -Path $dataRoot|Out-Null

$workerToken=""
if(Test-Path $credentialFile){
    try{
        $savedSecure=ConvertTo-SecureString ([IO.File]::ReadAllText($credentialFile))
        $ptr=[Runtime.InteropServices.Marshal]::SecureStringToBSTR($savedSecure)
        try{$saved=[Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr)|ConvertFrom-Json}
        finally{[Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr);$savedSecure.Dispose()}
        if($saved.worker_id -ne $workerId){throw "Saved worker ID differs; preserve the DPAPI file and recover deliberately."}
        try{
            $identity=Invoke-RestMethod -Uri "$base/v1/worker/identity" -Headers @{Authorization="Bearer $($saved.worker_token)"} -TimeoutSec 12
            $now=[DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
            if($identity.worker_id -eq $workerId -and $identity.status -eq "ACTIVE" -and [double]$identity.expires_at -gt ($now+21600)){$workerToken=[string]$saved.worker_token}
        }catch{}
    }catch{throw "Could not read saved DPAPI worker credential. Do not delete it; recover using the same Windows user."}
}
if(-not $workerToken){
    $bootstrap=Hidden "Codespaces Main WORKER_BOOTSTRAP_TOKEN (hidden; used only to issue this named worker credential)"
    if($bootstrap.Length -lt 32 -or $bootstrap.Length -gt 512){throw "Invalid Render worker bootstrap token."}
    $operatorHeaders=@{Authorization="Bearer $bootstrap";Accept="application/json"}
    $known=$null
    try{$known=Invoke-RestMethod -Uri "$base/v1/operator/workers/$workerId" -Headers $operatorHeaders -TimeoutSec 12}catch{
        if((HttpStatus $_) -ne 404){$bootstrap=$null;throw "Worker registry access failed; bootstrap token may be wrong."}
    }
    if($known -and $known.status -eq "REVOKED"){$bootstrap=$null;throw "Worker identity is revoked. Use a new stable ID or operator recovery."}
    if($known){
        $issued=Invoke-RestMethod -Method Post -Uri "$base/v1/operator/workers/$workerId/rotate" -Headers $operatorHeaders -ContentType "application/json" -Body '{"expires_in_seconds":7776000}' -TimeoutSec 12
    }else{
        $body=@{worker_id=$workerId;expires_in_seconds=7776000}|ConvertTo-Json -Compress
        $issued=Invoke-RestMethod -Method Post -Uri "$base/v1/operator/workers" -Headers $operatorHeaders -ContentType "application/json" -Body $body -TimeoutSec 12
    }
    $bootstrap=$null
    if(-not $issued.credential -or $issued.worker_id -ne $workerId){throw "Render did not issue a named worker credential."}
    $workerToken=[string]$issued.credential
    SaveCredential $credentialFile $workerId $workerToken
    $verify=Invoke-RestMethod -Uri "$base/v1/worker/identity" -Headers @{Authorization="Bearer $workerToken"} -TimeoutSec 12
    if($verify.worker_id -ne $workerId -or $verify.status -ne "ACTIVE"){throw "Named worker identity handshake failed."}
}

$toml=@"
control_plane_url = $(TomlString $supportBase)
support_discovery_url = $(TomlString $supportBase)
data_root = $(TomlString $dataRoot)
single_broker_brand = $(TomlString $brand)
max_terminals = 1
mt5_install = $(TomlString $install)
terminal_exe = $(TomlString $terminal)
metaeditor_exe = $(TomlString $metaeditor)
ea_source = $(TomlString $eaPath)
compiled_ea = ""
symbol = "EURUSD"
poll_seconds = 5
auth_timeout_seconds = 300
max_restart_retries = 3
restart_backoff_seconds = 30
"@
[IO.File]::WriteAllText($config,$toml,[Text.UTF8Encoding]::new($false))
Write-Host "Render worker identity verified. Worker token is DPAPI-protected and is not stored in worker.toml."
Write-Host "Add this origin to MT5 Tools > Options > Expert Advisors > Allow WebRequest for listed URL: $base"
Write-Host "Start with a broker DEMO account. Android submits the broker login; the worker provisions the terminal; the EA reports the actual balance."
if((Read-Host "Type START WORKER to connect this PC to the Render Bridge") -cne "START WORKER"){exit 0}

$env:DESTINEDFX_WORKER_TOKEN=$workerToken
$env:DESTINEDFX_WORKER_ID=$workerId
try{
    Write-Host "Render-connected worker is running. Keep this window open; Ctrl+C stops it."
    & $py.Source -3 $workerPath --config $config
    if($LASTEXITCODE -ne 0){throw "Worker exited with code $LASTEXITCODE."}
}finally{
    Remove-Item Env:DESTINEDFX_WORKER_TOKEN -ErrorAction SilentlyContinue
    Remove-Item Env:DESTINEDFX_WORKER_ID -ErrorAction SilentlyContinue
    $workerToken=$null
}
