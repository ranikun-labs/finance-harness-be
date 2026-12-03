package labs.ranikun.finance.generalanalysis.web

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

/** Synthetic-only HTTP state machine: does not modify or invoke Finance's production API. */
class SyntheticCancelHttpTests {
    @Test
    fun `explicit cancellation prevents late publication and duplicate is stable`() {
        val id = "synthetic-analysis-1"
        val admitted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val providerAdmissions = AtomicInteger()
        val publications = AtomicInteger()
        val terminals = AtomicInteger()
        val executor = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val lock = Any()
        var status = "PENDING"
        var output: String? = null
        fun body(): String = synchronized(lock) {
            """{"analysisId":"$id","status":"$status","output":${if (output == null) "null" else "\"synthetic\""}}"""
        }
        fun reply(exchange: HttpExchange, code: Int, payload: String) {
            val bytes = payload.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.executor = executor
        server.createContext("/synthetic/analyses/$id") { exchange ->
            when (exchange.requestURI.path.removePrefix("/synthetic/analyses/$id")) {
                "/run" -> if (exchange.requestMethod == "POST") {
                    providerAdmissions.incrementAndGet()
                    admitted.countDown()
                    if (release.await(5, TimeUnit.SECONDS)) {
                        synchronized(lock) {
                            if (status == "PENDING") {
                                status = "COMPLETED"
                                output = "synthetic"
                                publications.incrementAndGet()
                                terminals.incrementAndGet()
                            }
                        }
                        reply(exchange, 200, body())
                    } else reply(exchange, 503, "{}")
                } else reply(exchange, 405, "{}")
                "/cancel" -> if (exchange.requestMethod == "POST") {
                    synchronized(lock) {
                        if (status == "PENDING") { status = "CANCELLED"; terminals.incrementAndGet() }
                    }
                    reply(exchange, 200, body())
                } else reply(exchange, 405, "{}")
                "" -> if (exchange.requestMethod == "GET") reply(exchange, 200, body()) else reply(exchange, 405, "{}")
                else -> reply(exchange, 404, "{}")
            }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}/synthetic/analyses/$id"
            val client = HttpClient.newHttpClient()
            fun request(path: String, post: Boolean) = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(10))
                .method(if (post) "POST" else "GET", HttpRequest.BodyPublishers.noBody()).build()
            val pending = client.sendAsync(request("/run", true), HttpResponse.BodyHandlers.ofString())
            assertThat(admitted.await(5, TimeUnit.SECONDS)).isTrue()
            val json = JsonMapper.builder().build()
            fun assertCancelled(response: HttpResponse<String>) {
                assertThat(response.statusCode()).isEqualTo(200)
                val parsed = json.readTree(response.body())
                assertThat(parsed.path("analysisId").stringValue()).isEqualTo(id)
                assertThat(parsed.path("status").stringValue()).isEqualTo("CANCELLED")
                assertThat(parsed.path("output").isNull).isTrue()
            }
            assertCancelled(client.send(request("/cancel", true), HttpResponse.BodyHandlers.ofString()))
            assertCancelled(client.send(request("/cancel", true), HttpResponse.BodyHandlers.ofString()))
            assertCancelled(client.send(request("", false), HttpResponse.BodyHandlers.ofString()))
            release.countDown()
            assertCancelled(pending.get(5, TimeUnit.SECONDS))
            assertCancelled(client.send(request("", false), HttpResponse.BodyHandlers.ofString()))
            assertThat(providerAdmissions.get()).isEqualTo(1)
            assertThat(terminals.get()).isEqualTo(1)
            assertThat(publications.get()).isZero()
        } finally {
            release.countDown()
            server.stop(0)
            executor.shutdownNow()
        }
    }
    @Test
    fun completionWinsAndLaterCancellationKeepsCompletedResult() {
        val lock = Any()
        var status = "PENDING"
        var output: String? = null
        val terminals = AtomicInteger()
        val publications = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/synthetic/analyses/synthetic-analysis-2") { exchange ->
            val suffix = exchange.requestURI.path.removePrefix("/synthetic/analyses/synthetic-analysis-2")
            val payload = synchronized(lock) {
                if (exchange.requestMethod == "POST" && suffix == "/run" && status == "PENDING") {
                    status = "COMPLETED"; output = "synthetic"; terminals.incrementAndGet(); publications.incrementAndGet()
                } else if (exchange.requestMethod == "POST" && suffix == "/cancel" && status == "PENDING") {
                    status = "CANCELLED"; terminals.incrementAndGet()
                }
                """{"analysisId":"synthetic-analysis-2","status":"$status","output":${if (output == null) "null" else "\"synthetic\""}}"""
            }
            val bytes = payload.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}/synthetic/analyses/synthetic-analysis-2"
            val client = HttpClient.newHttpClient()
            val json = JsonMapper.builder().build()
            fun call(path: String, post: Boolean) {
                val request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(5))
                    .method(if (post) "POST" else "GET", HttpRequest.BodyPublishers.noBody()).build()
                val response = client.send(request, HttpResponse.BodyHandlers.ofString())
                assertThat(response.statusCode()).isEqualTo(200)
                val body = json.readTree(response.body())
                assertThat(body.path("analysisId").stringValue()).isEqualTo("synthetic-analysis-2")
                assertThat(body.path("status").stringValue()).isEqualTo("COMPLETED")
                assertThat(body.path("output").stringValue()).isEqualTo("synthetic")
            }
            call("/run", true)
            call("/cancel", true)
            call("/cancel", true)
            call("", false)
            assertThat(terminals.get()).isEqualTo(1)
            assertThat(publications.get()).isEqualTo(1)
        } finally { server.stop(0) }
    }

}
