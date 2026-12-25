param(
    [string]$Serial,
    [string]$ApkPath,
    [string]$OutputDir,
    [int[]]$Case,
    [switch]$Build,
    [switch]$Install,
    [switch]$PreflightOnly
)

$ErrorActionPreference = "Stop"
$Package = "fi.italeino.aidos.engine"
$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$EngineRoot = Join-Path $RepoRoot "engine"
$ManifestPath = Join-Path $RepoRoot "engine\androidapp\src\androidMain\AndroidManifest.xml"
$ServicePath = Join-Path $RepoRoot "engine\androidapp\src\androidMain\kotlin\fi\italeino\aidos\engine\EngineService.kt"

$Cases = @(
    @{ Id = 1; Name = "Four-hour battery run"; Instructions = "Start the Engine from Home, lock the screen, and leave it for 4 hours on battery without battery optimisation." ; Pass = "Notification remains and /v1/models responds after unlock." },
    @{ Id = 2; Name = "Eight-hour Doze run"; Instructions = "Repeat with the screen locked overnight for 8 hours."; Pass = "The notification remains and /v1/models responds; record any Doze delay." },
    @{ Id = 3; Name = "Reboot behaviour"; Instructions = "Start the Engine, reboot the device, and do not open the app."; Pass = "The app does not auto-start from a boot receiver and does not enter a crash loop." },
    @{ Id = 4; Name = "Native process loss"; Instructions = "Load a model, then allow the runner to kill the native_inference process or apply memory pressure equivalent to real LMK."; Pass = "The main process survives, the user is told, inference restarts, and SQLite is intact." },
    @{ Id = 5; Name = "Memory pressure"; Instructions = "Open heavy apps until the OS trims the Engine or confirms that it remains resident."; Pass = "State recovers or remains intact, with the OS action recorded." },
    @{ Id = 6; Name = "Interrupted agent job"; Instructions = "Start an agent Run, then allow the runner to force-stop the app."; Pass = "The Run is resumable or explicitly failed; retry creates no duplicate effect." },
    @{ Id = 7; Name = "Background model download"; Instructions = "Start a roughly 1 GB model download, lock the screen, and wait up to 6 hours."; Pass = "Download completes or resumes and its SHA-256 digest is verified." },
    @{ Id = 8; Name = "STT foreground transition"; Instructions = "Exercise STT while the app is foregrounded and from its background transition path."; Pass = "Foreground start is allowed or refused exactly as documented." },
    @{ Id = 9; Name = "Second-app handshake"; Instructions = "Contact the Engine from another app, approve once, use the token, then revoke it."; Pass = "One pending approval appears, the token works, and revocation causes 401." },
    @{ Id = 10; Name = "dataSync comparison"; Instructions = "Use an intentionally rebuilt dataSync variant and repeat case 1."; Pass = "The stopping time or system warning is captured for comparison with specialUse." },
    @{ Id = 11; Name = "Real native inference"; Instructions = "Install a real GGUF and run a non-empty prompt from the diagnostic tester."; Pass = "Native loading and useful generated output succeed on arm64-v8a." },
    @{ Id = 12; Name = "Incremental streaming and cancellation"; Instructions = "Observe multiple token deltas, then cancel generation through the UI."; Pass = "Deltas arrive before completion and cancellation releases native work." },
    @{ Id = 13; Name = "Model lifecycle"; Instructions = "Load, unload, reload, and request one model concurrently from two clients."; Pass = "No duplicate load, disposal race, or shared-context corruption occurs." },
    @{ Id = 14; Name = "Real embeddings and persistence"; Instructions = "Index a real repository, close the Engine process, and restart it."; Pass = "Non-zero vectors have the declared dimension and project/run state survives." },
    @{ Id = 15; Name = "G3 offline scenario"; Instructions = "Enable airplane mode, open a real repository, ask a useful question, edit, review, and commit."; Pass = "The result is usable without network, with measurements and limitations recorded." }
)

