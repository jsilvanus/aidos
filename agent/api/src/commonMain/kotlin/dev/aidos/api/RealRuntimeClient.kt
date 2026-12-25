package dev.aidos.api

import app.cash.sqldelight.db.QueryResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import app.cash.sqldelight.db.SqlDriver
import dev.aidos.broker.AuditLog
import dev.aidos.identity.ProjectRegistry
import dev.aidos.identity.ProjectType
import dev.aidos.identity.UuidV7Generator
import dev.aidos.identity.applyTypeDefaults
import dev.aidos.settings.SettingsWriter
import dev.aidos.intent.DerivedStatusComputer
import dev.aidos.intent.EffectiveDispatchPolicy
import dev.aidos.intent.IntentActorKind
import dev.aidos.intent.IntentCycleDetector
import dev.aidos.intent.IntentEdgeKind
import dev.aidos.intent.IntentEdgeRecord
import dev.aidos.intent.IntentGraphRepository
import dev.aidos.intent.IntentLifecycle
import dev.aidos.intent.IntentMinLocality
import dev.aidos.intent.IntentNodeRecord
import dev.aidos.intent.IntentNodeStatusView
import dev.aidos.intent.IntentOperation
import dev.aidos.intent.IntentProposal
import dev.aidos.intent.IntentProposalEngine
import dev.aidos.intent.IntentSnapshotCodec
import dev.aidos.intent.ProposalResolutionDecision
import dev.aidos.intent.SnapshotReconcileResult
import dev.aidos.intent.checkStartable
import dev.aidos.kernel.ActorKind
import dev.aidos.kernel.ActorRef
import dev.aidos.kernel.AvailabilityReport
import dev.aidos.kernel.FileDiff
import dev.aidos.kernel.PlatformProfile
import dev.aidos.kernel.ProjectId
import dev.aidos.kernel.TaskKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant

/**
 * Real RuntimeClient implementation (RFC-0052, M9+).
 *
 * This is the production implementation of RuntimeClient that replaces MockRuntimeClient.
 * It maintains the same resumable event stream and structured diff semantics as the mock
 * but is structured to integrate with real services (storage, capability manager, git tool, etc.)
 * as they become available.
 *
 * Project, session, and (when no [runExecutor] is wired) run state hydrates from the project's
 * own `state.db` whenever [projectDbFactory] is wired -- unwired, everything falls back to the
 * pre-persistence in-memory-only behavior (PIPELINE.md "`RealRuntimeClient` is still in-memory").
 * As Phase 4 progresses:
 * - GitService will provide real diff operations
 * - KnowledgeService will provide semantic search
 * - CapabilityManager will enforce permissions (already available)
 *
 * Event stream is resumable via [EventFilter.sinceSequence] (RFC-0004):
 * buffered events with sequence > sinceSequence are replayed before the live stream continues,
 * allowing clients to reconnect and receive the gap.
 */
/** RFC-0124 Gates: parked tool arguments are shown truncated; the full call stays in `tool_calls`. */
private const val PARKED_ARGUMENTS_MAX_CHARS = 4000

class RealRuntimeClient : RuntimeClient {

    // ── Mutable state ──────────────────────────────────────────────────────────
    // For MVP, these are in-memory. Persistent storage arrives with Phase 4.

    private val _projects = mutableMapOf<String, ProjectSummary>()
    private val _projectPaths = mutableMapOf<String, String>()  // projectId → filesystem path
    private val _sessions = mutableMapOf<String, SessionSummary>()
    private val _runs = mutableMapOf<String, RunSummary>()
    private val _capabilities = mutableMapOf<String, CapabilitySummary>()
    private val _pendingCapabilities = mutableListOf<PendingCapabilityRequest>()

    /** runId → projectId, populated in `sessions.send()`. Lets `approveEffect`/`denyEffect` open
     *  the right project driver from a bare runId, without widening either method's signature. */
    private val _runProjectIds = mutableMapOf<String, String>()

    /** Buffered events with sequence numbers for sinceSequence replay (RFC-0004). */
    private val _eventBuffer = mutableListOf<SequencedEvent>()
    private val _eventFlow = MutableSharedFlow<SequencedEvent>(extraBufferCapacity = 256)
    private var _nextSequence = 1L

    private var _idCounter = 1

    /**
     * Optional knowledge service backend (Phase 2 integration).
     * Wired by external infrastructure (e.g., AppComponent in androidapp).
     */
    var knowledgeService: KnowledgeService? = null

    /** RFC-0049: current runtime platform profile, set by composition root / host. */
    var runtimeProfile: PlatformProfile = PlatformProfile.DESKTOP

    /** RFC-0049: evaluates project `[requirements]` against the current platform profile. */
    var availabilityEvaluator: ((projectId: String, projectPath: String?) -> AvailabilityReport)? = null

    // ── Persistent storage (RFC-0010, RFC-0040) ───────────────────────────────
    // All three are unset by default, preserving the pre-Phase-4 in-memory-only behavior.
    // Wired by external infrastructure once available (JVM: daemon's RuntimeClientFactory;
    // Android's own driver/locker wiring is follow-up work, same status as capability's
    // SqliteDirHandle -- not guessed at here).

    /** user.db driver, for the project registry (project_id -> path cache). */
    var userDriver: SqlDriver? = null

    /** Opens (creating and migrating if needed) a project's own `.aidos/state.db`. */
    var projectDbFactory: ((projectRootPath: String) -> SqlDriver)? = null

    /** RFC-0055 per-project advisory locking. */
    var projectLocker: ProjectLocker? = null

    /**
     * Base directory for [ProjectLocation.RuntimeManaged]/[ProjectLocation.CloneOf] projects --
     * "the runtime picks the directory from its storage root" (that sealed interface's own doc
     * comment). Unset keeps the pre-persistence placeholder (`/projects/<slug>`, never real I/O
     * against it); once [projectDbFactory] is wired for real, this must be too, or project
     * creation fails opening a `state.db` under a path nothing owns.
     */
    var runtimeManagedProjectsRoot: String? = null

    /**
     * Creates the durable Run for a user message (RFC-0008/0009), once storage is wired.
     * Unset preserves the pre-persistence in-memory `RunSummary`/`RunResult.Accepted` stub in
     * `sessions.send()` below. See [RunExecutor]'s own doc comment for why this is a seam rather
     * than `RealRuntimeClient` depending on `executor` directly (a module cycle).
     */
    var runExecutor: RunExecutor? = null

    /**
     * Resolves a Run parked on `CAPABILITY_APPROVAL` (RFC-0008 step 8d), once storage is wired.
     * Unset preserves the pre-wiring no-op stub `approveEffect`/`denyEffect` had before this seam
     * existed. See [EffectApprovalGateway]'s own doc comment for why this is a seam rather than
     * `RealRuntimeClient` depending on `executor` directly (a module cycle, same as [runExecutor]).
     */
    var effectApprovalGateway: EffectApprovalGateway? = null

    /** Optional project lifecycle port (RFC-0002, RFC-0010) for archiving (`CLOSED`) and
     * FK-ordered project deletion. Unset preserves the pre-wiring in-memory/unregister behavior.
     */
    var projectLifecycle: ProjectLifecyclePort? = null

    /** Optional structured Git diff/commit service (RFC-0052). */
    var diffService: DiffService? = null

    /** Optional secure clone implementation for [ProjectLocation.CloneOf]. */
    var projectCloner: ProjectCloner? = null

    /** Persists the clone's egress evidence after its project database exists. */
    var onProjectClone: ((driver: SqlDriver, projectId: String, audit: ProjectCloneAudit) -> Unit)? = null

    /** Optional hook run after a project is created (e.g. RFC-0054 `.gitignore` entry for `.aidos/`). */
    var onProjectCreate: ((projectPath: String) -> Unit)? = null

    /** Optional hook run when a project is opened (e.g. RFC-0053 repo fingerprint check). */
    var onProjectOpen: (suspend (projectId: String, driver: SqlDriver) -> Unit)? = null

    /**
     * Builds the real capability manager for a project's database. Set by hosts that have one (the daemon).
     * With it, a `SHELL_EXEC` grant, list and revoke are written to and read from the project's own
     * `capabilities` table (RFC-0033, RFC-0018), which is what the tools check; without it every grant
     * stays the in-memory placeholder it was.
     */
    var capabilityManagerFor: ((SqlDriver) -> dev.aidos.kernel.CapabilityManager)? = null

    /** Capabilities written through [capabilityManagerFor] in this process: id -> project, so revoke finds the right database. */
    private val _realCapabilityProjects = mutableMapOf<String, String>()

    /** Optional hook run when a session is archived (e.g. RFC-0032/0053 worker-ref pruning). */
    var onSessionArchive: (suspend (sessionId: String, projectId: String, projectPath: String?) -> Unit)? = null

    /** Releases all held project locks and closes open project drivers on daemon shutdown (RFC-0055). */
    fun shutdown() {
        projectLocker?.releaseAll()
        _bridges.keys.toList().forEach { stopEventBridge(it) }
        _openProjectDrivers.values.forEach { runCatching { it.close() } }
        _openProjectDrivers.clear()
    }

    /** Recorded on every Run for provenance (RFC-0049); no device-profile detection exists here. */
    var platformProfile: PlatformProfile = PlatformProfile.DESKTOP

