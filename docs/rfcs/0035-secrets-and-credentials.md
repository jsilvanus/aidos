# RFC-0035: Secrets and Credentials

Status: Implemented 2026-11-10 (Accepted 2026-08-03). Requirement-to-code-and-test map: [STATUS.md](STATUS.md#rfc-0035-requirement-map).
Non-MVP Work: **Remaining** (breach-response report, provider-assisted rotation, Android hardware-backed attestation)

## Abstract

This RFC defines the secrets vault: a user-scope store backed by the platform keystore, from
which secrets are resolved by reference at the point of use and never written into
configuration, prompts, logs, events, or exports. It also defines the redactor — the filter every
outbound and persisted string passes through — because in an AI runtime the greater risk is not
a stolen vault but a credential that leaks into a prompt.

## Motivation

Aidos handles credentials of several kinds: model provider API keys, Git remote credentials, MCP
server tokens, and later plugin secrets. Two failure modes matter, and they are not equally
likely.

**The obvious one:** secrets stored insecurely. Addressed by a vault with platform-backed
encryption.

**The one that will actually happen:** a secret ends up somewhere it was never meant to be. A
model reads a `.env` file and the value enters the transcript, which is persisted as a prompt
package, included in a diagnostic bundle, and sent to a remote provider. Or a tool returns a
command line containing a token, which is stored in an Attempt and published as an event.

The second failure needs no attacker. It is the default behaviour of a system that records
everything for auditability — which this one does, deliberately. **Auditability and secret
hygiene are in direct tension, and the redactor is where that tension is resolved.**

Prior RFCs made it worse by example: RFC-0031 once documented an MCP configuration containing a
literal API key, in a file RFC-0017 declares Git-authoritative.

## Goals

1. Define the vault, its scope, and its storage.
2. Define reference-based resolution and injection.
3. Define the redactor and where it runs.
4. Define detection of secrets in content.
5. Define rotation, revocation, and breach response.

## Non-goals

This RFC does not select cryptographic algorithms; it specifies platform-backed storage.
It does not define user authentication to the device.
It does not define capability semantics (RFC-0018).

## Design

### The vault is user scope

Secrets live at user scope (RFC-0054), never project scope. A credential belongs to a person,
not to a repository — and project state travels: `aidos.toml` is Git-tracked, exports are
shareable, and a project directory can be copied to another machine.

```
~/.aidos/secrets/
├── vault.db          encrypted values, keyed by secret id
└── (key material)    platform keystore — never on disk in the clear
```

| Platform | Key storage |
|---|---|
| Android | Android Keystore, hardware-backed where available |
| macOS | Keychain |
| Linux | Secret Service (libsecret); passphrase-derived key as fallback |
| Windows | DPAPI |

The vault database holds ciphertext. The key that decrypts it is held by the platform keystore
and never written to the filesystem by Aidos. Where no keystore exists, a passphrase-derived key
is used, and the user is told plainly that protection is weaker.

**Amendment 2026-08-14 (RFC-0103) — "the vault" is now one of two, on MOBILE.** This RFC describes
a single vault for the whole product, reasoned from "a credential belongs to a person" (singular).
RFC-0103 gives **Aidos Engine**, a separate app, its own Keystore-backed credential store —
explicitly "not a shared one," because Engine "cannot reach `agent/vault`... unreachable across the
app boundary by construction" (RFC-0103, "Vault"). Engine's vault holds a Hugging Face token today,
and per RFC-0103's Future Work, may eventually hold remote-provider credentials for calls Engine
executes on a client app's behalf.

This RFC's design is otherwise unaffected — Aidos Agent's own vault stays exactly as specified
here, for Agent's own secrets (its direct-remote-provider keys, Git remote credentials, MCP
tokens). What no longer holds as an unqualified statement is "the vault" as *the one place* a
credential belonging to this device's user lives: it is now "Aidos Agent's vault" for everything
this RFC governs, plus a second, separately-encrypted store inside Aidos Engine for Engine's own
credentials — same encryption model (platform keystore), same reference-based resolution pattern
within each app, but no shared storage, no shared key material, and **no cross-app redaction**:
the redactor below (Detection and the redactor) is registered with each app's own vault
independently; a value known to Engine's redactor is not known to Agent's, and vice versa. If a
Hugging Face token or a future Engine-held remote-provider key ever needs to be prevented from
leaking through *Aidos Agent's* logs, prompts, or exports (e.g. because Agent's UI ever displays
something derived from an Engine credential), that value would need registering with Agent's
redactor too — not automatic today, and not designed here.

