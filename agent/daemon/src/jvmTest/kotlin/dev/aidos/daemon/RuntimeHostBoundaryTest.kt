package dev.aidos.daemon

import java.io.File
import dev.aidos.mcp.core.McpTransport
import dev.aidos.kernel.PlatformProfile
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RuntimeHostBoundaryTest {
    private val agentDir: File = locateAgentDir()

    @Test
    fun `runtime host is registered and Android consumes it`() {
        assertTrue(File(agentDir, "runtime-host/build.gradle.kts").isFile)
        assertTrue(
            File(agentDir, "settings.gradle.kts").readText().contains("""include(":runtime-host")"""),
        )
        val androidBuild = File(agentDir, "androidapp/build.gradle.kts").readText()
        assertTrue(
            androidBuild.substringAfter("val androidMain by getting")
                .contains("""implementation(project(":runtime-host"))"""),
        )
    }

    @Test
    fun `runtime host contains no forbidden host APIs`() {
        val runtimeHost = File(agentDir, "runtime-host")
        val files = runtimeHost.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "kts") }
            .toList()
        val forbidden = listOf(
            "ProcessHandle",
            "java.net.http",
            "UnixDomainSocketAddress",
            "StandardProtocolFamily.UNIX",
            "JdbcSqliteDriver",
            "sqlite-driver",
            "System.getProperty(\"user.home\")",
        )
        val violations = files.flatMap { file ->
            val content = file.readText()
            forbidden.filter(content::contains).map { "$it in ${file.relativeTo(runtimeHost)}" }
        }
        assertTrue(violations.isEmpty(), violations.joinToString("\n"))
    }

    @Test
    fun `MOBILE composition excludes shell and stdio MCP descriptors`() {
        assertFalse(supportsShell(PlatformProfile.MOBILE))
        assertFalse(
            supportsMcpTransport(
                PlatformProfile.MOBILE,
                McpTransport.Stdio("stdio-mcp", emptyList()),
            ),
        )
        assertTrue(
            supportsMcpTransport(
                PlatformProfile.MOBILE,
                McpTransport.Http("https://example.com/mcp"),
            ),
        )
    }

    private fun locateAgentDir(): File {
        var dir: File? = File(System.getProperty("user.dir")).canonicalFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() && File(dir, "daemon").exists()) return dir
            val candidate = File(dir, "agent")
            if (File(candidate, "settings.gradle.kts").exists()) return candidate
            dir = dir.parentFile
        }
        error("Could not locate agent directory")
    }
}