    /** No network-reachability detection exists here; callers wire this once one does. */
    var networkAvailable: Boolean = false

    /** Real DeviceIdentity (RFC-0046). When unset, resolved from userDriver or falls back to instanceId. */
    var deviceIdentity: dev.aidos.identity.DeviceIdentity? = null

    val resolvedDeviceId: String
        get() = deviceIdentity?.deviceId?.value ?: userDriver?.let {
            dev.aidos.identity.DeviceIdentityStore(it).getOrRegister(platformProfile).deviceId.value
        } ?: instanceId

    private val instanceId: String by lazy { UuidV7Generator().next() }

    // Project and session ids are persisted (once userDriver/projectDbFactory are wired) and must
    // survive process restarts without colliding -- nextId()'s counter resets to 1 every
    // construction, which is safe for the still-in-memory-only entity types below but not for
    // these two.
    private val projectIdGen = UuidV7Generator()
    private val sessionIdGen = UuidV7Generator()
    private val runIdGen = UuidV7Generator()
    // Intent node, edge, proposal and audit ids are persisted in the project database, so they
    // need the same restart-safe generator as the ids above; nextId() restarts at aidos-1.
    private val intentIdGen = UuidV7Generator()
    // `tasks` rows written by the persistent send path (RFC-0008) are persisted too.
    private val taskIdGen = UuidV7Generator()

    private val _openProjectDrivers = mutableMapOf<String, SqlDriver>()
    private val _inMemoryIntents = InMemoryIntentCommands(
        nextId = ::nextId,
        nowIso = { Clock.System.now().toString() },
    )

    private fun projectRegistry(): ProjectRegistry? =
        userDriver?.let { ProjectRegistry(it, projectIdGen) }

    private fun resolveProjectDriver(projectId: String): SqlDriver? {
        _openProjectDrivers[projectId]?.let { return it }
        val path = _projectPaths[projectId]
            ?: projectRegistry()?.resolveById(ProjectId(projectId))?.getOrNull()
            ?: return null
        return ensureProjectDriverOpen(projectId, path)
    }

    private fun intentCycleDetector(driver: SqlDriver): IntentCycleDetector = IntentCycleDetector(
        driver = driver,
        audit = AuditLog(driver, resolvedDeviceId),
        idGen = { intentIdGen.next() },
        nowIso = { Clock.System.now().toString() },
    )

    private fun intentRepository(driver: SqlDriver): IntentGraphRepository = IntentGraphRepository(
        driver = driver,
        cycleDetector = intentCycleDetector(driver),
        idGen = { intentIdGen.next() },
        nowIso = { Clock.System.now().toString() },
    )

    private fun intentProposalEngine(driver: SqlDriver): IntentProposalEngine = IntentProposalEngine(
        driver = driver,
        audit = AuditLog(driver, resolvedDeviceId),
        cycleDetector = intentCycleDetector(driver),
        idGen = { intentIdGen.next() },
        nowIso = { Clock.System.now().toString() },
    )

    private fun intentSnapshotCodec(driver: SqlDriver): IntentSnapshotCodec = IntentSnapshotCodec(
        driver = driver,
        nowIso = { Clock.System.now().toString() },
        cycleDetector = intentCycleDetector(driver),
    )

    /**
     * `scope` for a shell grant is `shell:<working directory relative to the project>` optionally followed by
     * `|cmd1,cmd2` to allow only those programs (no shell is used then). Null when this host cannot persist
     * capabilities or the session is unknown, so the caller falls back to the placeholder behaviour.
     */
    private suspend fun realShellGrant(request: GrantCapabilityRequest): CapabilityResult? {
        val factory = capabilityManagerFor ?: return null
        val session = _sessions[request.sessionId] ?: return null
        val driver = _openProjectDrivers[session.projectId] ?: return null
        val spec = request.scope?.removePrefix("shell:")?.takeIf { request.scope.startsWith("shell:") } ?: "."
        val dir = spec.substringBefore('|').ifBlank { "." }
        val commands = if ('|' in spec) spec.substringAfter('|').split(',').map { it.trim() }.filter { it.isNotEmpty() } else null
        val result = factory(driver).grant(
            subjectId = request.sessionId,
            subjectKind = dev.aidos.kernel.SubjectKind.SESSION,
            permission = dev.aidos.kernel.Permission.SHELL_EXEC,
            scope = dev.aidos.kernel.CapabilityScope.Shell(ProjectId(session.projectId), dir, commands),
            constraints = dev.aidos.kernel.CapabilityConstraints(),
            expiresAt = request.expiresAt,
            grantedBy = dev.aidos.kernel.UserId("user"),
        )
        return result.fold(
            onSuccess = {
                _realCapabilityProjects[it.id.value] = session.projectId
                CapabilityResult.Success(it.id.value)
            },
            onFailure = { CapabilityResult.Error("capability.grant_failed", it.message ?: "grant refused") },
        )
    }

    private suspend fun realCapabilitiesFor(sessionId: String): List<CapabilitySummary> {
        val factory = capabilityManagerFor ?: return emptyList()
        val session = _sessions[sessionId] ?: return emptyList()
        val driver = _openProjectDrivers[session.projectId] ?: return emptyList()
        val now = Clock.System.now()
        return factory(driver).loadForSubject(sessionId)
            .filter { it.revokedAt == null && (it.expiresAt == null || it.expiresAt!! > now) }
            .map { cap ->
                _realCapabilityProjects[cap.id.value] = session.projectId
                val scope = when (val sc = cap.scope) {
                    is dev.aidos.kernel.CapabilityScope.Shell ->
                        "shell:${sc.workingDirectory}" + (sc.allowedCommands?.let { "|" + it.joinToString(",") } ?: "")
                    else -> null
                }
                CapabilitySummary(cap.id.value, cap.permission.name, scope, cap.expiresAt)
            }
    }

    /**
     * RFC-0113: `scope` for a `BLINDED_QUERY` or `MESSAGE_SEND` grant is `bridge:` followed by `;`-separated
     * `schemas=A,B`, `targets=<projectId>,...` and `channels=sms,matrix` lists, for example
     * `bridge:schemas=CheckAvailability;targets=life-1`. A list that is left out is empty, which allows
     * nothing: cross-project authority is always named. Returns null (placeholder behaviour) when this
     * host cannot persist capabilities or the session is unknown.
     */
    private suspend fun realBridgeGrant(request: GrantCapabilityRequest): CapabilityResult? {
        val factory = capabilityManagerFor ?: return null
        val session = _sessions[request.sessionId] ?: return null
        val driver = _openProjectDrivers[session.projectId] ?: return null
        val parts = request.scope?.removePrefix("bridge:").orEmpty().split(';')
            .mapNotNull { part -> part.split('=', limit = 2).takeIf { it.size == 2 } }
            .associate { (key, value) -> key.trim() to value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet() }
        val permission = dev.aidos.kernel.Permission.valueOf(request.permission)
        val result = factory(driver).grant(
            subjectId = request.sessionId,
            subjectKind = dev.aidos.kernel.SubjectKind.SESSION,
            permission = permission,
            scope = dev.aidos.kernel.CapabilityScope.Bridge(
                allowedQuerySchemas = parts["schemas"].orEmpty(),
                targetProjectIds = parts["targets"].orEmpty(),
                allowedChannels = parts["channels"].orEmpty(),
            ),
            constraints = dev.aidos.kernel.CapabilityConstraints(),
            expiresAt = request.expiresAt,
            grantedBy = dev.aidos.kernel.UserId("user"),
        )
        return result.fold(
            onSuccess = {
                _realCapabilityProjects[it.id.value] = session.projectId
                CapabilityResult.Success(it.id.value)
            },
            onFailure = { CapabilityResult.Error("capability.grant_failed", it.message ?: "grant refused") },
        )
    }