### Secrets are referenced, never embedded

Nothing outside the vault holds a secret value. Consumers hold a `secret_ref`:

```toml
# ~/.aidos/mcp/servers.toml  — user scope, still only a reference
[[server]]
name       = "github"
secret_ref = "github_token"
```

```kotlin
data class SecretEntry(
    val id: SecretId,
    val name: String,
    val kind: SecretKind,              // API_KEY | TOKEN | PASSWORD | SSH_KEY | GENERIC
    val allowedConsumers: List<ConsumerRef>,   // which providers/servers may resolve it
    val createdAt: Instant,
    val expiresAt: Instant?,
    val lastUsedAt: Instant?,
    val lastRotatedAt: Instant?
)
```

Resolution requires a capability (`secrets:read` naming specific IDs — never a wildcard,
RFC-0054) and happens at the point of use:

- **Provider adapters** receive the value in memory when constructing a request.
- **MCP child processes** receive it as an environment variable at spawn, in an otherwise
  scrubbed environment (RFC-0055).
- **Git remotes** receive it through a credential provider at connection time.

The value is never returned to a session, never placed in a `PromptPackage`, and never crosses
the Runtime API. **A session cannot read a secret; it can only cause one to be used.** That
distinction is the whole design: an injected instruction can ask the model to exfiltrate a
credential, and the model has no way to comply because it has never seen one.

Values are held in `CharArray`/`ByteArray` and zeroed after use rather than in `String`, which
is immutable and lingers on the JVM heap until collected.

### The redactor

The redactor is the filter every string crosses before it is persisted, transmitted, or shown.
It runs unconditionally — not at a log level, not behind a flag.

Where it runs:

| Boundary | Reason |
|---|---|
| Event payloads (RFC-0004) | events are permanent |
| Attempt input/output snapshots (RFC-0019) | the audit trail |
| Prompt packages (RFC-0025) | before any model sees it |
| Diagnostic logs and bundles (RFC-0037) | before it can be shared |
| Memory entries (RFC-0026) | before a secret becomes a remembered "fact" |
| Exports (RFC-0041) | archives get shared |

Two detection strategies, both needed:

**Known values.** Every vault value is registered with the redactor at load. Any occurrence in
any outbound string is replaced with `«redacted:github_token»`. This catches the case that
matters most — a credential the runtime itself injected coming back in a tool's output or error
message.

**Pattern detection.** Provider key formats, JWTs, PEM blocks, connection strings, and
high-entropy strings in credential-shaped assignments (`API_KEY=…`). Patterns are necessarily
imperfect: they miss unusual formats and occasionally fire on innocuous strings. That trade is
accepted in this direction — a false positive costs a truncated log line, a false negative costs
a credential.

Detection is reported without recording the value: the audit entry says *what kind was found and
where*, never the match.

### Secrets found in content

When the detector matches content being read into the runtime — a `.env` file, a config file, a
tool result — the response depends on how much of the content matched. A single credential-like
value in an ordinary file should not hide the file, so only credential-shaped content is withheld
whole; any other content keeps its text, with each matched value replaced by a marker. The rule
(`SecretContentPolicy`) for the text of one result:

1. No match: the text passes unchanged.
2. **Withheld as a whole** when any of these holds: it contains a PEM private key block; it has
   four or more pattern matches; or it is assignment-shaped, meaning it has at least one pattern
   match, at least three non-blank lines, and at least half of its non-blank lines are
   `NAME=value` or `NAME: value` lines (the shape of `.env`, `.properties` and simple YAML). The
   assignment rule exists because in such a file the patterns catch some secrets and miss others,
   so keeping the rest would leak the ones missed.
3. **Otherwise redacted:** every matched value is replaced with `«redacted:<kind>»`, the rest of
   the text is kept, and one line is appended stating how many values were replaced.
4. A value equal to a registered vault secret is always replaced, and does not count toward the
   four: that match is exact, not a guess.

The thresholds are constants in code, each pointing back to this section.

Withheld content is the case described here. Its label means:

- excluded from all prompts, local and remote;
- excluded from exports;
- excluded from diagnostic bundles;
- deleted immediately rather than aged, if it was runtime-produced (RFC-0056).

The user is told, once, non-modally: *"`.env` looks like it contains credentials. It has been
excluded from AI context."* Not a blocking dialog — this is common and the user usually knows —
but not silent either, because a user who does not know their secrets are being skipped will
wonder why the model cannot see their configuration.

A redacted result is not excluded, so the model sees its text. The line appended to it reads
*"N credential-like value(s) in this result were replaced with redaction markers."* Both cases
are audited: `SecretContentWithheld` (kinds only) and `SecretContentRedacted` (kinds and the count).
Neither records a matched value.

### Rotation and revocation

- **Rotation** replaces the value under the same `secret_ref`. Consumers are unaffected; that is
  the point of references. The prior value is removed from the vault and remains registered with
  the redactor for a grace period, so a leaked old value is still filtered.
- **Deletion** removes the value. Consumers referencing it fail with `secrets.not_found`
  (RFC-0029) — clearly, rather than by producing an unauthenticated request.
- **Expiry** marks a secret expired; resolution fails and the user is prompted.

### Breach response

If a secret is believed exposed, the runtime provides the evidence to act on:

1. **Where it went** — `egress_records` (RFC-0042) filtered by the Attempts that resolved it:
   which destinations, when, how many times.
2. **What retained it** — provider retention policies recorded at call time (RFC-0026).
3. **What to purge** — the content nodes, attempts, and logs where a match was detected.

Aidos cannot rotate a credential at the provider; that is the user's action at the provider.
What it can do is answer "where has this been?" precisely, which is the question that determines
how bad an exposure is — and it is unanswerable in most systems.

## Data Model

```sql
-- ~/.aidos/secrets/vault.db  (user scope; values encrypted)
CREATE TABLE secrets (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL UNIQUE,
    kind TEXT NOT NULL,
    ciphertext BLOB NOT NULL,
    nonce BLOB NOT NULL,
    allowed_consumers_json TEXT NOT NULL DEFAULT '[]',
    created_at TEXT NOT NULL,
    expires_at TEXT,
    last_used_at TEXT,
    last_rotated_at TEXT
);

-- Audit of resolution. Project-scope; never contains a value.
CREATE TABLE secret_accesses (
    id TEXT PRIMARY KEY,
    secret_id TEXT NOT NULL,
    consumer_kind TEXT NOT NULL,      -- 'PROVIDER' | 'MCP_SERVER' | 'GIT_REMOTE'
    consumer_id TEXT NOT NULL,
    attempt_id TEXT,
    capability_id TEXT NOT NULL,
    occurred_at TEXT NOT NULL
);

-- Detections. Records that something was found, never what.
CREATE TABLE redaction_events (
    id TEXT PRIMARY KEY,
    project_id TEXT,
    boundary TEXT NOT NULL,           -- 'prompt' | 'event' | 'log' | 'export' | 'memory'
    detection_kind TEXT NOT NULL,     -- 'known_value' | 'pattern:jwt' | ...
    content_node_id TEXT,
    occurred_at TEXT NOT NULL
);
```

## Security

