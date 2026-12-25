# RFC-0003: Security

Status: Implemented 2026-11-15 (Accepted 2026-08-03). Implementation evidence: [STATUS.md](STATUS.md).
Non-MVP Work: **Remaining** (encrypted secrets at rest, OS-level sandboxing, cryptographic audit verification, capability certificates, policy language)
## Abstract

Aidos uses capability-based security to protect user data and control what AI agents can do. The runtime enforces explicit permissions: every tool access requires explicit grant, every permission is auditable and revocable, and there is no implicit trust. This RFC establishes the security model that protects the user and their projects.

## Motivation

AI systems are powerful and opaque. An uncontrolled AI agent running with full filesystem and shell access is a serious risk. Yet users want to grant AI systems enough capability to be useful.

Capability-based security resolves this tension. Instead of:
- "The AI has full access to your computer" (unsafe).
- "The AI has no access to your computer" (useless).

Aidos allows:
- "The AI can read files in this directory, write patches to this file, and run tests, but cannot modify configuration or access the network."

The security model must satisfy several properties:

1. **Fine-grained**: Permissions are specific, not blanket.
2. **Explicit**: Permissions are granted by the user, not assumed.
3. **Auditable**: All permission grants and exercises are logged.
4. **Revocable**: Permissions can be revoked immediately without affecting other sessions or operations.
5. **Composable**: A session can delegate a capability to a worker without granting its full capability set.

Traditional role-based access control (RBAC) fails on these criteria. The admin role has all permissions; there is no way to revoke just shell access. Aidos uses capability-based access control (CapBAC) instead.

## Goals

1. **Establish a capability-based access control model** that is fine-grained, auditable, and revocable.

2. **Define the threat model**: What are we protecting against? What are we not protecting against?

3. **Specify the permission categories** (filesystem, shell, network, model usage, etc.).

4. **Establish audit logging**: All permission-relevant events are logged.

5. **Define secret storage**: Credentials and API keys must be protected.

6. **Ensure that no implicit trust exists**: Every operation is checked.

## Non-goals

This RFC does not specify cryptographic details (encryption algorithms, key management). Those are implementation concerns.

This RFC does not address physical security (securing the device itself) or OS-level security (protecting against a compromised OS). We assume the OS and hardware are trustworthy.

This RFC does not address encrypted transport or authentication between frontends and runtime. That is a separate network security concern, not part of capability-based access control.

This RFC does not address collaboration security (how to share capabilities across users). Multi-user scenarios are future work; Aidos is single-user by design.

## Design

### Threat Model

The whole threat model, with attack paths, the code that implements each control, and known gaps, is in [docs/threat-model.md](../threat-model.md). The text below is the design-time summary.

The adversary Aidos is designed against is **not** someone who has already compromised the
device. It is content and code that the user's agent will read or run in the course of ordinary
work, and which the user has no reason to have inspected.

**Threat 1 (primary): Indirect prompt injection**

An attacker writes content the agent will read — a README in a vendored dependency, an issue
body, a fetched web page, an MCP server's response — containing instructions aimed at the
model. This is the highest-likelihood threat, because reading untrusted text is what a coding
agent does all day.

*What does not work:* asking the model to ignore instructions inside delimiters. That makes the
model the enforcement point, and models are not reliable enforcement points.

*Mitigation:* the danger is not that the model read the text, it is that its next tool call
carries the session's full authority. **A Run whose context has admitted untrusted content
operates under an attenuated capability set for the remainder of the Run** (RFC-0027):
in-project reversible work continues frictionlessly, while egress, secrets, out-of-project
mutation, and `UNSAFE` effects require per-call approval naming the specific tainting content.
Structural sandboxing with mandatory delimiter escaping (RFC-0025) is defence in depth.

*Residual risk:* an injected instruction can still cause in-project damage — writing nonsense
into the user's source. Git makes that reviewable and revertible. This is accepted.

**Threat 2: Hostile project content — "clone equals execution"**

The user clones or imports a project from someone else. If any project-supplied file can cause
code to run or authority to be granted, opening a repository is equivalent to running it.

*Mitigation, structural:* project configuration expresses **preferences and requests only**
(RFC-0010). It cannot contain secrets, capability grants, or executable commands. MCP servers
and plugins are registered at **user scope** and merely *requested* by name from a project
(RFC-0031, RFC-0054). Git hooks are never executed (RFC-0053). Nothing executable is fixed at
anything but build time on MOBILE (RFC-0049).

