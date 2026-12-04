package com.retrofm.android.playback

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import androidx.media3.cast.CastPlayer
import androidx.media3.cast.RemoteCastPlayer
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.PlayerTransferState
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.common.ForwardingPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import com.google.android.gms.cast.framework.CastContext
import com.retrofm.android.data.config.RetroFmConfig
import com.retrofm.android.telemetry.PlaybackMeter
import com.retrofm.android.telemetry.LoadEnd
import com.retrofm.android.telemetry.PlaybackMetricSink
import com.retrofm.android.telemetry.StreamTraceSink
import com.retrofm.android.telemetry.selectHeaders
import com.retrofm.android.telemetry.resolvedHostOf
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber

class PlayerManager(
    context: Context,
    private val scope: CoroutineScope,
    metricSink: PlaybackMetricSink = PlaybackMetricSink.NONE,
    /** The stream's connection traces, fed from [LoadEventListener] and `onPlayerError`. */
    private val traceSink: StreamTraceSink = StreamTraceSink.NONE,
) {
    /**
     * The playback metrics, fed from [PlayerEventListener] — the one place that sees every
     * state, isPlaying and error transition — and from the Cast watchdog's escalations, which
     * are failures the player itself never reports.
     */
    private val meter = PlaybackMeter(metricSink) { SystemClock.elapsedRealtime() }

    private var reconnectAttempts = 0
    private var reconnectJob: Job? = null
    private var wasPlayingBeforeError = false

    /**
     * Tells a hand-over this app asked for (the stall watchdog rescuing a dead receiver, which
     * must resume audibly) from one it did not (the session dropping, which must not). The rule
     * and the claim's lifetime live in the class so they can be tested; see
     * [RetroFmConfig.CAST_RESUME_LOCALLY_ON_SESSION_LOSS] for why the default is to stay quiet.
     */
    private val handOverPolicy =
        CastHandOverPolicy(RetroFmConfig.CAST_RESUME_LOCALLY_ON_SESSION_LOSS)

    /**
     * Armed while the Cast receiver is stalled; see [RetroFmConfig.CAST_STALL_RECOVER_MS].
     *
     * Deliberately *not* restarted by state churn: the 2026-08-22 failure flapped READY/IDLE
     * three times in two seconds, and a timer reset on every transition would have kept the
     * watchdog from ever firing. It is armed once when the stall starts and cancelled only
     * when playback actually resumes, the route goes local, or the user stops.
     */
    private var castStallJob: Job? = null

    private val castStallWatchdog = CastStallWatchdog(
        recoverAfterMs = RetroFmConfig.CAST_STALL_RECOVER_MS,
        handBackAfterMs = RetroFmConfig.CAST_STALL_HANDBACK_MS,
        handBackEnabled = RetroFmConfig.CAST_HANDBACK_ENABLED
    )

    private val appContext = context.applicationContext

    /**
     * Reads the receiver's side of a Cast failure; null on every build that has no Cast.
     *
     * Assigned inside the branch that builds the [CastPlayer] rather than here, because
     * [CastReceiverProbe] touches `com.google.android.gms` and `:automotive` strips that group
     * — constructing it unconditionally would fail class verification on the car. It must also
     * be declared *before* [player], whose initializer assigns it: a property initializer that
     * ran afterwards would overwrite the assignment with null.
     */
    private var castProbe: CastReceiverProbe? = null

    private val exoPlayer: ExoPlayer = ExoPlayer.Builder(
        context,
        DefaultMediaSourceFactory(
            DefaultDataSource.Factory(
                context,
                DefaultHttpDataSource.Factory()
                    .setConnectTimeoutMs(RetroFmConfig.STREAM_CONNECT_TIMEOUT_MS)
                    .setReadTimeoutMs(RetroFmConfig.STREAM_READ_TIMEOUT_MS)
            )
        ).setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(6))
    )
        .setLoadControl(
            // Live stream: the buffer can never grow beyond what the server has sent, so the
            // only meaningful knobs are the start and resume thresholds (see RetroFmConfig).
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                    DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                    RetroFmConfig.BUFFER_FOR_PLAYBACK_MS,
                    RetroFmConfig.BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
                )
                .build()
        )
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .setUsage(C.USAGE_MEDIA)
                .build(),
            true
        )
        .setHandleAudioBecomingNoisy(true)
        .build()
        .also { it.addAnalyticsListener(LoadEventListener()) }

    /**
     * The player the [MediaLibrarySession] is built on. When Google Play services and the
     * Cast meta-data are present (the phone build), this is a unified [CastPlayer] that wraps
     * [exoPlayer] as its local player and switches automatically to a Cast device when a route
     * is selected — no manual player swapping. On builds without Cast activation (`:automotive`,
     * or any device without Play services) `CastContext` initialization throws and we fall back
     * to plain [exoPlayer], keeping local-only playback working.
     *
     * All playback control is routed through this property: when not casting, [CastPlayer]
     * delegates to the wrapped [exoPlayer]; when casting, it targets the receiver.
     */
    val player: Player = PlayGatedPlayer(
        if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)) {
            // Never probe Cast on Automotive OS — the phone APK can be installed in cars via the
            // Play device catalog, and the cast framework then nags about the car's Play services
            // version. Casting from a car makes no sense anyway.
            exoPlayer
        } else {
            try {
                CastPlayer.Builder(context)
                    .setLocalPlayer(exoPlayer)
                    // Mostly observation — the hand-over runs Media3's way except for the
                    // position going TO the receiver and playWhenReady coming back. The
                    // route was previously visible just as onDeviceInfoChanged *after* the
                    // fact, which is how a transfer back to a not-yet-ready receiver read as
                    // "the app went silent for no reason" (2026-08-22). There is no veto here:
                    // transferState is called while the switch happens, so this cannot delay
                    // or refuse it — the recovery for a receiver that will not start is the
                    // stall watchdog below.
                    .setTransferCallback { from, to ->
                        val fromRemote = describePlayer(from) == "REMOTE"
                        val toRemote = describePlayer(to) == "REMOTE"
                        // The receiver's model closes a gap the agent notes (AGENTS.md) carried
                        // since 2026-08-23: neither this line nor the LOAD payload said which device
                        // a session was on, so a Nest Hub and a speaker could not be told apart
                        // afterwards. Only on the way out — coming back the session is already
                        // gone and the answer would be "unknown" every time.
                        if (toRemote) {
                            Timber.tag(TAG).i(
                                "cast transfer: %s -> %s (state=%d playWhenReady=%b) receiver=%s",
                                describePlayer(from), describePlayer(to),
                                from.playbackState, from.playWhenReady,
                                castProbe?.deviceModel() ?: "unknown"
                            )
                        } else {
                            Timber.tag(TAG).i(
                                "cast transfer: %s -> %s (state=%d playWhenReady=%b)",
                                describePlayer(from), describePlayer(to),
                                from.playbackState, from.playWhenReady
                            )
                        }
                        // Watch the receiver for exactly as long as it has the audio. Attaching
                        // here rather than on a SessionManagerListener keeps the whole Cast
                        // lifecycle on the one seam this class already owns.
                        if (toRemote) castProbe?.attach() else castProbe?.detach()
                        // DEFAULT is PlayerTransferState.fromPlayer(from).setToPlayer(to), which
                        // calls setMediaItems(items, index, from.currentPosition) — read from the
                        // 1.10.1 bytecode. On this live stream that position is just how long
                        // the phone had been playing, and the receiver cannot honour it: it
                        // reached READY ~1.6 s after the LOAD, fell back to BUFFERING 0.5 s
                        // later and sat silent until the stall watchdog's re-load, 3 of 3
                        // transfers on 2026-10-05. Going TO the receiver, cross with the
                        // default position instead, which for a live item is the live edge.
                        // Coming back keeps DEFAULT: the local player handles its own position.
                        val state = PlayerTransferState.builderFromPlayer(from)
                        if (toRemote) {
                            Timber.tag(TAG).d(
                                "cast transfer: dropping local position %d ms, receiver starts at the live edge",
                                from.currentPosition
                            )
                            state.setCurrentPosition(C.TIME_UNSET)
                        }
                        state.build().setToPlayer(to)
                        // DEFAULT carries playWhenReady across, which is right coming FROM the
                        // phone and wrong coming back TO it: the receiver streams on its own, so
                        // a phone that walks out of Wi-Fi range loses only the remote control
                        // while the speakers keep playing. See
                        // RetroFmConfig.CAST_RESUME_LOCALLY_ON_SESSION_LOSS for the field case
                        // and for why stopping the cast by hand pauses too.
                        val silence = handOverPolicy.silenceOnHandOver(
                            fromRemote = fromRemote,
                            toRemote = toRemote
                        )
                        if (silence && to.playWhenReady) {
                            Timber.tag(TAG).i(
                                "cast session ended without us asking — staying paused on this device"
                            )
                            to.playWhenReady = false
                        }
                    }
                    .setRemotePlayer(
                        RemoteCastPlayer.Builder(context)
                            // Marks the stream LIVE for the receiver; the default converter's
                            // BUFFERED type left the Default Media Receiver loading forever.
                            .setMediaItemConverter(RetroFmMediaItemConverter())
                            .build()
                    )
                    .build()
                    // Only once the CastPlayer exists, so `castProbe != null` means exactly
                    // "this build casts". Created before the builder it would survive a failed
                    // build and make "no probe" in a log line mean two different things.
                    .also { castProbe = CastReceiverProbe(appContext) }
            } catch (e: Exception) {
                // No Play services / no cast meta-data (e.g. :automotive) → local-only.
                exoPlayer
            }
        }
    ).apply {
        setMediaItem(MediaItemTree.getStationItem())
        addListener(PlayerEventListener())
    }

    /**
     * Gates every network-touching player transition on the user actually wanting playback.
     *
     * The car's media host calls prepare() on the session the moment it binds at boot — a
     * prefetch. Un-gated, that opened the live stream minutes before the user pressed play:
     * data spent, artwork fetched, and — worst — the connect-time preroll ad announced its ICY
     * marker while playWhenReady was still false, so the marker was ignored and the buffered
     * preroll later played UNMUTED when the user finally pressed play. That is why ad handling
     * looked intermittent: it depended on whether the boot prefetch or the user opened the
     * stream.
     *
     * Rules, applying to every control surface (car UI, phone UI, voice, media buttons) because
     * the session drives this wrapped player directly:
     *  - prepare() is a no-op until playback is requested — nothing touches the network before
     *    play. Play flows that prepare-then-play still work: the play half prepares itself.
     *  - play (= setPlayWhenReady(true)) self-prepares from IDLE/ENDED, and a resume from pause
     *    first seeks to the live edge — the radio convention (never replay a stale buffer),
     *    and the invariant clearAdState-on-pause relies on.
     */
    private inner class PlayGatedPlayer(delegate: Player) : ForwardingPlayer(delegate) {
        override fun prepare() {
            if (!playWhenReady) {
                Timber.tag(TAG).d("prepare gated — playback not requested yet")
                return
            }
            super.prepare()
        }

        override fun play() = setPlayWhenReady(true)

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (!playWhenReady) {
                super.setPlayWhenReady(false)
                return
            }
            when {
                playbackState == Player.STATE_IDLE -> {
                    noteStreamAction("prepare", "play pressed from IDLE")
                    super.setPlayWhenReady(true)
                    super.prepare()
                }
                playbackState == Player.STATE_ENDED -> {
                    noteStreamAction("seek+prepare", "play pressed from ENDED")
                    super.seekToDefaultPosition()
                    super.setPlayWhenReady(true)
                    super.prepare()
                }
                !this.playWhenReady -> {
                    // Resume from pause: back to the live edge, never the stale buffer.
                    noteStreamAction("seek", "resume from pause — to the live edge")
                    super.seekToDefaultPosition()
                    super.setPlayWhenReady(true)
                }
                else -> super.setPlayWhenReady(true)
            }
        }
    }

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    // Fire on VALIDATED internet, not mere availability. The car's modem reports the network
    // "available" seconds before it can actually reach the stream, so onAvailable retried too
    // early (and then the reconnect loop backed off past the point where real internet arrived).
    // NET_CAPABILITY_VALIDATED is the "the internet actually works now" signal. Also fires for
    // the current network at registration — harmless: with no player error it's a no-op.
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            Timber.tag("Network").d(
                "capabilities: %s internet=%b validated=%b",
                describeCapabilities(caps), internet, validated
            )
            if (validated) {
                scope.launch { retryNowIfRecovering() }
            }
        }

        override fun onAvailable(network: Network) {
            Timber.tag("Network").d("network available (%s)", describeTransports(network))
        }

        override fun onLost(network: Network) {
            Timber.tag("Network").w("network lost (%s)", describeTransports(network))
        }
    }

    init {
        // Loudness alignment with normalized services — on the local player only, so a Cast
        // receiver's level is untouched. The ad-mute logic captures/restores player.volume
        // generically, so this baseline flows through it unchanged.
        exoPlayer.volume = RetroFmConfig.PLAYER_BASE_GAIN
        connectivityManager.registerDefaultNetworkCallback(networkCallback)
        logNetworkSnapshot()
    }

    /**
     * Which link this is — the field the 2026-08-29 investigation needed and did not have.
     *
     * The symptom to explain was "I leave Wi-Fi and playback goes strange", and the record said
     * only `network lost` / `network available`. Because the callback is registered for the
     * *default* network, a Wi-Fi → cellular handover appears as a bare `network available` for a
     * different link with no `lost` beside it (2026-08-29 18:53:02), which is unreadable without
     * the transport.
     *
     * Reports `unknown` rather than guessing when the capabilities are gone — which is the norm
     * in [ConnectivityManager.NetworkCallback.onLost], since the network has already been torn
     * down by the time it is called. A confident wrong transport would be worse than the gap.
     */
    private fun describeTransports(network: Network): String =
        connectivityManager.getNetworkCapabilities(network)
            ?.let { describeCapabilities(it) } ?: "unknown"

    private fun describeCapabilities(caps: NetworkCapabilities): String = buildList {
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cellular")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("ethernet")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("vpn")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) add("bluetooth")
    }.joinToString("+").ifEmpty { "other" }

    /** One-shot snapshot of connectivity at process start — tests whether the car has real
     *  internet the moment it launches us (the suspected trigger for launch-time verification). */
    private fun logNetworkSnapshot() {
        val net = connectivityManager.activeNetwork
        val caps = net?.let { connectivityManager.getNetworkCapabilities(it) }
        Timber.tag("Network").i(
            "startup snapshot: %s activeNetwork=%b internet=%b validated=%b",
            caps?.let { describeCapabilities(it) } ?: "unknown",
            net != null,
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        )
    }

    fun release() {
        connectivityManager.unregisterNetworkCallback(networkCallback)
        reconnectJob?.cancel()
        castStallJob?.cancel()
        castProbe?.detach()
        // CastPlayer.release() also releases the wrapped local player (ExoPlayer supports
        // COMMAND_RELEASE), so releasing `player` alone is correct in both the cast and the
        // local-fallback case — no separate exoPlayer.release() (verified for media3 1.10.1).
        player.release()
    }

    /** Swaps in updated metadata (title/artist/artwork) without interrupting the live stream. */
    fun updateMediaItem(item: MediaItem) {
        player.replaceMediaItem(0, item)
    }

    /**
     * Connectivity came back: skip the remaining backoff and retry immediately instead of
     * waiting out the timer. Only acts when an error interrupted actual playback — never
     * re-opens the stream when the user had paused.
     */
    private fun retryNowIfRecovering() {
        val waitingToReconnect = reconnectJob?.isActive == true || player.playerError != null
        if (!waitingToReconnect || !wasPlayingBeforeError) return
        // playWhenReady is the live truth — the user may have paused since the error.
        if (!player.playWhenReady) return
        reconnectJob?.cancel()
        reconnectAttempts = 0
        noteStreamAction("prepare", "validated internet returned — retrying now")
        player.prepare()
        player.play()
    }

    private fun scheduleReconnect() {
        // Keep retrying for as long as playback is wanted rather than giving up after a fixed
        // count. The car frequently powers on before its modem has validated internet, and the
        // old hard cap (~1 min) left the stream dead — buffer drains, then silence until a
        // manual restart. Backoff escalates to RECONNECT_BACKOFF_MS.last() and holds there; the
        // validated-internet callback (onCapabilitiesChanged) short-circuits the wait the moment
        // the connection is real. When the user has paused, wasPlayingBeforeError is false and
        // we don't loop.
        if (!wasPlayingBeforeError) return
        val delayMs = RetroFmConfig.RECONNECT_BACKOFF_MS.getOrElse(reconnectAttempts) {
            RetroFmConfig.RECONNECT_BACKOFF_MS.last()
        }
        reconnectAttempts++
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(delayMs)
            // The user may have pressed pause while we waited — a paused player must stay quiet.
            if (!player.playWhenReady) return@launch
            // prepare() reopens the live stream at the live edge, so recovery is never stale.
            // On the cast route this re-loads the stream on the receiver — acceptable.
            noteStreamAction("prepare", "reconnect backoff attempt $reconnectAttempts")
            player.prepare()
            player.play()
        }
    }

    /**
     * Records who asked for a seek or a re-open, so `discontinuity SEEK` in the log has a named
     * caller instead of an argument about it. Every deliberate call site goes through this; a
     * discontinuity with no line beside it was the player's own doing.
     */
    private fun noteStreamAction(verb: String, cause: String) {
        Timber.tag(TAG).d("stream %s — %s", verb, cause)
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
     * logged separately by [LoadEventListener], which is the only place it is actually known.
     */
    private fun describeHttpStatus(error: Throwable?): String =
        httpStatusOf(error)?.let { " http=$it" } ?: ""

    /** The HTTP status behind [error], or null when the cause was not an HTTP response. */
    private fun httpStatusOf(error: Throwable?): Int? {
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

    private fun feedMeter() {
        meter.update(player.playWhenReady, player.playbackState, player.isPlaying, onRemoteRoute())
    }

    /**
     * Records every load attempt that failed, including the ones the player swallows.
     *
     * [DefaultLoadErrorHandlingPolicy] retries six times before any of it reaches
     * `onPlayerError`, so until now a burst of failures and a single clean failure looked
     * identical from the sink — the 2026-08-29 investigation into 30 `BUFFERING -> READY` round
     * trips could not tell a quiet loader retry from a seek, and stalled there.
     *
     * This is the one place the **resolved** URI is known: Media3 builds [LoadEventInfo] with
     * `StatsDataSource.getLastOpenedUri()`, i.e. the host after the 302, so a Revma edge node
     * is named here and nowhere else. Only the host is logged — the full edge URL carries a
     * token and would be both long and credential-ish on the wire.
     *
     * DEBUG on purpose. A long tunnel can produce six of these per reconnect attempt and the
     * backoff keeps reconnecting, so at WARN this would be exactly the kind of loop that filled
     * the 4 KB ingest batches. The decisive fact — the status code — is on the WARN line above.
     */
    private inner class LoadEventListener : AnalyticsListener {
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
            Timber.tag(TAG).d(
                "load error %s%s from %s after %d ms%s",
                error.javaClass.simpleName,
                describeHttpStatus(error),
                loadEventInfo.uri.host ?: "?",
                loadEventInfo.loadDurationMs,
                if (wasCanceled) " (canceled)" else ""
            )
        }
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
        return LoadEnd(
            outcome = outcome,
            resolvedHost = resolvedHostOf(
                opened = error == null || http?.type == HttpDataSource.HttpDataSourceException.TYPE_READ ||
                    http?.type == HttpDataSource.HttpDataSourceException.TYPE_CLOSE,
                uriHost = info.uri.host,
            ),
            httpStatus = invalid?.responseCode,
            bytes = info.bytesLoaded,
            loadMs = info.loadDurationMs,
            errorType = error?.javaClass?.simpleName,
            errorCode = dataSource?.let { PlaybackException.getErrorCodeName(it.reason) },
            ioPhase = when (http?.type) {
                HttpDataSource.HttpDataSourceException.TYPE_OPEN -> "OPEN"
                HttpDataSource.HttpDataSourceException.TYPE_READ -> "READ"
                HttpDataSource.HttpDataSourceException.TYPE_CLOSE -> "CLOSE"
                else -> null
            },
            headers = selectHeaders(headers),
        )
    }

    private fun describePlayer(p: Player): String =
        if (p.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE) "REMOTE" else "LOCAL"

    private fun onRemoteRoute(): Boolean =
        player.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE

    /** Playback is wanted, the receiver has it, and nothing is coming out. */
    private fun castStalled(): Boolean = onRemoteRoute() && player.playWhenReady && !player.isPlaying

    /**
     * Arms or cancels the Cast stall watchdog after any event that could change the answer.
     *
     * The decision lives in [CastStallWatchdog] so it can be tested; this only feeds it the
     * player's condition and carries out what it returns. While a stall is running the state
     * is re-fed on a short poll, because the escalation is time-based and the receiver can
     * stay silent without emitting a single further event — which is exactly what happened on
     * 2026-08-21.
     */
    private fun updateCastStallWatchdog() {
        castStallWatchdog.update(onRemoteRoute(), player.playWhenReady, player.isPlaying)
        if (!castStalled()) {
            castStallJob?.cancel()
            castStallJob = null
            return
        }
        if (castStallJob?.isActive == true) return      // already counting — never restart it
        castStallJob = scope.launch {
            while (true) {
                delay(RetroFmConfig.CAST_STALL_POLL_MS)
                castStallWatchdog.update(onRemoteRoute(), player.playWhenReady, player.isPlaying)
                // Read before due(), which clears the clock when it hands back. The number is
                // the point: it is what showed a re-load firing at 139 s instead of 45
                // (2026-08-23), so it belongs on BOTH escalation lines — otherwise the next
                // one has to be diagnosed by subtracting log timestamps.
                val stalledSeconds = castStallWatchdog.stalledMs / 1000
                when (castStallWatchdog.due()) {
                    CastStallWatchdog.Action.NONE -> if (!castStalled()) return@launch
                    CastStallWatchdog.Action.RELOAD -> {
                        // The receiver's own state belongs on this line, not a separate one:
                        // "silent 45 s" alone cannot say whether the receiver failed to fetch
                        // the stream (IDLE/ERROR) or is still trying (BUFFERING), which is the
                        // distinction the 2026-09-21 investigation had to get from the CDN.
                        Timber.tag(TAG).w(
                            "cast receiver silent %d s — re-loading the stream (%s)",
                            stalledSeconds, castProbe?.describe() ?: "no probe"
                        )
                        // Reuse the error path's notion of "playback was wanted", so a later
                        // failure lands in the same reconnect machinery, not a parallel one.
                        wasPlayingBeforeError = true
                        meter.watchdogEscalation(PlaybackMeter.REASON_CAST_RELOAD)
                        noteStreamAction("prepare", "cast stall watchdog re-load")
                        player.prepare()
                        player.play()
                    }
                    CastStallWatchdog.Action.HAND_BACK -> {
                        Timber.tag(TAG).w(
                            "cast receiver still silent %d s (%s) — handing playback back to this device",
                            stalledSeconds, castProbe?.describe() ?: "no probe"
                        )
                        meter.watchdogEscalation(PlaybackMeter.REASON_CAST_HAND_BACK)
                        handBackToLocal()
                        return@launch
                    }
                }
            }
        }
    }

    /**
     * Ends the Cast session so [CastPlayer] falls back to the local player.
     *
     * Isolated in its own function and guarded: `:automotive` strips the whole
     * `com.google.android.gms` group, so CastContext does not exist there. It can only be
     * reached from the remote route, which that build never enters, but a lone method keeps a
     * failed class resolution from touching anything else.
     */
    private fun handBackToLocal() {
        // Claim this hand-over before ending the session: the transfer callback fires from
        // inside endCurrentSession, so setting the flag afterwards would be too late and the
        // watchdog's rescue would arrive muted — the one case where local audio is the point.
        handOverPolicy.handBackRequested()
        try {
            CastContext.getSharedInstance(appContext).sessionManager.endCurrentSession(true)
        } catch (e: Exception) {
            // No transfer callback will fire, so the claim above must not survive: left set, it
            // would exempt the *next* hand-over — which is the unrequested one this exists to
            // silence.
            handOverPolicy.handBackAbandoned()
            Timber.tag(TAG).w("could not end the cast session: %s", e.javaClass.simpleName)
        }
    }

    private inner class PlayerEventListener : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            val name = when (playbackState) {
                Player.STATE_IDLE -> "IDLE"
                Player.STATE_BUFFERING -> "BUFFERING"
                Player.STATE_READY -> "READY"
                Player.STATE_ENDED -> "ENDED"
                else -> "?$playbackState"
            }
            Timber.tag(TAG).d("playbackState=%s playWhenReady=%b", name, player.playWhenReady)
            if (playbackState == Player.STATE_READY) {
                reconnectAttempts = 0
            }
            updateCastStallWatchdog()
            feedMeter()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            Timber.tag(TAG).i("isPlaying=%b", isPlaying)
            updateCastStallWatchdog()
            feedMeter()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            Timber.tag(TAG).d("playWhenReady=%b reason=%d", playWhenReady, reason)
            updateCastStallWatchdog()
            feedMeter()
        }

        // The route itself decides whether the watchdog applies at all.
        override fun onDeviceInfoChanged(deviceInfo: DeviceInfo) {
            updateCastStallWatchdog()
            feedMeter()
        }

        /**
         * Why the playback position jumped — the field this log could not answer on 2026-08-29.
         *
         * After a Cast session dropped, the phone logged 30 `BUFFERING -> READY` round trips,
         * 29 of them completing in **≤0.1 s** and eighteen of them exactly 2 s apart. A 10 s
         * `BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS` cannot be satisfied in 100 ms from a live
         * realtime source, so those were not rebuffers — but nothing recorded whether the
         * buffer was thrown away by a seek or the loader was quietly retrying underneath
         * ([DefaultLoadErrorHandlingPolicy] swallows six attempts before raising anything).
         * The two have completely different fixes and the record could not tell them apart.
         *
         * `SEEK` here means someone called for it and [noteStreamAction]'s lines name who;
         * `INTERNAL` means the player did it to itself, which is the loader's signature.
         */
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            val name = when (reason) {
                Player.DISCONTINUITY_REASON_AUTO_TRANSITION -> "AUTO_TRANSITION"
                Player.DISCONTINUITY_REASON_SEEK -> "SEEK"
                Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT -> "SEEK_ADJUSTMENT"
                Player.DISCONTINUITY_REASON_SKIP -> "SKIP"
                Player.DISCONTINUITY_REASON_REMOVE -> "REMOVE"
                Player.DISCONTINUITY_REASON_INTERNAL -> "INTERNAL"
                else -> "?$reason"
            }
            Timber.tag(TAG).d(
                "discontinuity %s %d -> %d s", name,
                oldPosition.positionMs / 1000, newPosition.positionMs / 1000
            )
        }

        override fun onPlayerError(error: PlaybackException) {
            Timber.tag(TAG).w(
                "player error %s%s (reconnect attempt %d, playWhenReady=%b)",
                error.errorCodeName, describeHttpStatus(error),
                reconnectAttempts, player.playWhenReady
            )
            wasPlayingBeforeError = player.playWhenReady
            meter.playerError(error.errorCodeName, httpStatusOf(error))
            traceSink.playerError(error.errorCodeName, httpStatusOf(error), reconnectAttempts, onRemoteRoute())
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                noteStreamAction("seek+prepare", "fell behind the live window")
                player.seekToDefaultPosition()
                player.prepare()
                return
            }
            scheduleReconnect()
        }
    }

    private companion object {
        const val TAG = "Playback"

        /** Depth bound for [describeHttpStatus]'s walk up the cause chain. */
        const val MAX_CAUSE_DEPTH = 8
    }
}
