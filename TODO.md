# TODO: work orders for coding agents

Written 2026-12-25 from the code on `main`, not from status lines. This is the queue a coding agent
(GitHub Copilot or any other) works from. It covers this repository, Dictator and the sibling
repositories.

[`PIPELINE.md`](PIPELINE.md) stays the roadmap: what the MVP is and why the order is what it is. This
file turns its next stretch into tasks that can each be done in one pull request. If the two disagree,
PIPELINE.md wins and this file is the bug.

## Where the project really is

The MVP sentence is: open a real Git repository on a mid-range Android phone, in airplane mode, ask
about the code, get a useful answer, make an edit, review the diff, commit.

Until now the roadmap said that only hardware stands in the way. **Reading the code shows that is not
true.** The desktop daemon composes the whole agent runtime, but the Android app never got it:

| Step in the sentence | State on Android | Evidence |
|---|---|---|
| Open a real repository | There is no clone. `ProjectLocation.CloneOf` only computes a folder name | `RealRuntimeClient.kt` (`is ProjectLocation.CloneOf`), no `cloneRepository` call anywhere |
| Ask, get an answer | A message is stored as a `PENDING` run and nothing ever runs it | `AndroidRuntimeClientFactory.kt` never sets `runExecutor`; only `agent/daemon` does |
| Use the local model | The agent runtime has no connection to the Engine's models, on Android or desktop | `RuntimeClientFactory.kt` builds `RuntimeCompositionRoot` without `modelRuntime` |
| Search the code | The knowledge index is built for the JVM only | `agent/knowledge/build.gradle.kts`, Android block commented out |
| Review the diff | Returns an empty diff | `diffService` is never set on Android |

So Track A below is the critical path. Everything else is useful, and can run beside it.

## Rules for every task

1. **One task, one branch, one pull request.** Branch `copilot/<task-id>-<slug>` from current `main`.
   Never commit to `main` and never force-push. Juha or the project's Claude reviews and merges.
2. **Read first:** [`CLAUDE.md`](CLAUDE.md), [`lessons.md`](lessons.md), and the RFCs the task names.
   In other repositories, read that repository's `CLAUDE.md` or `README.md`.
3. **Check that the task is still open.** Line references age. If the code already does it, say so in
   a pull request that only updates this file.
4. **Stay inside the task.** Put other problems you find under "Found along the way" at the end.
5. **`kernel/` is frozen**, `schema/` is the canonical DDL, and API v1 (`sdk/CONTRACT.md`) is
   additive only. If a task seems to need more than that, stop and ask.
6. **An RFC changes before the code does**, in its own commit in the same pull request. Update its
   `## Implementation Files` list, its Post-MVP checklist and `docs/rfcs/STATUS.md` when they change.
   Update `docs/threat-model.md` when a listener, credential, permission or trust boundary changes.
7. **Never delete, skip or loosen a test to get green.** Never write "verified on device" for
   something that ran on the JVM or an emulator.
8. **Finish by ticking the task here**, in the same pull request, with one line on anything that
   differs from the plan. For a task in another repository, tick it with a small pull request here.

**Stop and ask Juha** when a step would change a decision in `docs/decisions.md`, delete user data,
publish a release, need a secret, or widen what an agent may do without approval.

### Build and check

JDK 21. `aidos-tcr` must be checked out next to this repository (`../aidos-tcr`), or inside it as CI
does. The Binder and gitsema libraries come from GitHub Packages, which needs a token with
`read:packages`: `gpr.user` and `gpr.key` in `~/.gradle/gradle.properties`, or `GITHUB_ACTOR` and
`GITHUB_TOKEN`.

```bash
python3 schema/check.py
python3 scripts/rfc/postmvp.py
(cd agent  && gradle jvmTest --continue)
(cd engine && gradle jvmTest --continue && gradle :engine-cli:test :desktopapp:test)
(cd sdk    && gradle jvmTest)
(cd agent  && gradle :androidapp:assembleDebug)     # needs an Android SDK
(cd engine && gradle :androidapp:assembleDebug)     # needs an Android SDK
```

While fixing a failure, re-run only the module that failed. Known flaky tests, worth one rerun:
`RealSocketIntegrationTest`, `TunnelManagerTest`, and occasionally `:aidin:jvmTest`.

## Order

