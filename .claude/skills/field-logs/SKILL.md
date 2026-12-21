---
name: field-logs
description: How Retro FM's field logs and metrics leave the device over OpenTelemetry to home-server's telemetry ingest, and its stream-connection traces to Tempo, and how to read them - where they land, this app's queries, the ingest URL and CI secrets, the remote log level, how the client in core/src/main/java/com/retrofm/android/telemetry/ is built and why (EdgeClient, EdgeQueue, LogSpool, PlaybackMeter, SeverityGate, TelemetryTree, StreamTraces), and lessons on silent sinks and log lines. Use when debugging the car or phone from the field (the car has no adb), when adding or changing a log line, metric or span, or when touching anything under that telemetry package. The query tool itself is the seat's telemetry-query skill.
---

## Field logs

The app ships logs and three metrics over **OpenTelemetry** (OTLP/HTTP protobuf) to home-server's
**telemetry ingest** at `ingest.falle.se` (the telemetry edge before U6; the native Alloy paths
since); read them for car/phone debugging (the car has no adb). Unit U7 of home-server
`docs/planning/TELEMETRY-DESIGN.md` (signed off 2026-10-04), built 2026-10-04.

- **Where it lands:** on the Grafana stack since home-server GRAFANA-STACK U6 (2026-12-19),
  which removed the VictoriaLogs/VictoriaMetrics stores (`logs-apps`/`metrics-apps`): logs in
  Loki tenant `retro-fm` (30 d), metrics in Mimir tenant `retro-fm` (90 d), spans in Tempo
  tenant `retro-fm` (14 d), all in Grafana — production `https://logs.falle.se`, lab
  `https://logs-lab.falle.se` (off; see below). Logs: LogQL `{service_name="retro-fm"}`;
  `tag`, `session_id`, `service_version` and `detected_level` are structured metadata, so
  filter them in the pipeline, e.g. `{service_name="retro-fm"} | tag="Playback"` or
  `| session_id="<id>"` (measured 2026-12-20: a selector matcher on them matches nothing).
  Metrics: PromQL with `job="retro-fm"`, e.g.
  `retrofm_stream_connect_seconds_bucket{job="retro-fm"}`, `retrofm_playback_errors_total`,
  `retrofm_rebuffer_total`.
- **Reading them from the seat**, without Grafana: `telemetry-query check`, then e.g.
  `telemetry-query logs retro-fm '{service_name="retro-fm"} | tag="Playback"' --start "$(date -d '1 hour ago' +%s)"`
  or `telemetry-query metrics retro-fm 'retrofm_stream_connect_seconds_bucket{job="retro-fm"}'` or
  `telemetry-query traces retro-fm '{ name = "stream.episode" && span.stream.episode_end = "player_error" }' --start "$(date -d '7 days ago' +%s)" --end "$(date +%s)"`.
  The tool and its `telemetry-query` skill are installed on the dev seat by home-server
  (`bootstrap-dev.sh` §8); the skill says how to read an empty answer or an exit 1, and the
  queries above are the part that belongs to this app.
