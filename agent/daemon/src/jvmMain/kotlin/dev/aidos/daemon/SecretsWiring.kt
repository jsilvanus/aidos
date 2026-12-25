package dev.aidos.daemon

import dev.aidos.vault.RedactionBoundary
import dev.aidos.vault.Redactor

/**
 * Where diagnostic log lines go (RFC-0035 boundary "Diagnostic logs"): through the redactor
 * first. The host installs its vault-seeded redactor at start-up; until then lines are still
 * pattern-redacted.
 */
object DaemonLog {
    @Volatile
    var redactor: Redactor = Redactor()

    fun err(line: String) = System.err.println(redactor.redact(line, RedactionBoundary.LOG))
}
