package dev.aidos.api

import dev.aidos.intent.EffectiveDispatchPolicy
import dev.aidos.intent.IntentActorKind
import dev.aidos.intent.IntentCheckKind
import dev.aidos.intent.IntentEdgeKind
import dev.aidos.intent.IntentEdgeRecord
import dev.aidos.intent.IntentGranularity
import dev.aidos.intent.IntentGraphRepository
import dev.aidos.intent.IntentMinLocality
import dev.aidos.intent.IntentNodeRecord
import dev.aidos.intent.IntentNodeStatusView
import dev.aidos.intent.IntentNodeType
import dev.aidos.intent.IntentOperation
import dev.aidos.intent.IntentProposal
import dev.aidos.intent.IntentTargetProfile
import dev.aidos.intent.NodeDispatchPolicy
import dev.aidos.intent.ProposalResolutionDecision
import dev.aidos.intent.SnapshotReconcileResult
import dev.aidos.kernel.ActorKind
import dev.aidos.kernel.ActorRef
import dev.aidos.kernel.AvailabilityReport
import dev.aidos.kernel.FileDiff
import dev.aidos.kernel.PlatformProfile
import kotlinx.coroutines.flow.Flow
import kotlinx.datetime.Instant

/**
 * The complete public surface of the Aidos runtime as seen by frontends (RFC-0052).
 *
 * Transport is abstracted: in-process on Android (mobile), socket on desktop. Both sides
 * see the same interface. No method takes or returns a **client-side filesystem path** —
 * the reservation that lets a remote transport land without an API version bump.
 */
interface RuntimeClient {
    val projects: ProjectCommands
    val sessions: SessionCommands
    val capabilities: CapabilityCommands
    val knowledge: KnowledgeQueries
    val diff: DiffQueries
    val artifacts: ArtifactQueries
    val events: EventSubscriptions
    val intents: IntentCommands
    val runtime: RuntimeInfo
}

// ─── Project Commands ─────────────────────────────────────────────────────────

interface ProjectCommands {
    suspend fun create(request: CreateProjectRequest): ProjectResult
    suspend fun create(
        request: CreateProjectRequest,
        onCloneProgress: (ProjectCloneProgress) -> Unit,
    ): ProjectResult = create(request)
    suspend fun open(projectId: String): ProjectResult
    suspend fun close(projectId: String)
    suspend fun list(): List<ProjectSummary>
    suspend fun get(projectId: String): ProjectDetail?
    suspend fun delete(projectId: String, confirm: Boolean)
}

data class CreateProjectRequest(
    val name: String,
    val description: String,
    val location: ProjectLocation,
    val initGit: Boolean = true,
    val templateId: String? = null,
    val projectType: String = "generic",
)

data class ProjectCloneProgress(
    val task: String,
    val completed: Int,
    val total: Int,
) {
    val fraction: Float?
        get() = total.takeIf { it > 0 }?.let { completed.coerceIn(0, it).toFloat() / it }
}

data class ProjectCloneAudit(
    val id: String,
    val capabilityId: String,
    val destinationHost: String,
    val addressClass: String,
    val requestBytes: Long,
    val responseBytes: Long,
    val payloadHash: String,
    val durationMs: Long,
    val outcome: String,
    val occurredAt: String,
)

sealed interface ProjectCloneResult {
    data class Success(
        val projectPath: String,
        val audit: ProjectCloneAudit,
    ) : ProjectCloneResult

    data class Error(
        val code: String,
        val message: String,
    ) : ProjectCloneResult
}

/** Host-owned implementation of the network and filesystem parts of [ProjectLocation.CloneOf]. */
fun interface ProjectCloner {
    suspend fun clone(
        remoteUrl: String,
        managedRoot: String,
        slug: String,
        onProgress: (ProjectCloneProgress) -> Unit,
    ): ProjectCloneResult

    suspend fun clone(
        remoteUrl: String,
        managedRoot: String,
        slug: String,
    ): ProjectCloneResult = clone(remoteUrl, managedRoot, slug) {}

    suspend fun discard(projectPath: String) = Unit
    suspend fun accept(projectPath: String) = Unit
}

