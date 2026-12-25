# Runs the device-test runner against a fake adb, so a broken adb call is found here and not after a
# four-hour battery case. Linux or Windows PowerShell 7: pwsh scripts/android/test/run-device-test.Tests.ps1
$ErrorActionPreference = "Stop"
$runner = Join-Path $PSScriptRoot "../run-device-test.ps1"
$work = Join-Path ([IO.Path]::GetTempPath()) "aidos-runner-$([Guid]::NewGuid())"
New-Item -ItemType Directory -Path $work | Out-Null
$log = Join-Path $work "calls.log"
$global:FakeAdbLog = $log
$global:FakeAnswers = [Collections.Generic.Queue[string]]::new([string[]]@("y", "", "pass", "note | one", "", "fail", "two"))

# Functions win over executables in command lookup, and the runner starts adb by the path it finds.
$fake = Join-Path $work "adb.ps1"
@'
Add-Content $global:FakeAdbLog ($args -join " ")
$global:LASTEXITCODE = 0
if ($args[0] -eq "devices") { "List of devices attached"; "SER1`tdevice"; return }
if ($args -contains "logcat" -and $args -notcontains "-d" -and $args -notcontains "-c") { throw "adb logcat without -d never returns" }
"EngineService fi.italeino.aidos.engine"
'@ | Set-Content $fake
function global:Get-Command { [pscustomobject]@{ Source = $fake } }
function global:Read-Host { $global:FakeAnswers.Dequeue() }

try {
    & $runner -Case 4, 11 -OutputDir (Join-Path $work "out") | Out-Null
    $calls = Get-Content $log
    foreach ($expected in @(
            "-s SER1 logcat -d -v threadtime",
            "-s SER1 shell ps -A",
            "-s SER1 shell monkey -p fi.italeino.aidos.engine -c android.intent.category.LAUNCHER 1",
            '-s SER1 shell run-as fi.italeino.aidos.engine kill -9 $(pidof fi.italeino.aidos.engine:native_inference)')) {
        if ($calls -notcontains $expected) { throw "adb was never called as: $expected`nCalls:`n$($calls -join "`n")" }
    }
    $results = Get-Content -Raw (Join-Path $work "out/results.json") | ConvertFrom-Json
    if (($results.result -join ",") -ne "pass,fail") { throw "Wrong results recorded: $($results.result)" }
    Write-Host "run-device-test runner: ok"
} finally {
    Remove-Item function:global:Get-Command, function:global:Read-Host
    Remove-Item -Recurse -Force $work
}