- **Ingest:** `RETROFM_TELEMETRY_URL` (production `https://ingest.falle.se` since home-server
  U9, 2026-10-04; lab `https://ingest-lab.falle.se`). Every request carries the source key and
  the Cloudflare Access service token (`RETROFM_TELEMETRY_KEY`, `RETROFM_TELEMETRY_CF_ID`,
  `RETROFM_TELEMETRY_CF_SECRET` → BuildConfig; CI secrets `TELEMETRY_*`). **The CI secrets hold
  the PRODUCTION values since 2026-10-04 18:47 UTC** (the operator piped them from home-server's
  ops into `gh secret set`, never displayed): release builds from then on report to
  `ingest.falle.se`. Builds released before that (1.0.67's first Play upload) carry the LAB
  values and report to `ingest-lab.falle.se` for as long as they are installed. The local
  `local.properties` is separate and names whichever edge the operator last put there.
  `gh secret list` shows when each was last set; it cannot show which edge they name. **A blank URL or key builds an app with telemetry off** — no
  exporter, no thread, no file, no request (`TelemetryTest` pins it). The edge stamps
  `service.name` from the key; what the app sends there is ignored.
- **The native ingest path (home-server GRAFANA-STACK U3, built 2026-12-05; logs and metrics on
  production since home-server GRAFANA-STACK U6, 2026-12-19, which removed the Victoria
  stores; spans on production since home-server PR #146, 2026-12-20, the first half of
  GRAFANA-STACK U7).** A build that also
  carries `RETROFM_TELEMETRY_NATIVE_CF_ID` and `RETROFM_TELEMETRY_NATIVE_CF_SECRET` (the Access
  service token `telemetry-retro-fm`, this source's own) posts logs to `/retro-fm/v1/logs`,
  metrics to `/retro-fm/v1/metrics` and spans to `/v1/traces`, with that token alone and no
  source key. Production's `/v1/traces` admits `telemetry-retro-fm` since 2026-12-20
  (home-server PR #146), so an edge-path build's shared token is refused there as on the lab;
  spans from 1.0.75 arrived in production Tempo on 2026-12-20 23:39 (dated state under "Stream
  traces (Tempo)" below). The lab token was made by home-server's `terraform/lab` (record
  `secrets/telemetry-retro-fm-lab.enc.yaml`); the release workflow passes
  `TELEMETRY_NATIVE_CF_ID` and `TELEMETRY_NATIVE_CF_SECRET` from production's token (record
  `secrets/telemetry-retro-fm-prod.enc.yaml`) since 2026-12-20, so a release built from a commit
  carrying that workflow change, with both secrets set, posts on the native paths. Behind
  Access, one Alloy receiver sets the tenant `retro-fm` in Loki, Mimir and Tempo whatever the
  client sends, for requests that reach it; `service.name` is then not overwritten by anyone. The level is still read from
  the edge's `/v1/config` with the four properties above (the plan's D4), so URL and key stay
  required. Absent either half, the build behaves exactly as before U3 — after U6 the edge
  ingest has no store and answers 503, so an edge-path build keeps retrying and spools logs on
  disk. The paths are home-server's declaration
  (`clusters/base/telemetry/sources/retro-fm.yaml`, `native`), so they are a contract like the
  metric names. Logcat says which one a build uses, once at start: `ingest: native paths (…)` or
  `ingest: edge paths (…)`.
  - Read it with the Grafana backend: the seat commands are under "Reading them from the
    seat" above. On the lab set `TELEMETRY_CLUSTER=lab` (the lab is off since home-server
    LONGHORN-PROD-D18, so it answers unknown until a rehearsal brings it back); in Grafana on
    `https://logs.falle.se` (production) and `https://logs-lab.falle.se` (lab), datasources
    `loki-retro-fm`, `mimir-retro-fm`, `traces-retro-fm`.
  - Refusals on that path: Access answers a wrong or revoked token 302, a refusal as on the edge;
    a ~2.7 MB body was answered **400, not 413** (home-server's U2 canaries; the layer was not
    shown), so it is dropped, not split; Loki's 429 over the tenant rate passes through and is
    retried. A metric name outside Alloy's allowlist is dropped there **inside a request answered
    200** (the same canaries), so a new metric is a
    change in `retro-fm.yaml` and `alloy-ingest.yaml` first, or it vanishes without a refusal.