/** Where a project lives — resolved by the runtime, not dictated by the client (RFC-0052). */
sealed interface ProjectLocation {
    /** Runtime picks the directory from its storage root. */
    data class RuntimeManaged(val slug: String) : ProjectLocation
    /** Absolute path on the runtime's filesystem — in-process transport only. */
    data class LocalPath(val path: String) : ProjectLocation
    /** Clone from remote. */
    data class CloneOf(val remoteUrl: String, val slug: String) : ProjectLocation
}

data class ProjectSummary(
    val id: String,
    val name: String,
    val description: String,
    val projectPath: String,
    val createdAt: Instant,
    val lastActiveAt: Instant,
    val sessionCount: Int,
)

data class ProjectDetail(
    val summary: ProjectSummary,
    val rootPath: String,
    val projectType: String,
)

sealed interface ProjectResult {
    data class Success(val project: ProjectSummary) : ProjectResult
    data class Error(val code: String, val message: String) : ProjectResult
}

// ─── Session Commands ─────────────────────────────────────────────────────────

interface SessionCommands {
    suspend fun create(request: CreateSessionRequest): SessionResult
    suspend fun send(sessionId: String, message: UserMessage): RunResult
    suspend fun cancel(sessionId: String, runId: String)
    suspend fun list(projectId: String): List<SessionSummary>
    suspend fun get(sessionId: String): SessionDetail?
    suspend fun archive(sessionId: String)
    suspend fun delete(sessionId: String)
}

data class CreateSessionRequest(
    val projectId: String,
    val name: String,
    val role: SessionRole = SessionRole.DRIVER,
    val instructionSetId: String? = null,
)

enum class SessionRole { DRIVER, WORKER }

data class UserMessage(
    val content: String,
    val attachments: List<String> = emptyList(),
    val runOptions: RunOptions = RunOptions(),
)

data class RunOptions(
    val maxTokens: Int? = null,
    val requireApprovalBeforeToolUse: Boolean = false,
    val timeoutSeconds: Int = 300,
    val taintApprovalPolicy: String? = null,
    val modelId: String? = null,
    val modelLocality: String? = null,
)

data class SessionSummary(
    val id: String,
    val projectId: String,
    val name: String,
    val role: SessionRole,
    val state: SessionState,
    val createdAt: Instant,
    val lastActiveAt: Instant,
    val runCount: Int,
)

enum class SessionState { CREATED, SLEEPING, RUNNING, ARCHIVED }

data class SessionDetail(
    val summary: SessionSummary,
    val recentRuns: List<RunSummary>,
)

data class RunSummary(
    val id: String,
    val state: String,
    val startedAt: Instant,
    val endedAt: Instant?,
    val stepCount: Int,
)

sealed interface SessionResult {
    data class Success(val session: SessionSummary) : SessionResult
    data class Error(val code: String, val message: String) : SessionResult
}

sealed interface RunResult {
    data class Accepted(val runId: String) : RunResult
    data class Error(val code: String, val message: String) : RunResult
}

// ─── Capability Commands ──────────────────────────────────────────────────────

interface CapabilityCommands {
    suspend fun grant(request: GrantCapabilityRequest): CapabilityResult
    suspend fun revoke(capabilityId: String)
    suspend fun list(sessionId: String): List<CapabilitySummary>
    suspend fun listPending(): List<PendingCapabilityRequest>

    /**
     * RFC-0113 §4.3: outbound messages a zero-egress project's agent wants to send, parked until a
     * person decides. Approve or deny with [approveEffect] / [denyEffect] using [ParkedEgressRequest.runId].
     * Hosts that cannot read project state return an empty list.
     */
    suspend fun listParkedEgress(): List<ParkedEgressRequest> = emptyList()

    /**
     * A tool call parked until a person approves or denies it (RFC-0018, RFC-0124 Gates).
     * Approve or deny with [approveEffect] / [denyEffect] using [ParkedEffectRequest.runId] and
     * [ParkedEffectRequest.taskId]. `message:send` is not included: it is in [listParkedEgress].
     */
    suspend fun listParkedEffects(): List<ParkedEffectRequest> = emptyList()
    suspend fun approve(requestId: String): CapabilityResult
    suspend fun deny(requestId: String, reason: String)
    suspend fun approveEffect(runId: String, taskId: String): CapabilityResult
    suspend fun approveEffect(
        runId: String,
        taskId: String,
        approvalChannel: String,
        approvalPhrase: String? = null,
    ): CapabilityResult = approveEffect(runId, taskId)
    suspend fun denyEffect(runId: String, taskId: String, reason: String)