*Why this matters more than it appears:* the earlier design allowed a Git-tracked
`mcp_servers` block containing a `command` string, which made `git pull` a code-execution
primitive.

**Threat 3: Malicious or compromised tool provider**

An MCP server or plugin attempts to escalate, exfiltrate, or steer the agent.

*Mitigation:* tool providers are **capability subjects in their own right** (RFC-0018) holding
attenuated grants, rather than borrowing the calling session's authority — otherwise a hostile
provider inherits whatever the session holds. Their output is `UNTRUSTED` and taints the Run.
Spawned processes receive a **scrubbed environment** with no runtime connection token
(RFC-0055), which prevents the specific attack of a spawned MCP server connecting back to the
runtime and approving its own capability request.

*Honest limitation:* a subprocess with the same user ID is not sandboxed by virtue of being a
subprocess. On DESKTOP, platform sandboxing is applied where available; the load-bearing
controls are the attenuated grant, the scrubbed environment, and audit.

**Threat 4: Local process on the user's machine**

Another program running as the same user attempts to drive the runtime through its API.

*Mitigation:* owner-only socket permissions plus a connection token; authority-granting
commands additionally require a `user_interactive` connection (RFC-0052, RFC-0055). "Same
device implies trusted" was not a defensible model once the runtime began spawning processes it
does not trust.

**Threat 5: Runaway cost and self-amplification**

Not an attacker at all, and more likely than any of the above: an event loop between two
sessions, or an agent loop that never terminates, spending money and battery.

*Mitigation:* hard step ceilings, budgets enforced as capability constraints, causal-depth
limits, wake-rate circuit breakers, and no event replay on boot (RFC-0008, RFC-0028).

**Threat 6: Secret leakage into recorded state**

A credential reaches a prompt, an event payload, an artifact, or a diagnostic bundle. This needs
no attacker — it is the default behaviour of a system that records everything for auditability,
which this one does deliberately.

*Mitigation:* the vault holds values; consumers hold references; the redactor runs unconditionally
at every persistence and transmission boundary (RFC-0035). **A session cannot read a secret, only
cause one to be used** — which is what makes exfiltration-by-injection structurally impossible
rather than merely unlikely.

**Threat 7: Privilege escalation by a session**

A session attempts to widen its own authority, or a worker attempts to exceed its parent's.

*Mitigation:* capabilities are created only by the Capability Manager and granted only by the
user. Delegation is strictly attenuating in scope, constraints, expiry, and budget (RFC-0018,
RFC-0028). A session cannot resolve a proposal, confirm its own `IMPLEMENTS` edge, or verify its
own acceptance criteria (RFC-0012, RFC-0019) — the model may propose, run, and report, but never
confirm its own success.

**Threat 8: Session-to-session interference**

One session reads or influences another's work.

*Mitigation:* per-subject capabilities; no shared memory; coordination through artifacts and
events only. Event subscriptions are themselves capability-checked and events carry a visibility
class (RFC-0004) — without which the bus is a side channel around the entire model, since a
narrow worker could subscribe to `**` and observe everything.

**What We Do Not Protect Against:**

- **Compromised OS or hardware**: assumed trustworthy.
- **Side-channel attacks**: out of scope.
- **A coerced or careless user**: if the user approves everything, no control helps. This is why
  escalation prompts must be *rare and specific* — a design constraint, not a disclaimer. In
  particular, in-project reversible work is deliberately frictionless so that the prompts which
  do appear carry signal.
- **A malicious runtime build**: users are expected to obtain Aidos from a trusted source.
- **The model being wrong**: correctness of model output is not a security property. Git
  history and preview-before-mutate are the mitigations for bad output, not the capability
  model.

### Capability model: what the term means here

RFC-0018 defines the mechanism. Two properties are worth stating at this level, because they
determine whether the rest of this threat model holds:

- **Designation travels with authority.** A subject exercises a *named* capability, and
  hierarchical resources are reached through handles that resolve paths against their own root.
  The runtime never searches for an authority that would permit a requested operation. Without
  this, the model is an ACL keyed by session identity and Threat 1 is unmitigated.
- **Authority is contextual, not static.** The effective grant is a function of the held
  capability *and* the Run's taint (RFC-0027).

### Capability-Based Access Control

A **capability** is a token that grants access to a specific resource or operation. Capabilities have the following properties:

- **Unforgeable**: A session cannot create a capability; only the runtime can.
- **Fine-grained**: A capability grants access to specific operations (e.g., read files in /project, write to /project/src/main.rs, run shell with timeout).
- **Delegable**: A capability can be passed to a worker or subordinate session.
- **Revocable**: A capability can be revoked immediately.
- **Auditable**: Every exercise of a capability is logged.

