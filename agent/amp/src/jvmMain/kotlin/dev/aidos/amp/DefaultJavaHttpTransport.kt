package dev.aidos.amp

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Desktop/headless JVM HTTP implementation; hosts inject it into common runtime code. */
class DefaultJavaHttpTransport(
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build(),
    private val requestTimeoutSeconds: Long = 45,
) : HttpTransport {
    override suspend fun postJson(url: String, headers: Map<String, String>, bodyJson: String): String =
        withContext(Dispatchers.IO) {
            val reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(bodyJson))
                .timeout(Duration.ofSeconds(requestTimeoutSeconds))

            headers.forEach { (key, value) -> reqBuilder.header(key, value) }

            val response = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString())
            check(response.statusCode() in 200..299) {
                "HTTP ${response.statusCode()}: ${response.body()}"
            }
            response.body()
        }
}