    /**
     * Answers a Run parked on `USER_PROMPT` (RFC-0008 step 8d: the model called `ask_user`) with
     * free text. Distinct from [approveEffect]/[denyEffect] — a question is not a yes/no decision.
     */
    suspend fun answerPrompt(runId: String, answer: String): CapabilityResult
}

data class GrantCapabilityRequest(
    val sessionId: String,
    val permission: String,
    val scope: String? = null,
    val constraints: Map<String, String> = emptyMap(),
    val expiresAt: Instant? = null,
)

data class CapabilitySummary(
    val id: String,
    val permission: String,
    val scope: String?,
    val expiresAt: Instant?,
)

/** A `message:send` call waiting for a person's declassification decision (RFC-0113 §4.3). */
data class ParkedEgressRequest(
    val runId: String,
    val projectId: String,
    val channel: String,
    val recipient: String,
    val payload: String,
    val reason: String? = null,
) {
    /** Lowercase hex SHA-256 of [payload]: what the approval's declassification grant is bound to. */
    val payloadFingerprint: String get() = PayloadFingerprint.sha256Hex(payload)
}

/** A tool call parked until a person approves or denies it (RFC-0018, RFC-0124 Gates). */
data class ParkedEffectRequest(
    val runId: String,
    val taskId: String,
    val projectId: String,
    val toolName: String,
    val argumentsJson: String,
    val runTaint: String,
)

/**
 * One persisted `present_ui` tool call (RFC-0124 generative layer, U13): an A2UI v1 card an agent
 * asked to show next to an intent node. [manifestJson] is the `manifest` argument re-serialized;
 * the TCR parser validates it fully at render time. [runTaint] is the run's `taint_level`.
 */
data class UiManifestRecord(
    val callId: String,
    val runId: String,
    val projectId: String,
    val targetNodeId: String,
    val manifestJson: String,
    val runTaint: String,
    val createdAt: String?,
)

data class PendingCapabilityRequest(
    val requestId: String,
    val sessionId: String,
    val permission: String,
    val reason: String,
)

sealed interface CapabilityResult {
    data class Success(val capabilityId: String) : CapabilityResult
    data class Error(val code: String, val message: String) : CapabilityResult
}

// ─── Knowledge Queries ────────────────────────────────────────────────────────

interface KnowledgeQueries {
    suspend fun search(projectId: String, query: KnowledgeQuery): KnowledgeResult
    suspend fun indexStatus(projectId: String): IndexStatus
}

data class KnowledgeQuery(
    val text: String,
    val limit: Int = 20,
    val semanticSearch: Boolean = false,
)

data class KnowledgeResult(
    val items: List<KnowledgeItem>,
    val totalMatches: Int,
    val indexedAt: Instant?,
)

data class KnowledgeItem(
    val id: String,
    val kind: String,
    val title: String,
    val snippet: String,
    val score: Float,
)

data class IndexStatus(
    val projectId: String,
    val indexedAt: Instant?,
    val nodeCount: Int,
    val isIndexing: Boolean,
)

// ─── Diff and Review Queries ──────────────────────────────────────────────────

/**
 * Structured diff API (D25, RFC-0052).
 *
 * Returns structured hunks, never a formatted diff string. Structure crosses the wire once;
 * re-formatting is done by each client. `unified()` is the fallback view, one tap away.
 */
interface DiffQueries {
    /** File-level change set (hunk counts, not content). */
    suspend fun changes(projectId: String, range: DiffRange = DiffRange.WorkingTree): DiffSummary

    /** Hunks for one file — fetched when the user reaches that file in the card stack. */
    suspend fun hunks(projectId: String, range: DiffRange, path: String): Result<FileDiff>

    /** Raw unified diff — fallback view. */
    suspend fun unified(projectId: String, range: DiffRange, path: String): Result<String>

