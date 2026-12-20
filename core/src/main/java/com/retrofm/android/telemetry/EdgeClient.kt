package com.retrofm.android.telemetry

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * What the edge's answer means for the bytes that were sent. The mapping is the edge's
 * contract (telemetry-edge README, home-server TELEMETRY-DESIGN §4.2), decided in [classify].
 */
sealed interface EdgeResult {
    data object Ok : EdgeResult

    /**
     * The same bytes will be refused every time — retrying cannot help, so they are dropped.
     * [auth] marks the refusals that will also refuse *everything else* (a wrong key, a missing
     * Access token): the caller backs off rather than re-asking every flush.
     */
    data class Drop(val status: Int, val why: String, val auth: Boolean) : EdgeResult

    /** 413: the body is too large for the path. Never resend it unchanged — split it. */
    data object TooLarge : EdgeResult

    /** Worth retrying later. [afterMs] is the edge's own Retry-After, when it sent one. */
    data class Retry(val afterMs: Long?, val why: String) : EdgeResult
}

/**
 * Pure: the edge's status code → what to do with the batch.
 *
 * The redirect row is the one that passes silently if it is wrong. Cloudflare Access answers a
 * request without a valid service token with a **302 to its login page**; a client that follows
 * it reads the login page's 200 as "shipped" and drops the lines without a trace. The old
 * client learned that against applogs (see its history); [EdgeClient] never follows redirects,
 * and this treats any 3xx as an auth refusal.
 *
 * The same table reads the native path's answers (home-server GRAFANA-STACK U2/U3), where
 * Access is in front as before and Alloy's OTLP receiver behind it. Its refusals were measured
 * there (the U2 canaries, home-server `docs/planning/evidence/2026-12-05-grafana-stack-u2-canaries.md`):
 * a ~2.7 MB body was answered **400, not 413** (which layer answered was not shown; the
 * receiver's 1 MiB limit is the likely one), so it is dropped rather than split. Batches are
 * capped well under that ([TelemetryLimits.maxBatchBytes], before gzip), so the split only ever
 * mattered on the edge. A store over its tenant's rate answers 429 through the receiver (seen
 * there too), which is a [EdgeResult.Retry] as on the edge. The `why` texts name the edge's meanings; on the native
 * path a 401 or 403 is not expected at all and its text is the edge's guess.
 */
internal fun classify(code: Int, retryAfterMs: Long?): EdgeResult = when {
    code in 200..299 -> EdgeResult.Ok
    code in 300..399 -> EdgeResult.Drop(code, "redirected — Access refused the service token", auth = true)
    code == 401 -> EdgeResult.Drop(code, "unknown source key", auth = true)
    code == 403 -> EdgeResult.Drop(code, "signal not declared for this source", auth = false)
    code == 413 -> EdgeResult.TooLarge
    code == 429 -> EdgeResult.Retry(retryAfterMs, "rate limited")
    code == 408 -> EdgeResult.Retry(retryAfterMs, "request timeout")
    code in 500..599 -> EdgeResult.Retry(retryAfterMs, "edge or store trouble ($code)")
    // 415 (media type), 422 (malformed) and anything else in 4xx: the bytes are the problem.
    else -> EdgeResult.Drop(code, "refused", auth = false)
}

/** `{"source":"retro-fm","level":"WARN","flush_interval_s":30}` from `GET /v1/config`. */
@Serializable
internal data class EdgeConfig(
    val level: String? = null,
    @SerialName("flush_interval_s") val flushIntervalS: Long? = null,
)

/**
 * The HTTP half of the ingest contract: OTLP/HTTP protobuf bodies (gzip — the edge and the
 * native receiver each allow ≤ 1 MiB), redirects never followed. To the edge, three headers on
 * every request (the source key and the shared Access token); to the native paths, when the
 * build carries this source's own Access token ([native]), that token alone. `GET /v1/config`
 * always goes to the edge with the edge's credentials: the plan's D4 keeps telemetry-edge as
 * the config service, behind the shared token, on both clusters.
 *
 * Never logs through Timber: a TelemetryTree would loop back into it. Its own diagnostics go to
 * the caller as [EdgeResult]s.
 */
