# RFC-0057: Glanceable and Hands-Free Operation

Status: Implemented 2026-11-15
Non-MVP Work: **Remaining** (Freeform Q&A, earcons, multi-run session summary)

## Abstract

The use case is development on the move: dictate an intent while walking, glance at what
happened while waiting for a light, approve something while standing on a platform, and hear
what happened while cycling. This RFC defines the **Run Summary** — a projection of the
Execution Graph, computed from rows rather than written by a model — and its three densities:
a strip, a one-page glance, and a spoken form. It also defines which approvals may be given at a
glance or by voice, and which may not, because approving without reading is exactly the failure
the capability model exists to prevent.

## Motivation

The phone is where the spare time is, but the spare time comes with the user's attention already
spent on something else. Three modes, and the product is only real if all three work:

| Mode | Attention available | Example |
|---|---|---|
| **Focused** | full, both hands | sitting down, reviewing a diff hunk by hunk |
| **Glance** | two seconds, one hand | waiting for a light, standing on a platform |
| **Eyes-free** | none visual, audio only | cycling, driving, walking with the phone pocketed |

Everything specified so far assumes focused. The session timeline (RFC-0050) is a scrolling list
of steps — correct when reading, useless at a glance. The approval card shows a diff — right when
sitting, wrong at a crossing. And nothing addresses eyes-free at all.

The gap matters more than it looks, because the *input* side is already solved for these modes.
Voice capture means an intent can be dictated while walking. What comes back cannot be a
scrolling transcript, or the interaction is asymmetric: speak in one second, read for two
minutes.

## Goals

1. Define a Run Summary that fits one screen without scrolling and is computed, not generated.
2. Define the three densities it renders as, from a single projection.
3. Define what may be collapsed and what never may.
4. Define which approvals are safe to give at a glance or by voice — and which are not.
5. Keep all of it working offline, with no inference.

## Non-goals

This RFC does not specify visual design or Compose implementation (RFC-0050).

This RFC does not define voice *commands* as a general control vocabulary — no "create project",
no "show me the log". Dictation is the input model (RFC-0050). The only spoken control surfaces
are asking about a pending approval and answering it.

This RFC does not define wake words or always-on listening. Both are privacy-hostile and
neither is needed.

This RFC does not define model-authored summaries. See "Why this is not a model call" below.

## Design

### The Run Summary is a projection, not a generation

**The Execution Graph is structured data.** Everything a glanceable summary needs is already in
rows: Task kinds and states, tool names, the paths and line counts inside each `Preview.Diff`,
the capabilities exercised, error classes, budget consumed, and what the Run is parked on.

So the summary is a **query**, not an inference:

```sql
-- Run summary: one row of headline state, plus per-file change totals.
SELECT r.state, r.step_index, r.max_steps, r.taint_level,
       r.error_class, r.instruction_set_hash,
       COUNT(DISTINCT t.id)                     AS tasks,
       SUM(a.tokens_input + a.tokens_output)    AS tokens,
       SUM(a.cost_units)                        AS cost
FROM runs r
LEFT JOIN tasks t    ON t.run_id  = r.id
LEFT JOIN attempts a ON a.task_id = t.id
WHERE r.id = ?
GROUP BY r.id;
```

Per-file totals come from `tool_calls` joined to the previews recorded for each `Mutate`, and
the pending set from Tasks in `AWAITING_APPROVAL`, `AWAITING_INPUT`, or parked on
`ForegroundRequired`.

#### Why this is not a model call

Asking the model to summarize what it just did is the model reporting on its own work — **D6**,
the same objection that deferred model-summarized diffs in D25. It is worse here than there,
because a glance summary is consumed *instead of* the detail rather than alongside it: the whole
point is that the user does not open the steps.

Three further reasons, any one sufficient:

- **Cost at the wrong moment.** An inference between "picked up phone" and "saw state" is ten
  seconds of a two-second interaction.
- **It would not work offline in the case that matters.** On a bike with no signal and no
  foreground service, a model call parks (D24). A projection does not.
- **It is not auditable.** A generated sentence cannot be checked against anything. A projection
  is the same rows the audit trail reads, so "why did it say that" has an answer.

A model-authored *gloss* — "added retry logic" rather than "`HttpClient.kt +31 −4`" — is real
added value and is deliberately Future Work, on the condition that it is visibly marked as
model-authored and never the thing an approval is given against.

### Three densities, one projection