    /** Stage a subset of hunks. Fails with `diff.base_moved` if any named base has moved. */
    suspend fun stage(projectId: String, hunks: List<HunkId>): Result<Unit>

    /** Revert a subset of hunks in the working tree (user-subject mutation — no approval). */
    suspend fun revert(projectId: String, hunks: List<HunkId>): Result<Unit>

    /**
     * Commit everything in the index with [message] (M31, RFC-0032).
     *
     * The staged index is the commit boundary: [stage] controls what goes in.
     * Committing with an empty index returns [CommitResult.NothingStaged] — never
     * creates an empty commit, which would mislead later history inspection.
     */
    suspend fun commit(projectId: String, message: String): CommitResult
}

sealed interface CommitResult {
    data class Success(val commitHash: String, val shortMessage: String) : CommitResult
    data object NothingStaged : CommitResult
    data class Error(val code: String, val message: String) : CommitResult
}

sealed interface DiffRange {
    data object WorkingTree : DiffRange
    data object Staged : DiffRange
    data class Refs(val base: String, val head: String) : DiffRange
}

/**
 * Hunk identity (RFC-0052).
 *
 * Keyed on `(path, baseBlobHash, index)` so staleness is detectable. If the base moves, staging
 * fails with `CONFLICT` rather than applying a decision made about different content.
 */
data class HunkId(
    val path: String,
    val baseBlobHash: String,
    val index: Int,
)

data class DiffSummary(
    val range: DiffRange,
    val files: List<FileChange>,
    val filesChanged: Int,
    val linesAdded: Int,
    val linesRemoved: Int,
)

data class FileChange(
    val path: String,
    val previousPath: String?,
    val kind: FileChangeKind,
    val baseBlobHash: String?,
    val headBlobHash: String?,
    val binary: Boolean,
    val modeChanged: Boolean,
    val hunkCount: Int,
    val linesAdded: Int,
    val linesRemoved: Int,
    val review: ReviewState,
    val origin: ChangeOrigin,
)

enum class FileChangeKind { ADDED, MODIFIED, DELETED, RENAMED, COPIED, TYPE_CHANGED }
enum class ReviewState { APPROVED_IN_RUN, NOT_REVIEWED }
enum class ChangeOrigin { SESSION, USER_EDIT, FETCH, UNKNOWN }

// ─── Artifact Queries ─────────────────────────────────────────────────────────

interface ArtifactQueries {
    suspend fun list(projectId: String, filter: ArtifactFilter = ArtifactFilter()): List<ArtifactSummary>
    suspend fun get(artifactId: String): ArtifactDetail?
    suspend fun getAuditTrail(artifactId: String): List<AuditEntry>
}

data class ArtifactFilter(
    val sessionId: String? = null,
    val contentType: String? = null,
    val since: Instant? = null,
    val limit: Int = 50,
)

data class ArtifactSummary(
    val id: String,
    val contentType: String,
    val label: String?,
    val createdAt: Instant,
)

data class ArtifactDetail(
    val summary: ArtifactSummary,
    val payloadSize: Long,
)

data class AuditEntry(
    val id: String,
    val kind: String,
    val occurredAt: Instant,
    val actorKind: String,
    val actorId: String,
    val subjectRef: String?,
)

// ─── Event Subscriptions ──────────────────────────────────────────────────────

/**
 * Event subscription interface (RFC-0052, RFC-0004).
 *
 * `sinceSequence` makes the stream **resumable**: a client that disconnects reconnects with the
 * last sequence it saw and receives the gap rather than a fresh stream with a hole in it.
 */
interface EventSubscriptions {
    fun subscribe(filter: EventFilter): Flow<RuntimeEvent>
}

data class EventFilter(
    val projectIds: List<String> = emptyList(),
    val sessionIds: List<String> = emptyList(),
    val types: List<RuntimeEventType> = emptyList(),
    /** Resume point: null means start from now. */
    val sinceSequence: Long? = null,
)