### Permission Categories

Permissions fall into the following categories:

#### Filesystem

- **fs:read**: Read files from specified paths.
- **fs:write**: Write files to specified paths.
- **fs:delete**: Delete files from specified paths.
- **fs:metadata**: Read file metadata (size, timestamps, permissions).
- **fs:watch**: Subscribe to filesystem change events.

Each permission can be scoped to a specific directory tree. A session might have `fs:read` for `/project` and `fs:write` for `/project/src`.

#### Git

- **git:read**: Read Git history, branches, tags.
- **git:write**: Create commits, branches, tags.
- **git:push**: Push to remote repositories.
- **git:pull**: Pull from remote repositories.
- **git:worktree**: Create and manage worktrees.

#### Shell

- **shell:exec**: Execute shell commands.

This is a single broad permission because shell access is powerful. It can be further restricted by:
- Timeout (commands must complete within T seconds).
- Environment isolation (limited env vars).
- Process sandbox (via OS-level isolation).

#### Network

- **net:http**: Make HTTP/HTTPS requests.
- **net:webhook**: Receive incoming webhooks.

Each can be scoped to specific domains or IP ranges.

#### Model Usage

- **model:query**: Query a model (LLM, embedding, vision, etc.).
- **model:fine-tune**: Fine-tune a model (future).

This permission can be scoped to specific models or providers. A session might have permission to query Claude but not GPT-4.

#### AI Engine

- **ai:generate**: Generate text/code.
- **ai:analyze**: Analyze code or documents.
- **ai:plan**: Generate plans and sequences of actions.

#### Worker

- **worker:create**: Create a new session or worker.
- **worker:delegate**: Pass a capability to a worker.

#### Secrets

- **secrets:read**: Read encrypted secrets.
- **secrets:write**: Write encrypted secrets.

Secrets are not returned in plain text; they are only provided to specific operations (AI queries, tool invocations).

#### Audit

- **audit:read**: Read audit logs (restricted; only the user can do this).
- **audit:write**: Write to audit logs (internal; sessions do not have this).

### Permission Grants

Permissions are granted in one of three ways:

#### Explicit Grant

The user explicitly grants a permission via the frontend or configuration. This creates an audit log entry and stores the capability in the session's capability set.

```
User: "Session S, I grant you fs:write:/project/src"
System: Creates capability, logs grant, adds to session.
```

#### Implicit Grant from User Intent

When the user requests an action that requires a permission the session doesn't have, the system prompts the user to approve it.

```
Session: "I need to write a patch to /project/src/main.rs"
System: Session lacks fs:write:/project/src
System: Prompt user: "Allow session to write to /project/src?"
User: "Yes"
System: Grant capability, log, proceed.
```

#### Default Capabilities

Some sessions may have default capabilities assigned by the project configuration. For example, a coding session might always have `fs:read:/project` and `fs:write:/project/src`.

### Revocation

Permissions can be revoked immediately:

```
User: "Revoke fs:write from Session S"
System: Removes capability, logs revocation
System: Future operations by S requiring fs:write are denied
System: In-flight operations are canceled/rolled back where possible
```

Revocation is immediate and complete. A revoked capability cannot be exercised, even if the session has a stale copy of it.

### Audit Logging

Every permission-relevant event is logged:

- **Permission Grant**: Who granted it, when, which capability, to which session.
- **Permission Revocation**: Who revoked it, when, which capability, from which session.
- **Permission Exercise**: Which session, when, which operation, on which resource, success or denial reason.

Logs are immutable and tamper-evident (stored in Git or signed).

### Secret Storage

Credentials (API keys, passwords, private keys) are stored encrypted at rest:

1. Each project has a master encryption key (user-provided or derived from a passphrase).
2. Secrets are encrypted with this key.
3. Secrets are only decrypted when needed (e.g., when making an API call).
4. Decrypted secrets are held in memory briefly and wiped when no longer needed.
5. Secrets are never logged or included in artifacts.

The MVP may omit encryption at rest. Future versions should support it.

### Isolation

Sessions are isolated from each other:

- **Memory**: Separate processes or isolated memory spaces.
- **Storage**: Sessions do not directly access each other's data (they communicate through artifacts and events).
- **Capabilities**: Each session has its own capability set.

Process-level isolation (separate processes per session) is recommended for shell execution to prevent cross-contamination.

### No Implicit Trust

The entire security model is based on the principle that nothing is implicitly trusted:

