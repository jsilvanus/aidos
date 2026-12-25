package dev.aidos.api

import dev.aidos.storage.AidosStorage
import dev.aidos.storage.DesktopPaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RealRuntimeClientCloneTest {
    @Test
    fun `project database is opened and audit recorded only after clone succeeds`() = runTest {
        val home = Files.createTempDirectory("aidos-clone-runtime").toFile()
        var dbOpened = 0
        var cloneCalledWithDbOpen = false
        var auditedProject: String? = null
        val audit = ProjectCloneAudit(
            id = "egress-1",
            capabilityId = "git:clone",
            destinationHost = "git.example",
            addressClass = "PUBLIC",
            requestBytes = 0,
            responseBytes = 10,
            payloadHash = "hash",
            durationMs = 5,
            outcome = "SUCCESS",
            occurredAt = "2026-12-25T00:00:00Z",
        )
        val client = RealRuntimeClient().apply {
            userDriver = AidosStorage.openUser(
                DesktopPaths.userDb(home.path),
                "test",
                { "2026-12-25T00:00:00Z" },
            ).driver
            runtimeManagedProjectsRoot = "$home/projects"
            projectDbFactory = { root ->
                dbOpened += 1
                AidosStorage.openProject(
                    DesktopPaths.stateDb(root),
                    "test",
                ) { "2026-12-25T00:00:00Z" }.driver
            }
            projectCloner = ProjectCloner { _, _, slug, progress ->
                cloneCalledWithDbOpen = dbOpened != 0
                progress(ProjectCloneProgress("Receiving objects", 1, 2))
                ProjectCloneResult.Success("$home/projects/$slug", audit)
            }
            onProjectClone = { _, projectId, record ->
                assertEquals(audit, record)
                auditedProject = projectId
            }
        }

        val result = client.projects.create(
            CreateProjectRequest(
                name = "Demo",
                description = "clone",
                location = ProjectLocation.CloneOf("https://git.example/demo.git", "demo"),
            ),
        )

        assertIs<ProjectResult.Success>(result)
        assertEquals(false, cloneCalledWithDbOpen)
        assertEquals(1, dbOpened)
        assertEquals(result.project.id, auditedProject)
    }

    @Test
    fun `clone failure creates no project database or registry entry`() = runTest {
        val home = Files.createTempDirectory("aidos-clone-runtime").toFile()
        var dbOpened = 0
        val client = RealRuntimeClient().apply {
            userDriver = AidosStorage.openUser(
                DesktopPaths.userDb(home.path),
                "test",
                { "2026-12-25T00:00:00Z" },
            ).driver
            runtimeManagedProjectsRoot = "$home/projects"
            projectDbFactory = {
                dbOpened += 1
                AidosStorage.openProject(
                    DesktopPaths.stateDb(it),
                    "test",
                ) { "2026-12-25T00:00:00Z" }.driver
            }
            projectCloner = ProjectCloner { _, _, _, _ ->
                ProjectCloneResult.Error("project.clone_failed", "Clone failed")
            }
        }

        val result = client.projects.create(
            CreateProjectRequest(
                "Demo",
                "clone",
                ProjectLocation.CloneOf("https://git.example/demo.git", "demo"),
            ),
        )

        assertIs<ProjectResult.Error>(result)
        assertEquals(0, dbOpened)
        assertTrue(client.projects.list().isEmpty())
    }

    @Test
    fun `clone cancellation propagates before persistence`() = runTest {
        var dbOpened = 0
        val client = RealRuntimeClient().apply {
            runtimeManagedProjectsRoot = Files.createTempDirectory("aidos-projects").toString()
            projectDbFactory = {
                dbOpened += 1
                error("database must not open")
            }
            projectCloner = ProjectCloner { _, _, _, _ ->
                throw CancellationException("cancelled")
            }
        }

        assertFailsWith<CancellationException> {
            client.projects.create(
                CreateProjectRequest(
                    "Demo",
                    "clone",
                    ProjectLocation.CloneOf("https://git.example/demo.git", "demo"),
                ),
            )
        }
        assertEquals(0, dbOpened)
    }

    @Test
    fun `published clone is discarded when project persistence fails`() = runTest {
        var discardedPath: String? = null
        val root = Files.createTempDirectory("aidos-projects")
        val client = RealRuntimeClient().apply {
            runtimeManagedProjectsRoot = root.toString()
            projectDbFactory = { throw IllegalStateException("database failure") }
            projectCloner = object : ProjectCloner {
                override suspend fun clone(
                    remoteUrl: String,
                    managedRoot: String,
                    slug: String,
                    onProgress: (ProjectCloneProgress) -> Unit,
                ) = ProjectCloneResult.Success(
                    "$managedRoot/$slug",
                    ProjectCloneAudit(
                        "egress-2",
                        "git:clone",
                        "git.example",
                        "PUBLIC",
                        0,
                        0,
                        "hash",
                        1,
                        "SUCCESS",
                        "2026-12-25T00:00:00Z",
                    ),
                )

                override suspend fun discard(projectPath: String) {
                    discardedPath = projectPath
                }
            }
        }

        assertFailsWith<IllegalStateException> {
            client.projects.create(
                CreateProjectRequest(
                    "Demo",
                    "clone",
                    ProjectLocation.CloneOf("https://git.example/demo.git", "demo"),
                ),
            )
        }
        assertEquals(root.resolve("demo").toString(), discardedPath)
        assertTrue(client.projects.list().isEmpty())
    }
}