enum class RuntimeEventType {
    SESSION_CREATED,
    SESSION_STATE_CHANGED,
    RUN_STARTED,
    RUN_COMPLETED,
    RUN_FAILED,
    RUN_STEP_COMPLETED,
    AI_RESPONSE_DELTA,
    TOOL_APPROVAL_REQUIRED,
    TOOL_APPROVED,
    TOOL_DENIED,
    INTENT_GRAPH_CHANGED,
    /** Appended (API v1 is additive-only): a tool call finished. */
    TOOL_CALL_COMPLETED,
}

/** Per-event sequence number (RFC-0004) — monotonic within the project. */
data class SequencedEvent(
    val event: RuntimeEvent,
    val projectSequence: Long,
)

sealed class RuntimeEvent {
    abstract val eventId: String
    abstract val timestamp: Instant
    abstract val projectId: String?
    abstract val sessionId: String?

    data class SessionCreated(
        override val eventId: String,
        override val timestamp: Instant,
        override val projectId: String,
        override val sessionId: String,
        val name: String,
        val role: SessionRole,
    ) : RuntimeEvent()

    data class SessionStateChanged(
        override val eventId: String,
        override val timestamp: Instant,
        override val projectId: String,
        override val sessionId: String,
        val from: SessionState,
        val to: SessionState,
    ) : RuntimeEvent()

    data class RunStarted(
        override val eventId: String,
        override val timestamp: Instant,
        override val projectId: String,
        override val sessionId: String,
        val runId: String,
    ) : RuntimeEvent()

    data class RunCompleted(
        override val eventId: String,
        override val timestamp: Instant,
        override val projectId: String,
        override val sessionId: String,
        val runId: String,
        val artifactIds: List<String>,
    ) : RuntimeEvent()

    data class RunFailed(
        override val eventId: String,
        override val timestamp: Instant,
        override val projectId: String,
        override val sessionId: String,
        val runId: String,
        val errorCode: String,
        val errorMessage: String,
    ) : RuntimeEvent()

    data class RunStepCompleted(
        override val eventId: String,
        override val timestamp: Instant,
        override val projectId: String,
        override val sessionId: String,
        val runId: String,
        val taskId: String,
        val stepIndex: Int,
        val taskState: String,
    ) : RuntimeEvent()

    data class AiResponseDelta(
        override val eventId: String,
        override val timestamp: Instant,
        override val projectId: String,
        override val sessionId: String,
        val runId: String,
        val delta: String,
        val isFinal: Boolean,
    ) : RuntimeEvent()

    data class ToolApprovalRequired(
        override val eventId: String,
        override val timestamp: Instant,
        override val projectId: String,
        override val sessionId: String,
        val runId: String,
        val taskId: String,
        val toolName: String,
        val previewDescription: String,
    ) : RuntimeEvent()

    /** RFC-0052: a tool call finished; views refresh what the tool may have changed (e.g. `present_ui` cards). */
    data class ToolCallCompleted(
        override val eventId: String,
        override val timestamp: Instant,
        override val projectId: String,
        override val sessionId: String,
        val runId: String,
        val callId: String,
        val toolName: String,
        val outcome: String,
    ) : RuntimeEvent()

    /** RFC-0110/RFC-0124: something in a project's intent graph changed. Views re-read; the event carries no graph data. */
    data class IntentGraphChanged(
        override val eventId: String,
        override val timestamp: Instant,
        override val projectId: String,
        override val sessionId: String? = null,
        val nodeIds: List<String>,
        val change: String, // NODE_CREATED|NODE_UPDATED|NODE_ARCHIVED|NODE_COMPLETED|EDGE_ADDED|EDGE_REMOVED|PROPOSAL_CREATED|PROPOSAL_RESOLVED|IMPLEMENTATION_CONFIRMED|SNAPSHOT_IMPORTED
    ) : RuntimeEvent()
}

// ─── Runtime Info ─────────────────────────────────────────────────────────────

interface RuntimeInfo {
    suspend fun version(): RuntimeVersion
    suspend fun ping(): Boolean
    suspend fun profile(): PlatformProfile
    suspend fun availability(projectId: String): AvailabilityReport
}

data class RuntimeVersion(
    val version: String,
    val apiVersion: Int,
    val profile: String,
    val minApiVersion: Int = 1,
)

/**
 * Backend service for structured Git diff, hunk staging/reverting, and commit (RFC-0052).
 *
 * Wired by `agent/git` (`JGitDiffService`) and injected into [RealRuntimeClient].
 */
