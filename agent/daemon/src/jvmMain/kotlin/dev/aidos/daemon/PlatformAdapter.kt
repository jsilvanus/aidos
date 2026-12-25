package dev.aidos.daemon

import dev.aidos.kernel.PlatformProfile
import java.nio.file.Path

/**
 * JVM desktop / headless-server [PlatformAdapter] (RFC-0048, RFC-0049).
 *
 * Profile defaults to `AIDOS_PROFILE` environment variable when set (`DESKTOP`,
 * `HEADLESS_SERVER`, `MOBILE`), otherwise [PlatformProfile.DESKTOP].
 */
class DesktopPlatformAdapter(
    home: String = System.getProperty("user.home"),
    override val userDataDir: Path = Path.of(home, ".aidos"),
    override val modelDir: Path = Path.of(home, ".aidos", "models"),
    override val profile: PlatformProfile = detectProfile(),
    private val networkCheck: () -> Boolean = { true },
    private val sidecarCheck: () -> Boolean = { false },
    private val windowPolicy: ExecutionWindowPolicy = ExecutionWindowPolicy(),
) : PlatformAdapter {
    override fun networkAvailable(): Boolean = networkCheck()
    override fun sidecarAvailable(): Boolean = sidecarCheck()
    override fun executionWindow(): ExecutionWindowPolicy = windowPolicy

    companion object {
        fun detectProfile(env: (String) -> String? = System::getenv): PlatformProfile {
            val raw = env("AIDOS_PROFILE")?.trim()?.uppercase()
            return if (raw != null) {
                PlatformProfile.entries.firstOrNull { it.name == raw } ?: PlatformProfile.DESKTOP
            } else {
                PlatformProfile.DESKTOP
            }
        }
    }
}
