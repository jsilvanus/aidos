package dev.aidos.git

import dev.aidos.kernel.AvailabilityTier
import dev.aidos.kernel.ChangeOrigin
import dev.aidos.kernel.ContentBlock
import dev.aidos.kernel.DiffHunk
import dev.aidos.kernel.DiffLine
import dev.aidos.kernel.DiffLineKind
import dev.aidos.kernel.EffectKind
import dev.aidos.kernel.ErrorClass
import dev.aidos.kernel.FileChange
import dev.aidos.kernel.FileChangeKind
import dev.aidos.kernel.FileDiff
import dev.aidos.kernel.HunkId
import dev.aidos.kernel.MutationScope
import dev.aidos.kernel.Permission
import dev.aidos.kernel.PlatformProfile
import dev.aidos.kernel.Preview
import dev.aidos.kernel.RecoveryClass
import dev.aidos.kernel.ResourceHandle
import dev.aidos.kernel.ReviewState
import dev.aidos.kernel.Tool
import dev.aidos.kernel.ToolAvailability
import dev.aidos.kernel.ToolCallResult
import dev.aidos.kernel.ToolDescriptor
import dev.aidos.kernel.ToolOutcome
import dev.aidos.kernel.TrustLevel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.MergeCommand
import org.eclipse.jgit.api.ResetCommand
import org.eclipse.jgit.diff.DiffEntry
import org.eclipse.jgit.diff.DiffFormatter
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.revwalk.RevCommit
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.treewalk.CanonicalTreeParser
import org.eclipse.jgit.treewalk.EmptyTreeIterator
import org.eclipse.jgit.treewalk.FileTreeIterator
import org.eclipse.jgit.treewalk.filter.PathFilter
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Git tool backed by JGit (RFC-0032, RFC-0053, D4, M13).
 *
 * JGit is pure JVM — no native dependency, works on Android.
 *
 * Operations: git:status, git:diff, git:add, git:commit, git:branch, git:log, git:checkout.
 * `git:push` is UNSAFE and declares it — RFC-0032 says so, and the broker will not retry it.
 *
 * Reconciliation: any operation that checks the working tree re-reads the index and status
 * on every call, so changes made outside Aidos between two steps are always reflected.
 */
/** A username and secret for one remote. The caller zeroes [secret] after use. */
class GitCredential(val username: String, val secret: CharArray)

/**
 * RFC-0035 "Git remotes receive it through a credential provider at connection time": resolves
 * the credential for a remote URL, or null when none is configured (the Git operation then goes
 * out unauthenticated and the remote decides). Implemented over the vault by the daemon and also
 * consumed by project cloning.
 */
fun interface GitCredentialSource {
    fun credentialFor(remoteUrl: String): GitCredential?
}