1. **Values never leave the vault except into a consumer at the point of use.** Not into
   sessions, prompts, the Runtime API, or any persisted record.
2. **The redactor runs unconditionally** at every boundary listed above, in every build.
3. **Known-value redaction is exact**; pattern detection is best-effort and biased toward false
   positives.
4. **Resolution requires an explicit capability naming specific secret IDs.** No wildcard grant
   exists.
5. **Detections are audited without recording values.**
6. **A tainted Run cannot resolve secrets at all** (RFC-0027) — a Run that has read untrusted
   content is denied `secrets:read` for its remainder. This is the specific mitigation for
   "read a hostile file, then use my credentials."
7. **Zeroed buffers**, not `String`, for values in memory.

## MVP

1. Vault at user scope with platform-keystore-backed encryption; passphrase fallback on Linux.
2. `secret_ref` resolution for provider adapters, MCP spawn, and Git remotes.
3. The redactor at all six boundaries, with known-value registration.
4. Pattern detection for common provider key formats, JWTs, and PEM blocks.
5. `SECRET` labelling of content containing matches, with a non-modal notice.
6. `secrets:read` capability naming specific IDs; taint denial.
7. `secret_accesses` and `redaction_events` audit.

Not in MVP: rotation grace periods, expiry prompts, the breach-response report, SSH key
management.

## Future Work

The breach-response report as a single view: where a secret went, what retained it, what to
purge.

Provider-assisted rotation for providers whose APIs support it.

Hardware-backed attestation on Android, so a secret can be bound to the device rather than only
encrypted on it.

## Implementation Amendments

Recorded 2026-11-10 with the implementation. The design above is unchanged; these are what building it settled.