**Strip** — notification, lock screen, wearable. Eight words, no detail:

```
aidos · paused · 3 files · needs approval
⚠ aidos · paused · 3 files · needs approval      (tainted Run)
```

**Taint is a symbol at strip density and a word where there is room.** `runs.taint_level` is
already in the projection above, so this costs nothing to render. A tainted Run carries `⚠`
ahead of its name on the strip, the word `tainted` in the Page headline where `trusted` would
otherwise appear, and — on tap — the specific content that caused it, which is the same
provenance the escalation prompt uses (RFC-0027).

The symbol marks the exceptional case rather than the normal one, because a glance surface has
no room to affirm what is already expected. The Page density still states `trusted` explicitly,
because at that density silence is ambiguous with "not rendered" and the user is deciding
something.

This is the **only** thing that carries a Run's taint forward (D32). There is no model-written
summary that could carry untrusted prose into a later Run — what crosses the boundary is the
marker and its provenance, both runtime-owned.

**Page** — one screen, no scrolling, thumb-reachable actions:

```
  aidos                                    4m ago
  ────────────────────────────────────────────────
   ⏸  paused · 6 of 24 steps · trusted
  ────────────────────────────────────────────────
   3 files                            +47   −12
     src/http/Client.kt               +31    −4
     src/http/Retry.kt                +16     0
     build.gradle.kts                   0    −8
  ────────────────────────────────────────────────
   !  approve — write outside src/
   ○  2 model calls · 18k tokens · local
  ────────────────────────────────────────────────
        [ approve ]            [ open ]
```

**Spoken** — templated from the same fields, no model:

> *"Aidos is paused on the aidos project, six steps in. It changed three files in the HTTP
> client — forty-seven lines added, twelve removed. One thing needs you: writing to
> `build.gradle.kts`, which is outside the source tree. Say approve, say skip, or say details."*

The template is deterministic and its slots are structured values. Numbers are spoken as
quantities, paths as paths. Nothing in the spoken form is free text from a model or from a file.

### The glance shows three

A glance surface shows **at most three items plus a count**; the full list is one gesture away.
Three is what a person actually takes in without focusing, and a list that runs past the fold
has already stopped being a glance — it is a screen you read, which is a different mode.

```
   ● approve   write src/http/Client.kt        2m
   ● continue  needs foreground                14m
   ● review    4 changes ready to commit        1h
   ⋯ 5 more
```

The same rule applies wherever a glance surface carries a list: the inbox, the changed-file list
in a Run Summary, the Runs in a session. Overflow is a count and a tap, never a scroll — because
a scrollable glance is how "two seconds at a crossing" turns into ninety seconds of thumbing.

**Exception, and it is the same exception as everywhere else in this RFC:** the never-collapse
set below is never truncated to fit three. If four things are pending, four are shown. The rule
governs how much of the *routine* fits, not whether something that needs the user can be dropped
for tidiness.

### Session summaries, and the swipe back through time

A Run Summary describes one Run. A session has several, so it gets a **session summary composed
from theirs** — an aggregation of aggregations, not a second projection and not a model call.

```
  aidos · fix backoff                          4m ago
  ─────────────────────────────────────────────────────
   4 runs · 1 paused · 1 failed · 2 committed
  ─────────────────────────────────────────────────────
   7 files                              +212  −64
   ! 1 approval waiting
  ─────────────────────────────────────────────────────
        ‹ swipe for the latest run
```

Note what it does **not** do: it does not pick a single headline state for the session. Four Runs
in three states have no one state, and choosing one would be exactly the rounding this RFC
forbids elsewhere. It reports the counts, which are true.

Navigation is a horizontal stack, newest to oldest:

```
   session summary  ‹—›  latest run  ‹—›  previous run  ‹—›  …
```

This settles the app's gesture grammar, which is worth stating once because it then holds
everywhere: **horizontal moves between peers, vertical continues a list, tap goes deeper.** Home
swipes between inbox and projects; a session swipes back through its Runs; a Run Summary taps
into its steps. A user who learns it on the home screen already knows it in the session.

### What collapses and what never collapses

A Run of forty steps must still fit one page, so the projection groups aggressively — but
grouping is where a summary becomes a lie, so the rules are explicit.

**Collapses into counts:** repeated tool calls of the same kind, `Read` effects, retried attempts
that eventually succeeded, model calls, token and cost totals.

**Never collapses:**