    private fun parkedEgressIn(projectId: String, driver: SqlDriver): List<ParkedEgressRequest> {
        val parked = driver.executeQuery(
            identifier = null,
            sql = "SELECT run_id, operation_detail_json FROM continuations WHERE suspended_operation = 'TOOL_CALL'",
            mapper = { cursor ->
                val out = mutableListOf<Pair<String, String>>()
                while (cursor.next().value) out += cursor.getString(0)!! to cursor.getString(1)!!
                QueryResult.Value(out)
            },
            parameters = 0,
        ).value
        return parked.mapNotNull { (runId, detailJson) ->
            // The continuation names the one call that is parked; a Run's history may hold others.
            val detail = runCatching { Json.parseToJsonElement(detailJson).jsonObject }.getOrNull() ?: return@mapNotNull null
            if (detail["toolName"]?.jsonPrimitive?.content != "message:send") return@mapNotNull null
            val callId = detail["callId"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val argumentsJson = driver.executeQuery(
                identifier = null,
                sql = "SELECT arguments_json FROM tool_calls WHERE call_id = ? AND tool_name = 'message:send'",
                mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null) },
                parameters = 1,
            ) { bindString(0, callId) }.value ?: return@mapNotNull null
            val arguments = runCatching { Json.parseToJsonElement(argumentsJson).jsonObject }.getOrNull() ?: return@mapNotNull null
            fun arg(name: String) = arguments[name]?.jsonPrimitive?.content
            ParkedEgressRequest(
                runId = runId,
                projectId = projectId,
                channel = arg("channel") ?: return@mapNotNull null,
                recipient = arg("recipient") ?: return@mapNotNull null,
                payload = arg("payload") ?: return@mapNotNull null,
                reason = arg("reason"),
            )
        }
    }

    /** RFC-0124 Gates: every parked TOOL_CALL except message:send, read from durable state like [parkedEgressIn]. */
    private fun parkedEffectsIn(projectId: String, driver: SqlDriver): List<ParkedEffectRequest> {
        val parked = driver.executeQuery(
            identifier = null,
            sql = "SELECT run_id, task_id, operation_detail_json FROM continuations WHERE suspended_operation = 'TOOL_CALL'",
            mapper = { cursor ->
                val out = mutableListOf<Triple<String, String, String>>()
                while (cursor.next().value) out += Triple(cursor.getString(0)!!, cursor.getString(1)!!, cursor.getString(2)!!)
                QueryResult.Value(out)
            },
            parameters = 0,
        ).value
        return parked.mapNotNull { (runId, taskId, detailJson) ->
            val detail = runCatching { Json.parseToJsonElement(detailJson).jsonObject }.getOrNull() ?: return@mapNotNull null
            val toolName = detail["toolName"]?.jsonPrimitive?.content ?: return@mapNotNull null
            if (toolName == "message:send") return@mapNotNull null
            val callId = detail["callId"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val argumentsJson = driver.executeQuery(
                identifier = null,
                sql = "SELECT arguments_json FROM tool_calls WHERE call_id = ?",
                mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null) },
                parameters = 1,
            ) { bindString(0, callId) }.value ?: return@mapNotNull null
            val runTaint = driver.executeQuery(
                identifier = null,
                sql = "SELECT taint_level FROM runs WHERE id = ?",
                mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null) },
                parameters = 1,
            ) { bindString(0, runId) }.value ?: return@mapNotNull null
            ParkedEffectRequest(
                runId = runId,
                taskId = taskId,
                projectId = projectId,
                toolName = toolName,
                argumentsJson = argumentsJson.take(PARKED_ARGUMENTS_MAX_CHARS),
                runTaint = runTaint,
            )
        }
    }

    /** Opens (or reuses an already-open) driver for a project's own state.db. */
    private fun ensureProjectDriverOpen(id: String, path: String): SqlDriver? {
        val dbFactory = projectDbFactory ?: return null
        _openProjectDrivers[id]?.let { return it }
        val driver = dbFactory(path)
        _openProjectDrivers[id] = driver
        startEventBridge(id, driver)
        return driver
    }

    /**
     * RFC-0052: when enabled (hosts that run or share an executor, e.g. the daemon), tails the
     * project's `events` table and republishes executor activity to subscribers.
     */
    var liveEventBridgeEnabled: Boolean = false

    private val _bridges = mutableMapOf<String, Pair<RuntimeEventBridge, Job>>()
    private val _bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun startEventBridge(projectId: String, driver: SqlDriver) {
        if (!liveEventBridgeEnabled || projectId in _bridges) return
        val bridge = RuntimeEventBridge(projectId, driver, ::emit, ::nextId)
        _bridges[projectId] = bridge to bridge.start(_bridgeScope)
    }

    private fun stopEventBridge(projectId: String) {
        _bridges.remove(projectId)?.second?.cancel()
    }

    /** One synchronous poll of [projectId]'s event tail; for hosts and tests that drive it themselves. */
    fun pollEventBridgeOnce(projectId: String) {
        _bridges[projectId]?.first?.pollOnce()
    }

    /** Reads a project's own `projects` row and populates the in-memory cache from it. */
    private fun hydrateProjectSummary(id: String, path: String): ProjectSummary? {
        val driver = ensureProjectDriverOpen(id, path) ?: return null
        val row = driver.executeQuery(
            identifier = null,
            sql = "SELECT name, description, created_at FROM projects WHERE id = ?",
            mapper = { cursor ->
                QueryResult.Value(
                    if (cursor.next().value) {
                        Triple(cursor.getString(0)!!, cursor.getString(1), cursor.getString(2)!!)
                    } else {
                        null
                    }
                )
            },
            parameters = 1,
        ) { bindString(0, id) }.value ?: return null

        val (name, description, createdAtIso) = row
        val createdAt = Instant.parse(createdAtIso)
        val summary = ProjectSummary(
            id = id, name = name, description = description ?: "",
            projectPath = path, createdAt = createdAt, lastActiveAt = createdAt,
            sessionCount = _sessions.values.count { it.projectId == id },
        )
        _projects[id] = summary
        _projectPaths[id] = path
        return summary
    }

    /** Reads a session's own `sessions` row plus its run count, and populates the in-memory cache. */
    private fun hydrateSessionSummary(driver: SqlDriver, projectId: String, id: String): SessionSummary? {
        val row = driver.executeQuery(
            identifier = null,
            sql = "SELECT name, role, state, created_at, last_active_at FROM sessions WHERE id = ?",
            mapper = { cursor ->
                QueryResult.Value(
                    if (cursor.next().value) {
                        listOf(
                            cursor.getString(0)!!, cursor.getString(1)!!, cursor.getString(2)!!,
                            cursor.getString(3)!!, cursor.getString(4)!!,
                        )
                    } else {
                        null
                    }
                )
            },
            parameters = 1,
        ) { bindString(0, id) }.value ?: return null

        val (name, role, state, createdAtIso, lastActiveAtIso) = row
        val runCount = driver.executeQuery(
            identifier = null,
            sql = "SELECT COUNT(*) FROM runs WHERE session_id = ?",
            mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0)!! else 0L) },
            parameters = 1,
        ) { bindString(0, id) }.value

        val summary = SessionSummary(
            id = id, projectId = projectId, name = name,
            role = SessionRole.valueOf(role), state = SessionState.valueOf(state),
            createdAt = Instant.parse(createdAtIso), lastActiveAt = Instant.parse(lastActiveAtIso),
            runCount = runCount.toInt(),
        )
        _sessions[id] = summary
        return summary
    }

    /** Reads a session's `runs` rows, newest first, capped at 50 (no UI shows more at once). */
    private fun readRunsForSession(driver: SqlDriver, sessionId: String): List<RunSummary> =
        driver.executeQuery(
            identifier = null,
            sql = "SELECT id, state, started_at, ended_at, step_index FROM runs " +
                "WHERE session_id = ? ORDER BY started_at DESC LIMIT 50",
            mapper = { cursor ->
                val runs = mutableListOf<RunSummary>()
                while (cursor.next().value) {
                    runs.add(
                        RunSummary(
                            id = cursor.getString(0)!!,
                            state = cursor.getString(1)!!,
                            startedAt = Instant.parse(cursor.getString(2)!!),
                            endedAt = cursor.getString(3)?.let { Instant.parse(it) },
                            stepCount = (cursor.getLong(4) ?: 0L).toInt(),
                        )
                    )
                }
                QueryResult.Value(runs)
            },
            parameters = 1,
        ) { bindString(0, sessionId) }.value

    private fun lockedByOtherError(outcome: ProjectLockOutcome.HeldByOther): ProjectResult.Error =
        ProjectResult.Error(
            "runtime.locked_by_other_instance",
            "Project path is locked by another Aidos instance (${outcome.instanceId}, since ${outcome.acquiredAt})",
        )

    private fun recordLockBreak(
        driver: SqlDriver,
        projectId: String,
        outcome: ProjectLockOutcome.AcquiredAfterBreakingStale,
        nowIso: String,
    ) {
        val auditId = projectIdGen.next()
        val breakId = projectIdGen.next()
        val deviceId = deviceIdentity?.deviceId?.value ?: "runtime"
        AuditLog(driver, deviceId).write(
            id = auditId,
            projectId = projectId,
            kind = "LockBroken",
            actorKind = "RUNTIME",
            actorId = instanceId,
            subjectRef = projectId,
            detailJson = "{\"previousInstanceId\":\"${outcome.previousInstanceId}\",\"previousHeartbeatAt\":\"${outcome.previousHeartbeatAt}\"}",
            nowIso = nowIso,
        )
        driver.execute(
            identifier = null,
            sql = "INSERT INTO lock_breaks " +
                "(id, project_id, previous_instance_id, previous_heartbeat_at, broken_by_instance_id, broken_at, audit_ref) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
            parameters = 7,
        ) {
            bindString(0, breakId)
            bindString(1, projectId)
            bindString(2, outcome.previousInstanceId)
            bindString(3, outcome.previousHeartbeatAt)
            bindString(4, instanceId)
            bindString(5, nowIso)
            bindString(6, auditId)
        }
    }

    // ── Path resolution ────────────────────────────────────────────────────────

    /**
     * Resolve a filesystem path from a ProjectLocation (RFC-0010, RFC-0052).
     * LocalPath is used as-is; RuntimeManaged creates a standard directory.
     */
    private fun resolveProjectPath(location: ProjectLocation): String {
        val managedRoot = runtimeManagedProjectsRoot ?: "/projects"
        return when (location) {
            is ProjectLocation.LocalPath -> location.path
            is ProjectLocation.RuntimeManaged -> "$managedRoot/${location.slug}"
            is ProjectLocation.CloneOf -> "$managedRoot/${location.slug}"
        }
    }

    private fun isSafeManagedSlug(slug: String): Boolean =
        slug.isNotBlank() &&
            slug.length <= 128 &&
            slug.none { it == '/' || it == '\\' || it == ':' } &&
            slug != "." &&
            slug != ".."

    private suspend fun cleanupFailedClone(
        projectId: String,
        projectPath: String,
        locker: ProjectLocker?,
        cloner: ProjectCloner,
        failure: Throwable,
    ) {
        _projects.remove(projectId)
        _projectPaths.remove(projectId)
        stopEventBridge(projectId)
        try {
            _openProjectDrivers.remove(projectId)?.close()
        } catch (cleanup: Throwable) {
            failure.addSuppressed(cleanup)
        }
        try {
            projectRegistry()?.unregister(ProjectId(projectId))
        } catch (cleanup: Throwable) {
            failure.addSuppressed(cleanup)
        }
        try {
            locker?.release(projectId)
        } catch (cleanup: Throwable) {
            failure.addSuppressed(cleanup)
        }
        try {
            cloner.discard(projectPath)
        } catch (cleanup: Throwable) {
            failure.addSuppressed(cleanup)
        }
    }

    // ── Id generation ──────────────────────────────────────────────────────────

    // Process-local ids only; never for rows in a project database (they would collide after a restart).
    fun nextId(): String = "aidos-${_idCounter++}"

    // ── Publish events (for use by internal services) ────────────────────────

    // @Synchronized: the event bridge emits from its own polling coroutine.
    @Synchronized
    fun emit(event: RuntimeEvent) {
        val seq = _nextSequence++
        val sequenced = SequencedEvent(event, seq)
        _eventBuffer.add(sequenced)
        _eventFlow.tryEmit(sequenced)
    }

    @Synchronized
    private fun bufferSnapshot(): List<SequencedEvent> = _eventBuffer.toList()

    /** RFC-0124 (UI-02): announces a successful intent graph mutation, on both the persisted and in-memory paths. */
    private fun emitIntentGraphChanged(projectId: String, change: String, nodeIds: List<String>) {
        emit(RuntimeEvent.IntentGraphChanged(
            eventId = nextId(), timestamp = Clock.System.now(), projectId = projectId,
            nodeIds = nodeIds, change = change,
        ))
    }

    /** Injects a pending capability request for testing approval workflows. */
    fun injectPendingCapability(request: PendingCapabilityRequest) {
        _pendingCapabilities.add(request)
    }

    /**
     * Resolve a projectId to its filesystem path (Phase 1: projectId-to-projectPath mapping).
     */
    fun resolveProjectPath(projectId: String): String? = _projectPaths[projectId]

    // ── RuntimeClient ──────────────────────────────────────────────────────────

    override val projects: ProjectCommands = object : ProjectCommands {
        override suspend fun create(request: CreateProjectRequest): ProjectResult {
            return create(request) {}
        }

        override suspend fun create(
            request: CreateProjectRequest,
            onCloneProgress: (ProjectCloneProgress) -> Unit,
        ): ProjectResult {
            val id = projectIdGen.next()
            val now = Clock.System.now()
            val nowIso = now.toString()
            val location = request.location
            var cloneAudit: ProjectCloneAudit? = null
            var clonePath: String? = null
            var cloner: ProjectCloner? = null
            if (location is ProjectLocation.CloneOf) {
                if (!isSafeManagedSlug(location.slug)) {
                    return ProjectResult.Error("project.invalid_slug", "Project clone destination is invalid")
                }
                val managedRoot = runtimeManagedProjectsRoot
                    ?: return ProjectResult.Error(
                        "project.clone_unavailable",
                        "The runtime has no managed project storage",
                    )
                val activeCloner = projectCloner
                    ?: return ProjectResult.Error(
                        "project.clone_unavailable",
                        "Repository cloning is not available on this runtime",
                    )
                cloner = activeCloner
                when (val result = activeCloner.clone(location.remoteUrl, managedRoot, location.slug, onCloneProgress)) {
                    is ProjectCloneResult.Success -> {
                        clonePath = result.projectPath
                        cloneAudit = result.audit
                    }
                    is ProjectCloneResult.Error -> return ProjectResult.Error(result.code, result.message)
                }
            }
            val projectPath = clonePath ?: resolveProjectPath(location)

            val locker = projectLocker
            var lockBreak: ProjectLockOutcome.AcquiredAfterBreakingStale? = null
            try {
                if (locker != null) {
                    when (val outcome = locker.tryAcquire(id, projectPath, instanceId)) {
                        is ProjectLockOutcome.HeldByOther -> {
                            try {
                                cloner?.discard(projectPath)
                            } catch (_: Throwable) {
                                return ProjectResult.Error(
                                    "project.clone_cleanup_failed",
                                    "The clone could not be removed after a lock conflict",
                                )
                            }
                            return lockedByOtherError(outcome)
                        }
                        is ProjectLockOutcome.AcquiredAfterBreakingStale -> lockBreak = outcome
                        ProjectLockOutcome.Acquired -> Unit
                    }
                }
            } catch (failure: Throwable) {
                if (cloner != null) {
                    cleanupFailedClone(id, projectPath, locker, cloner, failure)
                }
                throw failure
            }

            try {
                val resolvedType = ProjectType.fromValue(request.projectType)
                val driver = ensureProjectDriverOpen(id, projectPath)
                if (driver != null) {
                    driver.execute(
                        identifier = null,
                        sql = "INSERT INTO projects " +
                            "(id, name, description, root_path, project_type, state, created_at, updated_at, state_updated_at) " +
                            "VALUES (?, ?, ?, ?, ?, 'OPEN', ?, ?, ?)",
                        parameters = 8,
                    ) {
                        bindString(0, id)
                        bindString(1, request.name)
                        bindString(2, request.description)
                        bindString(3, projectPath)
                        bindString(4, resolvedType.value)
                        bindString(5, nowIso)
                        bindString(6, nowIso)
                        bindString(7, nowIso)
                    }
                    lockBreak?.let { recordLockBreak(driver, id, it, nowIso) }
                    projectRegistry()?.register(ProjectId(id), projectPath, nowIso = nowIso)
                    userDriver?.let { uDriver ->
                        applyTypeDefaults(resolvedType, id, SettingsWriter(uDriver, driver), nowIso)
                    }
                    cloneAudit?.let { onProjectClone?.invoke(driver, id, it) }
                }
                onProjectCreate?.invoke(projectPath)

                val summary = ProjectSummary(
                    id = id, name = request.name, description = request.description,
                    projectPath = projectPath,
                    createdAt = now, lastActiveAt = now, sessionCount = 0,
                )
                _projects[id] = summary
                _projectPaths[id] = projectPath
                emit(RuntimeEvent.SessionCreated(
                    eventId = nextId(), timestamp = now, projectId = id, sessionId = id,
                    name = request.name, role = SessionRole.DRIVER,
                ))
                cloner?.accept(projectPath)
                return ProjectResult.Success(summary)
            } catch (failure: Throwable) {
                if (cloner != null) {
                    cleanupFailedClone(id, projectPath, locker, cloner, failure)
                }
                throw failure
            }
        }

        override suspend fun open(projectId: String): ProjectResult {
            val cached = _projects[projectId]
            if (cached != null && projectId in _openProjectDrivers) {
                return ProjectResult.Success(cached)
            }

            val path = cached?.projectPath
                ?: projectRegistry()?.resolveById(ProjectId(projectId))?.getOrNull()
                ?: return ProjectResult.Error("project.not_found", "Project $projectId not found")

            val locker = projectLocker
            var lockBreak: ProjectLockOutcome.AcquiredAfterBreakingStale? = null
            if (locker != null) {
                when (val outcome = locker.tryAcquire(projectId, path, instanceId)) {
                    is ProjectLockOutcome.HeldByOther -> return lockedByOtherError(outcome)
                    is ProjectLockOutcome.AcquiredAfterBreakingStale -> lockBreak = outcome
                    ProjectLockOutcome.Acquired -> Unit
                }
            }

            val summary = cached ?: hydrateProjectSummary(projectId, path)
            if (summary == null) {
                locker?.release(projectId)
                return ProjectResult.Error("project.not_found", "Project $projectId has no recorded state")
            }
            val driver = if (cached != null) ensureProjectDriverOpen(projectId, path) else _openProjectDrivers[projectId]
            if (driver != null) {
                lockBreak?.let { recordLockBreak(driver, projectId, it, Clock.System.now().toString()) }
                onProjectOpen?.invoke(projectId, driver)
            }
            return ProjectResult.Success(summary)
        }

        private fun openProjectDriverForLifecycle(projectId: String): SqlDriver? {
            _openProjectDrivers[projectId]?.let { return it }
            val path = _projectPaths[projectId]
                ?: projectRegistry()?.resolveById(ProjectId(projectId))?.getOrNull()
                ?: return null
            return ensureProjectDriverOpen(projectId, path)
        }

        override suspend fun close(projectId: String) {
            val lifecycle = projectLifecycle
            if (lifecycle != null) {
                val driver = openProjectDriverForLifecycle(projectId)
                    ?: throw IllegalStateException("Project $projectId not found")
                lifecycle.archiveProject(driver, projectId).getOrThrow()
            }
            projectLocker?.release(projectId)
            stopEventBridge(projectId)
            _openProjectDrivers.remove(projectId)?.close()
        }

        override suspend fun list(): List<ProjectSummary> {
            projectRegistry()?.listAll()?.forEach { (id, path) ->
                if (id.value !in _projects) hydrateProjectSummary(id.value, path)
            }
            return _projects.values.toList()
        }

        override suspend fun get(projectId: String): ProjectDetail? {
            val p = _projects[projectId]
                ?: projectRegistry()?.resolveById(ProjectId(projectId))?.getOrNull()
                    ?.let { path -> hydrateProjectSummary(projectId, path) }
                ?: return null
            val driver = resolveProjectDriver(projectId)
            val projectType = driver?.executeQuery(
                identifier = null,
                sql = "SELECT project_type FROM projects WHERE id = ?",
                mapper = { c -> QueryResult.Value(if (c.next().value) c.getString(0) else null) },
                parameters = 1,
            ) { bindString(0, projectId) }?.value ?: "generic"
            return ProjectDetail(p, p.projectPath, projectType)
        }

        override suspend fun delete(projectId: String, confirm: Boolean) {
            if (confirm) {
                val lifecycle = projectLifecycle
                if (lifecycle != null) {
                    val driver = openProjectDriverForLifecycle(projectId)
                        ?: throw IllegalStateException("Project $projectId not found")
                    lifecycle.deleteProject(driver, projectId).getOrThrow()
                }
                projectLocker?.release(projectId)
                stopEventBridge(projectId)
                _openProjectDrivers.remove(projectId)?.close()
                projectRegistry()?.unregister(ProjectId(projectId))
                _projects.remove(projectId)
                _projectPaths.remove(projectId)
            }
        }
    }

    override val sessions: SessionCommands = object : SessionCommands {
        override suspend fun create(request: CreateSessionRequest): SessionResult {
            val id = sessionIdGen.next()
            val now = Clock.System.now()
            val nowIso = now.toString()
            val summary = SessionSummary(
                id = id, projectId = request.projectId, name = request.name,
                role = request.role, state = SessionState.CREATED,
                createdAt = now, lastActiveAt = now, runCount = 0,
            )

            // Persisted once the project's own driver is open -- unset (or the project never
            // opened) preserves the pre-persistence in-memory-only behavior. A session needs a
            // real row before RunExecutor can create a Run for it: runs.session_id and
            // tasks.session_id are foreign keys onto this table.
            _openProjectDrivers[request.projectId]?.execute(
                identifier = null,
                sql = "INSERT INTO sessions (id, project_id, name, role, state, created_at, " +
                    "last_active_at, state_updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                parameters = 8,
            ) {
                bindString(0, id)
                bindString(1, request.projectId)
                bindString(2, request.name)
                bindString(3, request.role.name)
                bindString(4, SessionState.CREATED.name)
                bindString(5, nowIso)
                bindString(6, nowIso)
                bindString(7, nowIso)
            }

            _sessions[id] = summary
            emit(RuntimeEvent.SessionCreated(
                eventId = nextId(), timestamp = now, projectId = request.projectId,
                sessionId = id, name = request.name, role = request.role,
            ))
            return SessionResult.Success(summary)
        }

        override suspend fun send(sessionId: String, message: UserMessage): RunResult {
            val session = _sessions[sessionId]
                ?: return RunResult.Error("session.not_found", "Session $sessionId not found")

            val executor = runExecutor
            val driver = _openProjectDrivers[session.projectId]
            val result = if (executor != null && driver != null) {
                executor.send(
                    projectDriver = driver,
                    projectId = session.projectId,
                    sessionId = sessionId,
                    message = message,
                    platformProfile = platformProfile,
                    // Real DeviceIdentity (RFC-0046) maintains authentic forensic fidelity
                    deviceId = resolvedDeviceId,
                    networkAvailable = networkAvailable,
                )
            } else if (driver != null) {
                // No RunExecutor wired yet, but the project's own storage is real: persist a
                // genuine PENDING `runs` row (+ its first `tasks` row, same shape as
                // `executor`'s RunCreator) rather than the pre-persistence in-memory-only
                // RunSummary. `api` cannot depend on `executor` (module cycle, see RunExecutor's
                // own doc comment), so this mirrors RunCreator.createForUserMessage's insert
                // directly instead of calling it. Nothing drives this Run without a real
                // executor, but it survives a restart and is visible to sessions.get() /
                // list() instead of vanishing -- PIPELINE.md #4.
                val runId = runIdGen.next()
                val now = Clock.System.now().toString()
                driver.execute(
                    identifier = null,
                    sql = "INSERT INTO runs (id, session_id, project_id, trigger_event_id, started_at, " +
                        "state, user_message_summary, retry_policy_json, max_steps, platform_profile, " +
                        "device_id, network_available) VALUES (?, ?, ?, ?, ?, 'PENDING', ?, '{}', ?, ?, ?, ?)",
                    parameters = 10,
                ) {
                    bindString(0, runId)
                    bindString(1, sessionId)
                    bindString(2, session.projectId)
                    bindString(3, "unwired-$runId")
                    bindString(4, now)
                    bindString(5, message.content)
                    bindLong(6, 24)
                    bindString(7, platformProfile.name)
                    bindString(8, resolvedDeviceId)
                    bindLong(9, if (networkAvailable) 1L else 0L)
                }
                driver.execute(
                    identifier = null,
                    sql = "INSERT INTO tasks (id, run_id, session_id, project_id, ordinal, kind, " +
                        "description, state, retry_policy_json) VALUES (?, ?, ?, ?, 0, ?, ?, 'PENDING', '{}')",
                    parameters = 6,
                ) {
                    bindString(0, taskIdGen.next())
                    bindString(1, runId)
                    bindString(2, sessionId)
                    bindString(3, session.projectId)
                    bindString(4, TaskKind.MODEL_CALL.name)
                    bindString(5, "Model call for user message")
                }
                RunResult.Accepted(runId)
            } else {
                val runId = nextId()
                _runs[runId] = RunSummary(
                    id = runId, state = "RUNNING",
                    startedAt = Clock.System.now(), endedAt = null, stepCount = 0,
                )
                RunResult.Accepted(runId)
            }

            if (result is RunResult.Accepted) {
                _runProjectIds[result.runId] = session.projectId
                _bridges[session.projectId]?.first?.noteRunStarted(result.runId, sessionId)
                emit(RuntimeEvent.RunStarted(
                    eventId = nextId(), timestamp = Clock.System.now(), projectId = session.projectId,
                    sessionId = sessionId, runId = result.runId,
                ))
            }
            return result
        }

        override suspend fun cancel(sessionId: String, runId: String) {
            _runs[runId]?.let { _runs[runId] = it.copy(state = "CANCELLED") }
            val projectId = _runProjectIds[runId]
            val driver = projectId?.let { _openProjectDrivers[it] }
            if (driver != null) {
                val now = Clock.System.now().toString()
                driver.execute(
                    identifier = null,
                    sql = "UPDATE runs SET state = 'CANCELLED', ended_at = ?, row_version = row_version + 1 " +
                        "WHERE id = ? AND session_id = ? AND state IN ('PENDING', 'RUNNING', 'YIELDED')",
                    parameters = 3,
                ) { bindString(0, now); bindString(1, runId); bindString(2, sessionId) }
                driver.execute(
                    identifier = null,
                    sql = "UPDATE tasks SET state = 'SKIPPED', ended_at = ?, row_version = row_version + 1 " +
                        "WHERE run_id = ? AND state = 'PENDING'",
                    parameters = 2,
                ) { bindString(0, now); bindString(1, runId) }
                driver.execute(
                    identifier = null,
                    sql = "DELETE FROM continuations WHERE run_id = ?",
                    parameters = 1,
                ) { bindString(0, runId) }
            }
        }

        override suspend fun list(projectId: String): List<SessionSummary> {
            val driver = _openProjectDrivers[projectId]
            if (driver != null) {
                val ids = driver.executeQuery(
                    identifier = null,
                    sql = "SELECT id FROM sessions WHERE project_id = ?",
                    mapper = { cursor ->
                        val ids = mutableListOf<String>()
                        while (cursor.next().value) ids.add(cursor.getString(0)!!)
                        QueryResult.Value(ids)
                    },
                    parameters = 1,
                ) { bindString(0, projectId) }.value
                ids.forEach { hydrateSessionSummary(driver, projectId, it) }
            }
            return _sessions.values.filter { it.projectId == projectId }
        }

        override suspend fun get(sessionId: String): SessionDetail? {
            val cached = _sessions[sessionId] ?: return null
            val driver = _openProjectDrivers[cached.projectId]
            val summary = driver?.let { hydrateSessionSummary(it, cached.projectId, sessionId) } ?: cached
            val runs = driver?.let { readRunsForSession(it, sessionId) } ?: emptyList()
            return SessionDetail(summary, runs)
        }

        override suspend fun archive(sessionId: String) {
            val existing = _sessions[sessionId] ?: return
            _sessions[sessionId] = existing.copy(state = SessionState.ARCHIVED)
            val nowIso = Clock.System.now().toString()
            _openProjectDrivers[existing.projectId]?.execute(
                identifier = null,
                sql = "UPDATE sessions SET state = 'ARCHIVED', archived_at = ?, state_updated_at = ? WHERE id = ?",
                parameters = 3,
            ) {
                bindString(0, nowIso)
                bindString(1, nowIso)
                bindString(2, sessionId)
            }
            onSessionArchive?.invoke(sessionId, existing.projectId, _projectPaths[existing.projectId])
        }

        override suspend fun delete(sessionId: String) { _sessions.remove(sessionId) }
    }

    override val capabilities: CapabilityCommands = object : CapabilityCommands {
        override suspend fun grant(request: GrantCapabilityRequest): CapabilityResult {
            if (request.permission == "SHELL_EXEC") realShellGrant(request)?.let { return it }
            if (request.permission == "BLINDED_QUERY" || request.permission == "MESSAGE_SEND") {
                realBridgeGrant(request)?.let { return it }
            }
            val id = nextId()
            _capabilities[id] = CapabilitySummary(id, request.permission, request.scope, request.expiresAt)
            return CapabilityResult.Success(id)
        }

        override suspend fun revoke(capabilityId: String) {
            val projectId = _realCapabilityProjects.remove(capabilityId)
            val driver = projectId?.let { _openProjectDrivers[it] }
            val factory = capabilityManagerFor
            if (driver != null && factory != null) {
                factory(driver).revoke(dev.aidos.kernel.CapabilityId(capabilityId), revokedBy = "user")
            }
            _capabilities.remove(capabilityId)
        }

        override suspend fun list(sessionId: String): List<CapabilitySummary> =
            realCapabilitiesFor(sessionId) + _capabilities.values.toList()

        override suspend fun listPending(): List<PendingCapabilityRequest> =
            _pendingCapabilities.toList()

        // RFC-0113: read straight from the durable parked state (the TOOL_CALL continuation and the
        // tool_calls row it points at), so a restart or a second process sees the same queue.
        override suspend fun listParkedEgress(): List<ParkedEgressRequest> =
            _openProjectDrivers.flatMap { (projectId, driver) -> parkedEgressIn(projectId, driver) }

        override suspend fun listParkedEffects(): List<ParkedEffectRequest> =
            _openProjectDrivers.flatMap { (projectId, driver) -> parkedEffectsIn(projectId, driver) }

        override suspend fun approve(requestId: String): CapabilityResult {
            val req = _pendingCapabilities.firstOrNull { it.requestId == requestId }
                ?: return CapabilityResult.Error("capability.not_found", "Request $requestId not found")
            _pendingCapabilities.removeAll { it.requestId == requestId }
            val id = nextId()
            _capabilities[id] = CapabilitySummary(id, req.permission, null, null)
            return CapabilityResult.Success(id)
        }

        override suspend fun deny(requestId: String, reason: String) {
            _pendingCapabilities.removeAll { it.requestId == requestId }
        }

        override suspend fun approveEffect(runId: String, taskId: String): CapabilityResult =
            approveEffect(runId, taskId, approvalChannel = "tap", approvalPhrase = null)

        override suspend fun approveEffect(
            runId: String,
            taskId: String,
            approvalChannel: String,
            approvalPhrase: String?,
        ): CapabilityResult {
            val projectId = _runProjectIds[runId]
                ?: return CapabilityResult.Error("run.not_found", "Run $runId not found")
            val driver = _openProjectDrivers[projectId]
                ?: return CapabilityResult.Error("run.project_not_open", "Project for run $runId is not open")
            val gateway = effectApprovalGateway
                ?: return CapabilityResult.Error("run.approval_not_wired", "No effect approval gateway is wired")
            return when (
                gateway.resolve(
                    projectDriver = driver,
                    runId = runId,
                    approved = true,
                    denialReason = null,
                    approvalChannel = approvalChannel,
                    approvalPhrase = approvalPhrase,
                )
            ) {
                is EffectResolution.Resumed -> CapabilityResult.Success(runId)
                is EffectResolution.Denied ->
                    CapabilityResult.Error("run.already_denied", "Run $runId was already denied")
                is EffectResolution.NotFound ->
                    CapabilityResult.Error("continuation.not_found", "No pending approval for run $runId")
            }
        }

        override suspend fun denyEffect(runId: String, taskId: String, reason: String) {
            val projectId = _runProjectIds[runId] ?: return
            val driver = _openProjectDrivers[projectId] ?: return
            effectApprovalGateway?.resolve(driver, runId, approved = false, denialReason = reason)
        }

        override suspend fun answerPrompt(runId: String, answer: String): CapabilityResult {
            val projectId = _runProjectIds[runId]
                ?: return CapabilityResult.Error("run.not_found", "Run $runId not found")
            val driver = _openProjectDrivers[projectId]
                ?: return CapabilityResult.Error("run.project_not_open", "Project for run $runId is not open")
            val gateway = effectApprovalGateway
                ?: return CapabilityResult.Error("run.approval_not_wired", "No effect approval gateway is wired")
            return when (gateway.answer(driver, runId, answer)) {
                is EffectResolution.Resumed -> CapabilityResult.Success(runId)
                is EffectResolution.Denied ->
                    CapabilityResult.Error("run.already_denied", "Run $runId was already resolved")
                is EffectResolution.NotFound ->
                    CapabilityResult.Error("continuation.not_found", "No pending question for run $runId")
            }
        }
    }

    override val knowledge: KnowledgeQueries = object : KnowledgeQueries {
        override suspend fun search(projectId: String, query: KnowledgeQuery): KnowledgeResult {
            val projectPath = resolveProjectPath(projectId)
                ?: return KnowledgeResult(emptyList(), 0, null)
            return knowledgeService?.search(projectPath, query)
                ?: KnowledgeResult(emptyList(), 0, null)
        }

        override suspend fun indexStatus(projectId: String): IndexStatus {
            val projectPath = resolveProjectPath(projectId)
                ?: return IndexStatus(projectId, null, 0, false)
            return knowledgeService?.indexStatus(projectPath)
                ?: IndexStatus(projectId, null, 0, false)
        }
    }

    override val diff: DiffQueries = object : DiffQueries {
        override suspend fun changes(projectId: String, range: DiffRange): DiffSummary {
            val path = resolveProjectPath(projectId)
            val svc = diffService
            if (path != null && svc != null) return svc.changes(path, range)
            return DiffSummary(range, emptyList(), 0, 0, 0)
        }

        override suspend fun hunks(projectId: String, range: DiffRange, path: String): Result<FileDiff> {
            val projectPath = resolveProjectPath(projectId)
            val svc = diffService
            if (projectPath != null && svc != null) return svc.hunks(projectPath, range, path)
            return Result.failure(UnsupportedOperationException("RealRuntimeClient: diffService not wired for $projectId"))
        }

        override suspend fun unified(projectId: String, range: DiffRange, path: String): Result<String> {
            val projectPath = resolveProjectPath(projectId)
            val svc = diffService
            if (projectPath != null && svc != null) return svc.unified(projectPath, range, path)
            return Result.success("")
        }

        override suspend fun stage(projectId: String, hunks: List<HunkId>): Result<Unit> {
            val projectPath = resolveProjectPath(projectId)
            val svc = diffService
            if (projectPath != null && svc != null) return svc.stage(projectPath, hunks)
            return Result.success(Unit)
        }

        override suspend fun revert(projectId: String, hunks: List<HunkId>): Result<Unit> {
            val projectPath = resolveProjectPath(projectId)
            val svc = diffService
            if (projectPath != null && svc != null) return svc.revert(projectPath, hunks)
            return Result.success(Unit)
        }

        override suspend fun commit(projectId: String, message: String): CommitResult {
            if (message.isBlank()) return CommitResult.Error("commit.empty_message", "Commit message must not be empty")
            val projectPath = resolveProjectPath(projectId)
            val svc = diffService
            if (projectPath != null && svc != null) return svc.commit(projectPath, message)
            return CommitResult.Success(commitHash = "aidos-${message.take(8).replace(" ", "-")}", shortMessage = message.lines().first().take(72))
        }
    }

    override val artifacts: ArtifactQueries = object : ArtifactQueries {
        override suspend fun list(projectId: String, filter: ArtifactFilter): List<ArtifactSummary> =
            emptyList()

        override suspend fun get(artifactId: String): ArtifactDetail? = null

        override suspend fun getAuditTrail(artifactId: String): List<AuditEntry> = emptyList()
    }

    override val events: EventSubscriptions = object : EventSubscriptions {
        /**
         * Subscribes to events with resumable stream support (RFC-0004, RFC-0052).
         *
         * If [EventFilter.sinceSequence] is non-null, buffered events with sequence >
         * sinceSequence are replayed before the live stream continues. This allows
         * clients to disconnect and reconnect while receiving the gap.
         */
        override fun subscribe(filter: EventFilter): Flow<RuntimeEvent> {
            return channelFlow {
                val sinceSeq = filter.sinceSequence

                // Snapshot buffered events up to the current last sequence
                val snapshot = bufferSnapshot()
                val replayUntilSeq = snapshot.lastOrNull()?.projectSequence ?: 0L

                // Replay buffered events that match the filter and are after sinceSequence
                for (sequenced in snapshot) {
                    if (sinceSeq == null || sequenced.projectSequence > sinceSeq) {
                        if (matchesFilter(sequenced.event, filter)) {
                            send(sequenced.event)
                        }
                    }
                }

                // Subscribe to live events after the buffered ones
                _eventFlow.collect { sequenced ->
                    if (sequenced.projectSequence > replayUntilSeq &&
                        matchesFilter(sequenced.event, filter)
                    ) {
                        send(sequenced.event)
                    }
                }
            }
        }

        private fun matchesFilter(event: RuntimeEvent, filter: EventFilter): Boolean =
            (filter.projectIds.isEmpty() || (event.projectId != null && event.projectId in filter.projectIds)) &&
                (filter.sessionIds.isEmpty() || (event.sessionId != null && event.sessionId in filter.sessionIds)) &&
                (filter.types.isEmpty() || eventType(event) in filter.types)

        private fun eventType(event: RuntimeEvent): RuntimeEventType = when (event) {
            is RuntimeEvent.SessionCreated -> RuntimeEventType.SESSION_CREATED
            is RuntimeEvent.SessionStateChanged -> RuntimeEventType.SESSION_STATE_CHANGED
            is RuntimeEvent.RunStarted -> RuntimeEventType.RUN_STARTED
            is RuntimeEvent.RunCompleted -> RuntimeEventType.RUN_COMPLETED
            is RuntimeEvent.RunFailed -> RuntimeEventType.RUN_FAILED
            is RuntimeEvent.RunStepCompleted -> RuntimeEventType.RUN_STEP_COMPLETED
            is RuntimeEvent.AiResponseDelta -> RuntimeEventType.AI_RESPONSE_DELTA
            is RuntimeEvent.ToolApprovalRequired -> RuntimeEventType.TOOL_APPROVAL_REQUIRED
            is RuntimeEvent.ToolCallCompleted -> RuntimeEventType.TOOL_CALL_COMPLETED
            is RuntimeEvent.IntentGraphChanged -> RuntimeEventType.INTENT_GRAPH_CHANGED
        }
    }

    override val intents: IntentCommands = object : IntentCommands {
        override suspend fun createNode(request: CreateIntentNodeRequest): IntentNodeRecord {
            val driver = resolveProjectDriver(request.projectId)
                ?: return _inMemoryIntents.createNode(request).also { emitIntentGraphChanged(request.projectId, "NODE_CREATED", listOf(it.id)) }
            return intentRepository(driver).createNode(
                projectId = request.projectId,
                title = request.title,
                type = request.type,
                id = request.id ?: intentIdGen.next(),
                description = request.description,
                priority = request.priority,
                parentId = request.parentId,
                actorKind = request.actorKind,
                dispatchPolicy = request.dispatchPolicy,
                granularity = request.granularity,
                targetProfile = request.targetProfile,
                minLocality = request.minLocality,
                estimatedSteps = request.estimatedSteps,
                scopePaths = request.scopePaths,
                dueAt = request.dueAt,
                recurrenceJson = request.recurrenceJson,
                checkKind = request.checkKind,
                checkSpec = request.checkSpec,
                tags = request.tags,
                createdBy = ActorRef(ActorKind.USER, "local-user"),
            ).also { emitIntentGraphChanged(request.projectId, "NODE_CREATED", listOf(it.id)) }
        }

        override suspend fun updateNode(request: UpdateIntentNodeRequest): IntentNodeRecord {
            val driver = resolveProjectDriver(request.projectId)
                ?: return _inMemoryIntents.updateNode(request).also { emitIntentGraphChanged(request.projectId, "NODE_UPDATED", listOf(request.nodeId)) }
            return intentRepository(driver).updateNode(
                projectId = request.projectId,
                nodeId = request.nodeId,
                title = request.title,
                description = request.description,
                clearDescription = request.clearDescription,
                priority = request.priority,
                parentId = request.parentId,
                clearParentId = request.clearParentId,
                actorKind = request.actorKind,
                dispatchPolicy = request.dispatchPolicy,
                granularity = request.granularity,
                targetProfile = request.targetProfile,
                clearTargetProfile = request.clearTargetProfile,
                minLocality = request.minLocality,
                clearMinLocality = request.clearMinLocality,
                estimatedSteps = request.estimatedSteps,
                clearEstimatedSteps = request.clearEstimatedSteps,
                scopePaths = request.scopePaths,
                dueAt = request.dueAt,
                clearDueAt = request.clearDueAt,
                recurrenceJson = request.recurrenceJson,
                clearRecurrenceJson = request.clearRecurrenceJson,
                checkKind = request.checkKind,
                checkSpec = request.checkSpec,
                tags = request.tags,
                modifiedBy = ActorRef(ActorKind.USER, "local-user"),
            ).also { emitIntentGraphChanged(request.projectId, "NODE_UPDATED", listOf(request.nodeId)) }
        }

        override suspend fun archiveNode(projectId: String, nodeId: String): IntentNodeRecord {
            val driver = resolveProjectDriver(projectId)
                ?: return _inMemoryIntents.archiveNode(projectId, nodeId).also { emitIntentGraphChanged(projectId, "NODE_ARCHIVED", listOf(nodeId)) }
            return intentRepository(driver).archiveNode(projectId, nodeId).also { emitIntentGraphChanged(projectId, "NODE_ARCHIVED", listOf(nodeId)) }
        }

        override suspend fun getNodeStatus(
            projectId: String,
            nodeId: String,
            projectDefaultPolicy: EffectiveDispatchPolicy,
        ): IntentNodeStatusView? {
            val driver = resolveProjectDriver(projectId)
                ?: return _inMemoryIntents.getNodeStatus(projectId, nodeId, projectDefaultPolicy)
            val node = intentRepository(driver).getNode(projectId, nodeId) ?: return null
            return DerivedStatusComputer(driver).statusView(node, projectDefaultPolicy)
        }

        override suspend fun listNodes(
            projectId: String,
            includeArchived: Boolean,
            actorKind: IntentActorKind?,
            parentId: String?,
            filterByParent: Boolean,
        ): List<IntentNodeRecord> {
            val driver = resolveProjectDriver(projectId)
                ?: return _inMemoryIntents.listNodes(projectId, includeArchived, actorKind, parentId, filterByParent)
            return intentRepository(driver).listNodes(
                projectId = projectId,
                includeArchived = includeArchived,
                actorKind = actorKind,
                parentId = parentId,
                filterByParent = filterByParent,
            )
        }

        override suspend fun listActionableForHuman(
            projectId: String,
            projectDefaultPolicy: EffectiveDispatchPolicy,
        ): List<IntentNodeStatusView> {
            val driver = resolveProjectDriver(projectId)
                ?: return _inMemoryIntents.listActionableForHuman(projectId, projectDefaultPolicy)
            return DerivedStatusComputer(driver).listActionableForHuman(projectId, projectDefaultPolicy)
        }

        override suspend fun listReadyForAgent(
            projectId: String,
            profile: PlatformProfile,
            locality: IntentMinLocality,
            projectDefaultPolicy: EffectiveDispatchPolicy,
            onlyAutoDispatch: Boolean,
        ): List<IntentNodeStatusView> {
            val driver = resolveProjectDriver(projectId)
                ?: return _inMemoryIntents.listReadyForAgent(projectId, profile, locality, projectDefaultPolicy, onlyAutoDispatch)
            return DerivedStatusComputer(driver).listReadyForAgent(
                projectId = projectId,
                profile = profile,
                locality = locality,
                projectDefaultPolicy = projectDefaultPolicy,
                onlyAutoDispatch = onlyAutoDispatch,
            )
        }

        override suspend fun completeHumanNode(
            projectId: String,
            nodeId: String,
            userId: String,
            note: String?,
        ): IntentNodeRecord {
            val driver = resolveProjectDriver(projectId)
                ?: return _inMemoryIntents.completeHumanNode(projectId, nodeId, userId, note).also { emitIntentGraphChanged(projectId, "NODE_COMPLETED", listOf(nodeId)) }
            return intentRepository(driver).completeHumanNode(projectId, nodeId, userId, note).also { emitIntentGraphChanged(projectId, "NODE_COMPLETED", listOf(nodeId)) }
        }

        override suspend fun addEdge(
            projectId: String,
            fromNodeId: String,
            toNodeId: String,
            edgeKind: IntentEdgeKind,
        ): IntentEdgeRecord {
            val driver = resolveProjectDriver(projectId)
                ?: return _inMemoryIntents.addEdge(projectId, fromNodeId, toNodeId, edgeKind).also { emitIntentGraphChanged(projectId, "EDGE_ADDED", listOf(fromNodeId, toNodeId)) }
            return intentRepository(driver).addEdge(projectId, fromNodeId, toNodeId, edgeKind).also { emitIntentGraphChanged(projectId, "EDGE_ADDED", listOf(fromNodeId, toNodeId)) }
        }

        override suspend fun removeEdge(
            projectId: String,
            fromNodeId: String,
            toNodeId: String,
            edgeKind: IntentEdgeKind,
        ): Boolean {
            val driver = resolveProjectDriver(projectId)
                ?: return _inMemoryIntents.removeEdge(projectId, fromNodeId, toNodeId, edgeKind).also { if (it) emitIntentGraphChanged(projectId, "EDGE_REMOVED", listOf(fromNodeId, toNodeId)) }
            return intentRepository(driver).removeEdge(projectId, fromNodeId, toNodeId, edgeKind).also { if (it) emitIntentGraphChanged(projectId, "EDGE_REMOVED", listOf(fromNodeId, toNodeId)) }
        }

        override suspend fun listEdges(
            projectId: String,
            fromNodeId: String?,
            toNodeId: String?,
            edgeKind: IntentEdgeKind?,
        ): List<IntentEdgeRecord> {
            val driver = resolveProjectDriver(projectId)
                ?: return _inMemoryIntents.listEdges(projectId, fromNodeId, toNodeId, edgeKind)
            return intentRepository(driver).listEdges(projectId, fromNodeId, toNodeId, edgeKind)
        }

        override suspend fun propose(request: CreateIntentProposalRequest): String {
            val driver = resolveProjectDriver(request.projectId)
                ?: return _inMemoryIntents.propose(request).also { emitIntentGraphChanged(request.projectId, "PROPOSAL_CREATED", emptyList()) }
            return intentProposalEngine(driver).propose(
                projectId = request.projectId,
                runId = request.runId,
                operations = request.operations,
                rationale = request.rationale,
                runTaint = request.runTaint,
                actor = request.actor,
                expiresAtIso = request.expiresAtIso,
            ).also { emitIntentGraphChanged(request.projectId, "PROPOSAL_CREATED", emptyList()) }
        }

        override suspend fun listProposals(projectId: String, state: String?): List<IntentProposal> {
            val driver = resolveProjectDriver(projectId)
                ?: return _inMemoryIntents.listProposals(projectId, state)
            return intentProposalEngine(driver).listProposals(projectId, state)
        }

        override suspend fun resolveProposal(
            projectId: String,
            proposalId: String,
            decision: ProposalResolutionDecision,
            resolvedByUserId: String,
            editedOperations: List<IntentOperation>?,
        ): IntentProposal {
            val driver = resolveProjectDriver(projectId)
                ?: return _inMemoryIntents.resolveProposal(projectId, proposalId, decision, resolvedByUserId, editedOperations).also { emitIntentGraphChanged(projectId, "PROPOSAL_RESOLVED", emptyList()) }
            return intentProposalEngine(driver).resolve(
                projectId = projectId,
                proposalId = proposalId,
                decision = decision,
                resolvedByUserId = resolvedByUserId,
                editedOperations = editedOperations,
            ).also { emitIntentGraphChanged(projectId, "PROPOSAL_RESOLVED", emptyList()) }
        }

        override suspend fun confirmImplementation(
            projectId: String,
            nodeId: String,
            confirmedByKind: String,
            confirmedById: String,
            criterionIds: List<String>?,
        ) {
            val driver = resolveProjectDriver(projectId)
            if (driver == null) {
                _inMemoryIntents.confirmImplementation(projectId, nodeId, confirmedByKind, confirmedById, criterionIds)
            } else {
                intentRepository(driver).confirmPendingImplementation(
                    projectId = projectId,
                    nodeId = nodeId,
                    confirmedByKind = confirmedByKind,
                    confirmedById = confirmedById,
                    criterionIds = criterionIds,
                )
            }
            emitIntentGraphChanged(projectId, "IMPLEMENTATION_CONFIRMED", listOf(nodeId))
        }

        override suspend fun listUiManifests(
            projectId: String,
            targetNodeId: String?,
            limit: Int,
        ): List<UiManifestRecord> {
            val driver = resolveProjectDriver(projectId) ?: return emptyList()
            data class Row(val callId: String, val runId: String, val args: String, val taint: String, val at: String?)
            // Same row shape the executor persists for every tool call; 'OK' is the success outcome.
            val rows = driver.executeQuery(
                identifier = null,
                sql = "SELECT c.call_id, c.run_id, c.arguments_json, r.taint_level, r.started_at " +
                    "FROM tool_calls c JOIN runs r ON r.id = c.run_id " +
                    "WHERE c.tool_name = 'present_ui' AND c.outcome = 'OK' AND r.project_id = ? " +
                    "ORDER BY r.started_at DESC, c.step_index DESC, c.rowid DESC",
                mapper = { cursor ->
                    val out = mutableListOf<Row>()
                    while (cursor.next().value) {
                        out += Row(cursor.getString(0)!!, cursor.getString(1)!!, cursor.getString(2)!!, cursor.getString(3)!!, cursor.getString(4))
                    }
                    QueryResult.Value(out)
                },
                parameters = 1,
            ) { bindString(0, projectId) }.value
            val result = mutableListOf<UiManifestRecord>()
            for (row in rows) {
                if (result.size >= limit.coerceAtLeast(0)) break
                val args = runCatching { Json.parseToJsonElement(row.args).jsonObject }.getOrNull() ?: continue
                val node = args["targetNodeId"]?.jsonPrimitive?.contentOrNull ?: continue
                val manifest = args["manifest"] as? kotlinx.serialization.json.JsonObject ?: continue
                if (targetNodeId != null && node != targetNodeId) continue
                result += UiManifestRecord(row.callId, row.runId, projectId, node, manifest.toString(), row.taint, row.at)
            }
            return result
        }

        override suspend fun startNodeRun(
            projectId: String,
            nodeId: String,
            sessionId: String?,
        ): StartNodeRunResult {
            val driver = resolveProjectDriver(projectId)
                ?: return StartNodeRunResult.Refused("intent.no_project_db", "Project '$projectId' has no open database.")
            val repository = intentRepository(driver)
            // Same guards as IntentRunCoordinator.startTargetedRun (shared in :intent).
            val node = try {
                checkStartable(
                    repository = repository,
                    statusComputer = DerivedStatusComputer(driver),
                    projectId = projectId,
                    nodeId = nodeId,
                    platformProfile = platformProfile,
                    availableLocality = IntentMinLocality.LOCAL_ONLY,
                )
            } catch (e: IllegalArgumentException) {
                return StartNodeRunResult.Refused("intent.not_startable", e.message ?: "Node cannot be started.")
            } catch (e: IllegalStateException) {
                return StartNodeRunResult.Refused("intent.not_startable", e.message ?: "Node cannot be started.")
            }

            val targetSessionId = sessionId ?: when (
                val created = sessions.create(
                    CreateSessionRequest(projectId = projectId, name = "node: ${node.title}", role = SessionRole.WORKER),
                )
            ) {
                is SessionResult.Success -> created.session.id
                is SessionResult.Error -> return StartNodeRunResult.Refused(created.code, created.message)
            }

            // Acceptance criteria are the ACCEPTS-edge targets of the node (RFC-0110).
            val criteria = repository.listEdges(projectId, fromNodeId = nodeId, edgeKind = IntentEdgeKind.ACCEPTS)
                .mapNotNull { repository.getNode(projectId, it.toNodeId) }
                .filter { it.lifecycle == IntentLifecycle.ACTIVE }
            val content = buildString {
                append("Work on intent node ${node.id}: ${node.title}\n\n")
                append(node.description.orEmpty())
                append("\n\nAcceptance criteria:")
                criteria.forEach { append("\n- ${it.title}") }
            }

            return when (val result = sessions.send(targetSessionId, UserMessage(content = content))) {
                is RunResult.Accepted -> {
                    repository.recordRunTargeting(projectId, result.runId, node.id)
                    emitIntentGraphChanged(projectId, "NODE_UPDATED", listOf(node.id))
                    StartNodeRunResult.Started(runId = result.runId, sessionId = targetSessionId)
                }
                is RunResult.Error -> StartNodeRunResult.Refused(result.code, result.message)
            }
        }

        override suspend fun exportSnapshotJson(projectId: String): String {
            val driver = resolveProjectDriver(projectId)
                ?: return _inMemoryIntents.exportSnapshotJson(projectId)
            return intentSnapshotCodec(driver).exportJson(projectId)
        }

        override suspend fun importAndReconcileSnapshot(
            projectId: String,
            snapshotJson: String,
        ): SnapshotReconcileResult {
            val driver = resolveProjectDriver(projectId)
                ?: return _inMemoryIntents.importAndReconcileSnapshot(projectId, snapshotJson).also { emitIntentGraphChanged(projectId, "SNAPSHOT_IMPORTED", emptyList()) }
            return intentSnapshotCodec(driver).importAndReconcile(projectId, snapshotJson).also { emitIntentGraphChanged(projectId, "SNAPSHOT_IMPORTED", emptyList()) }
        }
    }

    override val runtime: RuntimeInfo = object : RuntimeInfo {
        override suspend fun version(): RuntimeVersion =
            RuntimeVersion(version = "0.1.0-alpha", apiVersion = 1, profile = runtimeProfile.name)

        override suspend fun ping(): Boolean = true

        override suspend fun profile(): PlatformProfile = runtimeProfile

        override suspend fun availability(projectId: String): AvailabilityReport {
            val path = _projectPaths[projectId]
                ?: _projects[projectId]?.projectPath
                ?: projectRegistry()?.resolveById(ProjectId(projectId))?.getOrNull()
            return availabilityEvaluator?.invoke(projectId, path)
                ?: AvailabilityReport(
                    profile = runtimeProfile,
                    networkAvailable = true,
                    satisfied = emptyList(),
                    degraded = emptyList(),
                    unsatisfied = emptyList(),
                )
        }
    }
}
