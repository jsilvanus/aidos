package dev.aidos.daemon

import dev.aidos.kernel.PlatformProfile
import dev.aidos.kernel.ToolDescriptor
import java.nio.file.Path

/**
 * Execution window policy provided by [PlatformAdapter] (RFC-0048, RFC-0009).
 */
data class ExecutionWindowPolicy(
    val maxMillis: Long? = null,
    val permitsLocalInference: Boolean = true,
)

/**
 * Host-injected platform boundary. Concrete desktop and Android adapters stay in their hosts.
 */
interface PlatformAdapter {
    val profile: PlatformProfile
    val userDataDir: Path
    val modelDir: Path
    fun networkAvailable(): Boolean = true
    fun sidecarAvailable(): Boolean = false
    fun availableTools(): List<ToolDescriptor> = emptyList()
    fun executionWindow(): ExecutionWindowPolicy = ExecutionWindowPolicy()
}
