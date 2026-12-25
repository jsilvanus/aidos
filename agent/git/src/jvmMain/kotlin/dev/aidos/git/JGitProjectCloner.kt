package dev.aidos.git

import dev.aidos.api.ProjectCloneAudit
import dev.aidos.api.ProjectCloneProgress
import dev.aidos.api.ProjectCloneResult
import dev.aidos.api.ProjectCloner
import dev.aidos.http.EgressSecurityPolicy
import dev.aidos.http.EgressValidationResult
import dev.aidos.kernel.CapabilityScope
import dev.aidos.kernel.RedirectPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.ProgressMonitor
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import org.eclipse.jgit.transport.TransportHttp
import java.io.File
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Secure, atomic implementation of project cloning for runtime hosts (RFC-0010, RFC-0032).
 *
 * The destination exists only after JGit has completed the clone. A coroutine cancellation or
 * failed clone removes the temporary sibling directory and never exposes a partial project.
 */
class JGitProjectCloner(
    private val credentials: GitCredentialSource? = null,
    private val policy: EgressSecurityPolicy = EgressSecurityPolicy(),
    private val httpsOnly: Boolean = true,
    private val allowPrivateAddresses: Boolean = false,
    private val now: () -> Instant = Instant::now,
    private val networkTimeoutSeconds: Int = NETWORK_TIMEOUT_SECONDS,
) : ProjectCloner {
    private val unpublishedDestinations = ConcurrentHashMap.newKeySet<String>()

    override suspend fun discard(projectPath: String) {
        withContext(Dispatchers.IO) {
            val path = File(projectPath).canonicalFile.path
            if (unpublishedDestinations.remove(path)) File(path).deleteRecursively()
        }
    }

    override suspend fun accept(projectPath: String) {
        unpublishedDestinations.remove(File(projectPath).canonicalFile.path)
    }

    override suspend fun clone(
        remoteUrl: String,
        managedRoot: String,
        slug: String,
        onProgress: (ProjectCloneProgress) -> Unit,
    ): ProjectCloneResult = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        val target = File(managedRoot, slug).canonicalFile
        val root = File(managedRoot).canonicalFile
        if (target.parentFile != root || slug.isBlank()) {
            return@withContext ProjectCloneResult.Error(
                "project.invalid_slug",
                "Project clone destination is invalid",
            )
        }
        if (target.exists()) {
            return@withContext ProjectCloneResult.Error(
                "project.destination_exists",
                "A project already exists at the selected destination",
            )
        }

        val uri = parseRemote(remoteUrl)
            ?: return@withContext ProjectCloneResult.Error(
                "project.clone_url_invalid",
                "Repository URL is invalid",
            )
        if (uri.rawUserInfo != null) {
            return@withContext ProjectCloneResult.Error(
                "project.clone_url_invalid",
                "Credentials in repository URLs are not allowed",
            )
        }
        val expectedScheme = uri.scheme?.lowercase()
        if (expectedScheme != "https" && !(expectedScheme == "http" && !httpsOnly)) {
            return@withContext ProjectCloneResult.Error(
                "project.clone_scheme_unsupported",
                "Only HTTPS repository URLs are supported",
            )
        }
        val host = uri.host?.lowercase()
            ?: return@withContext ProjectCloneResult.Error(
                "project.clone_url_invalid",
                "Repository URL must contain a host",
            )
        val port = if (uri.port >= 0) uri.port else if (expectedScheme == "https") 443 else 80
        val scope = CapabilityScope.Network(
            allowedHosts = listOf(host),
            allowedPorts = listOf(port),
            allowPrivateAddresses = allowPrivateAddresses,
            followRedirects = RedirectPolicy.NONE,
        )
        val validation = policy.validateDestination(
            remoteUrl,
            scope,
        )
        if (validation is EgressValidationResult.Denied) {
            return@withContext ProjectCloneResult.Error(
                "project.clone_destination_denied",
                "Repository destination is not permitted",
            )
        }
        validation as EgressValidationResult.Allowed

        check(root.isDirectory || root.mkdirs()) { "Managed project root is unavailable" }
        val temporary = target.resolveSibling(".${target.name}.${UUID.randomUUID()}.cloning")
        var published = false
        val credential = credentials?.credentialFor(remoteUrl)
        var connectionFactory: ValidatingHttpConnectionFactory? = null
        var cancellationWatcher: Thread? = null
        var stopWatching: AtomicBoolean? = null
        try {
            val job = currentCoroutineContext()[Job]
            val factory = ValidatingHttpConnectionFactory(policy, scope, httpsOnly)
            connectionFactory = factory
            val stop = AtomicBoolean(false)
            stopWatching = stop
            cancellationWatcher = Thread {
                try {
                    while (!stop.get() && job?.isActive != false) {
                        Thread.sleep(CANCELLATION_POLL_MILLIS)
                    }
                    if (job?.isActive == false) factory.cancel()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }.apply {
                name = "aidos-clone-cancellation"
                isDaemon = true
                start()
            }
            val clone = Git.cloneRepository()
                .setURI(remoteUrl)
                .setDirectory(temporary)
                .setTimeout(networkTimeoutSeconds)
                .setProgressMonitor(CoroutineProgressMonitor(job, onProgress))
                .setTransportConfigCallback { transport ->
                    if (transport is TransportHttp) {
                        transport.setHttpConnectionFactory(factory)
                    }
                }
            if (credential != null) {
                clone.setCredentialsProvider(
                    UsernamePasswordCredentialsProvider(
                        credential.username,
                        String(credential.secret),
                    ),
                )
            }
            runInterruptible { clone.call().use { } }
            currentCoroutineContext().ensureActive()
            try {
                Files.move(
                    temporary.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                throw IllegalStateException("Atomic project publication is not supported")
            }
            published = true
            unpublishedDestinations += target.path
            val addressClass = validation.addressClass
            ProjectCloneResult.Success(
                projectPath = target.path,
                audit = ProjectCloneAudit(
                    id = UUID.randomUUID().toString(),
                    capabilityId = "git:clone",
                    destinationHost = host,
                    addressClass = addressClass.name,
                    requestBytes = 0,
                    responseBytes = 0,
                    payloadHash = EgressSecurityPolicy.sha256Hex(ByteArray(0)),
                    durationMs = System.currentTimeMillis() - startedAt,
                    outcome = "SUCCESS",
                    occurredAt = now().toString(),
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            ProjectCloneResult.Error(
                "project.clone_failed",
                "Repository clone failed; check the address and access configuration",
            )
        } finally {
            stopWatching?.set(true)
            cancellationWatcher?.interrupt()
            connectionFactory?.cancel()
            credential?.secret?.fill('\u0000')
            if (!published && temporary.exists()) temporary.deleteRecursively()
        }
    }

    private fun parseRemote(remoteUrl: String): URI? = try {
        URI.create(remoteUrl)
    } catch (_: IllegalArgumentException) {
        null
    }

    companion object {
        private const val NETWORK_TIMEOUT_SECONDS = 15
        private const val CANCELLATION_POLL_MILLIS = 10L
    }
}

private class CoroutineProgressMonitor(
    private val job: Job?,
    private val onProgress: (ProjectCloneProgress) -> Unit,
) : ProgressMonitor {
    private var task = ""
    private var total = ProgressMonitor.UNKNOWN
    private var completed = 0

    override fun start(totalTasks: Int) = Unit

    override fun beginTask(title: String, totalWork: Int) {
        task = title
        total = totalWork
        completed = 0
        onProgress(ProjectCloneProgress(task, completed, total))
    }

    override fun update(completed: Int) {
        this.completed += completed
        onProgress(ProjectCloneProgress(task, this.completed, total))
    }

    override fun endTask() {
        val finalTotal = if (total == ProgressMonitor.UNKNOWN) completed else total
        onProgress(ProjectCloneProgress(task, finalTotal, finalTotal))
    }

    override fun isCancelled(): Boolean = job?.isActive == false

    override fun showDuration(enabled: Boolean) = Unit
}
