# Makes this computer the business's head office again, from the owner's
# recovery kit and the latest off-site backup.
#
# Run after a normal head office installation. It replaces this computer's
# cloud keys and backup key with head office's, downloads head office's newest
# off-site backup, and restores it over this computer's database — so the
# owner's staff, products, history and branches come back as they were.
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName PresentationFramework

$installRoot = Split-Path $PSScriptRoot -Parent
$dataRoot = Join-Path $env:ProgramData 'GiftedLabs\Radiance POS'
$configPath = Join-Path $dataRoot 'config\application.properties'
$secretsRoot = Join-Path $dataRoot 'secrets'
$pgBin = Join-Path $installRoot 'postgresql\bin'
$java = Join-Path $installRoot 'runtime\bin\java.exe'
$jar = Join-Path $installRoot 'app\pos-api.jar'
$title = 'Recover head office'

function Show-Message([string]$Text, [string]$Icon = 'Information') {
    [System.Windows.MessageBox]::Show($Text, $title, 'OK', $Icon) | Out-Null
}

function Read-Property([string]$Name) {
    $line = Get-Content $configPath | Where-Object { $_ -like "$Name=*" } | Select-Object -Last 1
    if (-not $line) { throw "Configuration property $Name is missing." }
    return $line.Substring($Name.Length + 1).Replace('\=', '=').Replace('\:', ':').Replace('\\', '\')
}

function ConvertTo-PropertyValue([AllowNull()][string]$Value) {
    if ($null -eq $Value) { return '' }
    return $Value.Replace('\', '\\').Replace("`r", '').Replace("`n", '\n').Replace(':', '\:').Replace('=', '\=')
}

# Each name is replaced where it stands, or added, so nothing else the
# installation wrote — the database password above all — is touched.
function Set-Properties([hashtable]$Values) {
    $lines = [Collections.Generic.List[string]]::new()
    foreach ($line in [IO.File]::ReadAllLines($configPath)) {
        $name = ($line -split '=', 2)[0]
        if (-not $Values.ContainsKey($name)) { $lines.Add($line) }
    }
    foreach ($name in $Values.Keys) { $lines.Add("$name=$(ConvertTo-PropertyValue $Values[$name])") }
    [IO.File]::WriteAllLines($configPath, $lines, [Text.UTF8Encoding]::new($false))
}

function Read-Passphrase {
    $form = [Windows.Forms.Form]::new()
    $form.Text = $title
    $form.Size = [Drawing.Size]::new(440, 190)
    $form.StartPosition = 'CenterScreen'
    $form.FormBorderStyle = 'FixedDialog'
    $form.MaximizeBox = $false
    $form.MinimizeBox = $false
    $label = [Windows.Forms.Label]::new()
    $label.Text = 'Enter the passphrase the owner chose when the recovery kit was made.'
    $label.Location = [Drawing.Point]::new(16, 16)
    $label.Size = [Drawing.Size]::new(400, 36)
    $box = [Windows.Forms.TextBox]::new()
    $box.UseSystemPasswordChar = $true
    $box.Location = [Drawing.Point]::new(16, 58)
    $box.Size = [Drawing.Size]::new(392, 24)
    $ok = [Windows.Forms.Button]::new()
    $ok.Text = 'Continue'
    $ok.DialogResult = [Windows.Forms.DialogResult]::OK
    $ok.Location = [Drawing.Point]::new(232, 100)
    $cancel = [Windows.Forms.Button]::new()
    $cancel.Text = 'Cancel'
    $cancel.DialogResult = [Windows.Forms.DialogResult]::Cancel
    $cancel.Location = [Drawing.Point]::new(320, 100)
    $form.Controls.AddRange(@($label, $box, $ok, $cancel))
    $form.AcceptButton = $ok
    $form.CancelButton = $cancel
    if ($form.ShowDialog() -ne [Windows.Forms.DialogResult]::OK) { return $null }
    return $box.Text
}

# The recovery tool inside the installed application; see RecoverHeadOffice.java.
# Exit 3: passphrase wrong or kit damaged. Exit 4: no backup head office's key opens.
function Invoke-RecoveryTool([string]$Command, [string]$Kit, [string]$Output, [string]$Passphrase) {
    $env:RADIANCE_KIT_PASSPHRASE = $Passphrase
    # Windows PowerShell turns a redirected stderr line into a terminating
    # error while ErrorActionPreference is Stop, and the tool's refusals are
    # written to stderr. Continue here, so the exit code decides.
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $said = & $java -cp $jar '-Dloader.main=gh.giftedlabs.pos.recovery.RecoverHeadOffice' `
            org.springframework.boot.loader.launch.PropertiesLauncher $Command $Kit $Output 2>&1
        $text = (@($said) | ForEach-Object { "$_" }) -join "`n"
        return [pscustomobject]@{ Code = $LASTEXITCODE; Said = $text.Trim() }
    } finally {
        $ErrorActionPreference = $previous
        Remove-Item Env:\RADIANCE_KIT_PASSPHRASE -ErrorAction SilentlyContinue
    }
}

if (-not (Test-Path $configPath)) {
    Show-Message ("Radiance POS has not been set up on this computer yet.`n`n" +
        "Install it and finish 'Configure or repair Radiance POS' as a head office first, " +
        'then run this again.') 'Warning'
    exit 0
}

$picker = [Windows.Forms.OpenFileDialog]::new()
$picker.Title = 'Choose the head office recovery kit'
$picker.Filter = 'Radiance recovery kit (*.radiance-recovery)|*.radiance-recovery|All files (*.*)|*.*'
if ($picker.ShowDialog() -ne [Windows.Forms.DialogResult]::OK) { exit 0 }
$kit = $picker.FileName

$passphrase = Read-Passphrase
if (-not $passphrase) { exit 0 }

. (Join-Path $PSScriptRoot 'setup-temp.ps1')
$workspace = $null
$stopped = $false
try {
    $workspace = Start-RadianceSetupTemp -DataRoot $dataRoot
    $valuesFile = Join-Path $workspace.Path 'kit.values'
    $dumpFile = Join-Path $workspace.Path 'head-office.dump'

    $opened = Invoke-RecoveryTool 'open' $kit $valuesFile $passphrase
    if ($opened.Code -eq 3) { throw $opened.Said }
    if ($opened.Code -ne 0) { throw "The recovery kit could not be read.`n`n$($opened.Said)" }
    $kitValues = @{}
    foreach ($line in [IO.File]::ReadAllLines($valuesFile)) {
        $pair = $line -split '=', 2
        if ($pair.Count -eq 2) { $kitValues[$pair[0]] = $pair[1] }
    }

    $choice = [System.Windows.MessageBox]::Show(
        ("This makes this computer $($kitValues['BUSINESS_NAME'])'s head office, " +
         "$($kitValues['OUTLET_NAME']) ($($kitValues['OUTLET_CODE'])).`n`n" +
         "Everything on this computer is replaced by head office's newest cloud backup. " +
         "A safety copy of this computer's database is kept first.`n`n" +
         'Do not switch the old head office computer on again afterwards: two head offices would ' +
         "publish over each other.`n`nContinue?"),
        $title, 'YesNo', 'Warning')
    if ($choice -ne 'Yes') { exit 0 }

    $fetched = Invoke-RecoveryTool 'fetch' $kit $dumpFile $passphrase
    if ($fetched.Code -eq 4) {
        throw ("No backup in the cloud could be opened with head office's key, so there is nothing to " +
               "restore. This computer was not changed.`n`n$($fetched.Said)")
    }
    if ($fetched.Code -ne 0) { throw "The backup could not be downloaded. This computer was not changed.`n`n$($fetched.Said)" }
    $backupName = ($fetched.Said -split "`n" | Select-Object -Last 1).Trim()

    $env:PGPASSWORD = Read-Property 'spring.datasource.password'
    $backupDir = Join-Path $dataRoot 'backups'
    New-Item -ItemType Directory -Force $backupDir | Out-Null
    $safety = Join-Path $backupDir ("pre-recovery-{0}.dump" -f (Get-Date).ToUniversalTime().ToString('yyyyMMdd-HHmmss'))

    Stop-Service RadiancePos -ErrorAction Stop
    $stopped = $true
    & (Join-Path $pgBin 'pg_dump.exe') --host=127.0.0.1 --port=54329 --username=giftedlabs --dbname=pos_system --format=custom --no-password "--file=$safety"
    if ($LASTEXITCODE -ne 0) { throw 'The safety backup failed; nothing was restored.' }

    # --no-owner and --no-privileges: the backup was made by head office's own
    # database account, and this installation's has a different password and
    # may have a different name. One transaction, so a failure leaves this
    # computer's database exactly as it was.
    & (Join-Path $pgBin 'pg_restore.exe') --host=127.0.0.1 --port=54329 --username=giftedlabs --dbname=pos_system `
        --clean --if-exists --no-owner --no-privileges --single-transaction --no-password $dumpFile
    if ($LASTEXITCODE -ne 0) { throw 'pg_restore failed. The single transaction left this computer''s database unchanged.' }

    # Head office's keys from here on — and in the secret files too, so that
    # 'Configure or repair' later keeps them rather than putting this
    # computer's back.
    Set-Properties @{
        'POS_BACKUP_ENCRYPTION_KEY' = $kitValues['BACKUP_ENCRYPTION_KEY']
        'POS_SYNC_ENCRYPTION_KEY' = $kitValues['SYNC_ENCRYPTION_KEY']
        'pos.backup.offsite.endpoint' = $kitValues['OFFSITE_ENDPOINT']
        'pos.backup.offsite.bucket' = $kitValues['OFFSITE_BUCKET']
        'pos.backup.offsite.access-key-id' = $kitValues['OFFSITE_ACCESS_KEY_ID']
        'pos.backup.offsite.secret-access-key' = $kitValues['OFFSITE_SECRET_ACCESS_KEY']
        'pos.backup.offsite.region' = $kitValues['OFFSITE_REGION']
        'pos.backup.offsite.prefix' = $kitValues['OFFSITE_PREFIX']
        'pos.deployment.outlet-code' = $kitValues['OUTLET_CODE']
        'pos.deployment.terminal-code' = $kitValues['TERMINAL_CODE']
        'pos.bootstrap.enabled' = 'false'
    }
    New-Item -ItemType Directory -Force $secretsRoot | Out-Null
    [IO.File]::WriteAllText((Join-Path $secretsRoot 'backup-encryption.secret'), $kitValues['BACKUP_ENCRYPTION_KEY'], [Text.UTF8Encoding]::new($false))
    [IO.File]::WriteAllText((Join-Path $secretsRoot 'sync-encryption.secret'), $kitValues['SYNC_ENCRYPTION_KEY'], [Text.UTF8Encoding]::new($false))

    $statePath = Join-Path $dataRoot 'install-state.json'
    $state = [ordered]@{
        configuredAt = (Get-Date).ToUniversalTime().ToString('o')
        setupMode = 'business'
        outletCode = $kitValues['OUTLET_CODE']
        terminalCode = $kitValues['TERMINAL_CODE']
        databasePort = 54329
        offsiteBackupConfigured = $true
        recoveredFrom = $backupName
    }
    $state | ConvertTo-Json | Set-Content $statePath -Encoding UTF8

    Start-Service RadiancePos
    $stopped = $false
    $healthy = $false
    for ($attempt = 0; $attempt -lt 90; $attempt++) {
        try {
            if ((Invoke-RestMethod 'http://127.0.0.1:8080/actuator/health' -TimeoutSec 2).status -eq 'UP') { $healthy = $true; break }
        } catch { }
        Start-Sleep 2
    }
    if (-not $healthy) { throw 'The backup was restored, but Radiance POS did not start. Run Diagnostics before trading.' }

    Show-Message ("This computer is head office again, restored from $backupName.`n`n" +
        "Sign in with the owner's usual username and password. Branches carry on syncing with it.`n`n" +
        "Safety copy of what was here before: $safety`n`n" +
        'Put the recovery kit back somewhere safe and offline.')
} catch {
    if ($stopped) { Start-Service RadiancePos -ErrorAction SilentlyContinue }
    Show-Message $_.Exception.Message 'Error'
    exit 64
} finally {
    Remove-Item Env:\PGPASSWORD -ErrorAction SilentlyContinue
    if ($workspace) { Stop-RadianceSetupTemp $workspace }
}
