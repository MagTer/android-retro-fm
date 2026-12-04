package com.retrofm.android.playback

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import androidx.test.core.app.ApplicationProvider
import com.retrofm.android.telemetry.LoadEnd
import com.retrofm.android.telemetry.OtelStreamTraces
import com.retrofm.android.telemetry.StreamTraceSink
import com.retrofm.android.telemetry.UNKNOWN_EDGE
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What [StreamLoadTracer] hands the trace sink when a REAL ExoPlayer, built on the app's own
 * [streamMediaSourceFactory] (DefaultHttpDataSource, its timeouts, six retries), plays from a
 * MockWebServer. Every value asserted here came out of Media3; the test only shapes what the
 * server answers.
 *
 * Why it exists: StreamTracesTest feeds hand-built [LoadEnd]s, so it proved only the event
 * sequences its authors imagined, and PR #10's three host review rounds each found two new
 * defects in what Media3 1.10.1 actually reports (home-server:GRAFANA-STACK-U10). Each test
 * here answers one of those questions by measurement.
 *
 * Two host names, one server: the request goes to `127.0.0.1`, the 302 points at `localhost`,
 * so a requested host and a resolved host are never the same string by accident.
 *
 * Limits, so nobody reads more into a green run than it holds:
 *  - Robolectric runs the JVM's own HttpURLConnection, not Android's (okhttp-based) one. Where
 *    they differ — notably a body shorter than its Content-Length, which the JVM read as a
 *    clean end (measured 2026-12-04) — this sees the JVM's behaviour. The cut tests therefore
 *    use the shapes that do not depend on it: no Content-Length, or chunked encoding.
 *  - The renderers are Media3's fakes (TestExoPlayerBuilder's default): nothing is decoded.
 *    Load events need no decoder; with the real DefaultRenderersFactory and no codec under
 *    Robolectric the player went BUFFERING → ENDED without reaching READY (measured
 *    2026-12-04), so the fakes are what lets playback, and with it a pause, happen at all.
 *  - The clock is Media3's auto-advancing FakeClock, so `loadMs` is not asserted anywhere, and
 *    a stall that needs real seconds (the 5 s read timeout) cannot be staged: the fake clock
 *    reaches Media3's stuck-buffering detector first.
 *  - The Cast route (`onPlayerError` on the CastPlayer wrapper) is not covered.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StreamLoadTracerTest {

    private sealed interface Call {
        data class Started(val taskId: Long, val requestedHost: String?, val retryCount: Int) : Call
        data class Ended(val taskId: Long, val end: LoadEnd) : Call
        data class PlayerError(val code: String, val httpStatus: Int?) : Call
    }

    /** Records each call exactly as made, and passes it on to the real OpenTelemetry sink. */
    private class RecordingSink(private val next: StreamTraceSink) : StreamTraceSink {
        val calls: MutableList<Call> = Collections.synchronizedList(mutableListOf())
        override fun loadStarted(taskId: Long, requestedHost: String?, retryCount: Int) {
            calls += Call.Started(taskId, requestedHost, retryCount)
            next.loadStarted(taskId, requestedHost, retryCount)
        }
        override fun loadEnded(taskId: Long, end: LoadEnd) {
            calls += Call.Ended(taskId, end)
            next.loadEnded(taskId, end)
        }
        override fun playerError(errorCodeName: String, httpStatus: Int?, reconnectAttempt: Int, remote: Boolean) {
            calls += Call.PlayerError(errorCodeName, httpStatus)
            next.playerError(errorCodeName, httpStatus, reconnectAttempt, remote)
        }
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val server = MockWebServer()
    private val exporter = InMemorySpanExporter.create()
    private val provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()
    private val sink = RecordingSink(OtelStreamTraces(provider.get("test")))
    private val rawHeaders: MutableList<Map<out String?, List<String>>> = Collections.synchronizedList(mutableListOf())
    private lateinit var player: ExoPlayer

    /** Five seconds of ADTS AAC-LC silence; the commit that added it says how it was made. */
    private val audio: ByteArray =
        javaClass.classLoader!!.getResourceAsStream("silence-lc-44k1-mono.aac")!!.use { it.readBytes() }

    @Before
    fun setUp() {
        server.start(InetAddress.getByName(REQUESTED_HOST), 0)
        val tracer = StreamLoadTracer(sink)
        player = TestExoPlayerBuilder(context)
            .setMediaSourceFactory(streamMediaSourceFactory(context))
            .build()
        player.addAnalyticsListener(tracer)
        // Media3's own header map, untouched, to answer what the event carries at all.
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onLoadCompleted(t: AnalyticsListener.EventTime, info: LoadEventInfo, data: MediaLoadData) {
                rawHeaders.add(info.responseHeaders)
            }
        })
        // As PlayerManager's onPlayerError does; the attempt and route are this test's inputs
        // and are not asserted.
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) = tracer.playerError(error, 0, false)
        })
    }

    @After
    fun tearDown() {
        player.release()
        server.shutdown()
    }

    // --- server shapes ---------------------------------------------------------------------

    /** `/stream` always redirects to the edge on the other host name; [edge] answers the rest. */
    private fun serve(edge: (attempt: Int) -> MockResponse) {
        var n = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/stream") {
                    MockResponse().setResponseCode(302).setHeader("Location", "http://$EDGE_HOST:${server.port}/edge")
                } else {
                    synchronized(this) { edge(n++) }
                }
        }
    }

    private fun audioResponse(body: Buffer = Buffer().write(audio)) = MockResponse().setResponseCode(200)
        .setHeader("Content-Type", "audio/aacp").setHeader("Server", "edge-test")
        .setBody(body)

    /**
     * Over 1 MB, Media3's progressive `continueLoadingCheckIntervalBytes`, so the load is still
     * open (held by the load control) when the player pauses — as it is on the live mount.
     */
    private fun liveBody() = Buffer().apply { repeat(520) { write(audio) } }

    private fun start() {
        player.setMediaItem(MediaItem.fromUri("http://$REQUESTED_HOST:${server.port}/stream"))
        player.prepare()
        player.play()
    }

    // --- reading what was recorded ---------------------------------------------------------

    private fun calls() = synchronized(sink.calls) { sink.calls.toList() }
    private fun starts() = calls().filterIsInstance<Call.Started>()
    private fun ends() = calls().filterIsInstance<Call.Ended>()
    private fun playerErrors() = calls().filterIsInstance<Call.PlayerError>()
    private fun spans(name: String): List<SpanData> = exporter.finishedSpanItems.filter { it.name == name }
    private fun SpanData.str(k: String) = attributes.asMap().entries.firstOrNull { it.key.key == k }?.value as String?
    private fun SpanData.num(k: String) = attributes.asMap().entries.firstOrNull { it.key.key == k }?.value as Long?

    // --- scenarios -------------------------------------------------------------------------

    @Test
    fun `a redirected stream names the edge it was served from, and carries no status`() {
        serve { audioResponse() }
        start()
        TestPlayerRunHelper.advance(player).untilState(Player.STATE_ENDED)

        val started = starts().single()
        assertEquals(REQUESTED_HOST, started.requestedHost)
        assertEquals(0, started.retryCount)
        val end = ends().single().end
        assertEquals("completed", end.outcome)
        assertEquals(EDGE_HOST, end.resolvedHost)
        assertNotEquals(started.requestedHost, end.resolvedHost)
        assertEquals(audio.size.toLong(), end.bytes)
        assertEquals(mapOf("server" to "edge-test", "content-type" to "audio/aacp"), end.headers)
        // Host review round 2 said the status line is lost, because Media3's
        // NullFilteringHeadersMap drops HttpURLConnection's null key. It is, from the keys and
        // entries the tracer reads, so the span carries no status on an opened load...
        assertNull(end.httpStatus)
        val raw = rawHeaders.single()
        assertTrue("headers seen: ${raw.keys}", raw.isNotEmpty())
        assertFalse(raw.containsKey(null))
        assertFalse(raw.entries.any { it.key == null })
        // ...but the map's values() still holds it (measured 2026-12-04 on the JVM's
        // HttpURLConnection). Not used: see LoadEnd.httpStatus. If a Media3 bump turns this red,
        // that KDoc and the field-logs skill say something that is no longer true.
        assertTrue("values seen: ${raw.values}", raw.values.flatten().contains("HTTP/1.1 200 OK"))
    }

    @Test
    fun `a refused edge is named, retried six times, and the player gives up on the last error`() {
        serve { MockResponse().setResponseCode(403).setHeader("Server", "guard").setBody("no") }
        start()
        TestPlayerRunHelper.advance(player).untilPlayerError()

        assertEquals((0..6).toList(), starts().map { it.retryCount })
        assertTrue(starts().all { it.requestedHost == REQUESTED_HOST })
        assertEquals(14, server.requestCount)                 // 7 × (302 + 403)
        val errors = ends().filter { it.end.outcome == "error" }
        assertEquals(7, errors.size)
        for (e in errors.map { it.end }) {
            // Host review round 2 said Media3 holds the pre-redirect URI on an OPEN failure.
            // Not on a refusal: StatsDataSource.open re-reads getUri() in a finally, and
            // DefaultHttpDataSource keeps the connection that answered 403 (1.10.1 bytecode),
            // so the URI is the edge's — the host that refused, which is what this unit is for.
            assertEquals(EDGE_HOST, e.resolvedHost)
            assertEquals(403, e.httpStatus)
            assertEquals("OPEN", e.ioPhase)
            assertEquals("InvalidResponseCodeException", e.errorType)
            assertEquals("ERROR_CODE_IO_BAD_HTTP_STATUS", e.errorCode)
            assertEquals(false, e.fatal)                      // retried errors, the last included
            assertEquals(mapOf("server" to "guard"), e.headers)
        }
        // Observed order after the seventh error: Media3 cancels the task (whose span is already
        // closed, so the sink ignores it), then raises the player error.
        val tail = calls().takeLast(3)
        assertEquals("error", (tail[0] as Call.Ended).end.outcome)
        assertEquals("canceled", (tail[1] as Call.Ended).end.outcome)
        assertEquals(Call.PlayerError("ERROR_CODE_IO_BAD_HTTP_STATUS", 403), tail[2])

        val episode = spans("stream.episode").single()
        assertEquals("player_error", episode.str("stream.episode_end"))
        assertEquals(7L, episode.num("stream.episode_loads"))
        val loads = spans("stream.load")
        assertEquals(7, loads.size)
        assertTrue(loads.all { it.str("stream.outcome") == "error" && it.traceId == episode.traceId })
        // The give-up is the last error load before the player error.
        assertEquals(6L, loads.last().num("stream.retry"))
    }

    @Test
    fun `an HTML answer after the redirect opened, names its edge, and ends the episode as an error`() {
        serve {
            MockResponse().setResponseCode(200).setHeader("Content-Type", "text/html")
                .setBody("<html><body>checking your browser</body></html>".repeat(20))
        }
        start()
        TestPlayerRunHelper.advance(player).untilPlayerError()

        assertEquals(1, starts().size)                       // not retried
        val end = ends().single().end
        assertEquals("error", end.outcome)
        assertEquals(EDGE_HOST, end.resolvedHost)             // host review round 3 #1
        assertEquals(true, end.fatal)
        assertEquals("UnrecognizedInputFormatException", end.errorType)
        assertNull(end.ioPhase)
        assertNull(end.httpStatus)
        assertTrue(end.bytes > 0)
        assertEquals(mapOf("content-type" to "text/html"), end.headers)
        assertEquals(Call.PlayerError("ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED", null), playerErrors().single())

        val episode = spans("stream.episode").single()
        assertEquals("player_error", episode.str("stream.episode_end"))
        assertEquals("error", spans("stream.load").single().str("stream.outcome"))
    }

    @Test
    fun `a chunked stream cut mid-body is a READ error that Media3 replaces with a new load`() {
        serve { attempt ->
            if (attempt == 0) {
                audioResponse().setChunkedBody(Buffer().write(audio), 500)
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            } else {
                audioResponse()
            }
        }
        start()
        TestPlayerRunHelper.advance(player).ignoringNonFatalErrors().untilState(Player.STATE_ENDED)

        val ended = ends().map { it.end }
        assertEquals(2, ended.size)
        val (cut, next) = ended
        assertEquals("error", cut.outcome)
        assertEquals("READ", cut.ioPhase)
        assertEquals(EDGE_HOST, cut.resolvedHost)
        assertEquals("HttpDataSourceException", cut.errorType)
        assertEquals("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED", cut.errorCode)
        assertTrue(cut.bytes in 1 until audio.size)
        // Media3 reports wasCanceled=true here (ProgressiveMediaPeriod defers the retry on a
        // stream of unknown length) and yet plays on: a new load, retry count 0, no player error.
        assertEquals(true, cut.fatal)
        assertEquals(listOf(0, 0), starts().map { it.retryCount })
        assertEquals("completed", next.outcome)
        assertTrue(playerErrors().isEmpty())

        val loads = spans("stream.load")
        assertEquals(2, loads.size)
        assertEquals(loads[0].traceId, loads[1].traceId)     // one episode, still open
        assertTrue(spans("stream.episode").isEmpty())
    }

    @Test
    fun `a stream without a length cut mid-body reads as completed, and playback ends`() {
        serve {
            audioResponse().removeHeader("Content-Length").setHeader("Connection", "close")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        }
        start()
        TestPlayerRunHelper.advance(player).untilState(Player.STATE_ENDED)

        val end = ends().single().end
        assertEquals("completed", end.outcome)
        assertEquals(EDGE_HOST, end.resolvedHost)
        assertTrue(end.bytes in 1 until audio.size)
        assertNull(end.ioPhase)
        assertEquals(1, starts().size)                        // no retry
        assertTrue(playerErrors().isEmpty())
    }

    @Test
    fun `a stop while the edge has not answered does not claim the edge`() {
        serve { audioResponse().setHeadersDelay(3, TimeUnit.SECONDS) }
        start()
        TestPlayerRunHelper.advance(player).untilPendingCommandsAreFullyHandled()
        assertEquals("/stream", server.takeRequest(5, TimeUnit.SECONDS)?.path)
        assertEquals("/edge", server.takeRequest(5, TimeUnit.SECONDS)?.path)
        player.stop()
        TestPlayerRunHelper.advance(player).untilPendingCommandsAreFullyHandled()

        val end = ends().single().end
        assertEquals("canceled", end.outcome)
        assertEquals(0L, end.bytes)
        assertEquals(UNKNOWN_EDGE, end.resolvedHost)          // host review round 3 #2
        assertEquals("canceled", spans("stream.episode").single().str("stream.episode_end"))
    }

    @Test
    fun `a resume from pause cancels the open load, and its episode ends as canceled`() {
        serve { audioResponse(liveBody()) }
        start()
        TestPlayerRunHelper.playUntilPosition(player, 0, 3_000)
        player.pause()
        TestPlayerRunHelper.advance(player).untilPendingCommandsAreFullyHandled()
        // PlayGatedPlayer's resume, which lives inside PlayerManager and is not reachable here:
        // seek to the live edge, then play.
        player.seekToDefaultPosition()
        player.play()
        TestPlayerRunHelper.advance(player).untilState(Player.STATE_READY)

        val calls = calls()
        val first = calls.indexOfFirst { it is Call.Ended }
        val firstEnd = (calls[first] as Call.Ended).end
        assertEquals("canceled", firstEnd.outcome)
        assertEquals(EDGE_HOST, firstEnd.resolvedHost)
        assertTrue(firstEnd.bytes > 0)
        // The cancel is reported before the new load starts, so the episode closes in between.
        val second = calls.drop(first + 1).first() as Call.Started
        assertEquals(0, second.retryCount)

        val episode = spans("stream.episode").single()       // the second is still open
        assertEquals("canceled", episode.str("stream.episode_end"))   // host review round 1 #1
        assertEquals(1L, episode.num("stream.episode_loads"))
        assertTrue(playerErrors().isEmpty())
    }

    @Test
    fun `an edge that refuses the connection is not named, since only a response proves who answered`() {
        val closed = java.net.ServerSocket(0, 1, InetAddress.getByName(REQUESTED_HOST)).use { it.localPort }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(302).setHeader("Location", "http://$EDGE_HOST:$closed/edge")
        }
        val rawErrorHosts = Collections.synchronizedList(mutableListOf<String?>())
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onLoadError(
                t: AnalyticsListener.EventTime, info: LoadEventInfo, data: MediaLoadData,
                e: java.io.IOException, wasCanceled: Boolean
            ) { rawErrorHosts += info.uri.host }
        })
        start()
        TestPlayerRunHelper.advance(player).untilPlayerError()

        assertEquals((0..6).toList(), starts().map { it.retryCount })
        val errors = ends().map { it.end }.filter { it.outcome == "error" }
        assertEquals(7, errors.size)
        for (e in errors) {
            assertEquals(UNKNOWN_EDGE, e.resolvedHost)
            assertEquals("OPEN", e.ioPhase)
            assertNull(e.httpStatus)
            assertEquals("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED", e.errorCode)
            assertEquals(false, e.fatal)
        }
        // The JVM's HttpURLConnection follows the 302 inside getResponseCode(), after Media3 has
        // kept the connection, so Media3 does report the edge here. Android's okhttp-based one
        // runs the whole exchange inside connect(), before Media3 keeps it, and then getUri()
        // falls back to the request's URI (DefaultHttpDataSource bytecode, 1.10.1; not measured
        // on a device). That disagreement is why no status means no edge.
        assertEquals(List(7) { EDGE_HOST }, rawErrorHosts.toList())
        assertEquals("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED", playerErrors().single().code)
    }

    private companion object {
        const val REQUESTED_HOST = "127.0.0.1"
        const val EDGE_HOST = "localhost"
    }
}
