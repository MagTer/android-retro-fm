package com.retrofm.android.telemetry

import androidx.media3.common.ParserException
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import androidx.media3.exoplayer.upstream.Loader
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * Where the stream's connection traces go (home-server GRAFANA-STACK U10). Telemetry provides
 * the OpenTelemetry-backed one; with telemetry off it is [NONE] and nothing is recorded.
 *
 * Why traces at all: the stream "works for a while and then dies" (operator, 2026-12-04), and
 * the questions that decides are per connection — which edge host answered after the 302, what
 * status and server it gave, how long the connection lived and how many bytes it carried before
 * it ended, and whether it died while OPENING or while READING. A log line per event carries
 * pieces of that; a span per load carries all of it, with its duration, under one trace per
 * episode.
 *
 * NEVER a URL: the edge URL carries a short-lived token. Hosts only, and a fixed set of response
 * headers whose values are bounded and cleaned ([selectHeaders]).
 */
interface StreamTraceSink {
    /** Media3 started loading task [taskId] from [requestedHost] (the URL before any redirect). */
    fun loadStarted(taskId: Long, requestedHost: String?, retryCount: Int)

    /** Task [taskId] ended, however it ended. */
    fun loadEnded(taskId: Long, end: LoadEnd)

    /** The player gave up and raised an error; the episode ends here. */
    fun playerError(errorCodeName: String, httpStatus: Int?, reconnectAttempt: Int, remote: Boolean)

    /**
     * Playback was wanted and audio arrived [durationMs] later ([PlaybackMeter]'s connect).
     * Reported when it ends, so the span is written whole, back-dated by its duration.
     */
    fun connected(durationMs: Long, cause: String, route: String) = Unit

    /** A stall under playing audio lasted [durationMs] and ended as [end] ([PlaybackMeter]). */
    fun rebuffered(durationMs: Long, route: String, end: String) = Unit

    companion object {
        val NONE = object : StreamTraceSink {
            override fun loadStarted(taskId: Long, requestedHost: String?, retryCount: Int) = Unit
            override fun loadEnded(taskId: Long, end: LoadEnd) = Unit
            override fun playerError(errorCodeName: String, httpStatus: Int?, reconnectAttempt: Int, remote: Boolean) = Unit
        }
    }
}

/**
 * How one load ended. [outcome] is `completed`, `error` or `canceled`; `canceled` only from
 * Media3's onLoadCanceled. That is NOT only "playback stopped": on this live progressive stream
 * a seek cancels the load too (ProgressiveMediaPeriod.seekToUs → loader.cancelLoading, per the
 * host review of 2026-12-04), and the app seeks to the live edge on every resume from pause,
 * and the local player stops on a Cast transfer. A load ERROR is always
 * `error`, and [fatal] is Media3's `wasCanceled`, which 1.10.1 computes as
 * `!loadErrorAction.isRetry()` (ProgressiveMediaPeriod's bytecode, read 2026-12-04): `true`
 * means Media3 will not retry THIS load. It does NOT mean playback is over: a parser or format
 * error (the case a bot guard's HTML answer produces) does end in a player error, but a stream
 * cut while READING also arrives as `true` — on a stream of unknown length Media3 defers the
 * retry and then starts a fresh load (retry count 0) and plays on, no player error
 * (`StreamLoadTracerTest`, measured 2026-12-04; this KDoc said until then that `true` meant a
 * parser or format error). Nor does it mark every give-up: a retried error (a 403, a 5xx, a timeout)
 * arrives as `false`, and once its error count passes the minimum retry count
 * `Loader.LoadTask.maybeThrowError` throws it to the player while the load waits to retry
 * (Loader$LoadTask's bytecode, same jar). So when the episode's `stream.player_error` is an IO
 * code, the last `error` load before it is the one the player gave up on, whatever its [fatal];
 * a renderer or decoder error ends the episode too, and then no load is the cause. Mapping wasCanceled to `canceled` had closed the failing episode as
 * "stopped" and put the player error on an empty trace of its own. A live progressive stream
 * "completes" only when the server closes it, so a completed load with a short [loadMs] is itself
 * a finding. [ioPhase] is `OPEN`, `READ` or `CLOSE` when the error was a Media3
 * `HttpDataSourceException`: dying while READING is the stream being cut under the player,
 * while OPENING is a refusal.
 */