- Sessions do not have implicit access to resources.
- External tools do not have implicit access to secrets or files.
- Frontends must authenticate with the runtime.
- Operations do not proceed without explicit permission checks.

## Data Model

> **Schema note.** `schema/project.sql` is the canonical DDL. The block below is the same
> definition, reproduced here so this RFC is readable on its own; where the two ever differ,
> the schema file governs and this RFC is the bug.

### The audit log

The audit log is the security record. It is append-only, `PERMANENT` retention (RFC-0056), and
**cannot be disabled, sampled, or dropped under pressure** — it is not a log level (RFC-0037).

```sql
CREATE TABLE audit_log (
    id            TEXT PRIMARY KEY,
    project_id    TEXT NOT NULL,
    sequence      INTEGER NOT NULL,
    occurred_at   TEXT NOT NULL,
    kind          TEXT NOT NULL,           -- CapabilityGranted, ToolInvoked, SecretResolved, ...
    actor_kind    TEXT NOT NULL,           -- USER|SESSION|WORKER|MCP_SERVER|PLUGIN|RUNTIME
    actor_id      TEXT NOT NULL,
    device_id     TEXT NOT NULL,           -- RFC-0046
    subject_ref   TEXT,                    -- what was acted upon
    capability_id TEXT,                    -- the authority exercised, where applicable
    detail_json   TEXT NOT NULL DEFAULT '{}',  -- redacted before write (RFC-0035)
    signature     TEXT,                    -- reserved; never written in v1 (RFC-0046)
    FOREIGN KEY (project_id) REFERENCES projects(id)
);

CREATE UNIQUE INDEX idx_audit_sequence ON audit_log(project_id, sequence);
CREATE INDEX idx_audit_actor ON audit_log(actor_kind, actor_id, occurred_at);
CREATE INDEX idx_audit_kind  ON audit_log(project_id, kind, occurred_at);
```

Four properties are structural rather than conventional:

- **Two-column actor attribution** (`actor_kind`, `actor_id`), never one polymorphic identifier
  (RFC-0046). A single `created_by TEXT` meaning "session or user" cannot be joined, cannot carry
  a foreign key, and is ambiguous whenever a UUID could be either.
- **`RUNTIME` is a real actor.** Crash recovery transitions Runs, migrations rewrite rows, and
  compaction discards payloads. Attributing those to the user would be a lie; attributing them to
  nothing would leave unexplained changes in the record.
- **`detail_json` is redacted before it is written** (RFC-0035). Tool errors routinely embed
  command lines, and command lines routinely embed credentials.
- **`signature` exists and stays empty in v1.** A signature scheme designed against no threat
  model and no key management would be worse than none — but the column must exist now, because
  this is the table that must never be rewritten.

The `sequence` is per project and monotonic, so a gap is detectable. Detection is the point: an
audit log whose deletions are invisible is not an audit log.

## Data Model

### Capability

```
Capability {
  id: UUID
  permission: PermissionType        # fs:read, git:write, model:query, etc.
  session_id: UUID
  granted_at: Timestamp
  granted_by: UserId | "system"
  resource_scope: String?           # /project/src, domain.com, etc.
  constraints: Map<String, Any>?    # timeout, env, etc.
  revoked_at: Timestamp?
  revoked_by: UserId | "system"?
}
```

### AuditLogEntry

```
AuditLogEntry {
  id: UUID
  timestamp: Timestamp
  actor: UserId | SessionId
  action: AuditAction               # Permission grant/revoke, operation attempt
  resource: String?
  permission: String?
  success: Boolean
  reason: String?                   # If denied, why
  details: Map<String, Any>?
}
```

## Security Considerations

### Threat: Malicious Prompt Injection

An attacker tries to trick an AI session into bypassing permission checks. Mitigation: Permission checks are performed by the runtime, not by the session. The session cannot bypass them.

### Threat: Capability Hijacking

An attacker tries to steal a capability from a session. Mitigation: Capabilities are tied to session identity. They cannot be transferred or forged. Capabilities are stored securely (encrypted at rest).

### Threat: Denial of Service

An attacker creates many sessions or triggers many events to exhaust resources. Mitigation: The system enforces quotas (max sessions per project, max events per second, etc.).

### Threat: Time-of-Check-Time-of-Use (TOCTOU)

The permission is checked, but then revoked before the operation. Mitigation: Operations are atomic. The permission check and operation are in a single transaction.

## MVP

The MVP security model includes:

1. **Capability-based access control** for filesystem, Git, and shell.
2. **Explicit permission grants** (user grants permissions via configuration or prompts).
3. **Audit logging** (all permission exercises are logged).
4. **Session isolation** (separate processes for shell execution).
5. **Secret storage** (unencrypted initially, but accessed through a secrets manager API).
6. **Permission revocation** (user can revoke permissions immediately).

The MVP does not include:
- Encrypted secrets at rest (future).
- Advanced OS-level sandboxing (future).
- Cryptographic verification of audit logs (future).
- Multi-user permission delegation (future).

## Future Work

### Encrypted Secrets

Secrets should be encrypted at rest with a user-provided key. The encryption key can be:
- Derived from a user passphrase.
- Stored in a hardware security module (HSM) or TPM.
- Managed by the OS keychain.

### OS-Level Sandboxing

For sensitive workloads (untrusted tools, experimental AI systems), Aidos should support OS-level sandboxing:
- Linux: seccomp, cgroups.
- macOS: sandbox, restricted entitlements.
- Android: native app sandboxing.

### Zero-Knowledge Proofs

Future versions could support zero-knowledge proofs of capability exercises, allowing third-party verification without revealing sensitive details.

### Capability Certificates

Capabilities could be signed and transferred (with user approval) to workers or other sessions, enabling secure delegation.

### Network Security

When distributed execution is added:
- Capabilities should be transmitted securely (TLS, signed).
- Frontends should authenticate with the runtime.
- Remote sessions should be encrypted end-to-end.

### Policy Language

A domain-specific language for permission policies:
```
allow fs:read on /project
allow fs:write on /project/src
allow shell:exec with timeout 60s
deny network:*
```

This allows projects to express complex policies declaratively.

### Revocation epoch fix (2026-11-15)

`SqliteCapabilityManager.revoke` bumps the project's revocation epoch so caches and open handles re-read. `validate` also denies any grant whose stored epoch is below the current one, so every grant issued before the bump was silently revoked along with the one the user meant: revoking one capability killed all the project's other grants. Surviving grants are now re-stamped to the new epoch in the same transaction, and `CapabilityTest` has a test that an unrelated grant stays valid after another is revoked.

## Implementation Files

```yaml
files:
  - agent/capability/src/jvmMain/kotlin/dev/aidos/capability/SqliteCapabilityManager.kt
  - agent/broker/src/commonMain/kotlin/dev/aidos/broker/AuditLog.kt
  - agent/broker/src/commonMain/kotlin/dev/aidos/broker/AuditVerifier.kt
  - agent/broker/src/commonMain/kotlin/dev/aidos/broker/ToolBroker.kt
  - agent/runtime-host/src/jvmMain/kotlin/dev/aidos/daemon/RuntimeCompositionRoot.kt
  - agent/broker/src/jvmTest/kotlin/dev/aidos/broker/AuditTest.kt
  - agent/broker/src/jvmTest/kotlin/dev/aidos/broker/AuditIntegrityTest.kt
  - schema/project.sql
  - agent/vault/src/jvmMain/kotlin/dev/aidos/vault/KeyProviders.kt
  - agent/vault/src/jvmMain/kotlin/dev/aidos/vault/SqliteSecretsVault.kt
  - agent/vault/src/jvmTest/kotlin/dev/aidos/vault/Rfc0035RequirementsTest.kt
  - engine/enginehost/src/jvmTest/kotlin/fi/italeino/aidos/engine/http/EngineHttpServerHardeningTest.kt
```

## Post-MVP Work

Checklist for work beyond the MVP. Each item has a stable id; set `status` to `partial` or `done` and list the implementing `files` (checked by `scripts/rfc/postmvp.py`). The `Non-MVP Work:` header must say `None` once every item is `done`.

```yaml
post_mvp:
  - id: "0003.1"
    title: "encrypted secrets at rest"
    status: done
    done_when: "Secrets are stored as AES-256-GCM ciphertext in the vault database"
    files:
      - agent/vault/src/jvmMain/kotlin/dev/aidos/vault/SqliteSecretsVault.kt
      - agent/vault/src/jvmMain/kotlin/dev/aidos/vault/KeyProviders.kt
      - agent/vault/src/jvmTest/kotlin/dev/aidos/vault/Rfc0035RequirementsTest.kt
  - id: "0003.2"
    title: "OS-level sandboxing"
    status: todo
  - id: "0003.3"
    title: "cryptographic audit verification"
    status: todo
  - id: "0003.4"
    title: "capability certificates"
    status: todo
  - id: "0003.5"
    title: "policy language"
    status: todo
```