| Wave | Tasks | Can run at the same time |
|---|---|---|
| 1 | A1, A2, A3, G1 | Yes. A3 leaves the wiring in `RuntimeClientFactory.kt` as its last, small commit, because A2 moves code around it |
| 2 | A4 (after A2 and A3), B1, B2, D1, D2 | Yes |
| 3 | A5 (after A4 and G1), A6 (after A4), A7 (after A1 and A4) | A5 and A6 yes, A7 last |
| Any time | B3 to B5, D3 to D5, M1, K1, H1 | Yes, small and independent |

Sizes: S is a few hours of agent work, M about a day, L several days and worth splitting into commits.

---

## Track A: an agent that really runs on Android

### [x] A1. Clone a repository into a project (M)

Implemented on `copilot/a1-clone-project`: atomic, cancellable JGit cloning with HTTPS-only production
validation, destination pinning, vault credentials, egress audit, daemon/UI/CLI wiring, and socket
progress. Seven isolated JVM clone tests pass with compiler warnings as errors. The full Agent Gradle
run could not start in this environment because `dl.google.com` was not resolvable for AGP 8.5.2.

**Why.** Without it nobody can get a repository onto the phone.
**Read.** RFC-0010, RFC-0032, RFC-0042, RFC-0035, RFC-0053.
**Do.**
- Add an optional seam to `RealRuntimeClient`, in the style of `diffService`, that performs the clone
  for `ProjectLocation.CloneOf`. Implement it with JGit in `agent/git`.
- Clone into a temporary sibling folder and rename it at the end, so a failed or cancelled clone never
  leaves a half project. Create the project row only after that.
- Accept `https://` only. Refuse `file:`, `ssh:`, `ext:`, and URLs with credentials in them. Apply the
  same destination checks as `EgressSecurityPolicy`, and write an `egress_records` row.
- Get credentials the way `GitTool.gitFetch` does, wipe them the same way, and keep them out of
  `.git/config`, logs and error texts.
- Report progress and support cancel. Wire it in the desktop daemon. Add "Clone from URL" to the
  create-project flow in `agent/ui-common`, and to the CLI.

**Done when** a test clones over HTTP from a local JGit test server, and tests prove these cases:
cancel leaves nothing behind, a bad URL scheme is refused, a private address is refused outside the
test configuration, and no credential reaches the config file or the error message.

### [ ] A2. Move the runtime composition out of the daemon (L)

Implementation on PR #213: added `agent/runtime-host`, moved the composition/executor and runtime
wiring helpers there, split `PlatformAdapter`/vault helpers from daemon-host code, and injected
desktop HTTP transport. The module has a forbidden-API guard and is consumed by
`androidapp.androidMain`; full Gradle verification is delegated to PR CI because Google Maven is
unresolvable in the local environment.

**Why.** `RuntimeCompositionRoot`, `SqliteRunExecutor` and `SqliteEffectApprovalGateway` are the agent
runtime, but they live in `agent/daemon` next to the socket server, so no other host can use them.
**Read.** RFC-0048, RFC-0049, RFC-0050, decision D49.
**Do.**
- Create `agent/runtime-host` and move the composition there, with what it needs from `agent/daemon`.
  The daemon keeps `main.kt`, the socket server, the vault gate, engine discovery and the desktop
  platform adapter, and depends on the new module.
- Move, do not rewrite. Package names may stay, to keep the diff readable.
- The new module must not use what Android lacks: `ProcessHandle`, `java.net.http`, Unix domain
  sockets, the JDBC SQLite driver, `user.home`. Pass such things in. `SystemOneTaintInputScreener` and
  `DefaultJavaHttpTransport` (in `agent/amp`) use `java.net.http` today, so give them an injected
  transport.
- An Android module can consume a plain `jvm()` module. `engine/androidapp` already does this with
  `:agenthost` and `:vault`, so do not convert every module to `androidTarget()`.
- Keep `ShellTool` and stdio MCP unavailable on the `MOBILE` profile, with a test for it.

**Done when** every existing daemon test passes with at most import changes, `ModuleDependencyRuleTest`
covers the new module, a test fails if a forbidden API above is used in it, and
`:androidapp:assembleDebug` succeeds with the new module as a dependency.

### [ ] A3. Let the agent runtime use the Engine's local models (L)

**Why.** Today the daemon reaches a local model only if someone sets `OPENAI_BASE_URL` by hand, and it
gets no embeddings at all, so code search is text only.
**Read.** RFC-0020, RFC-0021, RFC-0103, RFC-0104, RFC-0015, `sdk/CONTRACT.md`.
**Do.**
- Write `EngineModelRuntime`, an implementation of the kernel's `ModelRuntime` over the Engine's HTTP
  API: `installed()` from `/v1/models`, chat adapters from `/v1/chat/completions`, embedding adapters
  from `/v1/embeddings`. `PolicyInferenceRouter` and `ProjectKnowledgeService` already accept a
  `ModelRuntime`, so neither should need a new concept.
