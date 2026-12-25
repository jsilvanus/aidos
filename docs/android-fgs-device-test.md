# Android device acceptance test

Decision: D49 (2026-11-15): the Engine host runs as a `specialUse` foreground service. This
plan is the device test that confirms or overturns it and then proves the G3 product thesis.
RFC-0118 owns the host; M21/M22/M26 own inference, indexing and the offline scenario.

Run on at least two devices: a Pixel or other near-stock Android on the newest release, and a
Samsung (One UI) because OEM battery management is the main unknown. The result is not complete
until both devices have a recorded device test.

## Executable runner

Run from the D: repository root on PowerShell:

```powershell
.\scripts\android\run-device-test.ps1 -Build -Install -Serial <serial>
```

The runner first checks that the manifest and `EngineService` still agree on `specialUse`. It
builds/installs when requested, records device and battery metadata, captures service,
notification, process and logcat evidence for every case, and writes a Markdown summary plus
machine-readable JSON. To validate the build without a connected device:

```powershell
.\scripts\android\run-device-test.ps1 -Build -PreflightOnly
```

Resume or run selected cases with `-Case 4,11,15`. Set `-OutputDir` to keep results in a specific
directory. Reviewer-entered notes and captured logcat may contain sensitive project, model or
token details, so do not commit them without redaction.

## Setup
1. Use Android SDK Platform-Tools (`adb`) and the debug APK produced by the runner.
2. Confirm the service uses `FOREGROUND_SERVICE_SPECIAL_USE` and the required subtype property;
   grant the notification permission.
3. Do not whitelist the app from battery optimisation for the first run. Repeat the key cases with
   the whitelist on and record the difference.
4. Load one small chat model (about 1 GB) so memory pressure is realistic.
5. Record the exact model ID, quantization, size, digest, prompt, output length and Engine build.

## Cases
| # | Case | Pass condition |
|---|---|---|
| 1 | Start the host, lock the screen, leave it 4 hours on battery | Notification still present; `GET /v1/models` through a connected app answers after unlock |
| 2 | Same overnight (8 hours), idle | Same; note whether Doze delayed anything |
| 3 | Start, then reboot | Host does not auto-start from the boot receiver unless the user opens the app; no crash loop |
| 4 | Kill `:native_inference` (`adb shell am kill` or LMK under load) | Main process stays alive; user is told; inference warm-restarts; no lost typing, SQLite intact |
| 5 | Memory pressure: open heavy apps until the Engine is trimmed | Host survives or restarts with state recovered; record what the OS did |
| 6 | Interrupted agent job: start a run, kill the host process | The run is reported as failed or resumable, never silently lost; no duplicate effect on retry |
| 7 | Model download of 1 GB with the screen off (`dataSync` / data-transfer job) | Completes or resumes; SHA-256 verified; no timeout kill within 6 hours |
| 8 | STT in use with the microphone type | Foreground start from the background is refused or allowed as documented; record |
| 9 | First contact from a second app (Dictator) | Pending notification once; approve; token works; revoke then 401 |
| 10 | Switch comparison: repeat 1 with `dataSync` instead of `specialUse` | Record the time at which the system stops or warns the service |
| 11 | Real native inference | A real arm64-v8a GGUF loads and produces useful output |
| 12 | Incremental streaming and cancellation | Multiple deltas arrive before completion; cancel releases native work |
| 13 | Model lifecycle | Concurrent load/unload/reload causes no duplicate load, race, or context corruption |
| 14 | Real embeddings and persistence | Non-zero vectors have the declared dimension; project/run state survives process restart |
| 15 | G3 offline scenario | Airplane mode: open a repository, get a useful answer, edit, review, and commit |

## Record
For each case: pass/fail/blocked, start and completion time, model/runtime measurements, the
`ActivityManager` and foreground-service lines from logcat, and the OEM battery setting in effect.
The runner stores raw evidence beside `results.json`; review logs before committing them. Open an
issue per failure and link it from RFC-0118's checklist item.

For cases 11–15 also record load time, TTFT, generation tok/s, peak/estimated memory, prompt/output
tokens, stop reason, repository/index size, Android version, and thermal/battery conditions. G3 is
passed only by a physical-device run with a real repository and no prebuilt index.