data class LoadEnd(
    val outcome: String,
    /** From [resolvedHostOf]: the edge host, or why it is unknown. */
    val resolvedHost: String?,
    /**
     * Only from Media3's `InvalidResponseCodeException`. A load that opened has none: Media3's
     * `DefaultHttpDataSource` refuses anything outside 200–299 with that exception (1.10.1
     * bytecode), so an opened load was a 2xx. Its header map is a `NullFilteringHeadersMap`,
     * which drops HttpURLConnection's null-key status line from its keys, entries and `get`, but
     * NOT from `values()`, where "HTTP/1.1 200 OK" still sits (`StreamLoadTracerTest`, measured
     * 2026-12-04 on the JVM's HttpURLConnection; this KDoc said until then that the code was not
     * exposed at all). Deliberately not read from there: it is a leak in a map meant to hide it,
     * and using it would put a status on every opened load, changing what the attribute's
     * presence has meant (a refusal) — a decision for the operator, not a fix.
     */
    val httpStatus: Int?,
    val bytes: Long,
    val loadMs: Long,
    val errorType: String? = null,
    val errorCode: String? = null,
    val ioPhase: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val fatal: Boolean? = null,
)

/**
 * The response headers worth having on a span, from a Media3/HttpURLConnection header map.
 * Names are matched case-insensitively and written lower-case; each value is cut to
 * [MAX_HEADER_VALUE] characters and stripped of control characters. `cf-ray` and `x-amz-cf-id`
 * are reduced to "present": the value identifies a request, the presence identifies the CDN.
 * `location` is reduced to its host, because the redirect target carries the token.
 */
fun selectHeaders(raw: Map<out String?, List<String>>?): Map<String, String> {
    if (raw.isNullOrEmpty()) return emptyMap()
    val out = LinkedHashMap<String, String>()
    for ((name, values) in raw) {
        val key = name?.lowercase() ?: continue
        val value = values.firstOrNull() ?: continue
        when (key) {
            in KEPT_HEADERS -> out[key] = clean(value)
            in PRESENCE_HEADERS -> out[key] = "present"
            "location" -> hostOf(value)?.let { out["location_host"] = clean(it) }
        }
    }
    return out
}

/**
 * The host that answered: the URI Media3 reports for the load, which is the data source's own
 * (after Revma's 302) whether the open succeeded or failed.
 *
 * `LoadEventInfo.uri` is `StatsDataSource.getLastOpenedUri()`. `StatsDataSource.open` sets it to
 * the request's URI before opening, then replaces it with `getUri()` of the wrapped source on
 * success AND in its exception handler before rethrowing (Media3 1.10.1, `javap -c -p`, offsets
 * 53–82, `Exception table 15 26 53 any`; re-read 2026-12-04). `DefaultHttpDataSource.getUri()` is
 * the connection's URL once `makeConnection` has returned, else the request's own URI.
 *
 * This used to report "unknown, because Media3 reports the pre-redirect URI when the open fails"
 * for every load that failed while opening. **That premise was wrong**, taken from a reading of
 * the success path only: the first field traces (2026-12-04) said unknown on every edge timeout
 * while the app's own `load error … from <host>` line, which reads the same `uri.host`, named
 * n02-us1, n04-us1 and n02-us2.rcs.revma.com for the same loads.
 *
 * Except for a load canceled before it carried bytes, see [CANCELED_IN_OPEN].
 *
 * So on an OPEN failure this equals the requested host only when the redirect was never reached:
 * `DefaultHttpDataSource` connects to the first hop inside `makeConnection`, before it keeps the
 * connection, so a failure there leaves the request's URI.
 */
fun resolvedHostOf(outcome: String, bytes: Long, uriHost: String?): String = when {
    outcome == "canceled" && bytes == 0L -> CANCELED_IN_OPEN
    uriHost.isNullOrBlank() -> "unknown, because the URI had no host"
    else -> uriHost
}

