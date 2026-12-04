package com.retrofm.android.telemetry

import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamTracesTest {
    private val exporter = InMemorySpanExporter.create()
    private val provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()
    private var clock = 0L
    private val traces = OtelStreamTraces(provider.get("test"), now = { clock }, maxEpisodeMs = 10_000)

    private fun spans(): List<SpanData> = exporter.finishedSpanItems
    private fun SpanData.str(k: String) = attributes.asMap().entries.firstOrNull { it.key.key == k }?.value as String?
    private fun SpanData.num(k: String) = attributes.asMap().entries.firstOrNull { it.key.key == k }?.value as Long?

    @Test
    fun `loads are children of one episode, which a player error ends as an error`() {
        traces.loadStarted(1, "stream.rcs.revma.com", 0)
        traces.loadEnded(1, LoadEnd("completed", "n02-eu.rcs.revma.com", 200, bytes = 900_000, loadMs = 75_000))
        traces.loadStarted(2, "stream.rcs.revma.com", 1)
        traces.loadEnded(2, LoadEnd("error", "n02-eu.rcs.revma.com", 403, bytes = 0, loadMs = 90, errorType = "InvalidResponseCodeException", ioPhase = "OPEN"))
        traces.playerError("ERROR_CODE_IO_BAD_HTTP_STATUS", 403, 2, remote = false)

        val episode = spans().single { it.name == "stream.episode" }
        val loads = spans().filter { it.name == "stream.load" }
        assertEquals(2, loads.size)
        assertTrue(loads.all { it.traceId == episode.traceId && it.parentSpanId == episode.spanId })
        assertEquals(StatusCode.ERROR, episode.status.statusCode)
        assertEquals("player_error", episode.str("stream.episode_end"))
        assertEquals(2L, episode.num("stream.episode_loads"))
        val failed = loads.single { it.str("stream.outcome") == "error" }
        assertEquals(StatusCode.ERROR, failed.status.statusCode)
        assertEquals("n02-eu.rcs.revma.com", failed.str("stream.resolved_host"))
        assertEquals("OPEN", failed.str("stream.io_phase"))
        assertEquals(1L, failed.num("stream.retry"))
        val ok = loads.single { it.str("stream.outcome") == "completed" }
        assertEquals(StatusCode.UNSET, ok.status.statusCode)
        assertEquals(900_000L, ok.num("stream.bytes"))

        // The next load opens a NEW trace.
        traces.loadStarted(3, "stream.rcs.revma.com", 0)
        traces.loadEnded(3, LoadEnd("canceled", null, null, 0, 10))
        val second = spans().filter { it.name == "stream.episode" }
        assertEquals(2, second.size)
        assertFalse(second[0].traceId == second[1].traceId)
        assertEquals("canceled", second[1].str("stream.episode_end"))
    }

    @Test
    fun `a player error says which route it came from`() {
        traces.playerError("ERROR_CODE_REMOTE_ERROR", null, 0, remote = true)
        traces.loadStarted(1, "h", 0)
        traces.loadEnded(1, LoadEnd("error", "h", 403, 0, 10))
        traces.playerError("ERROR_CODE_IO_BAD_HTTP_STATUS", 403, 0, remote = false)
        val eps = spans().filter { it.name == "stream.episode" }
        assertEquals("remote", eps[0].str("stream.route"))
        assertEquals(0L, eps[0].num("stream.episode_loads"))
        assertEquals("local", eps[1].str("stream.route"))
    }

    @Test
    fun `an episode past its age is closed at the next load start`() {
        traces.loadStarted(1, "h", 0)
        traces.loadEnded(1, LoadEnd("completed", "h", 200, 1, 1))
        clock = 20_000
        traces.loadStarted(2, "h", 0)
        val closed = spans().single { it.name == "stream.episode" }
        assertEquals("max_age", closed.str("stream.episode_end"))
    }

    @Test
    fun `a player error with no episode open starts a fresh one, not the last one's count`() {
        traces.loadStarted(1, "h", 0)
        traces.loadEnded(1, LoadEnd("canceled", "h", null, 0, 5))
        traces.playerError("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED", null, 3, remote = false)
        val errored = spans().filter { it.name == "stream.episode" }.single { it.str("stream.episode_end") == "player_error" }
        assertEquals(0L, errored.num("stream.episode_loads"))
    }

    @Test
    fun `the fatal load error stays in its episode, which the player error then ends`() {
        // What Media3 sends when a bot guard answers 200 with HTML: one load error the player
        // will not retry (wasCanceled true), then onPlayerError.
        traces.loadStarted(1, "stream.rcs.revma.com", 0)
        traces.loadEnded(1, LoadEnd("error", "n02-eu.rcs.revma.com", null, 900, 300, errorType = "UnrecognizedInputFormatException", fatal = true))
        traces.playerError("ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED", null, 0, remote = false)
        val episodes = spans().filter { it.name == "stream.episode" }
        assertEquals("one episode, not a canceled one plus an empty one", 1, episodes.size)
        val ep = episodes.single()
        assertEquals("player_error", ep.str("stream.episode_end"))
        assertEquals(1L, ep.num("stream.episode_loads"))
        val load = spans().single { it.name == "stream.load" }
        assertEquals(ep.traceId, load.traceId)
        assertEquals(StatusCode.ERROR, load.status.statusCode)
        assertEquals(true, load.attributes.asMap().entries.first { it.key.key == "stream.fatal" }.value)
    }

    @Test
    fun `a request with no host says why the host is unknown`() {
        traces.loadStarted(1, null, 0)
        traces.loadEnded(1, LoadEnd("canceled", null, null, 0, 5))
        val load = spans().single { it.name == "stream.load" }
        assertTrue(load.str("stream.requested_host")!!.startsWith("unknown, because"))
    }

    @Test
    fun `a start for a task still open supersedes it rather than leaking it`() {
        traces.loadStarted(1, "h", 0)
        traces.loadStarted(1, "h", 1)
        assertEquals("superseded", spans().single { it.name == "stream.load" }.str("stream.outcome"))
    }

    @Test
    fun `a load opened if a host answered, unless it failed opening or carried no bytes`() {
        assertFalse(loadOpened("OPEN", 0, null))
        // A refusal with a status: the connection that answered is the URI (StreamLoadTracerTest).
        assertTrue(loadOpened("OPEN", 0, 403))
        assertTrue(loadOpened("READ", 0, null))
        assertTrue(loadOpened("CLOSE", 12, null))
        // The bot-guard case: an HTML 200 opened, then the parser refused it (no HTTP phase).
        assertTrue(loadOpened(null, 900, null))
        // Canceled while still inside open(): nothing read, the URI is still the pre-redirect one.
        assertFalse(loadOpened(null, 0, null))
    }

    @Test
    fun `the edge host is only claimed for a load that opened`() {
        assertEquals("n02-eu.rcs.revma.com", resolvedHostOf(opened = true, uriHost = "n02-eu.rcs.revma.com"))
        // On an OPEN failure Media3's URI is still the pre-redirect one; never report it as the edge.
        assertEquals(UNKNOWN_EDGE, resolvedHostOf(opened = false, uriHost = "stream.rcs.revma.com"))
        assertTrue(resolvedHostOf(opened = true, uriHost = null).startsWith("unknown, because"))
    }

    @Test
    fun `headers keep a fixed set, never a token, and say presence for request ids`() {
        val raw: Map<String?, List<String>> = mapOf(
            null to listOf("HTTP/1.1 403 Forbidden"),
            "Server" to listOf("cloudflare"),
            "Content-Type" to listOf("text/html; charset=UTF-8"),
            "CF-RAY" to listOf("8f1e2d3c4b5a6978-ARN"),
            "Location" to listOf("https://n02-eu.rcs.revma.com/25knctp5vepwv?rj-ttl=5&rj-tok=SECRET"),
            "Set-Cookie" to listOf("__cf_bm=SECRET"),
            "Retry-After" to listOf("x".repeat(200)),
        )
        val h = selectHeaders(raw)
        assertEquals("cloudflare", h["server"])
        assertEquals("text/html; charset=UTF-8", h["content-type"])
        assertEquals("present", h["cf-ray"])
        assertEquals("n02-eu.rcs.revma.com", h["location_host"])
        assertNull(h["set-cookie"])
        assertEquals(80, h.getValue("retry-after").length)
        assertFalse(h.values.any { "SECRET" in it || "rj-" in it })
        assertEquals(
            "userinfo is skipped, never taken for the host",
            "edge.example",
            selectHeaders(mapOf("Location" to listOf("https://user:SECRET@edge.example/x")))["location_host"],
        )
    }
}
