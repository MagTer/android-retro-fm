package com.retrofm.android.playback

import android.content.Context
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import com.retrofm.android.data.config.RetroFmConfig
import com.retrofm.android.telemetry.LoadEnd
import com.retrofm.android.telemetry.StreamTraceSink
import com.retrofm.android.telemetry.loadOpened
import com.retrofm.android.telemetry.resolvedHostOf
import com.retrofm.android.telemetry.selectHeaders
import java.io.IOException
import timber.log.Timber

/**
 * The media source the stream player is built with. One definition, so that
 * `StreamLoadTracerTest` drives the same timeouts and retry policy as the app instead of a copy
 * that could drift from it (moved out of [PlayerManager] 2026-12-04 for that test).
 */
fun streamMediaSourceFactory(context: Context): DefaultMediaSourceFactory =
    DefaultMediaSourceFactory(
        DefaultDataSource.Factory(
            context,
            DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(RetroFmConfig.STREAM_CONNECT_TIMEOUT_MS)
                .setReadTimeoutMs(RetroFmConfig.STREAM_READ_TIMEOUT_MS)
        )
    ).setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(6))

/**
 * Records every load attempt that failed, including the ones the player swallows, and turns
 * each Media3 load event into a span on [traceSink] (StreamTraces.kt). Moved out of
 * [PlayerManager] unchanged on 2026-12-04 so `StreamLoadTracerTest` can drive it from a real
 * ExoPlayer.
 *
 * [DefaultLoadErrorHandlingPolicy] retries six times before any of it reaches
 * `onPlayerError`, so until now a burst of failures and a single clean failure looked
 * identical from the sink — the 2026-08-29 investigation into 30 `BUFFERING -> READY` round
 * trips could not tell a quiet loader retry from a seek, and stalled there.
 *
 * This is the one place the **resolved** URI is known: Media3 builds [LoadEventInfo] with
 * `StatsDataSource.getLastOpenedUri()`, i.e. the host after the 302 once a host has answered
 * (`loadOpened` says when), so a Revma edge node is named here and nowhere else. Only the host
 * is logged — the full edge URL carries a token and would be both long and credential-ish on
 * the wire.
 *
 * The load-error line is DEBUG on purpose. A long tunnel can produce six of these per
 * reconnect attempt and the backoff keeps reconnecting, so at WARN this would be exactly the
 * kind of loop that filled the 4 KB ingest batches. The decisive fact — the status code — is
 * on the player's WARN line.
 */
class StreamLoadTracer(private val traceSink: StreamTraceSink) : AnalyticsListener {
    // Each load is also a span (StreamTraces.kt): the requested host here, the resolved
    // host, status, headers, bytes and duration when it ends. Hosts only, never a URL.
    override fun onLoadStarted(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData,
        retryCount: Int
    ) {
        traceSink.loadStarted(loadEventInfo.loadTaskId, loadEventInfo.dataSpec.uri.host, retryCount)
    }

    override fun onLoadCompleted(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData
    ) {
        traceSink.loadEnded(loadEventInfo.loadTaskId, loadEnd("completed", loadEventInfo, null))
    }

    override fun onLoadCanceled(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData
    ) {
        traceSink.loadEnded(loadEventInfo.loadTaskId, loadEnd("canceled", loadEventInfo, null))
    }

    override fun onLoadError(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData,
        error: IOException,
        wasCanceled: Boolean
    ) {
        traceSink.loadEnded(
            loadEventInfo.loadTaskId,
            // Always "error": wasCanceled is true for the error the player gives up on
            // (StreamTraces.kt, LoadEnd), which is the one the episode must keep.
            loadEnd("error", loadEventInfo, error).copy(fatal = wasCanceled)
        )
        Timber.tag(PLAYBACK_TAG).d(
            "load error %s%s from %s after %d ms%s",
            error.javaClass.simpleName,
            describeHttpStatus(error),
            loadEventInfo.uri.host ?: "?",
            loadEventInfo.loadDurationMs,
            if (wasCanceled) " (canceled)" else ""
        )
    }

