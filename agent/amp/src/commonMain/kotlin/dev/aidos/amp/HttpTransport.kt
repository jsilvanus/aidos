package dev.aidos.amp

/**
 * Functional interface for HTTP transport to enable seamless unit testing without live sockets.
 */
fun interface HttpTransport {
    suspend fun postJson(url: String, headers: Map<String, String>, bodyJson: String): String
}