/**
 * The one case where the URI is still the request's although the open did not throw: a load
 * canceled before it carried bytes. `Loader.LoadTask.cancel` calls `onLoadCanceled` at once on
 * the canceling thread, and `ProgressiveMediaPeriod.onLoadCanceled` reads `getLastOpenedUri()`
 * then, while the load thread may still be inside `open()` (Media3 1.10.1 bytecode, re-read
 * 2026-12-04 after the PR review of this change found the case had been dropped with the old
 * rule). Without bytes nothing says whether the open had finished, so it says why instead.
 */
const val CANCELED_IN_OPEN =
    "unknown, because the load was canceled before carrying bytes, when Media3 may still report the URI from before the redirect"

// Skips any userinfo (`user:secret@`) before the host, so it can never become the host.
private fun hostOf(url: String): String? =
    Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*://(?:[^/?#@]*@)?([^/?#:@]+)""").find(url)?.groupValues?.get(1)

private fun clean(v: String): String =
    v.filter { it >= ' ' && it != '\u007f' }.take(MAX_HEADER_VALUE)

private val KEPT_HEADERS = setOf("server", "content-type", "retry-after", "via", "x-cache", "icy-name")
private val PRESENCE_HEADERS = setOf("cf-ray", "x-amz-cf-id")
private const val MAX_HEADER_VALUE = 80

/**
 * The OpenTelemetry-backed sink. One trace per **episode**: a `stream.episode` span opens at the
 * first load with no episode open, every load is a `stream.load` child of it, and the episode
 * ends when the player raises an error (status ERROR) or when its last open load is canceled
 * (`canceled`: a stop, a resume's seek or a Cast transfer). An episode older than [maxEpisodeMs] is closed at the next load start, so
 * a day-long drive does not become one unreadable trace.
 *
 * Called from Media3's analytics callbacks (the application looper); synchronized anyway, since
 * nothing about that is promised to this class.
 */
