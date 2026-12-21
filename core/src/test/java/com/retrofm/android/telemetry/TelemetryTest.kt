package com.retrofm.android.telemetry

import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest
import io.opentelemetry.proto.logs.v1.LogRecord
import io.opentelemetry.sdk.resources.Resource
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import timber.log.Timber

/**
 * The whole pipeline — Timber tree, SDK, queues, marshalers, spool, HTTP — against a fake edge,
 * with the request bodies decoded as OTLP protobuf the way the edge would.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TelemetryTest {
    private lateinit var server: MockWebServer
    private val started = mutableListOf<Telemetry>()

    /** What the fake edge answers per path; tests change it mid-way. */
    @Volatile private var level = "WARN"
    @Volatile private var configStatus = 200
    @Volatile private var postStatus = 200
    private val logBodies: MutableList<ExportLogsServiceRequest> = Collections.synchronizedList(mutableListOf())
    private val metricBodies: MutableList<ExportMetricsServiceRequest> = Collections.synchronizedList(mutableListOf())
    private val traceBodies: MutableList<ExportTraceServiceRequest> = Collections.synchronizedList(mutableListOf())
    private val paths: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Before
    fun setUp() {
        org.robolectric.shadows.ShadowLog.stream = System.out
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path.also { paths += it.orEmpty() }) {
                "/v1/config" -> MockResponse().setResponseCode(configStatus)
                    .setBody("""{"source":"retro-fm","level":"$level","flush_interval_s":30}""")
                "/v1/logs", "/retro-fm/v1/logs" -> MockResponse().setResponseCode(postStatus).also {
                    if (postStatus == 200) logBodies += ExportLogsServiceRequest.parseFrom(gunzip(request))
                }
                "/v1/metrics", "/retro-fm/v1/metrics" -> MockResponse().setResponseCode(postStatus).also {
                    if (postStatus == 200) metricBodies += ExportMetricsServiceRequest.parseFrom(gunzip(request))
                }
                "/v1/traces" -> MockResponse().setResponseCode(postStatus).also {
                    if (postStatus == 200) traceBodies += ExportTraceServiceRequest.parseFrom(gunzip(request))
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        started.forEach { it.shutdown() }
        server.shutdown()
    }

    private fun gunzip(request: RecordedRequest) = GZIPInputStream(request.body.inputStream()).readBytes()

    private fun settings(
        url: String = server.url("/").toString(),
        key: String = "test-key",
        nativeId: String = "",
        nativeSecret: String = "",
    ) = TelemetrySettings(url, key, "cf-id", "cf-secret", nativeId, nativeSecret)

    private fun limits(spool: Boolean = false) = TelemetryLimits(
        spoolEnabled = spool,
        spoolMaxBytes = 128 * 1024,
        spoolMinWriteIntervalMs = 120_000,
        spoolMaxReplayRecords = 500,
    )

    private fun start(spoolDir: File? = null): Telemetry =
        Telemetry.start(settings(), Resource.empty(), limits(spool = spoolDir != null), spoolDir)!!
            .also { started += it }

    private fun sentRecords(): List<LogRecord> = synchronized(logBodies) {
        logBodies.flatMap { r -> r.resourceLogsList.flatMap { rl -> rl.scopeLogsList.flatMap { it.logRecordsList } } }
    }

    private fun LogRecord.attr(key: String) = attributesList.firstOrNull { it.key == key }?.value

    // --- no URL or key: nothing exists -------------------------------------------------------

    @Test
    fun `a build without URL and key creates no exporter and starts nothing`() {
        var factoryCalls = 0
        val countingFactory: (TelemetrySettings) -> EdgeClient = {
            factoryCalls++
            EdgeClient(it.url, it.key, it.accessClientId, it.accessClientSecret)
        }
        for (s in listOf(settings(url = "", key = ""), settings(url = ""), settings(key = ""), settings(key = "  "))) {
            assertNull(s.toString(), Telemetry.start(s, Resource.empty(), limits(), null, countingFactory))
        }
        assertEquals(0, factoryCalls)
        assertEquals(0, server.requestCount)

        Telemetry.start(settings(), Resource.empty(), limits(), null, countingFactory)!!.also { started += it }
        assertEquals(1, factoryCalls)
    }

    @Test
    fun `settings never print their credentials`() {
        val text = TelemetrySettings(
            "https://ingest.example", "s3cret-key", "id-value", "secret-value", "native-id-value", "native-secret-value",
        ).toString()
        listOf("s3cret-key", "id-value", "secret-value", "native-id-value", "native-secret-value")
            .forEach { assertTrue(text, it !in text) }
    }

    // --- the level from /v1/config -------------------------------------------------------------

    @Test
    fun `records below the edge's level are never sent`() = runBlocking {
        level = "WARN"
        val t = start()
        t.tree.d("a debug line")
        t.tree.i("an info line")
        t.tree.w("a warn line")
        t.tree.e("an error line")
        t.flush()

        val sent = sentRecords()
        assertEquals(listOf("a warn line", "an error line"), sent.map { it.body.stringValue })
        assertEquals(listOf(13, 17), sent.map { it.severityNumberValue })
        assertEquals(listOf("WARN", "ERROR"), sent.map { it.severityText })
    }

    @Test
    fun `at DEBUG everything is sent, with session id, seq and tag on every record`() = runBlocking {
        level = "DEBUG"
        val t = start()
        Timber.plant(t.tree)
        try {
            Timber.tag("Playback").d("one")
            Timber.i("two")
        } finally {
            Timber.uproot(t.tree)
        }
        t.flush()

        val sent = sentRecords()
        assertEquals(listOf("one", "two"), sent.map { it.body.stringValue })
        assertTrue(sent.all { it.attr("session.id")?.stringValue == t.sessionId })
        assertEquals(listOf(1L, 2L), sent.map { it.attr("seq")?.intValue })
        assertEquals("Playback", sent[0].attr("tag")?.stringValue)
    }

    @Test
    fun `nothing is sent before the level is known`() = runBlocking {
        configStatus = 503
        val t = start()
        t.tree.e("an error line")
        t.flush()
        assertTrue(sentRecords().isEmpty())
        assertTrue(server.requestCount >= 1)          // it did ask

        // The answer arrives: the waiting record is judged and sent.
        configStatus = 200
        t.flushNow()
        assertEquals(listOf("an error line"), sentRecords().map { it.body.stringValue })
    }

    // --- the spool ----------------------------------------------------------------------------

    @Test
    fun `records a process could not ship are backfilled from disk by the next process`() = runBlocking {
        level = "INFO"
        val dir = Files.createTempDirectory("spool").toFile()

        // Process 1: online for config, but the edge refuses to store — then it dies.
        postStatus = 503
        val first = start(spoolDir = dir)
        first.tree.w("said while offline")
        first.tree.e("also said while offline")
        first.flush()
        first.persistNow()
        first.shutdown()
        assertTrue("nothing may arrive while the edge refuses", sentRecords().isEmpty())
        assertTrue("the spool holds the records", dir.walk().any { it.isFile })

        // Process 2: the edge is back.
        postStatus = 200
        val second = start(spoolDir = dir)
        second.flush()
        // The replay marker is emitted on the telemetry thread; the first flush's drain is
        // queued behind the replay there, so a second flush is guaranteed to carry it.
        second.flush()

        val sent = sentRecords()
        val replayed = sent.filter { it.attr("session.id")?.stringValue == first.sessionId }
        assertEquals(listOf("said while offline", "also said while offline"), replayed.map { it.body.stringValue })
        assertEquals(listOf(1L, 2L), replayed.map { it.attr("seq")?.intValue })
        assertTrue(sent.map { it.body.stringValue }.toString(), sent.any { it.body.stringValue.startsWith("spool: replayed 2 records") })

        // Shipped means gone from disk: a third process replays nothing.
        logBodies.clear()
        second.shutdown()
        val third = start(spoolDir = dir)
        third.flush()
        assertTrue("replayed twice", sentRecords().none { it.attr("session.id")?.stringValue == first.sessionId })
    }

    @Test
    fun `an online session writes nothing to disk`() = runBlocking {
        level = "DEBUG"
        val dir = Files.createTempDirectory("spool").toFile()
        val t = start(spoolDir = dir)
        repeat(50) { t.tree.w("line $it") }
        t.flush()
        t.persistNow()
        assertEquals(50, sentRecords().count { it.body.stringValue.startsWith("line ") })
        assertEquals(emptyList<String>(), dir.walk().filter { it.isFile }.map { it.name }.toList())
    }

    // --- metrics -----------------------------------------------------------------------------

    @Test
    fun `a stream episode reaches POST v1 traces as one trace, whatever the log level`() = runBlocking {
        level = "WARN"
        val t = start()
        t.streamTraces.loadStarted(7, "stream.rcs.revma.com", 0)
        t.streamTraces.loadEnded(
            7, LoadEnd("error", "n02-us1.rcs.revma.com", 403, bytes = 0, loadMs = 120, errorType = "InvalidResponseCodeException", ioPhase = "OPEN")
        )
        t.streamTraces.playerError("ERROR_CODE_IO_BAD_HTTP_STATUS", 403, 0, remote = false)
        t.flush()

        val spans = synchronized(traceBodies) {
            traceBodies.flatMap { r -> r.resourceSpansList.flatMap { rs -> rs.scopeSpansList.flatMap { it.spansList } } }
        }
        assertEquals(setOf("stream.episode", "stream.load"), spans.map { it.name }.toSet())
        assertEquals("one trace for the episode", 1, spans.map { it.traceId }.toSet().size)
        val load = spans.first { it.name == "stream.load" }
        val attrs = load.attributesList.associate { it.key to it.value }
        assertEquals(403L, attrs.getValue("http.response.status_code").intValue)
        assertEquals("n02-us1.rcs.revma.com", attrs.getValue("stream.resolved_host").stringValue)
        assertEquals("OPEN", attrs.getValue("stream.io_phase").stringValue)
    }

    @Test
    fun `stream spans advance across deep sleep and stay aligned with stream connect`() = runBlocking {
        // Reproduces 2026-12-21 VolvoCars trace 76a3c4f6: the car slept ~337 s mid-episode,
        // during which System.nanoTime() paused while SystemClock.elapsedRealtimeNanos() and
        // wall time kept advancing. With OTel's default SystemClock, the post-sleep loads landed
        // 5 min 37 s before stream.connect and load 1's span duration missed the sleep.
        val wallMs = AtomicLong(1_797_839_700_000L)
        val t = Telemetry.start(
            settings(), Resource.empty(), limits(), null, now = wallMs::get,
        )!!.also { started += it }

        t.streamTraces.loadStarted(1, "stream.rcs.revma.com", 0)
        // Simulate 337 s of deep sleep: elapsedRealtimeNanos and wall clock advance; JVM
        // System.nanoTime() does not.
        val sleepMs = 337_000L
        wallMs.addAndGet(sleepMs)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(sleepMs))

        t.streamTraces.loadEnded(
            1,
            LoadEnd("error", "n02-eu2.rcs.revma.com", null, bytes = 4_606_347, loadMs = sleepMs, errorType = "SocketTimeoutException", ioPhase = "READ", fatal = true),
        )
        // Resume after sleep: connect starts at +3 s, retry load runs at +4 s, audio arrives at +17 s.
        wallMs.addAndGet(4_000L)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofSeconds(4))
        t.streamTraces.loadStarted(2, "stream.rcs.revma.com", 0)
        wallMs.addAndGet(1_000L)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        t.streamTraces.loadEnded(
            2,
            LoadEnd("error", "stream.rcs.revma.com", null, bytes = 0, loadMs = 1_000, errorType = "UnknownHostException", ioPhase = "OPEN", fatal = false),
        )
        wallMs.addAndGet(12_000L)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofSeconds(12))
        t.streamTraces.connected(14_000L, PlaybackMeter.CAUSE_START, PlaybackMeter.ROUTE_LOCAL)
        t.streamTraces.playerError("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED", null, 0, remote = false)
        t.flush()

        val spans = synchronized(traceBodies) {
            traceBodies.flatMap { r -> r.resourceSpansList.flatMap { rs -> rs.scopeSpansList.flatMap { it.spansList } } }
        }
        val episode = spans.single { it.name == "stream.episode" }
        val loads = spans.filter { it.name == "stream.load" }.sortedBy { it.startTimeUnixNano }
        val connect = spans.single { it.name == "stream.connect" }
        val sleepNanos = TimeUnit.MILLISECONDS.toNanos(sleepMs)

        assertTrue(
            "load 1 duration (${TimeUnit.NANOSECONDS.toMillis(loads[0].endTimeUnixNano - loads[0].startTimeUnixNano)} ms) must include the $sleepMs ms sleep",
            loads[0].endTimeUnixNano - loads[0].startTimeUnixNano >= sleepNanos,
        )
        assertTrue(
            "episode duration (${TimeUnit.NANOSECONDS.toMillis(episode.endTimeUnixNano - episode.startTimeUnixNano)} ms) must include the $sleepMs ms sleep",
            episode.endTimeUnixNano - episode.startTimeUnixNano >= sleepNanos,
        )
        assertTrue(
            "post-sleep load 2 (${loads[1].startTimeUnixNano}..${loads[1].endTimeUnixNano}) must sit inside stream.connect (${connect.startTimeUnixNano}..${connect.endTimeUnixNano}), not minutes before it",
            loads[1].startTimeUnixNano in connect.startTimeUnixNano..connect.endTimeUnixNano &&
                loads[1].endTimeUnixNano <= connect.endTimeUnixNano,
        )
    }

    @Test
    fun `a record logged while a stream episode is open carries the episode's ids, and one logged outside carries none`() = runBlocking {
        level = "DEBUG"
        val t = start()
        t.tree.i("before any episode")
        t.streamTraces.loadStarted(7, "stream.rcs.revma.com", 0)
        t.tree.w("inside the episode")
        // A canceled last load ends the episode.
        t.streamTraces.loadEnded(7, LoadEnd("canceled", null, null, 0, 10))
        t.tree.i("after the episode")
        t.flush()

        val episode = synchronized(traceBodies) {
            traceBodies.flatMap { r -> r.resourceSpansList.flatMap { rs -> rs.scopeSpansList.flatMap { it.spansList } } }
        }.single { it.name == "stream.episode" }
        val sent = sentRecords().associateBy { it.body.stringValue }
        val inside = sent.getValue("inside the episode")
        assertEquals(episode.traceId, inside.traceId)
        assertEquals(episode.spanId, inside.spanId)
        for (body in listOf("before any episode", "after the episode")) {
            assertTrue("$body carries no trace id", sent.getValue(body).traceId.isEmpty)
            assertTrue("$body carries no span id", sent.getValue(body).spanId.isEmpty)
        }
    }

    @Test
    fun `the three declared metric names, and only those, reach the edge`() = runBlocking {
        val t = start()
        t.playbackSink.connect(1.7, PlaybackMeter.CAUSE_START, PlaybackMeter.ROUTE_LOCAL)
        t.playbackSink.rebuffer(PlaybackMeter.ROUTE_LOCAL)
        t.playbackSink.error("io_bad_http_status", "5xx")
        t.flush()
        // A second collection: the SDK records its own reader's collection time AFTER a
        // collect, so a self-metric first appears in the next export. One flush passed
        // while production received otel.sdk.metric_reader.collection.duration
        // (home-server's edge v0.2.0 named it, 2026-10-04).
        t.flush()

        val metrics = synchronized(metricBodies) {
            metricBodies.flatMap { r -> r.resourceMetricsList.flatMap { rm -> rm.scopeMetricsList.flatMap { it.metricsList } } }
        }
        assertEquals(
            // The declaration in home-server clusters/base/telemetry/sources/retro-fm.yaml.
            setOf("retrofm_stream_connect_seconds", "retrofm_rebuffer_total", "retrofm_playback_errors_total"),
            metrics.map { it.name }.toSet(),
        )
        val connect = metrics.first { it.name == "retrofm_stream_connect_seconds" }
        assertEquals("s", connect.unit)
        assertTrue(connect.hasHistogram())
        val errors = metrics.first { it.name == "retrofm_playback_errors_total" }
        val point = errors.sum.dataPointsList.single()
        assertEquals(
            mapOf("reason" to "io_bad_http_status", "http_class" to "5xx"),
            point.attributesList.associate { it.key to it.value.stringValue },
        )
    }

    // --- the native ingest path (home-server GRAFANA-STACK U3) ---------------------------------

    @Test
    fun `with the source's own token, logs, metrics and spans go to the native paths and the level still comes from the edge`() = runBlocking {
        level = "WARN"
        val t = Telemetry.start(settings(nativeId = "native-id", nativeSecret = "native-secret"), Resource.empty(), limits(), null)!!
            .also { started += it }
        t.tree.w("a warn line")
        t.playbackSink.rebuffer(PlaybackMeter.ROUTE_LOCAL)
        t.streamTraces.loadStarted(1, "stream.rcs.revma.com", 0)
        t.streamTraces.loadEnded(1, LoadEnd("canceled", null, null, 0, 10))
        t.flush()
        t.flush()

        val seen = synchronized(paths) { paths.toSet() }
        assertTrue(seen.toString(), "/v1/config" in seen)
        assertTrue(seen.toString(), "/retro-fm/v1/logs" in seen)
        assertTrue(seen.toString(), "/retro-fm/v1/metrics" in seen)
        assertTrue(seen.toString(), "/v1/traces" in seen)
        // Nothing reaches the edge's own ingest paths: one place per signal, never both.
        assertTrue(seen.toString(), "/v1/logs" !in seen && "/v1/metrics" !in seen)
        assertEquals(listOf("a warn line"), sentRecords().map { it.body.stringValue })
    }

    @Test
    fun `without the source's own token nothing changes — the edge paths, as production uses them`() = runBlocking {
        val t = start()
        t.tree.w("a warn line")
        t.playbackSink.rebuffer(PlaybackMeter.ROUTE_LOCAL)
        t.flush()
        t.flush()
        val seen = synchronized(paths) { paths.toSet() }
        assertTrue(seen.toString(), "/v1/logs" in seen && "/v1/metrics" in seen)
        assertTrue(seen.toString(), seen.none { it.startsWith("/retro-fm/") })
    }
}
