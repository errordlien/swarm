# Tries a whole update, on a throwaway Windows machine in CI: installs the old
# build, points it at a stand-in for GitHub, and checks that it replaces itself
# with the new one and opens again.
param(
    [Parameter(Mandatory)][string]$OldMsi,
    [Parameter(Mandatory)][string]$NewMsi,
    [Parameter(Mandatory)][string]$NewVersion,
    [Parameter(Mandatory)][int]$NewBuild
)
$ErrorActionPreference = 'Stop'
if ($env:CI -ne 'true') { throw 'Only for CI: this uninstalls Swarm.' }

$root = (Resolve-Path "$PSScriptRoot/../..").Path
$work = Join-Path $env:RUNNER_TEMP 'update-test'
$logs = Join-Path $env:LOCALAPPDATA 'SwarmData\updates'
# Not the usual folder, and with a space in it.
$folder = "$env:LOCALAPPDATA\Swarm Test Folder"
New-Item -ItemType Directory -Force $work | Out-Null
Copy-Item $NewMsi "$work/swarm-windows.msi"

function Invoke-Msi([string]$Arguments) {
    $code = (Start-Process msiexec.exe -ArgumentList $Arguments -Wait -PassThru).ExitCode
    if ($code -ne 0) { throw "msiexec $Arguments failed with $code" }
}

# Signed with a key made up here, by the script the release uses.
& keytool -genkeypair -keystore "$work/test.p12" -storetype PKCS12 -storepass swarm-release -alias swarm -keyalg RSA -dname CN=Test
if ($LASTEXITCODE -ne 0) { throw 'keytool failed' }
$env:SWARM_SIGNING_KEY = [Convert]::ToBase64String([IO.File]::ReadAllBytes("$work/test.p12"))
& java "$root/.github/scripts/SignUpdate.java" "$work/swarm-windows.msi" $NewVersion $NewBuild
if ($LASTEXITCODE -ne 0) { throw 'Signing failed' }
$certificate = [Convert]::FromBase64String((Get-Content "$work/swarm-windows.msi.update" | ConvertFrom-Json).certificate)
$signer = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($certificate)).ToLower()

$server = Start-Process python -ArgumentList "-m http.server 8765 --bind 127.0.0.1 --directory `"$work`"" -PassThru -NoNewWindow
try {
    Invoke-Msi "/i `"$((Resolve-Path $OldMsi).Path)`" /qn INSTALLDIR=`"$folder`""
    $exe = "$folder\Swarm.exe"
    $cfg = "$folder\app\Swarm.cfg"
    if (-not (Test-Path $exe)) { throw "Swarm wasn't installed in $folder" }
    # Into the section that's there: the launcher lets a second [JavaOptions] replace the first.
    $options = @(
        '[JavaOptions]'
        'java-options=-Dswarm.updates=true'
        'java-options=-Dswarm.update.from=http://127.0.0.1:8765'
        "java-options=-Dswarm.update.signer=$signer"
        'java-options=-Dswarm.update.auto=true'
    )
    $lines = Get-Content $cfg | Where-Object { $_ -notlike '*-Dswarm.updates=*' }
    if ($lines -notcontains '[JavaOptions]') { throw "Unexpected Swarm.cfg:`n$($lines -join "`n")" }
    Set-Content $cfg ($lines | ForEach-Object { if ($_ -eq '[JavaOptions]') { $options } else { $_ } })
    Start-Process $exe

    # The new build doesn't look for updates itself, so what it leaves behind is the installer's
    # result, a different build in Swarm.cfg, and a running program.
    $ok = $false
    for ($i = 0; $i -lt 60 -and -not $ok; $i++) {
        Start-Sleep -Seconds 3
        $installed = (Get-Content $cfg -Raw -ErrorAction SilentlyContinue) -match "-Dswarm\.build=$NewBuild\b"
        $running = @(Get-Process Swarm -ErrorAction SilentlyContinue | Where-Object Path -eq $exe)
        $result = Get-Content "$logs\result.txt" -Raw -ErrorAction SilentlyContinue
        $ok = $installed -and $running.Count -gt 0 -and $result -eq "$NewVersion 0"
    }
    Get-Content "$logs\update.log", "$logs\install-script.log" -ErrorAction SilentlyContinue | Write-Host
    if (-not $ok) {
        Write-Host "Installed: $installed. Running: $($running.Count). Result: $result"
        Get-Content "$logs\install.log" -Tail 60 -ErrorAction SilentlyContinue | Write-Host
        throw 'Swarm did not update itself'
    }
    # Give it time to fall over.
    Start-Sleep -Seconds 5
    if (@(Get-Process Swarm -ErrorAction SilentlyContinue | Where-Object Path -eq $exe).Count -eq 0) { throw 'The new version closed again' }
    Get-Process Swarm | Where-Object Path -eq $exe | Stop-Process -Force
} finally {
    Stop-Process -Id $server.Id -Force -ErrorAction SilentlyContinue
}
Write-Host 'Swarm updated itself.'