1. **Key storage per platform.** Linux uses the Secret Service through `secret-tool`, macOS the Keychain through `security`, Windows DPAPI through PowerShell `ProtectedData`. The vault key is a random 256-bit key held there; on Windows the DPAPI-wrapped blob sits in `~/.aidos/secrets/vault.key.dpapi` and is useless to another user or machine. Where none of these exists, a passphrase (`AIDOS_VAULT_PASSPHRASE`) derives the key with PBKDF2-HmacSHA256 (salt and a verifier in `vault.salt`), and failing that a random key is kept in a file readable only by the owner. The last two report a weaker `KeyProtection`, and every host says so plainly.
2. **Android Keystore is not implemented.** The vault module is JVM-only and the Android host does not run the vault yet; the Android section of this RFC (the Engine's separate vault) still holds. *Superseded by amendment 10.*
3. **Ciphertext is bound to its row.** The secret's id is the AES-GCM associated data, so a ciphertext copied onto another row fails to decrypt.
4. **Audit location.** `secret_accesses` carries a non-null capability id under a foreign key, but the runtime's own resolutions have no capability. They are written to `audit_log` as `SecretResolved`. `secret_accesses` is kept for resolutions made under a `secrets:read` capability.
5. **Content found to contain secrets.** Credential-shaped content (see "Secrets found in content") is withheld from the transcript as a whole and audited (`SecretContentWithheld`); other content has its matched values replaced and is audited (`SecretContentRedacted`). Both are recorded on the audit row rather than on a content node, because no tool produces content nodes yet.
6. **Short values.** A known value shorter than four characters is not registered with the redactor: it would corrupt ordinary text more often than it would protect anything.
7. **`secrets:read` grants** are refused at grant time unless they name specific secret ids; an empty list, a blank id, `*` or `?` is rejected.
8. **Consumer allow-lists.** A secret with an allow-list can only be resolved by a named consumer (`MCP_SERVER:<server>`, `PROVIDER:<name>`, `GIT_REMOTE:<host>`); the runtime's anonymous resolve refuses it.
9. **Export.** Project files that contain credentials are left out of the archive and named in the export warnings; export signing keys (RFC-0041) can be kept in the vault (`keygen --vault`).
10. **Android host vault (2026-11-19).** On Android the Engine and the Agent are one app (D49), so the Android host has one vault, which is the Engine's vault of the 2026-08-14 amendment. Its key is a non-exportable AES-256-GCM key in the Android Keystore (`AndroidKeystoreKeyProvider`, hardware-backed where the device has a TEE or StrongBox; no user authentication, because the foreground service resolves tokens with the screen off). Android has no JDBC SQLite, so the values are not in `vault.db`: `RecordSecretsVault` keeps the same records (sealed value, kind, allow-list, timestamps) in `files/secrets/vault.json` through a `SecretRecordStore`, with the same checks as `SqliteSecretsVault`. The sealed value carries its IV, chosen by the cipher, because a Keystore key refuses a caller's IV. The Hugging Face token and the provider API keys, which were kept in plain preferences, are moved into the vault the first time it opens. The vault never falls back to plaintext: if the Keystore cannot be opened, a token reads as absent and is not saved.
11. **Tool results in the Engine's agent loop (2026-11-19).** The Engine's own agent loop (`AmpAgentRunner`, served by both the desktop and the Android Engine) now applies the "Secrets found in content" rule to every tool result, the calling app's and the Engine's own, before the model or the caller sees it (`SecretToolResultScreen` over `SecretContentPolicy`). On Android the redactor is the one the vault registers its values with; the desktop Engine's loop uses pattern detection only, because its vault may be locked.

## Implementation Files

```yaml
files:
  - agent/capability/src/jvmMain/kotlin/dev/aidos/capability/SqliteCapabilityManager.kt
  - agent/capability/src/jvmTest/kotlin/dev/aidos/capability/CapabilityTest.kt
  - agent/cli/src/jvmMain/kotlin/dev/aidos/cli/Main.kt
  - agent/cli/src/jvmMain/kotlin/dev/aidos/cli/SecretsCli.kt
  - agent/cli/src/jvmTest/kotlin/dev/aidos/cli/SecretsCliTest.kt
  - agent/daemon/src/jvmMain/kotlin/dev/aidos/daemon/RuntimeClientFactory.kt
  - agent/runtime-host/src/jvmMain/kotlin/dev/aidos/daemon/RuntimeCompositionRoot.kt
  - agent/daemon/src/jvmMain/kotlin/dev/aidos/daemon/SecretsWiring.kt
  - agent/runtime-host/src/jvmMain/kotlin/dev/aidos/daemon/SecretsWiring.kt
  - agent/daemon/src/jvmTest/kotlin/dev/aidos/daemon/SecretsWiringTest.kt
  - agent/executor/src/commonMain/kotlin/dev/aidos/executor/AgentLoopTaskRunner.kt
  - agent/executor/src/commonMain/kotlin/dev/aidos/executor/SecretScreeningResult.kt
  - agent/executor/src/commonMain/kotlin/dev/aidos/executor/EventStore.kt
  - agent/executor/src/jvmTest/kotlin/dev/aidos/executor/AgentLoopTaskRunnerTest.kt
  - agent/executor/src/jvmTest/kotlin/dev/aidos/executor/EventStoreReplayTest.kt
  - agent/git/src/jvmMain/kotlin/dev/aidos/git/GitTool.kt
  - agent/git/src/jvmMain/kotlin/dev/aidos/git/JGitProjectCloner.kt
  - agent/git/src/jvmMain/kotlin/dev/aidos/git/ValidatingHttpConnectionFactory.kt
  - agent/git/src/jvmTest/kotlin/dev/aidos/git/GitToolTest.kt
  - agent/git/src/jvmTest/kotlin/dev/aidos/git/JGitProjectClonerTest.kt
  - agent/mcp-broker/src/jvmMain/kotlin/dev/aidos/mcp/McpServerActivator.kt
  - agent/mcp-broker/src/jvmMain/kotlin/dev/aidos/mcp/McpServerStore.kt
  - agent/mcp-broker/src/jvmTest/kotlin/dev/aidos/mcp/McpServerStoreTest.kt
  - agent/mcp-core/src/jvmMain/kotlin/dev/aidos/mcp/core/McpRegistration.kt
  - agent/memory/src/jvmMain/kotlin/dev/aidos/memory/SessionMemoryStore.kt
  - agent/memory/src/jvmTest/kotlin/dev/aidos/memory/SessionMemoryTest.kt
  - agent/portability/src/jvmMain/kotlin/dev/aidos/portability/PortabilityCli.kt
  - agent/portability/src/jvmMain/kotlin/dev/aidos/portability/ProjectExporter.kt
  - agent/portability/src/jvmTest/kotlin/dev/aidos/portability/PortabilityCliTest.kt
  - agent/prompt/src/commonMain/kotlin/dev/aidos/prompt/PromptAssembler.kt
  - agent/prompt/src/jvmTest/kotlin/dev/aidos/prompt/ContextSandboxTest.kt
  - agent/settings/src/commonMain/kotlin/dev/aidos/settings/SecretRef.kt
  - agent/tunnel-manager/src/jvmMain/kotlin/dev/aidos/tunnel/TunnelManager.kt
  - agent/amp/src/commonMain/kotlin/dev/aidos/amp/AmpAgentRunner.kt
  - agent/amp/src/jvmTest/kotlin/dev/aidos/amp/AmpAgentRunnerTest.kt
  - agent/vault/src/jvmMain/kotlin/dev/aidos/vault/FileSecretRecordStore.kt
  - agent/vault/src/jvmMain/kotlin/dev/aidos/vault/RecordSecretsVault.kt
  - agent/vault/src/jvmTest/kotlin/dev/aidos/vault/RecordSecretsVaultTest.kt
  - engine/agenthost/src/main/kotlin/fi/italeino/aidos/engine/agent/SecretToolResultScreen.kt
  - engine/agenthost/src/test/kotlin/fi/italeino/aidos/engine/agent/EngineToolsTest.kt
  - engine/androidapp/src/androidMain/kotlin/fi/italeino/aidos/engine/vault/AndroidKeystoreKeyProvider.kt
  - engine/androidapp/src/androidMain/kotlin/fi/italeino/aidos/engine/vault/EngineVault.kt
  - agent/vault/src/jvmMain/kotlin/dev/aidos/vault/DesktopVault.kt
  - agent/vault/src/jvmMain/kotlin/dev/aidos/vault/KeyProviders.kt
  - agent/vault/src/jvmMain/kotlin/dev/aidos/vault/Redactor.kt
  - agent/vault/src/jvmMain/kotlin/dev/aidos/vault/SecretContentPolicy.kt
  - agent/vault/src/jvmMain/kotlin/dev/aidos/vault/SecretsVault.kt
  - agent/vault/src/jvmMain/kotlin/dev/aidos/vault/SqliteSecretsVault.kt
  - agent/vault/src/jvmTest/kotlin/dev/aidos/vault/Rfc0035RequirementsTest.kt
  - agent/vault/src/jvmTest/kotlin/dev/aidos/vault/SecretContentPolicyTest.kt
  - agent/vault/src/jvmTest/kotlin/dev/aidos/vault/VaultTest.kt
  - schema/project.sql
  - schema/user.sql
  - schema/vault.sql
  - agent/ssh-tunnel/src/jvmMain/kotlin/fi/italeino/sshtunnel/KeyGen.kt
```

## Post-MVP Work

Checklist for work beyond the MVP. Each item has a stable id; set `status` to `partial` or `done` and list the implementing `files` (checked by `scripts/rfc/postmvp.py`). The `Non-MVP Work:` header must say `None` once every item is `done`.

```yaml
post_mvp:
  - id: "0035.1"
    title: "breach-response report"
    status: todo
  - id: "0035.2"
    title: "provider-assisted rotation"
    status: todo
  - id: "0035.3"
    title: "Android hardware-backed attestation"
    status: todo
```
