package dev.aidos.git

import com.sun.net.httpserver.HttpServer
import dev.aidos.api.ProjectCloneProgress
import dev.aidos.api.ProjectCloneResult
import dev.aidos.http.EgressSecurityPolicy
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import org.eclipse.jgit.api.Git
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class JGitProjectClonerTest {
    @Test
    fun `clones over local HTTP and reports progress`() = runTest(timeout = 30.seconds) {
        withDumbHttpRepository { remoteUrl ->
            val projects = Files.createTempDirectory("aidos-projects")
            val progress = mutableListOf<ProjectCloneProgress>()
            val result = JGitProjectCloner(
                policy = loopbackPolicy(),
                httpsOnly = false,
                allowPrivateAddresses = true,
            ).clone(remoteUrl, projects.toString(), "demo") { progress += it }

            val success = assertIs<ProjectCloneResult.Success>(result)
            val repository = Path.of(success.projectPath)
            assertTrue(repository.resolve(".git").exists())
            assertTrue(repository.resolve("README.md").exists())
            assertTrue(progress.isNotEmpty())
            assertTrue(success.audit.destinationHost in setOf("localhost", "127.0.0.1"))
            assertFalse(projects.toFile().listFiles().orEmpty().any { it.name.startsWith(".demo.") })
        }
    }

    @Test
    fun `private address is refused by the production policy`() = runTest {
        val projects = Files.createTempDirectory("aidos-projects")
        val result = JGitProjectCloner(policy = loopbackPolicy()).clone(
            "https://127.0.0.1/private.git",
            projects.toString(),
            "private",
        )

        assertIs<ProjectCloneResult.Error>(result)
        assertFalse(projects.resolve("private").exists())
        assertTrue(projects.toFile().listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `unsupported schemes and URL credentials are refused`() = runTest {
        val projects = Files.createTempDirectory("aidos-projects")
        val cloner = JGitProjectCloner(policy = loopbackPolicy())

        val file = cloner.clone("file:///tmp/repository", projects.toString(), "file")
        val ssh = cloner.clone("ssh://git.example/repository", projects.toString(), "ssh")
        val embedded = cloner.clone(
            "https://user:secret@git.example/repository",
            projects.toString(),
            "embedded",
        )

        assertIs<ProjectCloneResult.Error>(file)
        assertIs<ProjectCloneResult.Error>(ssh)
        assertIs<ProjectCloneResult.Error>(embedded)
        assertTrue(projects.toFile().listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `cancelling clone leaves no destination or temporary sibling`() = runTest(timeout = 30.seconds) {
        withDumbHttpRepository { remoteUrl ->
            val projects = Files.createTempDirectory("aidos-projects")
            lateinit var cloneJob: Job
            cloneJob = launch {
                JGitProjectCloner(
                    policy = loopbackPolicy(),
                    httpsOnly = false,
                    allowPrivateAddresses = true,
                ).clone(remoteUrl, projects.toString(), "cancelled") {
                    cloneJob.cancel()
                }
            }

            cloneJob.join()

            assertFalse(projects.resolve("cancelled").exists())
            assertFalse(projects.toFile().listFiles().orEmpty().any { it.name.contains("cancelled") })
        }
    }

    @Test
    fun `cancelling a blocked read is bounded by the configured transport timeout`() = runTest(timeout = 15.seconds) {
        val requestStarted = Channel<Unit>(1)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            exchange.sendResponseHeaders(200, 1_000_000)
            exchange.responseBody.flush()
            requestStarted.trySend(Unit)
            Thread.sleep(10_000)
            exchange.close()
        }
        server.executor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "aidos-blocking-http").apply { isDaemon = true }
        }
        server.start()
        val projects = Files.createTempDirectory("aidos-projects")
        try {
            val cloneJob = launch {
                JGitProjectCloner(
                    policy = loopbackPolicy(),
                    httpsOnly = false,
                    allowPrivateAddresses = true,
                    networkTimeoutSeconds = 1,
                ).clone(
                    "http://127.0.0.1:${server.address.port}/repository.git",
                    projects.toString(),
                    "blocked",
                )
            }
            requestStarted.receive()
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(2.seconds) { cloneJob.cancelAndJoin() }
            }

            assertTrue(projects.toFile().listFiles().orEmpty().isEmpty())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `connection revalidates DNS before JGit dials`() {
        var lookups = 0
        val policy = EgressSecurityPolicy {
            if (lookups++ == 0) {
                arrayOf(InetAddress.getByName("93.184.216.34"))
            } else {
                arrayOf(InetAddress.getLoopbackAddress())
            }
        }
        val projects = Files.createTempDirectory("aidos-projects")

        val result = kotlinx.coroutines.runBlocking {
            JGitProjectCloner(policy = policy).clone(
                "https://repository.example/repository.git",
                projects.toString(),
                "rebound",
            )
        }

        assertIs<ProjectCloneResult.Error>(result)
        assertTrue(lookups >= 2)
        assertTrue(projects.toFile().listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `credential is wiped and never appears in config or failure message`() = runTest {
        withDumbHttpRepository { remoteUrl ->
            val projects = Files.createTempDirectory("aidos-projects")
            val secret = "credential-that-must-not-leak".toCharArray()
            val result = JGitProjectCloner(
                credentials = GitCredentialSource {
                    GitCredential("x-access-token", secret)
                },
                policy = loopbackPolicy(),
                httpsOnly = false,
                allowPrivateAddresses = true,
            ).clone(remoteUrl, projects.toString(), "credentialed")

            val success = assertIs<ProjectCloneResult.Success>(result)
            assertTrue(secret.all { it == '\u0000' })
            val config = Git.open(Path.of(success.projectPath).toFile()).use {
                it.repository.config.getString("remote", "origin", "url")
            }
            assertNotNull(config)
            assertFalse(config.contains("credential-that-must-not-leak"))
        }

        val secret = "failed-secret".toCharArray()
        val projects = Files.createTempDirectory("aidos-projects")
        val failure = JGitProjectCloner(
            credentials = GitCredentialSource { GitCredential("token", secret) },
            policy = loopbackPolicy(),
            httpsOnly = false,
            allowPrivateAddresses = true,
        ).clone("http://127.0.0.1:1/missing.git", projects.toString(), "failed")

        val error = assertIs<ProjectCloneResult.Error>(failure)
        assertFalse(error.message.contains("failed-secret"))
        assertTrue(secret.all { it == '\u0000' })
        assertTrue(projects.toFile().listFiles().orEmpty().isEmpty())
    }

    private fun loopbackPolicy() = EgressSecurityPolicy {
        arrayOf(InetAddress.getLoopbackAddress())
    }

    private suspend fun withDumbHttpRepository(test: suspend (String) -> Unit) {
        val work = Files.createTempDirectory("aidos-clone-work").toFile()
        val bare = Files.createTempDirectory("aidos-clone-remote")
        Git.init().setDirectory(work).call().use { git ->
            work.resolve("README.md").writeText("clone me\n")
            git.add().addFilepattern(".").call()
            git.commit()
                .setAuthor("Aidos Test", "test@aidos.dev")
                .setCommitter("Aidos Test", "test@aidos.dev")
                .setMessage("initial")
                .call()
        }
        Git.cloneRepository()
            .setURI(work.toURI().toString())
            .setDirectory(bare.toFile())
            .setBare(true)
            .call()
            .use { }
        writeDumbHttpMetadata(bare)

        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            val relative = exchange.requestURI.path.removePrefix("/").ifBlank { "HEAD" }
            val requested = bare.resolve(relative).normalize()
            if (!requested.startsWith(bare) || !Files.isRegularFile(requested)) {
                exchange.sendResponseHeaders(404, -1)
                exchange.close()
                return@createContext
            }
            Thread.sleep(5)
            val bytes = Files.readAllBytes(requested)
            exchange.responseHeaders.add("Content-Type", "application/octet-stream")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.executor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "aidos-dumb-http").apply { isDaemon = true }
        }
        server.start()
        try {
            test("http://127.0.0.1:${server.address.port}/")
        } finally {
            server.stop(0)
        }
    }

    private fun writeDumbHttpMetadata(bare: Path) {
        Git.open(bare.toFile()).use { git ->
            val refs = git.repository.refDatabase.refs
                .filterNot { it.isSymbolic }
                .joinToString(separator = "") { "${it.objectId.name}\t${it.name}\n" }
            Files.createDirectories(bare.resolve("info"))
            Files.writeString(bare.resolve("info/refs"), refs)
        }
        val objectInfo = bare.resolve("objects/info")
        Files.createDirectories(objectInfo)
        val packs = Files.list(bare.resolve("objects/pack")).use { stream ->
            stream
                .filter { it.fileName.toString().endsWith(".pack") }
                .map { "P ${it.fileName}\n" }
                .toList()
                .joinToString(separator = "")
        }
        Files.writeString(objectInfo.resolve("packs"), packs)
    }
}