class GitTool(
    private val repoDir: File,
    /** RFC-0035: where fetch/push credentials come from; never from repository config. */
    private val credentials: GitCredentialSource? = null,
    /**
     * Called after a successful `git:commit`, with an event shaped exactly like RFC-0004's own
     * worked "GitCommit" example. `GitTool` has no `EventStore`/`executor` dependency and no
     * `projectId` of its own — deliberately: the caller decides whether/how to publish this as a
     * real event (the same plain-callback pattern `AgentLoop.checkpoint` uses in `agentloop`).
     * Not yet exercised by any live caller — see PIPELINE.md's Group 1 notes.
     */
    private val onCommit: (GitCommitEvent) -> Unit = {},
) : Tool {

    override val id = "git"
    override val version = "0.1.0"

    private fun openGit(): Git = Git.open(repoDir)

    private val ALL_PROFILES = setOf(
        PlatformProfile.MOBILE, PlatformProfile.DESKTOP, PlatformProfile.HEADLESS_SERVER
    )
    private val UNIVERSAL = ToolAvailability(ALL_PROFILES, AvailabilityTier.UNIVERSAL)
    private val NETWORKED = ToolAvailability(ALL_PROFILES, AvailabilityTier.NETWORKED, requiresNetwork = true)

    override fun operations(): List<ToolDescriptor> = listOf(
        op("git:status", "Status", "Show working-tree status", EffectKind.Read, Permission.GIT_READ, RecoveryClass.PURE, UNIVERSAL),
        op("git:diff", "Diff", "Show working-tree diff as structured hunks", EffectKind.Read, Permission.GIT_READ, RecoveryClass.PURE, UNIVERSAL),
        op("git:add", "Add", "Stage a path", EffectKind.Mutate(MutationScope.IN_PROJECT), Permission.GIT_WRITE, RecoveryClass.IDEMPOTENT, UNIVERSAL),
        op("git:commit", "Commit", "Create a commit", EffectKind.Mutate(MutationScope.IN_PROJECT), Permission.GIT_WRITE, RecoveryClass.IDEMPOTENT, UNIVERSAL),
        op("git:branch", "Branch", "Create or list branches", EffectKind.Mutate(MutationScope.IN_PROJECT), Permission.GIT_WRITE, RecoveryClass.IDEMPOTENT, UNIVERSAL),
        op("git:log", "Log", "Show commit history", EffectKind.Read, Permission.GIT_READ, RecoveryClass.PURE, UNIVERSAL),
        op("git:checkout", "Checkout", "Switch branch — discards uncommitted changes", EffectKind.Mutate(MutationScope.IN_PROJECT, reversible = false), Permission.GIT_WRITE, RecoveryClass.CHECKABLE, UNIVERSAL),
        op("git:switch", "Switch", "Switch branch — discards uncommitted changes", EffectKind.Mutate(MutationScope.IN_PROJECT, reversible = false), Permission.GIT_WRITE, RecoveryClass.CHECKABLE, UNIVERSAL),
        op("git:fetch", "Fetch", "Fetch from remote without touching working tree", EffectKind.Egress("remote"), Permission.NETWORK_EGRESS, RecoveryClass.IDEMPOTENT, NETWORKED),
        op("git:merge_ff", "Fast-forward merge", "Fast-forward current branch to target ref", EffectKind.Mutate(MutationScope.IN_PROJECT), Permission.GIT_WRITE, RecoveryClass.IDEMPOTENT, UNIVERSAL),
        op("git:push", "Push", "Push to remote — UNSAFE, cannot be retried", EffectKind.Egress("remote"), Permission.NETWORK_EGRESS, RecoveryClass.UNSAFE, NETWORKED),
    )

    private fun op(
        name: String, title: String, description: String,
        effect: EffectKind, permission: Permission, recovery: RecoveryClass,
        availability: ToolAvailability,
    ) = ToolDescriptor(
        name = name, title = title, description = description,
        inputSchema = buildJsonObject { put("type", "object") },
        effect = effect, requiredPermission = permission,
        recoveryClass = recovery, availability = availability,
    )

    override suspend fun execute(handle: ResourceHandle, operation: String, arguments: JsonObject): ToolCallResult =
        when (operation) {
            "git:status"   -> runCatching { gitStatus() }.fold({ ok(it) }, { err(operation, it) })
            "git:diff"     -> runCatching { gitDiff() }.fold({ ok(it) }, { err(operation, it) })
            "git:add"      -> runCatching { gitAdd(arguments) }.fold({ ok(it) }, { err(operation, it) })
            "git:commit"   -> runCatching { gitCommit(arguments) }.fold({ ok(it) }, { err(operation, it) })
            "git:branch"   -> runCatching { gitBranch(arguments) }.fold({ ok(it) }, { err(operation, it) })
            "git:log"      -> runCatching { gitLog(arguments) }.fold({ ok(it) }, { err(operation, it) })
            "git:checkout" -> runCatching { gitCheckout(arguments) }.fold({ ok(it) }, { err(operation, it) })
            "git:switch"   -> runCatching { gitCheckout(arguments) }.fold({ ok(it) }, { err(operation, it) })
            "git:fetch"    -> runCatching { gitFetch(arguments) }.fold({ ok(it) }, { err(operation, it) })
            "git:merge_ff" -> runCatching { gitMergeFf(arguments) }.fold({ ok(it) }, { err(operation, it) })
            "git:push"     -> runCatching { gitPush() }.fold({ ok(it) }, { err(operation, it) })
            else           -> err(operation, "unknown operation: $operation")
        }

    override suspend fun preview(handle: ResourceHandle, operation: String, arguments: JsonObject): Result<Preview> =
        when (operation) {
            "git:add", "git:commit", "git:checkout", "git:switch" -> runCatching { previewMutation(operation, arguments) }
            else -> Result.failure(UnsupportedOperationException("no preview for $operation"))
        }

    override suspend fun cancel(operationId: String) = Unit

    // ── Operations ─────────────────────────────────────────────────────────────

    private fun gitStatus(): List<ContentBlock> {
        // Re-read status on every call — reconciliation for user edits outside Aidos.
        val git = openGit()
        return git.use { g ->
            val status = g.status().call()
            val lines = mutableListOf<String>()
            status.added.forEach { lines.add("A  $it") }
            status.changed.forEach { lines.add("M  $it") }
            status.removed.forEach { lines.add("D  $it") }
            status.untracked.forEach { lines.add("?  $it") }
            status.modified.forEach { if (!status.changed.contains(it)) lines.add(" M $it") }
            val text = if (lines.isEmpty()) "nothing to commit, working tree clean" else lines.joinToString("\n")
            listOf(ContentBlock.Text(text))
        }
    }

    private fun gitDiff(): List<ContentBlock> {
        val git = openGit()
        return git.use { g ->
            val out = ByteArrayOutputStream()
            DiffFormatter(out).use { formatter ->
                formatter.setRepository(g.repository)
                formatter.isDetectRenames = true
                // Scan working tree for changes vs HEAD (unstaged).
                // Use the working-tree-to-HEAD scan directly through the formatter.
                val headId = g.repository.resolve("HEAD")
                val diffs: List<DiffEntry> = if (headId != null) {
                    val reader = g.repository.newObjectReader()
                    val headTree = CanonicalTreeParser()
                    headTree.reset(reader, g.repository.resolve("HEAD^{tree}"))
                    val workTree = FileTreeIterator(g.repository)
                    formatter.scan(headTree, workTree)
                } else {
                    emptyList()
                }
                for (entry in diffs) formatter.format(entry)
            }
            val text = out.toString(Charsets.UTF_8.name())
            listOf(ContentBlock.Text(if (text.isBlank()) "no diff" else text))
        }
    }

    private fun gitAdd(args: JsonObject): List<ContentBlock> {
        val path = args["path"]?.jsonPrimitive?.content ?: "."
        val git = openGit()
        git.use { g -> g.add().addFilepattern(path).call() }
        return listOf(ContentBlock.Text("staged: $path"))
    }

    private fun gitCommit(args: JsonObject): List<ContentBlock> {
        val message = args["message"]?.jsonPrimitive?.content ?: "commit"
        val author = args["author"]?.jsonPrimitive?.content ?: "Aidos Session"
        val git = openGit()
        val event = git.use { g ->
            val rev = g.commit()
                .setMessage(message)
                .setAuthor(author, "session@aidos.dev")
                .setCommitter("Aidos", "aidos@aidos.dev")
                .call()
            GitCommitEvent(
                topic = "git:${g.repository.branch ?: "HEAD"}",
                commitHash = rev.name,
                author = author,
                message = message,
                files = changedFiles(g, rev),
            )
        }
        onCommit(event)
        return listOf(ContentBlock.Text("committed: ${event.commitHash.take(8)} $message"))
    }

    /** Paths changed by [commit] relative to its first parent (or an empty tree, for a root commit). */
    private fun changedFiles(git: Git, commit: RevCommit): List<String> {
        val repo = git.repository
        return RevWalk(repo).use { walk ->
            val reader = repo.newObjectReader()
            val newTree = CanonicalTreeParser().apply { reset(reader, commit.tree) }
            val oldTree = if (commit.parentCount > 0) {
                val parent = walk.parseCommit(commit.getParent(0).id)
                CanonicalTreeParser().apply { reset(reader, parent.tree) }
            } else {
                EmptyTreeIterator()
            }
            val diffs = git.diff().setOldTree(oldTree).setNewTree(newTree).call()
            diffs.map { entry -> entry.newPath.takeUnless { it == "/dev/null" } ?: entry.oldPath }
        }
    }

    private fun gitBranch(args: JsonObject): List<ContentBlock> {
        val name = args["name"]?.jsonPrimitive?.content
        val git = openGit()
        return git.use { g ->
            if (name != null) {
                g.branchCreate().setName(name).call()
                listOf(ContentBlock.Text("created branch: $name"))
            } else {
                val branches = g.branchList().call().map { it.name.removePrefix("refs/heads/") }
                listOf(ContentBlock.Text(branches.joinToString("\n")))
            }
        }
    }

    private fun gitLog(args: JsonObject): List<ContentBlock> {
        val maxCount = args["maxCount"]?.jsonPrimitive?.content?.toIntOrNull() ?: 10
        val git = openGit()
        return git.use { g ->
            val log = g.log().setMaxCount(maxCount).call()
            val lines = log.map { "${it.name.take(8)} ${it.shortMessage}" }
            listOf(ContentBlock.Text(lines.joinToString("\n").ifBlank { "no commits" }))
        }
    }

    private fun gitCheckout(args: JsonObject): List<ContentBlock> {
        val name = args["branch"]?.jsonPrimitive?.content
            ?: args["name"]?.jsonPrimitive?.content
            ?: error("missing 'branch'")
        val git = openGit()
        git.use { g ->
            requireNotNull(g.repository.resolve(name)) { "unknown branch or ref: $name" }
            // RFC-0053: switching branches discards uncommitted working-tree changes after preview/confirmation.
            if (g.repository.resolve("HEAD") != null) {
                g.reset().setMode(ResetCommand.ResetType.HARD).call()
            }
            g.clean().setCleanDirectories(true).setForce(true).call()
            g.checkout().setName(name).setForced(true).call()
        }
        return listOf(ContentBlock.Text("switched to branch: $name"))
    }

    /** RFC-0032: fetch from remote without touching the working tree. */
    private fun gitFetch(args: JsonObject): List<ContentBlock> {
        val remote = args["remote"]?.jsonPrimitive?.content ?: "origin"
        val git = openGit()
        val result = git.use { g ->
            val fetch = g.fetch().setRemote(remote)
            val url = g.repository.config.getString("remote", remote, "url")
            val cred = url?.let { credentials?.credentialFor(it) }
            try {
                if (cred != null) {
                    fetch.setCredentialsProvider(
                        org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider(cred.username, String(cred.secret))
                    )
                }
                fetch.call()
            } finally {
                cred?.secret?.fill('\u0000')
            }
        }
        val updates = result.trackingRefUpdates.map { "${it.localName}: ${it.result}" }
        return listOf(ContentBlock.Text(updates.joinToString("\n").ifBlank { "fetched from $remote" }))
    }

    /** RFC-0032: fast-forward only merge; fails cleanly if branches diverged. */
    private fun gitMergeFf(args: JsonObject): List<ContentBlock> {
        val refName = args["ref"]?.jsonPrimitive?.content
            ?: args["branch"]?.jsonPrimitive?.content
            ?: error("missing 'ref'")
        val git = openGit()
        return git.use { g ->
            val targetId = g.repository.resolve(refName)
                ?: error("unknown ref: $refName")
            val mergeResult = g.merge()
                .include(targetId)
                .setFastForward(MergeCommand.FastForwardMode.FF_ONLY)
                .call()
            check(mergeResult.mergeStatus.isSuccessful) {
                "cannot fast-forward to '$refName': ${mergeResult.mergeStatus}"
            }
            listOf(ContentBlock.Text("fast-forwarded to $refName (${targetId.name.take(8)})"))
        }
    }

    /** `push` is UNSAFE: cannot be retried and cannot be un-done. Declared as Egress. */
    private fun gitPush(): List<ContentBlock> {
        val git = openGit()
        val results = git.use { g ->
            val push = g.push()
            val remote = push.remote ?: "origin"
            val url = g.repository.config.getString("remote", remote, "url")
            val cred = url?.let { credentials?.credentialFor(it) }
            try {
                if (cred != null) {
                    push.setCredentialsProvider(org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider(cred.username, String(cred.secret)))
                }
                push.call()
            } finally {
                cred?.secret?.fill('\u0000')
            }
        }
        val messages = results.flatMap { r -> r.remoteUpdates.map { u -> "${u.remoteName}: ${u.status}" } }
        return listOf(ContentBlock.Text(messages.joinToString("\n").ifBlank { "pushed" }))
    }

    // ── Preview ────────────────────────────────────────────────────────────────

    /**
     * For mutations, produce a [Preview.Diff] showing what would change.
     * For checkout, list the files that would be lost.
     */
    private fun previewMutation(operation: String, args: JsonObject): Preview {
        val git = openGit()
        return git.use { g ->
            when (operation) {
                "git:checkout", "git:switch" -> {
                    val status = g.status().call()
                    val dirtyPaths = (status.modified + status.added + status.changed +
                        status.removed + status.missing + status.untracked).distinct().sorted()
                    if (dirtyPaths.isEmpty()) {
                        Preview.NoChange
                    } else {
                        val details = dirtyPaths.joinToString(", ") { path ->
                            val file = File(repoDir, path)
                            val lines = if (file.isFile) file.readLines().size else 0
                            "$path ($lines lines)"
                        }
                        Preview.Description(
                            "Switching branch will discard ${dirtyPaths.size} file(s) with uncommitted changes (commit first to keep): $details"
                        )
                    }
                }
                else -> {
                    // Show current staged diff as a structured FileDiff.
                    val diffs = g.diff().setCached(true).call()
                    if (diffs.isEmpty()) return Preview.NoChange
                    val fileDiffs = diffs.map { entry -> toDiff(g.repository, entry) }
                    Preview.Diff(fileDiffs.first())
                }
            }
        }
    }

    private fun toDiff(repo: Repository, entry: DiffEntry): FileDiff {
        val out = ByteArrayOutputStream()
        DiffFormatter(out).use { formatter ->
            formatter.setRepository(repo)
            formatter.format(entry)
        }
        val unified = out.toString(Charsets.UTF_8.name())
        val path = entry.newPath.takeUnless { it == "/dev/null" } ?: entry.oldPath
        val kind = when (entry.changeType!!) {
            DiffEntry.ChangeType.ADD    -> FileChangeKind.ADDED
            DiffEntry.ChangeType.MODIFY -> FileChangeKind.MODIFIED
            DiffEntry.ChangeType.DELETE -> FileChangeKind.DELETED
            DiffEntry.ChangeType.RENAME -> FileChangeKind.RENAMED
            DiffEntry.ChangeType.COPY   -> FileChangeKind.COPIED
        }
        // Parse unified diff into structured hunks (D25).
        val hunks = parseUnifiedDiff(path, unified)
        val linesAdded = hunks.sumOf { h -> h.lines.count { it.kind == DiffLineKind.ADDED } }
        val linesRemoved = hunks.sumOf { h -> h.lines.count { it.kind == DiffLineKind.REMOVED } }
        val fileChange = FileChange(
            path = path, previousPath = if (kind == FileChangeKind.RENAMED) entry.oldPath else null,
            kind = kind, baseBlobHash = entry.oldId.name(), headBlobHash = entry.newId.name(),
            binary = false, modeChanged = false,
            hunkCount = hunks.size, linesAdded = linesAdded, linesRemoved = linesRemoved,
            review = ReviewState.NOT_REVIEWED, origin = ChangeOrigin.SESSION,
        )
        return FileDiff(fileChange, hunks)
    }

    /** Parses a unified diff text into structured [DiffHunk] list. */
    private fun parseUnifiedDiff(path: String, unified: String): List<DiffHunk> {
        val hunks = mutableListOf<DiffHunk>()
        var hunkIndex = 0
        var baseStart = 0; var headStart = 0
        val lines = mutableListOf<DiffLine>()
        val headerRegex = Regex("""^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@""")

        for (line in unified.lines()) {
            val match = headerRegex.find(line)
            if (match != null) {
                if (lines.isNotEmpty()) {
                    hunks.add(makeHunk(path, hunkIndex++, baseStart, headStart, lines.toList()))
                    lines.clear()
                }
                baseStart = match.groupValues[1].toInt()
                headStart = match.groupValues[2].toInt()
            } else when {
                line.startsWith("+") && !line.startsWith("+++") ->
                    lines.add(DiffLine(DiffLineKind.ADDED, line.drop(1)))
                line.startsWith("-") && !line.startsWith("---") ->
                    lines.add(DiffLine(DiffLineKind.REMOVED, line.drop(1)))
                line.startsWith(" ") ->
                    lines.add(DiffLine(DiffLineKind.CONTEXT, line.drop(1)))
            }
        }
        if (lines.isNotEmpty()) {
            hunks.add(makeHunk(path, hunkIndex, baseStart, headStart, lines))
        }
        return hunks
    }

    private fun makeHunk(path: String, index: Int, baseStart: Int, headStart: Int, lines: List<DiffLine>) =
        DiffHunk(
            id = HunkId(path, path.hashCode().toString(), index),
            baseStart = baseStart, baseLines = lines.count { it.kind != DiffLineKind.ADDED },
            headStart = headStart, headLines = lines.count { it.kind != DiffLineKind.REMOVED },
            lines = lines,
        )

    // ── Helpers ────────────────────────────────────────────────────────────────

    // RFC-0027: repository state and history are PROJECT (present in the project's Git history),
    // not TRUSTED: commit messages and file contents were written by someone. PROJECT never
    // attenuates a Run; only UNTRUSTED does.
    private fun ok(content: List<ContentBlock>) =
        ToolCallResult("", ToolOutcome.Ok, content, TrustLevel.PROJECT)

    private fun err(op: String, msg: String) =
        ToolCallResult(
            "", ToolOutcome.Failed(dev.aidos.kernel.AidosError(
                code = "git.error", errorClass = ErrorClass.INTERNAL, message = "$op: $msg"
            )),
            listOf(ContentBlock.Text("error: $msg")), TrustLevel.TRUSTED,
        )

    private fun err(op: String, t: Throwable) = err(op, t.message ?: t::class.simpleName ?: "unknown")
}

/**
 * RFC-0004's `GitCommit` event, matching the RFC's own worked example shape
 * (`topic: "git:master"`, `payload: {commit, author, message, files}`). Plain data, not tied to
 * any event-bus type — the caller decides how (or whether) to publish it.
 */
data class GitCommitEvent(
    val topic: String,
    val commitHash: String,
    val author: String,
    val message: String,
    val files: List<String>,
)