interface DiffService {
    suspend fun changes(projectPath: String, range: DiffRange): DiffSummary
    suspend fun hunks(projectPath: String, range: DiffRange, path: String): Result<FileDiff>
    suspend fun unified(projectPath: String, range: DiffRange, path: String): Result<String>
    suspend fun stage(projectPath: String, hunks: List<HunkId>): Result<Unit>
    suspend fun revert(projectPath: String, hunks: List<HunkId>): Result<Unit>
    suspend fun commit(projectPath: String, message: String): CommitResult
}

// ─── Knowledge Service ────────────────────────────────────────────────────────

/**
 * Backend service for knowledge indexing and search (Phase 1-4 integration).
 * 
 * Wired by external infrastructure and injected into RealRuntimeClient.
 * Handles filesystem paths directly; the RuntimeClient maps projectId→projectPath.
 */
interface KnowledgeService {
    /**
     * Search for [query] in the project at [projectPath].
     * Returns results suitable for prompt context injection.
     */
    suspend fun search(projectPath: String, query: KnowledgeQuery): KnowledgeResult

    /**
     * Get indexing status for the project at [projectPath].
     */
    suspend fun indexStatus(projectPath: String): IndexStatus

    /**
     * Start/resume indexing for the project at [projectPath].
     * Reports progress via [onProgress] callback.
     */
    suspend fun startIndexing(projectPath: String, onProgress: (IndexingProgress) -> Unit = {})
}

/**
 * Indexing progress report (Phase 4 integration).
 */
data class IndexingProgress(
    val commitsProcessed: Int,
    val blobsSeen: Int,
    val blobsIndexed: Int,
    val blobsFailed: Int,
)

// ─── Intent Commands (RFC-0110) ───────────────────────────────────────────────

/**
 * RFC-0124 (UI-04): outcome of putting an agent on an intent node. [Refused] carries a stable
 * [code] (`intent.not_startable`, `intent.no_project_db`, ...) and a human-readable [message].
 */
sealed interface StartNodeRunResult {
    data class Started(val runId: String, val sessionId: String) : StartNodeRunResult
    data class Refused(val code: String, val message: String) : StartNodeRunResult
}

interface IntentCommands {
    suspend fun createNode(request: CreateIntentNodeRequest): IntentNodeRecord
    suspend fun updateNode(request: UpdateIntentNodeRequest): IntentNodeRecord
    suspend fun archiveNode(projectId: String, nodeId: String): IntentNodeRecord
    suspend fun getNodeStatus(
        projectId: String,
        nodeId: String,
        projectDefaultPolicy: EffectiveDispatchPolicy = EffectiveDispatchPolicy.MANUAL_START,
    ): IntentNodeStatusView?

    suspend fun listNodes(
        projectId: String,
        includeArchived: Boolean = false,
        actorKind: IntentActorKind? = null,
        parentId: String? = null,
        filterByParent: Boolean = false,
    ): List<IntentNodeRecord>

    suspend fun listActionableForHuman(
        projectId: String,
        projectDefaultPolicy: EffectiveDispatchPolicy = EffectiveDispatchPolicy.MANUAL_START,
    ): List<IntentNodeStatusView>

    suspend fun listReadyForAgent(
        projectId: String,
        profile: PlatformProfile = PlatformProfile.DESKTOP,
        locality: IntentMinLocality = IntentMinLocality.ANY,
        projectDefaultPolicy: EffectiveDispatchPolicy = EffectiveDispatchPolicy.MANUAL_START,
        onlyAutoDispatch: Boolean = false,
    ): List<IntentNodeStatusView>

    suspend fun completeHumanNode(
        projectId: String,
        nodeId: String,
        userId: String = "local-user",
        note: String? = null,
    ): IntentNodeRecord

    suspend fun addEdge(
        projectId: String,
        fromNodeId: String,
        toNodeId: String,
        edgeKind: IntentEdgeKind,
    ): IntentEdgeRecord

    suspend fun removeEdge(
        projectId: String,
        fromNodeId: String,
        toNodeId: String,
        edgeKind: IntentEdgeKind,
    ): Boolean