class EdgeClient internal constructor(
    baseUrl: String,
    private val sourceKey: String,
    private val accessClientId: String,
    private val accessClientSecret: String,
    private val nativeClientId: String,
    private val nativeClientSecret: String,
    private val http: OkHttpClient,
) {
    constructor(
        baseUrl: String,
        sourceKey: String,
        accessClientId: String,
        accessClientSecret: String,
        nativeClientId: String = "",
        nativeClientSecret: String = "",
    ) : this(baseUrl, sourceKey, accessClientId, accessClientSecret, nativeClientId, nativeClientSecret, defaultHttpClient())

    /**
     * True when the build carries this source's own Access token (both halves): logs, metrics and
     * spans then go to the native ingest path (home-server GRAFANA-STACK U2/U3), the level still
     * to the edge. False keeps every request exactly as it was before U3. The release workflow
     * passes the native token since 2026-12-20; production's paths exist since home-server
     * GRAFANA-STACK U6 (2026-12-19), where the edge ingest has no store, and production's
     * `/v1/traces` admits this source's own token since home-server PR #146 (2026-12-20, the
     * first half of GRAFANA-STACK U7), so a native-path build's spans arrive there and an
     * edge-path build's are refused (302) as on the lab (see [postTraces]).
     */
    val native: Boolean = nativeClientId.isNotBlank() && nativeClientSecret.isNotBlank()

    private val base = baseUrl.trimEnd('/')
    private val sendAccess = accessClientId.isNotBlank() && accessClientSecret.isNotBlank()

    fun postLogs(body: ByteArray): EdgeResult =
        if (native) postNative("$NATIVE_SOURCE_PREFIX/v1/logs", body) else post("/v1/logs", body)

    fun postMetrics(body: ByteArray): EdgeResult =
        if (native) postNative("$NATIVE_SOURCE_PREFIX/v1/metrics", body) else post("/v1/metrics", body)

    /**
     * Spans, to Tempo rather than the edge. When admitted, they end at the Alloy receiver that
     * sets the tenant `retro-fm` (home-server GRAFANA-STACK U2 on the lab, U6-B on production);
     * the Access token differs. Both clusters' `/v1/traces` admit only this source's own
     * `telemetry-retro-fm` — the lab since U2, production since home-server PR #146 (2026-12-20,
     * the first half of GRAFANA-STACK U7) — so a native-path build's spans reach the receiver on
     * both while an edge-path build's shared token is refused before it (302). Spans from 1.0.75
     * arrived in production Tempo on 2026-12-20 23:39.
     */
    fun postTraces(body: ByteArray): EdgeResult =
        if (native) postNative("/v1/traces", body) else post("/v1/traces", body)

    private fun Request.Builder.authorize(): Request.Builder = apply {
        header("Authorization", "Bearer $sourceKey")
        if (sendAccess) {
            header("CF-Access-Client-Id", accessClientId)
            header("CF-Access-Client-Secret", accessClientSecret)
        }
    }

    /**
     * Only the source's own Access token. Access is the whole identity on the native path (the
     * route picks the receiver and the receiver the tenant), so the edge's source key would be
     * read by nothing there; it is not sent where nothing needs it.
     */
    private fun Request.Builder.authorizeNative(): Request.Builder = apply {
        header("CF-Access-Client-Id", nativeClientId)
        header("CF-Access-Client-Secret", nativeClientSecret)
    }

    internal fun post(path: String, body: ByteArray): EdgeResult = send(path, body) { authorize() }

    private fun postNative(path: String, body: ByteArray): EdgeResult = send(path, body) { authorizeNative() }

    /**
     * One wire for both paths, so the redirect rule, gzip and the classification of an answer
     * cannot differ between them: Access sits in front of both and refuses with the same 302.
     */
    private fun send(path: String, body: ByteArray, auth: Request.Builder.() -> Request.Builder): EdgeResult {
        val request = Request.Builder()
            .url(base + path)
            .auth()
            .header("Content-Encoding", "gzip")
            .post(gzip(body).toRequestBody(PROTOBUF))
            .build()
        return try {
            http.newCall(request).execute().use { classify(it.code, retryAfterMs(it)) }
        } catch (e: IOException) {
            // DNS, connect, TLS, a dead socket: the car's modem does all of these mid-drive.
            EdgeResult.Retry(null, "transport: ${e.javaClass.simpleName}")
        }
    }

    /**
     * `GET /v1/config`. Returns the parsed answer, or the [EdgeResult] that explains why there
     * is none — a refusal here means the same refusal for every POST, so callers treat it alike.
     */
    internal fun fetchConfig(): Pair<EdgeConfig?, EdgeResult> {
        val request = Request.Builder().url("$base/v1/config").authorize().get().build()
        return try {
            http.newCall(request).execute().use { response ->
                val result = classify(response.code, retryAfterMs(response))
                if (result != EdgeResult.Ok) return null to result
                val text = response.body?.string().orEmpty()
                val parsed = runCatching { json.decodeFromString(EdgeConfig.serializer(), text) }.getOrNull()
                    ?: return null to EdgeResult.Drop(response.code, "unparseable config", auth = false)
                parsed to result
            }
        } catch (e: IOException) {
            null to EdgeResult.Retry(null, "transport: ${e.javaClass.simpleName}")
        }
    }

    internal companion object {
        /**
         * The source's own path prefix on the ingest host: home-server
         * `clusters/base/telemetry/sources/retro-fm.yaml`, `native.receivers[].paths` (logs and
         * metrics; traces keep `/v1/traces`). A shipped contract on that side: renaming it there
         * strands every installed build, so it changes there by adding a path, never here alone.
         */
        const val NATIVE_SOURCE_PREFIX = "/retro-fm"

        private val PROTOBUF = "application/x-protobuf".toMediaType()
        private val json = Json { ignoreUnknownKeys = true }

        /** A Retry-After past this is not honoured literally — an hour of silence is enough. */
        const val MAX_RETRY_AFTER_MS = 60 * 60_000L

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            // Never follow: see [classify]. A followed Access redirect reads as success.
            .followRedirects(false)
            .followSslRedirects(false)
            // The car's first request after a modem comes up can need a full retransmitted SYN
            // series to connect (now-playing-metadata skill, "The car's link, not the API, decides
            // whether art appears"); 10 s covers it, and nothing waits.
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()

        fun gzip(bytes: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(bytes.size / 4 + 64)
            GZIPOutputStream(out).use { it.write(bytes) }
            return out.toByteArray()
        }

        /** Retry-After as delta-seconds or an HTTP date, capped; null when absent or unreadable. */
        fun retryAfterMs(response: Response): Long? {
            val raw = response.header("Retry-After") ?: return null
            val ms = raw.trim().toLongOrNull()?.let { it * 1000 }
                ?: response.headers.getDate("Retry-After")?.let { it.time - System.currentTimeMillis() }
                ?: return null
            return ms.coerceIn(0, MAX_RETRY_AFTER_MS)
        }
    }
}