class OtelStreamTraces(
    private val tracer: Tracer,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxEpisodeMs: Long = 60 * 60_000L,
) : StreamTraceSink {
    private val lock = Any()
    private var episode: Span? = null
    private var episodeStartMs = 0L
    private var episodeLoads = 0
    private val loads = HashMap<Long, Span>()

    override fun loadStarted(taskId: Long, requestedHost: String?, retryCount: Int) = synchronized(lock) {
        // A start for a task still open means its end was never reported; close it as such
        // rather than leak it or let two spans share one id.
        loads.remove(taskId)?.let { it.setAttribute(OUTCOME, "superseded"); it.end() }
        if (episode != null && now() - episodeStartMs > maxEpisodeMs && loads.isEmpty()) {
            endEpisode("max_age", error = false)
        }
        val parent = episode ?: startEpisode()
        episodeLoads++
        val span = tracer.spanBuilder("stream.load")
            .setParent(Context.root().with(parent))
            .setAttribute(REQUESTED_HOST, requestedHost ?: NO_HOST)
            .setAttribute(RETRY, retryCount.toLong())
            .startSpan()
        loads[taskId] = span
    }

    override fun loadEnded(taskId: Long, end: LoadEnd) = synchronized(lock) {
        val span = loads.remove(taskId) ?: return@synchronized
        span.setAttribute(OUTCOME, end.outcome)
        end.resolvedHost?.let { span.setAttribute(RESOLVED_HOST, it) }
        end.httpStatus?.let { span.setAttribute(HTTP_STATUS, it.toLong()) }
        span.setAttribute(BYTES, end.bytes)
        span.setAttribute(LOAD_MS, end.loadMs)
        end.errorType?.let { span.setAttribute(ERROR_TYPE, it) }
        end.errorCode?.let { span.setAttribute(ERROR_CODE, it) }
        end.ioPhase?.let { span.setAttribute(IO_PHASE, it) }
        end.fatal?.let { span.setAttribute(FATAL, it) }
        for ((k, v) in end.headers) span.setAttribute("http.response.header.$k", v)
        if (end.outcome == "error") span.setStatus(StatusCode.ERROR, end.errorType ?: "unknown, because the load reported no exception")
        span.end()
        // "canceled", not "stopped": a stop, a resume's seek to the live edge and a Cast
        // transfer all end here, and nothing in the event says which.
        if (end.outcome == "canceled" && loads.isEmpty()) endEpisode("canceled", error = false)
    }

    override fun playerError(errorCodeName: String, httpStatus: Int?, reconnectAttempt: Int, remote: Boolean) = synchronized(lock) {
        val ep = episode ?: startEpisode()
        ep.setAttribute(PLAYER_ERROR, errorCodeName)
        // The listener sits on the Cast wrapper, the load listener on the local ExoPlayer only:
        // a `remote` player error is the receiver's, with no load of this device behind it.
        ep.setAttribute(ROUTE, if (remote) "remote" else "local")
        httpStatus?.let { ep.setAttribute(HTTP_STATUS, it.toLong()) }
        ep.setAttribute(RECONNECT_ATTEMPT, reconnectAttempt.toLong())
        endEpisode("player_error", error = true)
    }

    /**
     * The open episode as the context for a log record, or null when none is open, so a line
     * logged during an episode carries its trace and span id and Grafana can go from the trace
     * to its logs (home-server GRAFANA-STACK U13).
     *
     * Why the episode and not "the current span": no span here is ever made current. Each is
     * started and ended from a separate Media3 callback, so nothing scopes a Context around the
     * code that logs, and the SDK's default, `Context.current()`, is always the root (measured
     * 2026-12-13: every record's trace id was empty, `TelemetryTest`). The episode is the one
     * span that is unambiguous while it is open; several loads can be open at once.
     *
     * So a line is attributed by the episode's lifetime, which this class decides: an episode
     * whose last load completes or errors with no player error and no new load stays open, and
     * every line logged until it ends carries its ids, unrelated ones included (found by the
     * push review of 2026-12-13, not measured on a device). A line logged just before
     * [playerError] opens an episode, as PlayerManager logs a remote error, carries none.
     */
    fun logContext(): Context? = synchronized(lock) { episode?.let { Context.root().with(it) } }

    override fun connected(durationMs: Long, cause: String, route: String) = synchronized(lock) {
        span("stream.connect", durationMs)
            .setAttribute(CONNECT_CAUSE, cause)
            .setAttribute(ROUTE, route)
            .setAttribute(DURATION_MS, durationMs)
            .startSpan()
            .end(now(), TimeUnit.MILLISECONDS)
    }

    override fun rebuffered(durationMs: Long, route: String, end: String) = synchronized(lock) {
        span("stream.rebuffer", durationMs)
            .setAttribute(REBUFFER_END, end)
            .setAttribute(ROUTE, route)
            .setAttribute(DURATION_MS, durationMs)
            .startSpan()
            .end(now(), TimeUnit.MILLISECONDS)
    }

    /**
     * A span reported after the fact, back-dated by [durationMs]. Under the open episode when
     * there is one, so it sits in the trace with the loads it overlapped; otherwise a trace of
     * its own. It never OPENS an episode: an episode is the loads' and their end decides it.
     */
    private fun span(name: String, durationMs: Long) =
        tracer.spanBuilder(name)
            .let { b -> episode?.let { b.setParent(Context.root().with(it)) } ?: b.setNoParent() }
            .setStartTimestamp(now() - durationMs, TimeUnit.MILLISECONDS)

    // One place opens an episode, so its start time and load count are always reset with it: a
    // player error arriving after the last episode closed used to inherit that one's count.
    private fun startEpisode(): Span =
        tracer.spanBuilder("stream.episode").setNoParent().startSpan().also {
            episode = it
            episodeStartMs = now()
            episodeLoads = 0
        }

    private fun endEpisode(reason: String, error: Boolean) {
        val ep = episode ?: return
        ep.setAttribute(EPISODE_END, reason)
        ep.setAttribute(EPISODE_LOADS, episodeLoads.toLong())
        if (error) ep.setStatus(StatusCode.ERROR, reason)
        ep.end()
        episode = null
    }

    internal companion object {
        /** A request URI without a host: say so, rather than a placeholder that reads as a host. */
        const val NO_HOST = "unknown, because the request URI had no host"
        val REQUESTED_HOST: AttributeKey<String> = AttributeKey.stringKey("stream.requested_host")
        val RESOLVED_HOST: AttributeKey<String> = AttributeKey.stringKey("stream.resolved_host")
        val RETRY: AttributeKey<Long> = AttributeKey.longKey("stream.retry")
        val OUTCOME: AttributeKey<String> = AttributeKey.stringKey("stream.outcome")
        val FATAL: AttributeKey<Boolean> = AttributeKey.booleanKey("stream.fatal")
        val ROUTE: AttributeKey<String> = AttributeKey.stringKey("stream.route")
        val HTTP_STATUS: AttributeKey<Long> = AttributeKey.longKey("http.response.status_code")
        val BYTES: AttributeKey<Long> = AttributeKey.longKey("stream.bytes")
        val LOAD_MS: AttributeKey<Long> = AttributeKey.longKey("stream.load_ms")
        val ERROR_TYPE: AttributeKey<String> = AttributeKey.stringKey("error.type")
        val ERROR_CODE: AttributeKey<String> = AttributeKey.stringKey("stream.error_code")
        val IO_PHASE: AttributeKey<String> = AttributeKey.stringKey("stream.io_phase")
        val PLAYER_ERROR: AttributeKey<String> = AttributeKey.stringKey("stream.player_error")
        val RECONNECT_ATTEMPT: AttributeKey<Long> = AttributeKey.longKey("stream.reconnect_attempt")
        val EPISODE_END: AttributeKey<String> = AttributeKey.stringKey("stream.episode_end")
        val EPISODE_LOADS: AttributeKey<Long> = AttributeKey.longKey("stream.episode_loads")
        val CONNECT_CAUSE: AttributeKey<String> = AttributeKey.stringKey("stream.connect_cause")
        val REBUFFER_END: AttributeKey<String> = AttributeKey.stringKey("stream.rebuffer_end")
        val DURATION_MS: AttributeKey<Long> = AttributeKey.longKey("stream.duration_ms")
    }
}