- Take the address and token from an injected provider that is asked again once after a 401 or a
  refused connection. Desktop uses `EngineDiscovery`. Android uses the SDK handshake (A4).
- Send `X-Aidos-Locality: local_only` on every request, so "local" is enforced and not assumed.
- Send tool definitions and read tool calls back. `OpenAiHttpModelAdapter` already does this. The SDK's
  `EngineLocalModelAdapter` does not: it claims native tool calls, never sends the tools, and collapses
  repeated spaces inside messages, which destroys code indentation. Fix it or make it use the same
  code, with a test for each of the two faults.
- Fix the related privacy fault: `OpenAiHttpModelAdapter.isLocal` is always `true`, so with
  `OPENAI_BASE_URL` pointing at a cloud provider, `AgentLoopTaskRunner` skips the remote egress gate.
  It must be local only for a loopback address. Add a test that a non-loopback address goes through
  `RemoteModelEgressTool`.
- Wire it into the desktop daemon when an Engine is running. With no Engine, the run must end with a
  clear "no local model" message.

**Done when** a test runs the real composition against a fake Engine over loopback HTTP and shows: a
turn with one tool call and its result, embeddings giving a non-text-only search, recovery after the
Engine restarts with a new token, and a clear failure when no Engine is there.

### [ ] A4. Run agents in the Android app (L, needs A2 and A3)

**Why.** This is the missing heart of the MVP.
**Read.** RFC-0050, RFC-0009, RFC-0027, RFC-0118, decisions D24 and D49.
**Do.**
- Share one runtime per process. `MainActivity`, `LifeMainActivity`, `ProjectActivity`,
  `ScheduledJobWorker` and `AidosService` each create their own `RealRuntimeClient` on the same
  database today. Hold it in an `Application` class.
- In `AndroidRuntimeClientFactory`, set `runExecutor`, `effectApprovalGateway`, `diffService`,
  `capabilityManagerFor`, `deviceIdentity`, `runtimeProfile = MOBILE`, the project lifecycle and the
  cloner from A1 if it has landed. Mirror what the daemon's `RuntimeClientFactory` does.
- Connect to the Engine through `aidos-sdk-client`. Show each state it reports (not installed, waiting
  for approval, denied, incompatible) with the action that fixes it.
- Sending a message starts `AidosService` and the run stays inside that foreground service. When the
  process dies, recovery runs on the next start and no effect happens twice.
- Change `AidosService` from `dataSync` to `specialUse`, as the Engine did in #211.
- Leave `projectLocker` null and keep the comment. Its device behaviour is unverified.
- Correct the rows for RFC-0050 and RFC-0015 in `docs/rfcs/STATUS.md` to match what Android has.

**Done when** the debug APK builds, and an instrumented or Robolectric test with a fake Engine sends a
message, approves a file write, sees a non-empty diff and commits it. A second test kills the run in
the middle and shows that it recovers.

### [ ] A5. Knowledge index on Android (M, needs A4 and G1)

**Do.** Use the published Android artifact of `gitsema-core` (0.1.0-build.N, the `androidRelease`
publication), open its database with the Android driver, and call `configureJGitForAndroid()` once
before the first `JGitRepository`. Index only while the foreground service runs, one job at a time.
**Done when** an emulator test indexes a small repository, finds a file by content, and shows that a
second start does not embed the same blobs again.

### [ ] A6. Speech input through the Engine on Android (S, needs A4)

**Why.** `AidosEngineSttClient` calls `127.0.0.1:11434` with no token. The Engine uses a changing port
and requires a token, so this can never work.
**Do.** Use the SDK client from A4 for transcription, and make `isAvailable()` report the real state,
so that `HybridSttRouter` falls back to the device recogniser correctly.
**Done when** tests cover approved, not approved, no speech model, and a token that changed.

### [ ] A7. The MVP sentence as an emulator test (M, last)

**Do.** Add a CI job that runs the whole sentence in an emulator with a scripted fake Engine: clone,
index, ask, tool call, approve, diff, commit. Follow the emulator job in `kotlin-mcp-android-binder`.
Also make CI build `agent/androidapp` on every pull request that touches `kernel/`; today that
workflow only looks at `agent/**`.
**Done when** the job is green and required steps fail loudly. It does not replace gate G3, which needs
a phone and a real model.