| Always shown | Why |
|---|---|
| Anything pending the user | It is the reason the user is looking |
| Every error, by class | A Run that failed twice and succeeded is not the same as one that succeeded |
| Every `Egress` | Data left the device. That is never a footnote |
| Every out-of-project mutation | The blast radius exceeded the project |
| Any `INDETERMINATE` outcome | An `UNSAFE` effect whose result is unknown must not render as done |
| Taint, when not `TRUSTED` | It changes what the Run is allowed to do next |

**The summary states its own incompleteness.** A `RUNNING` Run reads *"so far"* — and it still
shows its change totals. Withholding numbers because a later step might revert them would blank
the summary during exactly the window someone is glancing at it, and a revert renders as a
subsequent change anyway. The label carries the caveat; the numbers stay. A `FAILED` Run shows
what happened plus the error, never a completion claim. This is D6 again at the
presentation layer: the graph records what was attempted and what was observed, and the summary
may not round that up.

### Glanceable approval: the benign class

Approving without reading is what the capability model exists to prevent, so most approvals must
not be glanceable. But treating them all alike means either no glance approvals at all, or
training the user to tap through everything — and the second is worse than the first.

The architecture already carries the classifier. An approval is **benign** when *all* hold:

```
effect      is Read, or Mutate(IN_PROJECT)
recovery    is not UNSAFE
run.taint   is TRUSTED
capability  is already granted; this is an exercise, not a new grant
```

Benign approvals render as a one-line strip with two buttons and may be given at a glance.
Everything else — egress, out-of-project mutation, `UNSAFE` effects, a tainted Run, a new
capability grant — renders the full card with its preview and its reason, and says plainly that
it needs the user's eyes. It does not become approvable by walking closer to it.

This is not a new policy. It is the same signal set RFC-0027 uses to decide what needs approval
at all, applied one level further to decide what needs *reading*.

### Voice, and what voice may not do

**In:** microphone → local STT → editable transcript → send (RFC-0050). Voice is for dictating
intent, which is the case where a phone genuinely beats a laptop.

**Out:** the spoken Run Summary, on demand or on a terminal event, through a local TTS model
(`ModelKind.TTS`). Availability follows RFC-0049 — where no TTS model is installed, the feature
is absent rather than degraded, and the user is told which model kind is missing.

**Amendment 2026-08-14 (RFC-0103) — STT and TTS execution moved to a sibling app; this section's
"model installed" framing needs a second condition, and the eyes-free loop below needs new
latency/coordination questions answered before it can be built as written.** RFC-0103 keeps
`SpokenSummaryGenerator` and `VoiceApprovalHandler` (this RFC's actual concern — composing what to
say and gating what voice may approve) in Aidos Agent, unchanged, but moves the `SttProvider`/
`TtsProvider` model-serving interfaces themselves to **Aidos Engine**. Every transcription and every
spoken response in this RFC's voice flow now crosses a loopback IPC call to a separate app, not an
in-process model invocation.

Three things this creates that neither this RFC nor RFC-0103 currently answers:

1. **"No TTS model installed" is no longer the only absence condition.** Per RFC-0049's own
   2026-08-14 amendment (new `SIDECAR` tier), voice can now also be unavailable because Aidos Engine
   itself isn't installed or hasn't been approved via its handshake flow (RFC-0103, Trust model) —
   a condition this section's "where no TTS model is installed" phrasing doesn't cover, even though
   RFC-0103's own unified "local inference unavailable" signal (Degradation, RFC-0103) is exactly
   the right thing to report it through, once this section is updated to say so.
2. **New latency in the eyes-free loop's real-time exchange.** The loop below assumes STT/TTS
   round-trips are fast enough to sustain a natural back-and-forth while cycling. An added IPC hop,
   Engine's own admission-queue latency under contention from other apps (RFC-0103, "Concurrency and
   memory policy"), and Engine's foreground service potentially cold-starting are all new latency
   sources this design did not budget for. Whether they're small enough to preserve "press to talk,
   release to send" as written is an open, unmeasured question.
3. **Cross-app foreground-service coordination during a single voice turn.** Holding audio focus
   (`AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`, below) is Aidos Agent's job; the actual STT/TTS compute
   now runs under Aidos Engine's separate foreground service. Whether Agent's own D24 foreground
   service is still required to hold the audio session open while awaiting Engine's response — the
   same open question RFC-0006's 2026-08-14 amendment raises for local model calls generally —
   applies here too, for a case (a live, user-present voice exchange) where getting it wrong is more
   noticeable than a silent background Run parking.