    /** The player gave up: ends the episode. Called from the player's `onPlayerError`. */
    fun playerError(error: PlaybackException, reconnectAttempt: Int, remote: Boolean) {
        traceSink.playerError(error.errorCodeName, httpStatusOf(error), reconnectAttempt, remote)
    }

    /**
     * What a span needs from a load event. The error's own response headers win over the
     * event's: on an HTTP refusal the event's map can be empty while the exception carries the
     * refusing server's. [HttpDataSource.HttpDataSourceException.type] says whether it died
     * OPENING (a refusal) or READING (the stream cut under the player).
     */
    private fun loadEnd(outcome: String, info: LoadEventInfo, error: IOException?): LoadEnd {
        var invalid: HttpDataSource.InvalidResponseCodeException? = null
        var http: HttpDataSource.HttpDataSourceException? = null
        var dataSource: DataSourceException? = null
        var cause: Throwable? = error
        var depth = 0
        while (cause != null && depth++ < MAX_CAUSE_DEPTH) {
            if (invalid == null && cause is HttpDataSource.InvalidResponseCodeException) invalid = cause
            if (http == null && cause is HttpDataSource.HttpDataSourceException) http = cause
            if (dataSource == null && cause is DataSourceException) dataSource = cause
            cause = cause.cause
        }
        val headers = invalid?.headerFields ?: info.responseHeaders
        val phase = when (http?.type) {
            HttpDataSource.HttpDataSourceException.TYPE_OPEN -> "OPEN"
            HttpDataSource.HttpDataSourceException.TYPE_READ -> "READ"
            HttpDataSource.HttpDataSourceException.TYPE_CLOSE -> "CLOSE"
            else -> null
        }
        return LoadEnd(
            outcome = outcome,
            resolvedHost = resolvedHostOf(loadOpened(phase, info.bytesLoaded, invalid?.responseCode), info.uri.host),
            httpStatus = invalid?.responseCode,
            bytes = info.bytesLoaded,
            loadMs = info.loadDurationMs,
            errorType = error?.javaClass?.simpleName,
            errorCode = dataSource?.let { PlaybackException.getErrorCodeName(it.reason) },
            ioPhase = phase,
            headers = selectHeaders(headers),
        )
    }
}

/**
 * Renders the HTTP status behind a failure as " http=404", or "" when the cause was not an
 * HTTP response at all (a timeout, a dead socket, DNS).
 *
 * The stream URL has now moved twice in six weeks — Bauer → Mad Men Media 2026-08-08 →
 * Revma 2026-09-14 — and both times the symptom in the car was simply silence, with the
 * field log repeating `player error ERROR_CODE_IO_BAD_HTTP_STATUS`. That code is the same
 * for every one of them, so it cannot separate "404, the mount is gone, ship a new URL"
 * from "502, the edge is having a moment, just wait". The 2026-09-14 move was diagnosed by
 * driving retrofm.se in headless Chromium instead, because the logs could not say it.
 *
 * Note what this deliberately does **not** claim: which host answered. The exception
 * carries the original `DataSpec`, not the redirect target, so on this CDN the status may
 * well come from an edge node whose name is nowhere in this line. The resolved host is
 * logged separately by [StreamLoadTracer], which is the only place it is actually known.
 */
internal fun describeHttpStatus(error: Throwable?): String =
    httpStatusOf(error)?.let { " http=$it" } ?: ""

/** The HTTP status behind [error], or null when the cause was not an HTTP response. */
internal fun httpStatusOf(error: Throwable?): Int? {
    var cause: Throwable? = error
    // Bounded: a self-referential cause chain would otherwise spin here, on the error path,
    // which is the worst possible place to hang.
    var depth = 0
    while (cause != null && depth++ < MAX_CAUSE_DEPTH) {
        if (cause is HttpDataSource.InvalidResponseCodeException) return cause.responseCode
        cause = cause.cause
    }
    return null
}

/** The log tag of the playback path; field-log queries filter on it. */
internal const val PLAYBACK_TAG = "Playback"

/** Depth bound for the walks up a cause chain above. */
private const val MAX_CAUSE_DEPTH = 8