    suspend fun listEdges(
        projectId: String,
        fromNodeId: String? = null,
        toNodeId: String? = null,
        edgeKind: IntentEdgeKind? = null,
    ): List<IntentEdgeRecord>

    suspend fun propose(request: CreateIntentProposalRequest): String

    suspend fun listProposals(projectId: String, state: String? = null): List<IntentProposal>

    suspend fun resolveProposal(
        projectId: String,
        proposalId: String,
        decision: ProposalResolutionDecision,
        resolvedByUserId: String = "local-user",
        editedOperations: List<IntentOperation>? = null,
    ): IntentProposal

    suspend fun confirmImplementation(
        projectId: String,
        nodeId: String,
        confirmedByKind: String = "USER",
        confirmedById: String = "local-user",
        criterionIds: List<String>? = null,
    )

    /**
     * Starts an agent Run on [nodeId] through the normal `sessions.send` path (guards: human-task
     * isolation, status, profile, locality) and records the node-to-run link. Additive to Agent
     * API v1: the default refuses, so runtimes that cannot do this stay source compatible.
     */
    suspend fun startNodeRun(projectId: String, nodeId: String, sessionId: String? = null): StartNodeRunResult =
        StartNodeRunResult.Refused("intent.start_unsupported", "This runtime cannot start runs on intent nodes.")

    /**
     * Successful `present_ui` calls of [projectId], newest first, optionally for one
     * [targetNodeId]. Additive to Agent API v1: the default is empty.
     */
    suspend fun listUiManifests(projectId: String, targetNodeId: String? = null, limit: Int = 50): List<UiManifestRecord> =
        emptyList()

    suspend fun exportSnapshotJson(projectId: String): String

    suspend fun importAndReconcileSnapshot(
        projectId: String,
        snapshotJson: String,
    ): SnapshotReconcileResult
}

data class CreateIntentNodeRequest(
    val projectId: String,
    val title: String,
    val type: IntentNodeType = IntentNodeType.GOAL,
    val id: String? = null,
    val description: String? = null,
    val priority: Int = 100,
    val parentId: String? = null,
    val actorKind: IntentActorKind = IntentActorKind.AGENT,
    val dispatchPolicy: NodeDispatchPolicy = NodeDispatchPolicy.INHERIT,
    val granularity: IntentGranularity = IntentGraphRepository.defaultGranularityForType(type),
    val targetProfile: IntentTargetProfile? = null,
    val minLocality: IntentMinLocality? = null,
    val estimatedSteps: Int? = null,
    val scopePaths: List<String> = emptyList(),
    val dueAt: String? = null,
    val recurrenceJson: String? = null,
    val checkKind: IntentCheckKind? = null,
    val checkSpec: String? = null,
    val tags: List<String> = emptyList(),
)

data class UpdateIntentNodeRequest(
    val projectId: String,
    val nodeId: String,
    val title: String? = null,
    val description: String? = null,
    val clearDescription: Boolean = false,
    val priority: Int? = null,
    val parentId: String? = null,
    val clearParentId: Boolean = false,
    val actorKind: IntentActorKind? = null,
    val dispatchPolicy: NodeDispatchPolicy? = null,
    val granularity: IntentGranularity? = null,
    val targetProfile: IntentTargetProfile? = null,
    val clearTargetProfile: Boolean = false,
    val minLocality: IntentMinLocality? = null,
    val clearMinLocality: Boolean = false,
    val estimatedSteps: Int? = null,
    val clearEstimatedSteps: Boolean = false,
    val scopePaths: List<String>? = null,
    val dueAt: String? = null,
    val clearDueAt: Boolean = false,
    val recurrenceJson: String? = null,
    val clearRecurrenceJson: Boolean = false,
    val checkKind: IntentCheckKind? = null,
    val checkSpec: String? = null,
    val tags: List<String>? = null,
)

data class CreateIntentProposalRequest(
    val projectId: String,
    val runId: String,
    val operations: List<IntentOperation>,
    val rationale: String,
    val runTaint: String = "TRUSTED",
    val actor: ActorRef = ActorRef(ActorKind.SESSION, "runtime"),
    val expiresAtIso: String,
)