/**
 * A stable name for a load error, decided by type checks over the cause chain, never by a class
 * name: R8 renames Media3's classes in a release build, and the first field traces (2026-12-04)
 * carried `error.type: "e31"` from `javaClass.simpleName`. `instanceof` survives renaming; a name
 * does not. An R8 keep rule for Media3 was rejected: it would change the APK for every class to
 * name one attribute.
 *
 * The most telling type anywhere in the chain wins, in the order of [ERROR_TYPES]: Media3's own
 * refusals, then the JDK's network causes (Media3 wraps a connect timeout as an
 * `HttpDataSourceException` whose cause is the `SocketTimeoutException`, which is what names it),
 * then Media3's generic wrappers. The set is what Media3 1.10.1's HTTP data source, extractor
 * selection and Loader throw, and the `java.net`/`javax.net.ssl` failures under them. An
 * IOException outside the set is "IOException": true, and the span's `stream.error_code` and
 * `stream.io_phase` carry the rest.
 */
fun ioErrorName(error: Throwable): String {
    val chain = ArrayList<Throwable>()
    var cause: Throwable? = error
    while (cause != null && chain.size < MAX_CAUSE_DEPTH && chain.none { it === cause }) {
        chain += cause
        cause = cause.cause
    }
    for ((name, matches) in ERROR_TYPES) if (chain.any(matches)) return name
    return if (error is IOException) "IOException" else "unknown, because the error was not an IOException"
}

private const val MAX_CAUSE_DEPTH = 8

// Order is precedence: a subtype before its supertype, a specific cause before a generic wrapper.
private val ERROR_TYPES: List<Pair<String, (Throwable) -> Boolean>> = listOf(
    "InvalidResponseCodeException" to { it is HttpDataSource.InvalidResponseCodeException },
    "InvalidContentTypeException" to { it is HttpDataSource.InvalidContentTypeException },
    "CleartextNotPermittedException" to { it is HttpDataSource.CleartextNotPermittedException },
    "UnrecognizedInputFormatException" to { it is UnrecognizedInputFormatException },
    "ParserException" to { it is ParserException },
    "UnexpectedLoaderException" to { it is Loader.UnexpectedLoaderException },
    "SocketTimeoutException" to { it is SocketTimeoutException },
    "UnknownHostException" to { it is UnknownHostException },
    "SSLException" to { it is SSLException },
    "ConnectException" to { it is ConnectException },
    "NoRouteToHostException" to { it is NoRouteToHostException },
    "SocketException" to { it is SocketException },
    "EOFException" to { it is EOFException },
    "HttpDataSourceException" to { it is HttpDataSource.HttpDataSourceException },
    "DataSourceException" to { it is DataSourceException },
)