function Assert-Preflight {
    $manifest = Get-Content -Raw $ManifestPath
    $service = Get-Content -Raw $ServicePath
    if ($manifest -notmatch 'FOREGROUND_SERVICE_SPECIAL_USE') {
        throw "Manifest is missing FOREGROUND_SERVICE_SPECIAL_USE."
    }
    if ($manifest -notmatch 'foregroundServiceType="specialUse"') {
        throw "EngineService is not declared as a specialUse foreground service."
    }
    if ($manifest -notmatch 'PROPERTY_SPECIAL_USE_FGS_SUBTYPE') {
        throw "Manifest is missing the required specialUse subtype property."
    }
    if ($service -notmatch 'FOREGROUND_SERVICE_TYPE_SPECIAL_USE') {
        throw "EngineService does not start with FOREGROUND_SERVICE_TYPE_SPECIAL_USE."
    }
    Write-Host "Preflight: specialUse declaration and runtime wiring agree."
}

function Resolve-Adb {
    $command = Get-Command adb.exe -ErrorAction SilentlyContinue
    if ($command) { return $command.Source }
    $candidates = @(
        $(if ($env:ANDROID_SDK_ROOT) { Join-Path $env:ANDROID_SDK_ROOT "platform-tools\adb.exe" }),
        $(if ($env:ANDROID_HOME) { Join-Path $env:ANDROID_HOME "platform-tools\adb.exe" }),
        $(Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe")
    )
    $candidate = $candidates | Where-Object { $_ -and (Test-Path $_) } | Select-Object -First 1
    if (-not $candidate) {
        throw "adb.exe was not found. Install Android SDK Platform-Tools or set ANDROID_SDK_ROOT."
    }
    return $candidate
}

# A simple function reading $args, on purpose. Declaring a [Parameter()] would make it an advanced
# function, whose common parameters swallow adb's own flags: "logcat -d -v" arrives as -Debug and
# -Verbose, so adb gets a plain "logcat" and never returns, and "monkey -p" / "ps -A" fail to bind.
function Invoke-Adb {
    # Windows PowerShell 5.1 turns redirected native stderr into a terminating error under "Stop",
    # and adb and monkey write progress to stderr. The exit code decides instead.
    $ErrorActionPreference = "Continue"
    $output = & $script:Adb -s $Serial @args 2>&1 | ForEach-Object { "$_" }
    if ($LASTEXITCODE -ne 0) {
        throw "adb $($args -join ' ') failed: $($output -join [Environment]::NewLine)"
    }
    return $output
}

function Read-Result {
    do {
        $value = (Read-Host "Result [pass/fail/blocked]").Trim().ToLowerInvariant()
    } while (@("pass", "fail", "blocked") -notcontains $value)
    return $value
}

function Capture-Snapshot {
    param([string]$CaseOutput, [int]$CaseId)
    Invoke-Adb shell dumpsys activity services $Package | Out-File (Join-Path $CaseOutput "services.txt")
    Invoke-Adb shell dumpsys notification | Out-File (Join-Path $CaseOutput "notifications.txt")
    Invoke-Adb shell dumpsys battery | Out-File (Join-Path $CaseOutput "battery.txt")
    Invoke-Adb logcat -d -v threadtime | Out-File (Join-Path $CaseOutput "logcat.txt")
    $processes = @(Invoke-Adb shell ps -A | Select-String -Pattern $Package | ForEach-Object { $_.Line.Trim() })
    $processes | Out-File (Join-Path $CaseOutput "processes.txt")
    return [ordered]@{
        processList = @($processes)
        servicePresent = [bool](Invoke-Adb shell dumpsys activity services $Package | Select-String -Pattern "EngineService" -Quiet)
        capturedAt = (Get-Date).ToString("o")
    }
}

Assert-Preflight

if ($Build) {
    Push-Location $EngineRoot
    try {
        & .\gradlew.bat :androidapp:assembleDebug
        if ($LASTEXITCODE -ne 0) { throw "Android debug build failed." }
    } finally {
        Pop-Location
    }
}

if ($PreflightOnly) {
    exit 0
}

$script:Adb = Resolve-Adb
$devices = @(& $script:Adb devices | Select-String 'device$' | ForEach-Object { ($_ -split "\s+")[0] })
if (-not $Serial) {
    if ($devices.Count -ne 1) {
        throw "Pass -Serial when zero or multiple devices are connected. Connected: $($devices -join ', ')"
    }
    $Serial = $devices[0]
}
if ($devices -notcontains $Serial) {
    throw "Serial '$Serial' is not connected."
}

if (-not $ApkPath) {
    $ApkPath = Join-Path $EngineRoot "androidapp\build\outputs\apk\debug\androidapp-debug.apk"
}
if ($Install) {
    if (-not (Test-Path $ApkPath)) { throw "APK not found: $ApkPath" }
    Invoke-Adb install -r -g $ApkPath | Out-Host
}

if (-not $OutputDir) {
    $stamp = Get-Date -Format "yyyyMMdd-HHmmss"
    $safeSerial = $Serial -replace '[^A-Za-z0-9._-]', '_'
    $OutputDir = Join-Path $RepoRoot "docs\device-test-results\$stamp-$safeSerial"
}
New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null

$device = [ordered]@{
    serial = $Serial
    model = (Invoke-Adb shell getprop ro.product.model | Out-String).Trim()
    manufacturer = (Invoke-Adb shell getprop ro.product.manufacturer | Out-String).Trim()
    android = (Invoke-Adb shell getprop ro.build.version.release | Out-String).Trim()
    sdk = (Invoke-Adb shell getprop ro.build.version.sdk | Out-String).Trim()
    build = (Invoke-Adb shell getprop ro.build.fingerprint | Out-String).Trim()
    battery = @(Invoke-Adb shell dumpsys battery)
    recordedAt = (Get-Date).ToString("o")
}
$device | ConvertTo-Json -Depth 5 | Set-Content (Join-Path $OutputDir "device.json")

$selectedCases = if ($Case -and $Case.Count -gt 0) {
    $Case | ForEach-Object { $id = $_; $Cases | Where-Object Id -eq $id }
} else {
    $Cases
}
if (-not $selectedCases -or ($Case -and @($selectedCases).Count -ne @($Case).Count)) {
    throw "Unknown case number. Valid cases are 1 through 15."
}

$results = @()
Invoke-Adb shell monkey -p $Package -c android.intent.category.LAUNCHER 1 | Out-Host
foreach ($item in $selectedCases) {
    Write-Host "`n=== Case $($item.Id): $($item.Name) ===" -ForegroundColor Cyan
    Write-Host $item.Instructions
    Write-Host "Pass condition: $($item.Pass)"
    $caseOutput = Join-Path $OutputDir ("case-{0:D2}" -f $item.Id)
    New-Item -ItemType Directory -Force -Path $caseOutput | Out-Null
    Invoke-Adb logcat -c
    $startedAt = Get-Date

    if ($item.Id -eq 4 -and (Read-Host "Kill the native_inference process now? [y/N]") -eq "y") {
        # "am kill" spares a process with a foreground service, so it would not test anything here.
        # run-as works because this is the debug build.
        Invoke-Adb shell "run-as $Package kill -9 `$(pidof ${Package}:native_inference)" | Out-Host
    }
    if ($item.Id -eq 6 -and (Read-Host "Force-stop the app now? [y/N]") -eq "y") {
        Invoke-Adb shell am force-stop $Package | Out-Host
    }
    if ($item.Id -eq 3 -and (Read-Host "Reboot the device now? [y/N]") -eq "y") {
        & $script:Adb -s $Serial reboot
        Write-Host "Waiting for device to return after reboot..."
        & $script:Adb -s $Serial wait-for-device
    }

    Read-Host "Perform the case, then press Enter to capture evidence" | Out-Null
    $snapshot = Capture-Snapshot $caseOutput $item.Id
    $result = [ordered]@{
        case = $item.Id
        name = $item.Name
        result = Read-Result
        notes = Read-Host "Notes (model, timings, limitations, battery/OEM state)"
        startedAt = $startedAt.ToString("o")
        completedAt = (Get-Date).ToString("o")
        evidence = $snapshot
    }
    $result | ConvertTo-Json -Depth 8 | Set-Content (Join-Path $caseOutput "result.json")
    $results += $result
}

$results | ConvertTo-Json -Depth 8 | Set-Content (Join-Path $OutputDir "results.json")
$summary = @(
    "# Android device acceptance results",
    "",
    "Device: $($device.manufacturer) $($device.model), Android $($device.android) (SDK $($device.sdk))",
    "Serial: ``$Serial``",
    "Build: ``$($device.build)``",
    "Recorded: $($device.recordedAt)",
    "",
    "| Case | Name | Result | Notes |",
    "|---:|---|---|---|"
)
$results | ForEach-Object {
    $summary += "| $($_.case) | $($_.name) | $($_.result) | $($_.notes -replace '\|', '\|') |"
}
$summary | Set-Content (Join-Path $OutputDir "README.md")

Write-Host "`nEvidence written to $OutputDir" -ForegroundColor Green