- **Level:** the steady state is WARN. The operator raises it at the ingest host's `/admin`; the
  app reads `GET /v1/config` at start and every flush interval (30 s, from the same answer) and
  applies it **on the device** (`SeverityGate`): a record below the level is never sent, and
  nothing is sent before the first answer — records wait in memory/spool and are judged then.
  So DEBUG takes effect within one flush interval of the change. The edge returns to WARN when
  it restarts (the source declaration's own comment), so re-check the level before an
  investigation rather than assuming it is still DEBUG.
- **The old pipeline is retired from this repo** (applogs.falle.se, logsink-shim, the vendored
  `se.falle.logsink` client). **Removed 2026-10-04** (home-server U11, ADR-013): applogs is gone
  from both clusters, `applogs.falle.se` no longer resolves, and `logsink-clients` is archived.
  Builds up to 1.0.66 post to a name that does not exist (1.0.67 is the first on the edge). Its
  history is in `git log -- core/src/main/java/se/falle/logsink`.

How the client is built (`core/.../telemetry/`), and why — each is what the old client learned,
moved over, or a property of the edge contract:

- **The SDK's own `OtlpHttp*Exporter` is not used, on purpose.** Its OkHttp sender follows
  redirects (OkHttp's default; read in opentelemetry-java 1.66.0, 2026-10-04), so Access's
  302-to-login reads as a 200 and the batch is silently lost; and it has no answer to 413 but
  failure. `EdgeClient` never follows a redirect and treats any 3xx as an auth refusal;
  `EdgeQueue` owns the rest: 401/302 drop and back off at the cap, 403/415/422 drop, 413 halves
  the batch (never the same bytes twice), 429 waits out `Retry-After`, 5xx and transport errors
  back off exponentially, and a validated network flushes past the backoff. The marshalers are
  the SDK's `exporter.internal` API, pinned with the BOM.
- **Timber stays the call-site API; `TelemetryTree` bridges it, not `android-log`.** That
  instrumentation captures every `android.util.Log` in the APK, libraries included, which were
  not written to the log-hygiene contract (AGENTS.md, Conventions & gotchas) — ExoPlayer logs data-source URIs, and this
  CDN's edge URL carries a token. The tree also strips URL queries/userinfo as a backstop.
- **`session.id` and `seq` are record attributes**, replacing `sid`/`seq`. OTel has no gap
  signal of its own (the batch processor drops silently when full), so a hole in `seq` within
  one `session.id` is the only evidence of loss. Never a resource attribute: the edge counts
  metric series, and a per-process resource attribute would mint new ones every start.
- **Metrics** (`PlaybackMeter`, fed from `PlayerManager`'s listener): `retrofm_stream_connect_seconds`
  {cause=start|reconnect, route=local|remote}, `retrofm_rebuffer_total` {route},
  `retrofm_playback_errors_total` {reason, http_class} — `reason` is the Media3 error-code name,
  plus `cast_stall_reload`/`cast_stall_hand_back` for the watchdog's escalations, which
  `onPlayerError` never sees. **The names are a shipped contract**: the edge admits exactly these
  three (home-server `clusters/base/telemetry/sources/retro-fm.yaml`) and drops any other, so a
  new metric is a change there first. The Prometheus naming leaves them unchanged (the unit
  suffix and `total` are already in the name; Mimir returns `retrofm_stream_connect_seconds_bucket`
  and `_count` under those names, measured 2026-12-20; the `sanitize.go` note was read on
  VictoriaMetrics upstream main 2026-10-04, before the Victoria stack was removed).
  Budget: 500 series a day; this set is ~70.
  Cumulative temporality; metric points are buffered in memory only, not spooled — a process
  killed while offline loses its unsent points, i.e. the increments of that window (a new
  process starts its counters at zero, which `rate()`/`increase()` treat as a reset).
- **Durable spool** (`LogSpool`, opentelemetry-disk-buffering's file storage; knobs and kill
  switch `RetroFmConfig.LOG_SPOOL_*`). The car's modem drops repeatedly mid-drive; the in-memory
  buffer survives that, but not the process being killed at park while still offline — which is
  why a drive's tail never reached the sink before the first spool. The spool closes only that gap.
  - It is a last resort, not a mirror: **nothing touches disk on the logging path**, and a
    normal online drive writes nothing at all (`TelemetryTest` pins it). Disk is touched only
    after a flush has actually failed (≥2 min apart, only records not written before) and at
    teardown via `persistNow()`.
  - **The library's own wiring is deliberately not used.** opentelemetry-android core
    (1.7.0-alpha, read 2026-10-04) writes *every* batch to disk before sending it, and its reader
    deletes a batch whose re-export failed on the next pass (`deleteItemsOnIteration` default +
    a cached iterator) — continuous writes online, loss offline. Here the storage is iterated
    with deletion off and each record removed only once it is in memory.
  - A first attempt (`DiskLogTree`, 1.0.28) **took logging down completely** — one line per boot,
    then silence, worse each restart. It appended every line synchronously on the logging thread
    and replayed an ever-growing backlog on the main thread inside `Application.onCreate`, so
    the car ANR'd at boot and was killed before it could ship anything. Do not reintroduce
    per-line I/O, main-thread replay, or an uncapped file.
  - If that signature ever returns, flip `LOG_SPOOL_ENABLED` to false and ship — that is what
    it is for.
- **Where the client says what it is doing:** logcat tag `Telemetry` — `remote level X -> Y`,
  `edge accepting`, `edge refused <code>: <why>`, `edge unavailable (...)`, once per change, never
  shipped (it would loop). A gap in the store is explained in the store by `telemetry buffer
  overflow: dropped N records on device` and `spool: replayed N records from a previous process`.
- **Observed on a device** (2026-10-04, Pixel 10 Pro, 1.0.67): records and the three metrics
  reached the lab edge, then production's at DEBUG, 55 records accepted = 55 stored with `seq`
  contiguous (home-server TELEMETRY-DESIGN §10). **The SDK measures itself unless told not to**:
  `PeriodicMetricReader` defaults to `InternalTelemetryVersion.LATEST` and then exports
  `otel.sdk.metric_reader.collection.duration`, which the edge drops as undeclared (its v0.2.0
  log named it). Pinned to LEGACY; `TelemetryTest` flushes twice, because the self-metric
  first appears in the export AFTER a collection, which is how a one-flush test passed.

### Stream traces (Tempo)

Added 2026-12-04 (home-server `docs/planning/GRAFANA-STACK-DESIGN.md`, U9 + U10) because the
stream "works for a while and then dies" and the operator suspects a bot guard on Revma's CDN
(operator, 2026-12-04). Whether that is so is decided **per connection**: which edge host
answered after Revma's 302, its status and `server`, how long the connection lived and how many
bytes it carried, and whether it died while opening or while reading. A log line holds pieces
of that; a span holds all of it.

- **What is sent** (`StreamTraces.kt`, fed from `StreamLoadTracer` (on the local ExoPlayer) and `PlayerManager`'s
  `onPlayerError`):
  - `stream.episode`, the root of one trace. It opens at the first load when no episode is
    open, and ends when the player raises an error (`stream.episode_end=player_error`, status
    ERROR, `stream.player_error`, `http.response.status_code`, `stream.reconnect_attempt`,
    `stream.route`), when its last open load is canceled (`canceled`: a stop, but also the seek
    to the live edge the app makes on every resume from pause, and a Cast transfer, so one
    listening session can span several traces),
    or at the next load start
    once it is over an hour old (`max_age`). `stream.episode_loads` counts its loads.
  - `stream.load`, one child per Media3 load: `stream.requested_host` (before the redirect),
    `stream.resolved_host` (after it: the host of the URI Media3 reports for the load, on every
    load end, including one that failed while OPENING; `unknown, because the URI had no host`
    when that URI has none, and `unknown, because the load was canceled before carrying bytes…`
    for a cancel with no bytes, since Media3 reports a cancel at once, possibly while the load
    is still inside `open()` with the request's URI (`Loader.LoadTask.cancel` bytecode). **Until 2026-12-04 this said "unknown, because Media3 reports
    the pre-redirect URI when the open fails" for every OPEN failure, and that premise was
    wrong**: `StatsDataSource.open`'s exception handler also stores the data source's own URI
    (Media3 1.10.1 bytecode, `javap -c -p`, offsets 53–82), and the first phone traces said
    unknown while the app's own `load error … from <host>` line named n02-us1, n04-us1 and
    n02-us2.rcs.revma.com for the same loads. When it equals `stream.requested_host` on an OPEN
    failure, the redirect itself was not reached: `DefaultHttpDataSource` connects to the first
    hop before it keeps the connection, so a failure there leaves the request's URI.
    `StreamLoadTracerTest` measured a 403 from the edge naming the edge on the JVM's HTTP stack),
    `stream.retry`, `stream.outcome`
    (`completed`/`error`/`canceled`, or `superseded` when a start arrived for a task that was
    never reported as ended), `stream.fatal` on an error (`true`: Media3 will not retry this load,
    e.g. a parser or format error such as an HTML answer, which ends in a player error; but also a
    stream cut while READING, after which Media3 starts a fresh load (retry 0, same episode) and
    plays on, so `fatal=true` does NOT mean the episode died: measured 2026-12-04 by
    `StreamLoadTracerTest`, where this line had said only parser or format errors; a retried error such as a 403 or a
    timeout reads `false` even when it is the one the player finally gives up on, so when the
    episode's `stream.player_error` is an `ERROR_CODE_IO_*` code, the give-up is the last
    `error` load before it, whatever its `stream.fatal`; a renderer or decoder error has no
    load as its cause, and neither has `stream.route=remote`: that player error is the Cast
    receiver's, and this device's loads are not behind it. Filter on
    `span.stream.route = "local"` for the phone's or the car's own connection failures. Media3 reports
    `true` as `wasCanceled`, which is why an error is never mapped to `canceled`),
    `http.response.status_code` (only on a refusal: a load that opened was a 2xx, since Media3
    refuses anything else; its exact code survives only in the `values()` of a header map meant
    to hide it, and is deliberately not read from there, see `LoadEnd.httpStatus`), `stream.bytes`, `stream.load_ms`, and
    on an error `error.type` (`ioErrorName`: the most telling type in the cause chain, e.g.
    `SocketTimeoutException` for a connect timeout that Media3 wraps, decided by type checks and
    never by class name, because R8 renames Media3's classes: the first release traces of
    2026-12-04 read `e31`; the `load error` log line uses the same name), `stream.error_code`
    (Media3's error-code name) and
    `stream.io_phase` (`OPEN` = refused, `READ` = cut mid-stream, `CLOSE`). On a live
    progressive stream, `completed` means **the server closed the connection**. A short
    `stream.load_ms` on a completed load is itself a finding.
  - A few response headers as `http.response.header.<name>`: `server`, `content-type`,
    `retry-after`, `via`, `x-cache`, `icy-name`, each cut to 80 characters with control characters
    removed. `cf-ray` and `x-amz-cf-id` become `present` (which CDN, not which request), and
    `location` becomes `location_host`.
  - **Never a URL, a cookie or the source key.** The edge URL carries a token (`rj-tok`).
    `selectHeaders` is the one filter. `StreamTracesTest` pins it, and its canaries (`location`
    kept whole, `set-cookie` kept, the `cf-ray` value kept, no length cap) each went red.
  - An absent attribute means the load did not report it. Where a value is missing but expected,
    it says why: a request without a host reads `unknown, because the request URI had no host`.
  - `stream.connect` and `stream.rebuffer` (added 2026-12-05, home-server GRAFANA-STACK U3),
    from `PlaybackMeter`'s own judgements, so a span and its metric never disagree:
    `stream.connect` is play wanted → first audio, with `stream.connect_cause`
    (`start`/`reconnect`), `stream.route` and `stream.duration_ms`; `stream.rebuffer` is one
    stall under playing audio, from its first stalled observation, with `stream.rebuffer_end`
    (`resumed`, `paused` by the user, or `died`: the player went IDLE and the reconnect's
    `stream.connect` is the rest of the outage). Both are reported when they end and
    back-dated by their duration; under the open `stream.episode` when there is one, otherwise
    a trace of their own, and they never open an episode. They cover Cast too
    (`stream.route=remote`), which the loads do not.
  - **Not traced, from U3's list:** time to first byte, and station change. Media3's analytics
    report no first byte; a `TransferListener` would, but it runs on the loader thread while
    `onLoadStarted` reaches `StreamLoadTracer` posted through the application looper, so tying
    the two to one load is a race (read from Media3's threading, not measured). The app has
    exactly one station (`MediaItemTree`), so there is no station change to trace.
- **Not gated by the log level.** A connection trace is wanted exactly when the stream
  misbehaves, which is not when anyone has raised the level. Spans go to their own `EdgeQueue`
  (500 spans, memory only, never spooled). Its drops are counted in the same `telemetry buffer
  overflow` WARN as logs and metrics. `TelemetryTest` sends an episode at level WARN.
- **Span clock (`BootTimeClock` in `Telemetry.kt`, since 2026-12-21).** `SdkTracerProvider`
  uses `SystemClock.elapsedRealtimeNanos()` (`CLOCK_BOOTTIME`) for `Clock.nanoTime()` instead
  of OpenTelemetry's default `SystemClock` (`System.nanoTime()`, `CLOCK_MONOTONIC`). Because
  `SdkSpan` shares one `AnchoredClock` from the root `stream.episode` across every child
  `stream.load`, `System.nanoTime()` pausing during Android deep sleep shifted post-sleep
  `stream.load` spans behind `stream.connect` and Loki logs by the sleep duration (measured
  2026-12-21 on VolvoCars, trace `76a3c4f6`: 5 min 36.6 s behind). `TelemetryTest` pins it
  against `ShadowSystemClock.advanceBy`.
- **Where they land:** `POST /v1/traces` on the same ingest host, through `EdgeClient` (no
  redirect followed). **home-server routes that path to Tempo, not to the telemetry edge.** An
  Alloy receiver sets the tenant `retro-fm`. Both clusters' `/v1/traces` admit only this
  source's own `telemetry-retro-fm` token (production since 2026-12-20, home-server PR #146; the
  lab since U2), so a native-path build's spans arrive and an edge-path build's are refused (302)
  on both; the dated state is below. Read them in Grafana →
  Explore, datasource **`traces-retro-fm`**, on `https://logs.falle.se` (production) and
  `https://logs-lab.falle.se` (lab), or from the seat:
  `telemetry-query traces retro-fm '<TraceQL>' --start <unix> --end <unix>` (without them it
  reads only Tempo's recent live store). TraceQL, for example:
  `{ name = "stream.episode" && span.stream.episode_end = "player_error" }`,
  `{ span.stream.io_phase = "READ" }`, `{ name = "stream.load" && span.stream.outcome = "completed" && span.stream.load_ms < 60000 }`.
- **State as of home-server `origin/main` 8458f541 (2026-12-20 23:35 +0100, PR #146):** Tempo
  and the `traces-retro-fm` datasource are on **both clusters** (the lab is off; see above),
  Tempo's blocks are in S3 and its retention is 14 d. On production,
  `terraform/prod/routes.auto.tfvars.json` declares `/v1/traces` with `telemetry-retro-fm` since
  2026-12-20 (the first half of home-server GRAFANA-STACK U7; the route is home-server
  GRAFANA-STACK U6-B's alloy-ingest one). So on production **a native-path build's spans arrive
  and an edge-path build's are refused (302)**, as on the lab since home-server GRAFANA-STACK U2
  where `/v1/traces` admits only `telemetry-retro-fm`; 1.0.75's spans reached production Tempo
  on 2026-12-20 23:39. If a span batch is refused, logs and metrics are unaffected (separate
  queue and backoff) and the refusal shows in logcat only. Re-check the production token with
  `git -C ~/dev/home-server fetch && git -C ~/dev/home-server show origin/main:terraform/prod/routes.auto.tfvars.json`.
- **Seen in Tempo (measured 2026-12-20 23:43 +0100):** production Tempo holds traces, the newest
  four from `retro-fm` 1.0.75 on a Pixel 10 Pro, 23:39–23:41 local: three `stream.episode`
  traces with `stream.connect` spans and one standalone `stream.connect`; before them,
  home-server's `u12-canary*` and two `retro-fm` `stream.load` traces dated 2026-12-15. The
  1.0.75 spans come from a native-path build, confirming production admits
  `telemetry-retro-fm` (see the state above). The U10 lab acceptance cannot be re-run while the
  lab is off.

Lessons from the old pipeline, kept because the mechanisms still apply:

- **A silent sink is not necessarily the app's fault — check the edge.** On 2026-08-09 the car
  shipped 20 lines at boot and then nothing for 40 minutes, while its config polls kept
  succeeding every 5 min. Cause was three hops away: Traefik's `public-buffering` middleware
  (`maxRequestBodyBytes: 4096`, written for a static site) was also on the log *ingest* route,
  so every NDJSON batch over 4 KB was refused at the edge and never reached the shim. The
  client retried the identical bytes forever, blocking every line behind it. Fixed on both
  sides: a dedicated `ingest-buffering` middleware at 512 KB matching the shim's own cap
  (home-server repo), and a client that halves a 413'd batch instead of repeating it
  (logsink-clients). **Diagnostic order that worked: VictoriaLogs → shim access log → proxy
  log.** The shim log was decisive precisely because it showed *no* POSTs at all.
- **A state change with no recorded cause is not diagnosable, and that cost a whole
  investigation (2026-08-29).** After a Cast session dropped, the phone logged 30
  `BUFFERING -> READY` round trips, **29 of them completing in ≤0.1 s** and eighteen exactly 2 s
  apart. That rules out a rebuffer — `BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS` is 10 s and no
  realtime stream delivers ten seconds of audio in a hundred milliseconds — but nothing recorded
  whether the buffer was discarded by a **seek** or the loader was quietly retrying underneath
  (`DefaultLoadErrorHandlingPolicy(6)` swallows six attempts before raising anything). Different
  causes, different fixes, and the record could not separate them. **The mechanism is still
  unknown; do not repeat either guess as a finding.** Three lines were added in 1.0.62 so the
  next occurrence settles it:
  - `discontinuity <REASON> N -> N s` from `onPositionDiscontinuity`. `SEEK` means a caller asked;
    `INTERNAL` is the player acting on itself, which is the loader's signature.
  - `stream <verb> — <cause>` at every deliberate `seek`/`prepare` call site, so a `SEEK` always
    has a named caller instead of an argument about which one it was.
  - The transport on every Network line (`network available (wifi)`), because the callback is
    registered for the *default* network: a Wi-Fi → cellular handover appears as a bare
    `network available` with no `lost` beside it (2026-08-29 18:53:02) and was unreadable.
    Reports `unknown` when the capabilities are already gone — normal in `onLost` — rather than
    guessing a transport.
- **Log lines cost wire bytes, so keep them short.** The artwork `content://` URIs are the
  remote URL base64'd into the path — ~300 chars, twice per bitmap load. They alone filled the
  batches that the 4 KB cap then rejected. `AlbumArtContentProvider.describe` renders them as
  `host/name` instead; prefer that shape for anything logged in a loop.
- **But short is not the same as identifying, and that cost a whole investigation.** `describe`
  used to take the *last* path segment. Apple serves every cover under the same rendition
  filename, so all artwork logged as `is1-ssl.mzstatic.com/600x600bb.jpg` — one indistinguishable
  line per track, per drive. When a wrong cover was reported from the car (2026-08-21, Günther's
  "Pleasureman" under Samantha Fox) the logs could not say which image had been on screen; every
  candidate cover had to be re-fetched from the CDN by hand and eyeballed. It now skips a
  `WxH….ext` segment and names the one before it — Apple's is the release UPC.
  `AlbumArtDescribeTest` pins it, including that two different covers cannot render alike.
  **A shortened identifier that is equal for every value is not a log line, it is a constant.**