---

## Track B: desktop and shared Aidos work

### [ ] B1. Say honestly when no agent runtime is running (S)

**Why.** Without the daemon, the desktop window shows "Agent: in-app", accepts a message or a started
task, and leaves it `PENDING` forever.
**Read.** RFC-0115 (D60), `docs/ui-acceptance.md`.
**Do.** Expose whether runs can execute as an additive property with a default. When they cannot,
disable Start and Send, say that the Agent service is not running, and offer to install or start it
with the existing service controls. Fix step 5 of `docs/ui-acceptance.md`, which needs the daemon that
is only started in step 8.
**Done when** presenter tests cover both states and no path creates a run that nothing will run.

### [ ] B2. Engine usage per category, saved and exportable (M)

**Why.** Juha asked for this on 2026-11-19 and it stopped halfway. The widgets are in `aidos-tcr`
(`EngineUsageSnapshot`, `StatusPane`), and nothing in the Engine fills them.
**Do.**
- Amend RFC-0103. Categories: chat, embeddings, decisions, speech to text, vision, text to speech.
  For each: requests, plus tokens, audio seconds or images.
- Count in one place, where every request already passes (`InferenceRequestManager` or the HTTP
  layer). Save totals in the Engine's own store, so they survive a restart. Show both the current
  session and the lifetime totals.
- Serve it on a new additive admin endpoint, with JSON and CSV export. Never store prompts or replies.
- Fill `StatusUiState.usage` on desktop and Android. As asked: the current load is visible at once as a
  gauge, the last use is in small text, a press toggles the view, and holding opens the details.

**Done when** tests cover each category, a restart, and both export formats, and the contract freeze
tests still pass unchanged apart from additions.

### [ ] B3. Refuse from the notification (S)

RFC-0124 item 0124.6. The Gates badge exists; add a Refuse action to the approval notification. Refuse
only: approving from a notification stays out, because the person has not seen the preview. **Done
when** a test shows that refusal reaches the parked run and a repeated press does nothing.

### [ ] B4. Stronger local tool-call parsing (M)

RFC-0129 items 0129.1 and 0129.2. The parser reads two levels of nested braces, so real JSON arguments
break it. Read any depth with a proper scanner, respect strings and escapes, and make the grammar
require an object for `args`. **Done when** tests cover deep nesting, braces inside strings, text around
a call, and broken JSON.

### [ ] B5. Use the published component registry (S)

RFC-0123 items 0123.4 and 0123.10, decided 2026-11-17. `aidos-tcr` is published to GitHub Packages as
`0.1.0-build.N+sha`, but this repository builds whatever is on its `main`. Pin a version in
`gradle.properties` for `agent/` and `engine/`, as Dictator does with `aidosTcrVersion`. Keep the
sibling checkout as an explicit opt-in property, like `gitsemaDir`, and drop the extra checkout from
CI. **Done when** CI is green without checking out `aidos-tcr`.

---

## Track D: Dictator ([jsilvanus/dictator](https://github.com/jsilvanus/dictator))

The Android app already talks to the Engine through the SDK and has a fake-Engine test. What remains
there is the phone run. The desktop app is the weak part.

### [ ] D1. Dictator desktop: real dictation and saved documents (M)

**Why.** `DesktopEditorViewModel` uses an in-memory database, so every document is lost on exit, and
`DesktopVoicePipeline.simulateTranscription` inserts "Voice input captured (N bytes…)" into the text.
**Do.** Open the SQLite file in the user's data folder, with migrations. Find the running Aidos Engine
from `~/.aidos/engine.json` and transcribe through it. Read that file again once after a 401, because
the token changes at every Engine start. Remove the simulation. With no Engine, or no speech model, say
so and insert nothing.
**Done when** a test closes and reopens the store and finds the document, a fake-Engine test covers
success, 401 and no model, and CI builds and tests `:dictator-desktop`.

### [ ] D2. Stop reporting success for work not done (S)

`ToolExecutor` in `dictator-core` returns "Tool executed successfully" without calling anything.
`McpClient` posts a request with no body and reports success. `VoiceServiceImpl.processVoiceInput` is
simulated. Implement each one if a screen uses it; otherwise return a clear "not supported" failure and
hide the control. **Done when** no code path claims success without doing the work, with tests.

### [ ] D3. Remove simulated Android screens (S)