None of this changes what voice may approve (Voice, and what voice may not do, above) or the
benign-only gate (D26) — those are Aidos Agent's own decisions, unaffected by where STT/TTS
inference executes.

### The eyes-free loop

The target interaction, in full, is a conversation — not a notification with two buttons read
aloud. Cycling, one earbud, music playing:

```
  user     "look at the retry handling in the http client and fix the backoff"
             ─ dictated, sent, phone pocketed

  ~ music continues ~ Run executes under the foreground service (D24)

  aidos    ── ducks the music ──
           "Something needs you on aidos. A write outside the source tree."

  user     ── presses the headset button ──
           "what does it want"
  aidos    "To write forty-three lines to build.gradle.kts. That is outside
            src/, so it is out of project scope."
  user     "why"
  aidos    "The retry change needs a dependency. The Run is untainted and
            this capability is already granted — it is the scope that needs
            you."
  user     "what if I say no"
  aidos    "The Run parks. Nothing so far is lost; the three files it already
            changed stay changed."
  user     "approve out of project write"
  aidos    "Approved. Continuing."

  ~ music resumes ~
```

Four things make this work, and each is a constraint rather than a feature.

**Audio focus is requested, not seized.** A short spoken notification takes
`AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` — the music dips, it does not stop. Entering the Q&A takes
`AUDIOFOCUS_GAIN_TRANSIENT`, which pauses it, and focus is abandoned the moment the exchange
ends. A parked Run **waits**; it does not insist. The spoken offer is made at most once and then
the Run stays parked in the inbox like any other. Someone on a bicycle is not obliged to answer.

**The headset button is the trigger, not a wake word.** Always-on listening is ruled out
(Non-goals), and a bike user already has a media button under their thumb. Press to talk,
release to send. This also means the microphone is open only when the user opened it, which is
the property a wake word cannot offer.

**Questions are answered from a fixed vocabulary, by template.** *What*, *where*, *why*, *how
much*, *who asked for it*, *what happens if I refuse*. Every answer is composed from
runtime-owned structured fields — tool, path, effect kind, mutation scope, taint level, the
capability being exercised, the Task that requested it. No inference, so the reply is immediate
and works with no signal; and no attacker-controlled text, for the reason below. A freeform
question that matches nothing gets *"I can tell you what, where, why, how much, who asked, or
what happens if you refuse"* rather than a model call.

**"Read it to me" removes the approve affordance.** The user may ask to hear the actual content,
and it will be read — but that turn ends the approval exchange, and re-approving requires
starting over. Hearing attacker-controlled text and granting authority must not be possible in a
single breath, because that is precisely the sequence an injection needs.

### What voice may approve — three tiers (D26)

The original rule was that voice may answer only the *benign* class. The conversational loop
above changes the argument, and the rule with it: a user who has asked what, where, and why, and
heard structured answers, has verified the request **more** thoroughly than someone tapping
approve on a card they glanced at. Verification, not modality, is what should gate authority.

| Tier | What | How it is answered |
|---|---|---|
| **1 · Benign** | `Read`, `Mutate(IN_PROJECT)`, not `UNSAFE`, `TRUSTED` Run, capability already granted | a single *"approve"* |
| **2 · Readback** | out-of-project mutation, `UNSAFE` effects | the runtime states path, scope, and blast radius; the user answers with a **distinct phrase naming the action** — *"approve out of project write"* — never a bare *"yes"* |
| **3 · Never by voice** | egress of project content, any tainted Run, any **new** capability grant | *"That one needs your eyes."* Parks, and waits |

Tier 3 is not squeamishness about speech recognition. Each of the three changes the *authority
envelope* rather than exercising it: egress is irreversible and unobservable afterwards, a
tainted Run already has an adversary inside its context, and a new grant is the thing every other
check depends on. A structured readback cannot verify any of them, because what needs checking is
not a fact the runtime owns.

Tier 2's distinct phrase exists because *"yes"* is the single most likely thing to be
misrecognised out of ambient noise, half-heard music, or a sentence the user was saying to
somebody else. Requiring the action to be named makes a false positive require the speaker to
have produced the specific words.

`speech.voice_approvals` remains **off by default**, and enabling it is what makes tiers 1 and 2
available at all.

**Tier 2 is not gated on device motion.** Blocking a readback while the phone reports movement
was considered and rejected: it needs the activity-recognition permission, the signal is
unreliable, and it fails wrong on trains and in passenger seats. Tier 2 is already a separate
opt-in from tier 1, and the genuinely dangerous set is already tier 3. Adding a permission in
order to enforce a judgement about the user's circumstances is not a trade this project should
make.

### Injection through the speaker

A hazard specific to this RFC and worth naming, because it is easy to build wrong.

If spoken output can include project content or model output, then a hostile repository can craft
text that, read aloud to a user who cannot see the screen, sounds like a request they would
approve — prompt injection aimed at the human rather than the model. The user says "approve" to
a sentence the attacker wrote.

**Mitigation, structural rather than advisory:** the spoken form of an approval is composed
**only** from structured fields the runtime owns — tool name, effect kind, path, mutation scope,
taint level. Model output and file content are never read aloud inside an approval prompt. A
user may ask for details and hear content, but that is a *reading* action and it never carries an
approve affordance in the same breath.

This is the audio analogue of RFC-0025's rule that untrusted content never enters the system
turn, and it holds for the same reason: the boundary must be structural, because the party being
asked to enforce it cannot be relied on to notice.

### Everything here works offline

No part of this requires network. The projection is a local query. The templates are local
strings. TTS and STT are local models at user scope (RFC-0054) — on MOBILE, served by Aidos Engine
over loopback IPC rather than in-process (RFC-0103, and this RFC's own 2026-08-14 amendment above);
the claim in this sentence is about the offline guarantee, which still holds exactly as stated,
not about which process does the serving. This is deliberate: the eyes-free
mode is the one most likely to happen with no signal, and a hands-free interface that stops
working on a train is not one anybody will rely on.

## Data Model

**No new tables, two columns.** `tasks.approval_channel` records how an approval was given —
`tap`, `voice_tier1`, `voice_tier2` — and `tasks.approval_phrase` records the recognised phrase
for tier 2. The exercise of authority is the same whichever way it arrived; the *assurance* is
not, and a log that cannot tell them apart cannot answer a question about a disputed approval
later. Two columns now, impossible retroactively.

The Run Summary itself is a projection over `runs`, `tasks`, `attempts`,
`tool_calls`, and the recorded previews. It is computed on read and never stored — a stored
summary is a cache of derived state that goes stale exactly when a Run changes, which is
constantly.

One setting per user (RFC-0036):

```
speech.tts_model_id      -- which local TTS voice, or null for none
speech.summary_on_finish -- speak a terminal summary automatically
speech.voice_approvals   -- off | tier1 | tier2   (default: off)
speech.duck_other_audio  -- duck for notifications, pause for Q&A (default on)
```

`speech.voice_approvals` defaults **off**, and `tier2` is a separate opt-in from `tier1`. A
capability answered by voice is a meaningful extension of how authority can be exercised, and
each widening of it should be something the user turned on deliberately.

## Security

| Threat | Mitigation |
|---|---|
| User approves without reading, at a glance | Only the benign class is glanceable; everything else requires the full card |
| User approves by voice what they cannot see | Tiered: benign by a word, out-of-project and `UNSAFE` by a distinct phrase after a structured readback, egress/tainted/new-grant never. `speech.voice_approvals` off by default |
| A bare "yes" misheard from ambient noise, music, or a conversation | Tier 2 requires a phrase naming the action; a false positive must reproduce specific words |
| User hears attacker-controlled content, then approves in the same breath | "Read it to me" ends the approval exchange. Re-approving starts over |
| Hostile repository content read aloud inside an approval prompt | Spoken approvals are composed from runtime-owned structured fields only |
| Summary overstates what happened | Never-collapse list; `INDETERMINATE` renders as indeterminate; a `RUNNING` Run reads "so far" |
| Speech recognition mishears "approve" | Benign class only, and a benign approval is by construction in-project, reversible, and untainted |
| Spoken output leaks secrets in a public place | Secrets never appear in events or previews (RFC-0035), so they are not in the projection either |

## MVP

1. The Run Summary projection, with the collapse rules and the show-three rule.
2. Strip and page densities, plus the session summary composed from Run summaries.
3. The horizontal stack: session summary ‹—› latest Run ‹—› earlier Runs.
4. The benign-approval classifier, used by both the glance strip and the full card.
5. Spoken summaries via local TTS, where a TTS model is installed.
6. The eyes-free loop: headset-button push-to-talk, audio ducking, the fixed question
   vocabulary, and tier 1 and tier 2 voice approvals.
7. `speech.*` settings, with voice approvals off by default.

Spoken summaries ship with Phase 4 alongside voice capture (M33) and are cut with it if the
phase slips. **The projection and the benign classifier are not cuttable** — the page density is
the primary way a user sees what happened, and the classifier is a security boundary that the
approval card needs whether or not anything is ever spoken.

## Future Work

- **Model-authored gloss** over the projection — "added retry logic" rather than a file list —
  marked as model-authored, never the thing an approval is given against, and cached by the same
  content hash the diff uses.
- **Wearable inbox.** Approve or reject a benign request from the wrist. The classifier is what
  makes this expressible without it being reckless.
- **Spoken diff review.** Reading a hunk aloud is plausible for small hunks and bad for large
  ones; needs a size threshold nobody has measured yet — and it inherits the rule that hearing
  content and approving cannot happen in one turn.
- **Freeform questions** beyond the fixed vocabulary, answered by a local model. Useful, and it
  must not become the basis for an approval: a model-authored answer is model output, which is
  `UNTRUSTED` by construction (RFC-0027).
- **Earcons** — distinct short sounds for finished, needs-you, and failed, so the common case
  needs no speech at all.
- **Summary of a session**, not just a Run: "three Runs since yesterday, two committed."

## Open Questions

None. The four this RFC opened on 2026-08-03 — per-Run or per-session summaries, whether an
in-flight summary may show change totals, whether voice approvals need their own audit marker,
and whether tier 2 should be gated on device motion — were all settled the same day and folded
into the design above.

## Implementation Files

```yaml
files:
  - agent/androidapp/src/commonMain/kotlin/dev/aidos/androidapp/runsummary/RunSummaryComputer.kt
  - agent/androidapp/src/commonMain/kotlin/dev/aidos/androidapp/voice/LocalSpeechTypes.kt
  - agent/androidapp/src/commonMain/kotlin/dev/aidos/androidapp/voice/HybridSttRouter.kt
  - agent/androidapp/src/commonMain/kotlin/dev/aidos/androidapp/voice/GlanceVoicePresenter.kt
  - agent/androidapp/src/androidMain/kotlin/fi/italeino/aidos/voice/AndroidDeviceSttEngine.kt
  - agent/androidapp/src/androidMain/kotlin/fi/italeino/aidos/voice/AidosEngineSttClient.kt
  - agent/androidapp/src/androidMain/kotlin/fi/italeino/aidos/voice/AndroidDeviceTtsEngine.kt
  - agent/voice/src/commonMain/kotlin/dev/aidos/voice/SpokenSummaryGenerator.kt
  - agent/voice/src/commonMain/kotlin/dev/aidos/voice/VoiceApprovalHandler.kt
  - agent/executor/src/commonMain/kotlin/dev/aidos/executor/SqliteExecutor.kt
  - agent/runtime-host/src/jvmMain/kotlin/dev/aidos/daemon/RuntimeCompositionRoot.kt
  - agent/runtime-host/src/jvmMain/kotlin/dev/aidos/daemon/SqliteEffectApprovalGateway.kt
  - agent/androidapp/src/jvmTest/kotlin/dev/aidos/androidapp/runsummary/RunSummaryComputerTest.kt
  - agent/androidapp/src/jvmTest/kotlin/dev/aidos/androidapp/voice/HybridSttRouterTest.kt
  - agent/androidapp/src/jvmTest/kotlin/dev/aidos/androidapp/voice/GlanceVoicePresenterTest.kt
  - agent/voice/src/jvmTest/kotlin/dev/aidos/voice/VoiceApprovalTest.kt
  - agent/ui-common/src/commonMain/kotlin/dev/aidos/ui/tcr/core/AudioWaveformAtom.kt
  - engine/voice/src/commonMain/kotlin/dev/aidos/voice/VoiceProviders.kt
  - engine/voice/src/jvmTest/kotlin/dev/aidos/voice/VoiceProvidersTest.kt
```

## Post-MVP Work

Checklist for work beyond the MVP. Each item has a stable id; set `status` to `partial` or `done` and list the implementing `files` (checked by `scripts/rfc/postmvp.py`). The `Non-MVP Work:` header must say `None` once every item is `done`.

```yaml
post_mvp:
  - id: "0057.1"
    title: "Freeform Q&A"
    status: todo
  - id: "0057.2"
    title: "earcons"
    status: todo
  - id: "0057.3"
    title: "multi-run session summary"
    status: todo
```