`AIViewModel`, `AIPanel`, `AIHistoryScreen`, `SyncViewModel` and `SyncStatusIndicator` simulate their
content, and the navigation graph does not reach them. The real AI path is `AidosProvider` through
`EditorViewModel`. Confirm that nothing uses them, then delete them with their tests.

### [ ] D4. Clean the repository (S)

Stop tracking `dictator-kotlin/local.properties` (a Windows path that CI has to delete),
`playwright-report/` and `test-results/`, and add them to `.gitignore`. In `docs/`, replace the
outdated reports (`PROJECT_STATUS.md`, `REMAINING_WORK.md`, `FINAL_SUMMARY.md`, the `WEEK*` and
`*_SUMMARY.md` files) with one short `STATUS.md` written from the code. Keep guides, RFCs and privacy
documents.

### [ ] D5. Catch up Android settings (S)

Raise `targetSdk` from 34 to 35, as the Engine has, and check edge-to-edge layout on the editor,
document list and settings. Move `aidosSdkVersion` and `aidosTcrVersion` to the newest published
builds. **Done when** the APK builds and the unit tests pass.

---

## Sibling repositories

### [ ] G1. gitsema-kotlin: first tests on a real Android runtime (M)

In [gitsema-kotlin](https://github.com/jsilvanus/gitsema-kotlin), the README section "What still needs a
device" lists the risks. Add `connectedAndroidTest` tests and an emulator CI job for: indexing a small
packed repository after `configureJGitForAndroid()`, JGit running with no `git` executable, the database
opening at the exact absolute path, and search after a process restart. **Done when** the job is green
and the README says what is now proven and what still needs a phone. This task unblocks A5.

### [ ] M1. agentic-messenger: clean the repository (S)

In [agentic-messenger](https://github.com/jsilvanus/agentic-messenger), stop tracking `local.properties`
and the two `python_install_*.log` files, and ignore them. Correct `docs/roadmap.md` where it differs
from the code: Milestone 3 says MCP is deferred, but `amp-mcp` and `amp-mcp-android` exist.

### [ ] K1. kotlin-mcp-android-binder: more Android versions (S)

In [kotlin-mcp-android-binder](https://github.com/jsilvanus/kotlin-mcp-android-binder), CI runs API 28
and 34. Add 30 and 35 (RFC-0122 item 0122.3), and update M5 in `docs/ROADMAP.md`, which still says the
CI device jobs have never run.

### [ ] H1. hot-git: add CI (S)

[hot-git](https://github.com/jsilvanus/hot-git) has tests and no workflow. Run `pytest` on Python 3.11
to 3.13 on Linux for every push and pull request.

`gitsema`, `aidos-tcr` and `liturgos-auditor` have no agent task in this plan. `liturgos-auditor` has its
own plan, and its ONNX export needs a real fine-tuned model before anyone can test it.

---

## Only Juha can do these

They need a device, an account or a decision. An agent must not tick them.

**Worth doing now**
- [ ] OnePlus 8, Dictator with the Engine: `docs/AIDOS_PAIR_TEST.md` in the Dictator repository. It does
  not depend on Track A.
- [ ] OnePlus 8, the Engine alone: `.\scripts\android\run-device-test.ps1 -Build -Install -Case 1,9,11,12,13`
  (see [`docs/android-fgs-device-test.md`](docs/android-fgs-device-test.md)).
- [ ] Bonum: `docs/desktop-agent-e2e.md`, then `docs/desktop-services-e2e.md`.

**Wait for Track A.** Cases 6, 14 and 15 of the device test and the agent steps of
`docs/ui-acceptance.md` on the phone fail today, because no agent runs there. Do them after A7.

**Decisions**
- [ ] Merge the gitsema release pull request #130? Merging publishes 0.98.0 to npm.
- [ ] Close Dictator pull requests #16, #17 and #18, and binder #1? They are from September and October,
  conflict with `main` or build on one that does, and `main` has since got its own version of the work.
- [ ] D49 says one Android app, but there are two: `fi.italeino.aidos` and `fi.italeino.aidos.engine`.
  Track A works with either. Merge them after G3, or change the decision?

## Not now

These stay parked. Do not start them from this file: RFC-0109 capture devices, RFC-0128 hardware
acceleration, LoRA adapters, streaming and tools in split inference, MLS encryption in the messenger,
RFC-0043 plugins, and new user interface views.

## Found along the way

Agents add one line per finding here: date, repository, file, and what is wrong.
