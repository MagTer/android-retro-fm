---
key: OBSERVABILITY
status: signed
purpose: Go through the whole app and give it logs, metrics and traces that answer "what happened on that drive" without a rebuild, with every signal obeying the log level the operator sets over the network.
touches: [android-retro-fm, home-server]
signed: 2026-12-07
open_decisions: []
constraints:
  android-retro-fm: [agent-config:ADR-028]
  home-server: [ADR-003, ADR-007, ADR-008, ADR-010, ADR-012, ADR-013, ADR-014, ADR-015, ADR-016, ADR-017, ADR-018, ADR-019, ADR-020, ADR-021, ADR-022, ADR-023, ADR-024, ADR-025, ADR-026, ADR-027, ADR-028, ADR-029, ADR-030, ADR-031, ADR-032, ADR-033, ADR-034, ADR-035, ADR-036, ADR-037, ADR-038, ADR-039, ADR-040, ADR-041, ADR-042, ADR-043, ADR-044, ADR-045, ADR-046, ADR-047, ADR-048, ADR-050, agent-config:ADR-011, agent-config:ADR-014, agent-config:ADR-015]
units:
  U1: [android-retro-fm, todo]
  U2: [android-retro-fm, todo]
  U3: [android-retro-fm, todo]
  U4: [home-server, chat]
  U5: [android-retro-fm, todo]
  U6: [android-retro-fm, todo]
  U7: [android-retro-fm, todo]
  U8: [android-retro-fm, todo]
  U9: [home-server, todo]
  U10: [android-retro-fm, chat]
units_after:
  U2: [U1]
  U5: [U4]
  U6: [U2, U3]
  U7: [U2, U3]
  U8: [U2, U3]
  U9: [U10]
  U10: [U5, U6, U7, U8]
units_merged: []
units_done: []
---

# Observability for Retro FM: a survey of the app and a plan

Written 2026-12-07 at the operator's request, while home-server's `GRAFANA-STACK` is being
finished and this app has just gained span export (`stream.*`, 2026-12-04/05). Nothing here
is built. Signed by the operator on 2026-12-07 with every decision as recommended (D1–D5 below); a conductor executes the units.

*Re-read late on 2026-12-08, the evening the ADR was accepted and while it was still on its branch (it reached agent-config's main on 2026-12-09, and this note was committed then), against agent-config:ADR-028 (a Dependabot update merges by itself only through a job in the repository's own CI, no job merges an action pin, and action pins are proposed grouped; accepted 2026-12-08 at the sign-off of agent-config:DEPENDENCY-UPDATES, with android-retro-fm in its scope): no conflict. Read by searching this plan for Dependabot, auto-merge, `dependabot.yml` and `.github/workflows`: none of them occurs outside this note, and no unit here builds a merging job or changes Dependabot's configuration. Named in `constraints` because `plan-map check` requires it.*

**Read 2026-12-17 against home-server:ADR-046 to home-server:ADR-050: one conflict. Four of
the five are named in `constraints`; home-server:ADR-049 is not, so `plan-map check` still
refuses this plan, for that one reason.** Read by a planning session going through every open
plan at the operator's request, with a subagent's first pass checked by the session.

- home-server:ADR-046 (which jobs may take the home platform's runner), home-server:ADR-047
  (production's volumes on Longhorn), home-server:ADR-048 (Longhorn engines moved by hand) and
  home-server:ADR-050 (what is configured in Codeg on the dev seat, how its version moves and
  how loud its findings are): no conflict. Searched in this file as it stood at 1a7714d, before
  this note, which itself uses several of the words; without regard to case: "GitHub Actions",
  `ACTIONS_RUNNER`, "runner", "self-hosted", Longhorn, volume, storage, Proxmox, "replicat",
  backup, PVC and Codeg give no line, "workflow" gives one, the note above, and "telemetry"
  gives 35 lines (`git show 1a7714d:docs/planning/OBSERVABILITY-DESIGN.md | grep -ci telemetry`),
  so the search finds things. No unit changes a workflow, adds a volume, or
  configures Codeg, its version or the findings about it. Of these four the rule lines were
  read, not the whole records.
- **home-server:ADR-049 conflicts with U4, U9, U10 and D4's measurement, and
  home-server:ADR-019, which this plan names, no longer says what U4 cites it for.** U4 says
  "lab first (home-server:ADR-019)". That was the rule when this plan was signed on 2026-12-07.
  The operator amended home-server:ADR-019 on 2026-12-14, and its rule now reads: "a new
  release line (1.13 to 1.14, say) of Talos, Kubernetes, Cilium, Flux or Longhorn is rehearsed
  in the lab first, started for it, and reaches production by a later commit from one
  definition, while every other platform change goes straight to production". U4 declares
  metric names in `clusters/base/telemetry` and `alloy-ingest.yaml`: a configuration change,
  not a release line of those five, so by the amended rule it goes straight to production.
  home-server:ADR-049 (accepted 2026-12-17; the lab declared off since 2026-12-16, with no
  route in Cloudflare while off) adds: "a step another plan had left to the lab is done in
  production instead, unless it is a rehearsal home-server:ADR-019 sends there". What
  home-server:ADR-019 sends to the lab is a new release line of those five components, an
  app's first deployment and a rehearsal of the Beeper bridges; a major version "may be run in
  the lab when production lacks room for it, as a choice and not a rule". Four things here are
  written against the lab and are none of those: U4 is accepted by a canary on the lab; D4's
  open measurement says "U4 reads it from the lab before U5 is written" and U4's acceptance
  answers it "from the lab"; U10 points a debug build at the lab's native path; U9 renders
  against the lab's `retro-fm` tenant. They are metric declarations, a series count, a device
  run and a dashboard. So all of them move to production, and U4's "Must not touch:
  production's ingest route or tokens" has to be read again with it, since its canary would
  then go through production's route.

home-server:ADR-019 stays in `constraints`: the plan is bound by it, and obeys it once U4 is
redrawn. As U4 is written today it does not, and a name in `constraints` does not show that;
this note is the record of it.

**Not redrawn here.** Moving U4, U9, U10 and D4's measurement is a change to a signed plan's
acceptance checks and belongs with whoever takes the plan up, after
home-server:GRAFANA-STACK's production step (the order the operator set on 2026-12-17 puts
this plan after it): that step decides what production's `retro-fm` tenant and its native
path are. Until they are redrawn and home-server:ADR-049 is named, the plan is not ready as a
whole; U1 to U3 and U5 to U8 are not written against the lab, and of those U5 waits on U4.

**How this was made.** Every claim in "What exists today" was read from the code at
`origin/main` 07f7fb8 (the counts are from `grep` that day; they are moving values, re-run the
command before quoting them). Home-server's metric allowlist was read from
`clusters/base/telemetry/sources/retro-fm.yaml`. **Not looked up:** the OpenTelemetry SDK APIs
the units will use (sampler, `Span.current()`, log-record context), because no unit has started;
each unit checks them against the version `core/build.gradle.kts` pins, and a unit that finds an
assumption below wrong says so in its commit body and corrects this plan in place.

## What exists today

### The pipeline (sound, do not rebuild)

`Timber` → `TelemetryTree` → OTel logger → `EdgeQueue` → `EdgeClient`; `PlaybackMeter` → three
metrics; `OtelStreamTraces` → spans. Spool to disk after a failed send. Level from `GET
/v1/config` every flush interval, applied on the device by `SeverityGate` (`admitsAtEmit`
before the answer, `admitsForSend` after). The pipeline's own design, and why it avoids the
SDK's exporters, is in the `field-logs` skill and stays as it is.

### Logs

- **70 `Timber` call sites** in 10 files (`grep -rnE 'Timber\.(tag\(|[diwev]\()' --include=*.kt
  core/src/main app/src/main`, re-run 2026-12-07). `RetroFmPlaybackService` 31, `PlayerManager`
  18, the rest ≤4 each. (The first draft said 88 in 11: a looser grep that also matched imports,
  comments and `Timber.Tree`; corrected on the PR review.)
  `:app` and `:automotive` have none; the UI layer is silent.
- Tags on the wire: `Lifecycle`, `Network`, `Crash`, `Connect`, `MediaLibrary`, `NowPlaying`,
  `Artwork`, `Station`, `RetroFmCast`, `Playback`, and `Telemetry`. Mostly string literals at
  each `Timber.tag(…)`; some are constants, duplicated: `PLAYBACK_TAG = "Playback"`
  (`StreamLoadTracer`) re-aliased as `const val TAG = PLAYBACK_TAG` in `PlayerManager`, and `TAG =
  "RetroFmCast"` declared separately in `RetroFmMediaItemConverter` and `CastReceiverProbe`.
  `Telemetry` never goes through Timber: `Telemetry.kt` writes the overflow and replay records
  itself with the literal `TelemetryTree.TAG, "Telemetry"`. Its `private const val TAG =
  "Telemetry"`, and `LogSpool`'s `"TelemetrySpool"`, are `android.util.Log` (logcat) tags, not on
  the wire (corrected 2026-12-07 on the PR review: the first list left `Telemetry` out).
- Levels are a convention nobody wrote down: DEBUG for most state, INFO for lifecycle and
  `isPlaying`, WARN for failures. **At the steady-state level (WARN) the edge receives almost
  nothing**: `app process start`, `isPlaying=…`, `cast transfer`, `onConnect` and every
  `NowPlaying` line are INFO or DEBUG and never leave the device. An incident that happened
  before someone raised the level to DEBUG cannot be read afterwards (the trap the old pipeline's
  notes recorded: a silent investigation is far more likely to be the level than an app fault).
- Silent catches that discard the cause: `StationNowPlaying.fetch()` returns null on any
  exception and `artworkUrl` then logs only "page unreachable after N ms"; `AlbumArtContentProvider`'s
  `runCatching` around the download drops the exception type (the WARN names the host only).
  Both are "degrade to a default instead of to unknown, because X" in the working agreement's
  terms.
- Libraries are deliberately not captured (ExoPlayer logs data-source URIs; this CDN's URL
  carries a token). Stays.
- `Timber.DebugTree()` is planted unconditionally, release included (`RetroFmApplication`
  `onCreate`): logcat only, harmless to the wire, noted so nobody mistakes it for the sink.

### Metrics

Three, a shipped contract: `retrofm_stream_connect_seconds{cause,route}`,
`retrofm_rebuffer_total{route}`, `retrofm_playback_errors_total{reason,http_class}`. ~70 series
against a 500-a-day budget (`field-logs` skill). **Not gated by level, and cheap**: aggregates,
no per-event bytes. **A new name is dropped inside a request answered 200** unless home-server
declares it first (`retro-fm.yaml` `names`, and `alloy-ingest.yaml` on the native path).

### Traces

`stream.episode` → `stream.load` per Media3 load, plus `stream.connect` and `stream.rebuffer`
from `PlaybackMeter`. **Deliberately not gated by level** (`field-logs`, "Not gated by the
log level": a connection trace is wanted exactly when the stream misbehaves, which is when
nobody has raised the level). Own queue, 500 spans, memory only.

## Findings

- **F1: nothing ties a span to a log line.** Log records carry `session.id` and `seq`; spans
  carry neither (`grep -n -i session core/.../telemetry/StreamTraces.kt` is empty), and log
  records carry no `trace_id`/`span_id`. Grafana can show the trace and the logs but cannot jump
  between them; the only join is wall-clock time.
- **F2: spans ignore the level**, so the operator's setting cannot reduce them and a new span
  family would be sent whatever the level. Right for `stream.*`, wrong as a rule for everything
  this plan adds. The request behind this plan ("signals respect the log level") has no answer
  for spans today.
- **F3: the whole now-playing path is invisible as a unit.** ICY boundary → iTunes lookup (up
  to `ARTWORK_LOOKUP_ATTEMPTS`, with a retry delay) → possibly `retrofm.se` → `applyTrackMetadata`
  → late artwork. Its pieces log at DEBUG separately; no signal says "this track took N s to show
  a cover, from source X". Wrong and slow covers were the most-investigated bugs
  (`now-playing-metadata` skill) and each time were reconstructed from timestamps.
- **F4: Cast has no measure of a transfer.** A receiver stall already counts as
  `retrofm_rebuffer_total{route=remote}` and a `stream.rebuffer` span, and the watchdog's
  escalations as error reasons (`cast_stall_reload`, `cast_stall_hand_back`), but nothing says
  how long a transfer takes to become audible, the number the
  1.0.70/71 work was measured by hand with (AGENTS.md: 3.2 s and 2.6 s, n=2).
  **A transfer probably already lands in the existing metrics, under another name.**
  `PlayerManager.feedMeter` hands `PlaybackMeter` the state of whichever player is active on
  every change, and `audible` is not reset by a transfer, so a receiver that LOADs while
  playback is wanted reads as a stall (`BUFFERING` → `retrofm_rebuffer_total{route=remote}` and
  a `stream.rebuffer` span) or as a death (`IDLE` → a `cause=reconnect, route=remote` connect).
  That is read from the code on 2026-12-07, **not measured**; which of the two happens is a
  Tempo query away (`{ name = "stream.rebuffer" && span.stream.route = "remote" }` beside the
  `cast transfer` log lines). If it holds, the existing `route=remote` series mix transfers with
  real receiver stalls today, and U7 must say so rather than change what they count (R4).
- **F5: cold start has no signal.** The 2026-08-13 stale-binding case ("root answered,
  `onGetChildren` never called", AGENTS.md) was found by reading a log for a missing line. A
  milestone record per start makes the absence a thing the data states.
- **F6: the telemetry client's own state mostly never reaches the store.** The edge's answers
  (`edge refused`, `edge unavailable`, a level change) are logcat-only, on purpose (a log line
  about the log pipeline would loop). Two lines are written into the log queue
  (`Telemetry.drainAll` and `replaySpool`): `telemetry buffer overflow` at WARN and `spool:
  replayed N records` at **INFO**, so the second is judged by the level like any record and does
  not ship at the steady WARN (the first draft of this finding said a replay left no mark at
  all, and that the overflow was the only line; corrected 2026-12-07 on the PR review).
  Refusals, level changes and, at WARN, replays are therefore invisible in the store.
- **F7: two swallowed causes** (the silent catches above). `StationNowPlaying.fetch()` also
  turns a non-2xx status into null and discards the status; U3 logs that too.
- **F8: no dashboard, no query set.** The `field-logs` skill has queries; Grafana has no
  Retro FM board.

## Rules this plan holds itself to

- **R1: every signal is either gated by the level or exempt for a stated reason.** No third
  case. The exemptions are in D1.
- **R2: never a URL, a token, a cookie or a person.** Hosts only. **Track title and artist
  never become a span attribute or a metric label** (high cardinality and no diagnostic need:
  `eventId` identifies a track within a session). In logs they are today in DEBUG lines
  (`apply`, `icy boundary`, the artwork lookup) **and inside the Cast `LOAD payload` line, which
  is INFO** (`RetroFmMediaItemConverter`, whole `MediaQueueItem` JSON with its metadata, the
  stream URL (`contentId`) and the artwork URL); U3 decides whether that line stays whole, and no new line adds a title above DEBUG.
- **R3: every attribute value comes from a closed set**, named in the unit that adds it, with
  the series arithmetic for metrics.
- **R4: existing names, attribute keys and tags are append-only.** They are a shipped contract:
  a dashboard or a saved query is built on them.
- **R5: logic lives in a pure class `:core`'s suite can reach.** `RetroFmPlaybackService` and
  `PlayerManager`'s wiring have no harness; a service edit only calls the extracted class
  (`TrackPlayingClock` is the precedent).
- **R6: an absent attribute says why** (`unknown, because …`), never a default.
- **R7: a new metric name is declared in home-server first** (U4 before U5), or it vanishes
  inside a 200.
- **R8: each unit's test is seen red before the change** and its commit body says so.
- **R9: `:automotive` must not gain a gms dependency**; nothing here may need Play services.

## Decisions for the operator

**D1: what "respects the log level" means for spans and metrics.**
Logs are already gated on the device. The question is the other two signals.
- *(a, recommended) Tiered.* Metrics are never gated: they are aggregates with a fixed series
  budget and cost almost no bytes, and a gated counter would read as zero when it was merely
  switched off. Spans each declare a severity floor, and the existing `SeverityGate` decides
  with the same rule as logs (below the level → never created; before the first answer from the
  edge → created and judged at send time, like a log record). The existing `stream.*` family and
  the Cast escalations (new spans, U7) take an **always** floor, because that is the reason they exist
  (operator, 2026-12-04). New spans take INFO or DEBUG, so a WARN steady state sends only the
  failure-shaped ones and raising to DEBUG sends the full pipeline. Cost: one more concept
  (`SpanFloor`) and an orphan rule (a child gated out of an episode does not break the episode).
- *(b) Gate every span, `stream.*` included.* Simplest to explain, and the literal reading of
  the request. It removes the connection traces at the steady-state level, which are the reason
  they were built; not recommended.
- *(c) Leave spans ungated.* Least work; breaks the request (a new span per track boundary,
  somewhere between about 7 and 40 an hour: AGENTS.md's 20–40 `retrofm.se` requests an hour at
  one to three per change bound it, and a 3–4 minute song gives 15–20 as an assumption, not a
  measurement, would go out at any level).

**Decided 2026-12-07 by the operator: (a), tiered.**

**D2: should the app ship below-level lines around a failure ("breadcrumbs")?**
At WARN, a failure arrives alone and the DEBUG lines that explain it were never sent. A ring
buffer of the last N sub-level lines, attached when a WARN/ERROR fires, would explain it.
- *(a, recommended) No.* It sends data the level says not to send, which is the property
  `SeverityGate` exists for ("below the level is never sent"). Instead make the WARN level
  sufficient: where the audit (U3) finds an event class whose only evidence is DEBUG, it is
  promoted to a line at the level the taxonomy gives it, or covered by a metric or an
  always-on span, which carry "how long, how often" better than a log line does.
- *(b) Yes, bounded.* Better first-failure diagnosis; needs its own design (size, redaction, a
  looser reading of the level) and is a changed wire contract. Re-open if (a) proves
  insufficient after U10.

**Decided 2026-12-07 by the operator: (a), no breadcrumbs.**

**D3: trace/log correlation fields.** Add `session.id` to every span and `trace_id`/`span_id`
to log records written while an episode (or any recording span) is open. *Recommended: yes.* It
adds two attributes to spans and two to the records of an episode, no new metric series. Costs a
few bytes per record and a thread-safety point (records are written from several threads; the
open span is read under the existing lock in `OtelStreamTraces`). Without it F1 stays. Blocks
U1 only. **Decided 2026-12-07 by the operator: yes.**

**D4: the new metric set and its budget.** Recommended set below; the ceiling is **250 series
in total** (the edge's cap is 500 a day; today ~70). The estimate is arithmetic, not a
measurement; U4 and U10 measure it.

| Metric (type) | Attributes (closed sets) | ≈ series |
|---|---|---|
| `retrofm_artwork_lookup_seconds` (histogram, 5 bounds) | `source` itunes/station × `result` hit/miss/error | 48 |
| `retrofm_nowplaying_apply_seconds` (histogram, 6 bounds) | `art` itunes/station/none | 27 |
| `retrofm_nowplaying_fallback_total` | `reason` frozen/stale/end_of_track/idle_gap/empty | 5 |
| `retrofm_icy_frames_total` | `kind` title/empty/repeat/held/expired | 5 |
| `retrofm_cast_transfer_seconds` (histogram, 6 bounds) | `result` playing/stalled | 18 |
| `retrofm_cold_start_seconds` (histogram, 6 bounds) | `outcome` playing/no_children/timeout | 27 |
| `retrofm_network_events_total` | `event` lost/available × `transport` wifi/cellular/other/unknown | 8 |
| `retrofm_telemetry_events_total` | `event` refused/dropped/replayed/level_changed/unavailable | 5 |
| `retrofm_process_start_total` | none | 1 |

A histogram costs bounds + 3 series per attribute combination (bounds + 1 buckets with `+Inf`,
plus `_sum` and `_count`; the same rule gives the 60 in `field-logs` for 12 bounds × 4
combinations). About 144 new, about 214 of 500 with today's. Corrected twice on 2026-12-07 on
the PR review: the first draft counted bounds + 2 and said 120 and 190; the second still gave
the cold-start metric two outcomes where U8 has three (135 and 205). Open sub-question, **unmeasured**: whether the
resource attributes `service.version` and `device.model.name` multiply series on the native
path (Mimir may carry them as `target_info` or promote them to labels). U4 reads it from the
lab before U5 is written. U4 answers it; it is a measurement, not a decision. **Decided 2026-12-07 by the operator: the whole set above, ceiling 250 series.**

**D5: alerting.** *Recommended: none in this plan.* The source is `expect: on-demand` (silent
whenever the car is off), so an alert on absence would fire on every parked day, and under
home-server:ADR-034 "unknown alarms". Alerts on the new data are a separate plan with their own
design. Dashboard only (U9). **Decided 2026-12-07 by the operator: no alerts, dashboard only.**

## Design

**Level plumbing (U2).** `SeverityGate` already maps a name to a floor. A span site declares a
`SpanFloor` (`ALWAYS`, `INFO`, `DEBUG`) next to its name and asks the gate at start. Gated out =
a non-recording span, and a child started under it attaches to the nearest recording ancestor,
so an episode with its INFO children cut still reads as one trace. Before the first
`/v1/config` answer spans are created and judged when sent, exactly as log records are, so a car
boot offline loses nothing the level would have allowed. `spanQueue.drain` takes the same
`admit` predicate `logQueue` already takes. Two consequences U2 settles in writing: judged at
send, the floor must be readable from the `SpanData` (an attribute, either sent or stripped
when marshalled; U2 says which and why); and a child's floor is never above its parent's (no
`ALWAYS` child under an INFO parent), because a send-time drop cannot re-parent and would leave
the child pointing at a span that never arrived. `TelemetryTest` gets the counterpart of its existing
"episode at level WARN" case for each floor.

**The recorders (U6, U7, U8).** One pure class each, fed by the service and `PlayerManager`,
reporting into a `…TraceSink` interface with a `NONE`, the shape `StreamTraceSink` and
`PlaybackMetricSink` already have, so telemetry-off stays "no exporter, no thread, no request":
- *U6, now-playing:* a `nowplaying.track` span per ICY boundary (floor INFO) with children
  `artwork.lookup` (one per source and attempt, floor DEBUG; host and attempt, never a query)
  and `nowplaying.apply`. Attributes: `track.event_id`, `artwork.source`, `artwork.outcome`,
  `nowplaying.late` (the cover arrived after the first apply), `nowplaying.fallback_reason` when
  it ended in branding. Fed from `onIcyTrackMetadata`, `applyTrackMetadata` and the fallback
  sites, each of which today logs on its own line, and each mapping to one
  `nowplaying_fallback_total` reason: `scheduleStaleInfoReset` → `stale`, `maybeHandleIdleGap`
  → `idle_gap`, `armHandoverTimeout` → `end_of_track`, `maybeHandleFrozenMetadata` → `frozen`,
  an empty ICY frame with nothing to keep → `empty`.
- *U7, Cast:* `cast.transfer` from `LOCAL -> REMOTE` to the first `isPlaying`, written whole at its end like U8's (INFO when it played, `ALWAYS` when
  it stalled, `result=stalled`), with
  `cast.receiver_model` (the model, never the friendly name, as the log line already does) and
  `cast.nudge_fired`. **`stalled` is not "the nudge fired"**: since 1.0.71 the nudge fires on
  nearly every autoplay transfer (2 of 2 on 2026-10-05, AGENTS.md) and audio follows within a
  second, so that reading would make almost every transfer `ALWAYS`. A transfer ends `playing`
  at the first `isPlaying`, and `stalled` when the watchdog's first escalation
  (`CAST_STALL_RECOVER_MS`) or the end of the Cast session comes first; the span then ends
  there, so no transfer is left open. The metric's `result` uses the same two values. The watchdog's `RELOAD`/`HAND_BACK` as spans at `ALWAYS` (they are the
  failure the stall metric already counts). Coming back (REMOTE → LOCAL) is a span too, with
  the policy's decision (`silenced` true/false).
- *U8, cold start:* `app.cold_start` from `RetroFmApplication.onCreate` to the first
  `isPlaying`, with milestone events `service_created`, `library_root`, `get_children`,
  `play_requested`, `playing`. The span ending without `get_children` is the stale-binding
  signature written as data, not as an absence in a log. A start that never reaches playing
  within a cap ends as `no_children` (the library never asked for children) or `timeout` (it
  did, and audio never came).
  **Only a start where audio was expected is judged** (found by the PR review 2026-12-07: a
  phone opened to browse, or a process started by a media button, would otherwise read as the
  stale-binding signature at the always-sent floor and pollute the metric). Audio is expected on
  the car, where every healthy cold start reaches `playWhenReady=true` by itself (AGENTS.md), so
  there a start that does not play within the cap is judged; `play_requested` cannot be the test
  there, because the stale binding is exactly the case where it never comes. Elsewhere a start
  is judged only once `play_requested` has been seen. **The car half is an assumption, not a
  measurement:** AGENTS.md describes the cold starts that were looked at, where this app was the
  active source; whether the head unit also starts the process when another source is active
  (the launcher asking for the root to draw its source list) is unknown. If it does, every such
  start would end `no_children` at the always-sent floor. U10 settles it with a cold boot while
  another source plays; until then a car `no_children` is read with that caveat.
  A start not judged emits no span and no
  metric: silence on a phone nobody pressed play on is normal, not a finding. The surface is
  read from `FEATURE_AUTOMOTIVE`, which `PlayerManager` already reads.
  **The floor is chosen when the start ends, not when it begins** (found by the PR review
  2026-12-07: a floor is decided when a span starts, so a span begun at INFO would be
  non-recording at WARN from its first instant and the failure F5 exists for would never be
  sent). So the recorder keeps the milestones in memory and creates the span at the end,
  back-dated by its duration, the way `stream.connect` and `stream.rebuffer` already are: a
  start that reached `playing` is INFO, one that ended `no_children` or `timeout` is `ALWAYS`. A
  process killed before the end loses the milestones (memory only, as today); the plan says so
  rather than spooling spans.

**The audit (U3).** One pass over every `Timber` call site and every swallowed exception,
producing: a `LogTags` object replacing the string literals (values unchanged, R4); a written
level taxonomy in the `field-logs` skill (ERROR = something the user hears or sees broken;
WARN = a failure the app recovered from, or a refusal; INFO = a state change a session needs in
order to be read afterwards; DEBUG = detail); the two silent catches logging their exception
type (never the message: it can carry a URL, and `TelemetryTree.redact` is the backstop, not
the plan); re-levelling any line the taxonomy puts in a different class, listed in the commit
body one by one; and, for each event class whose only evidence is DEBUG (D2 a), either a
promoted line or a metric from U5. `RetroFmMediaItemConverter`'s INFO `LOAD payload` (the whole
JSON) is checked for wire size and for anything the hygiene contract forbids before it is left
at INFO.

**Telemetry self-observability (U5, F6).** `Telemetry.report()` and the overflow, replay and
level paths also count into `retrofm_telemetry_events_total`. The logcat lines stay as they are.

## Units

Verification for every app unit: `./gradlew :core:testDebugUnitTest --rerun` before and after,
and, where a unit adds OpenTelemetry classes, `./gradlew :app:bundleRelease
:automotive:bundleRelease` once, because R8 rules show only in a release build (AGENTS.md,
Build). A service or `PlayerManager` edit is *wired* only when a build is seen on a device
(U10); the suite proves the extracted class, and each unit says which level it reaches.

**U1: correlation.** Goal: F1, per D3. Files: `telemetry/StreamTraces.kt`, `TelemetryTree.kt`,
`Telemetry.kt`, their tests. Acceptance: a test shows `session.id` on every span kind and a
record written inside an open episode carrying that episode's `trace_id` and `span_id`, and one
outside carrying neither; seen red first. Must not touch: existing span and attribute names,
`EdgeClient`, `EdgeQueue`.

**U2: spans obey the level.** Goal: D1 (a). Files: `telemetry/SeverityGate.kt`, `Telemetry.kt`,
`StreamTraces.kt`, tests. Acceptance: `TelemetryTest` cases at DEBUG, INFO and WARN for each
floor, and the existing "episode at level WARN" case unchanged and green; `stream.*` keeps
`ALWAYS`; a gated-out child leaves its episode one trace; unknown-level spans are judged at
send; a span written whole at its end (the `stream.connect` shape) takes the floor its outcome
decides, tested for one outcome at INFO and one at `ALWAYS` under WARN. Must not touch: the metric path, the log path's gating.

**U3: logging audit and conventions.** Goal: the audit section. Files: every file with a
`Timber` site, `telemetry/Telemetry.kt` (its two records' tag), the `field-logs` skill, a new
`LogTags` in `telemetry/`. Acceptance: a table in the commit body of every re-levelled line
(old → new, why); every wire tag comes from `LogTags`, checked by two greps that must both print
nothing: `grep -rnE 'Timber\.tag\(' core/src/main app/src/main | grep -v 'Timber\.tag(LogTags\.'`
(a literal, `TAG` or `PLAYBACK_TAG` argument all show) and `grep -rn 'TelemetryTree\.TAG, "'
core/src/main` (the `Telemetry` records); `PLAYBACK_TAG` and the per-class wire `TAG` constants
are gone, the logcat-only `TAG`s stay. (The earlier form of this check grepped for `TAG = "`
definitions, which missed `PLAYBACK_TAG` and its alias, found on the PR review 2026-12-07.)
New log lines in U6–U8 use `LogTags`, which is why they wait for U3. Both silent catches log
the type (and `fetch()` the non-2xx status), and a test pins
the `StationNowPlaying` one; the taxonomy is in the skill. Must not touch: message texts other
than the two catches (queries saved in the `field-logs` skill match on them, R4).

**U4: declare the new metrics (home-server, chat).** Goal: R7 and D4's measurement. Files:
`clusters/base/telemetry/sources/retro-fm.yaml`, `clusters/base/grafana-stack/v1/alloy-ingest.yaml`,
`scripts/check-telemetry-sources.py` if it needs the names; lab first (home-server:ADR-019).
Acceptance: each new name admitted on the lab by a canary, as `GRAFANA-STACK` did for the
three (an undeclared name is dropped inside a 200, so the canary reads the store, not the
status); the `service.version` / `device.model.name` series question answered from the lab and
written into D4. Must not touch: production's ingest route or tokens (home-server:ADR-022).
The commit carries `Plan: android-retro-fm/docs/planning/OBSERVABILITY-DESIGN.md` and
`Unit: android-retro-fm:OBSERVABILITY-U4`.

**U5: the new metrics.** Goal: D4's table. After U4. Files: `telemetry/PlaybackMeter.kt` (and
a sibling for the now-playing and cold-start judgements), `Telemetry.kt`, the feeding sites,
tests. Acceptance: each metric has a test that records it through the pure class and one that
the names and attribute keys are the ones in a single constant list in `PlaybackMeter`'s file
(R4). That list is a hand-written copy of what home-server's `retro-fm.yaml` and
`alloy-ingest.yaml` admit, and no test here can read home-server, so drift is detected only in
the store: U4's canary and U10's read of each name. It is the seam the three existing metrics
already have, and it is kept for the same reason (the app cannot fetch the allowlist at build
time without a dependency on home-server; home-server:ADR-044 asks that this be said). A
`TelemetryTest` case flushes twice (the LEGACY self-metric lesson in `field-logs`). **The
metric queue is sized from the number of metrics:** `Telemetry.metricQueue` holds 180 items,
commented "3 metrics × an hour of one-minute exports", and each export adds one item per
metric, so with 12 metrics it would fill in 15 minutes offline and every loss writes a
`telemetry buffer overflow` WARN (found by the PR review 2026-12-07). U5 derives the size from
the metric count (metrics × 60) and a test shows an hour of offline exports of all metrics fits
without a drop. Must not touch: the three existing instruments' names and attributes.

**U6: now-playing spans and the pure recorder.** Goal: F3. After U2. Files: a new
`playback/TrackTraceRecorder.kt`, `RetroFmPlaybackService.kt` (calls only),
`data/api/ArtworkLookup.kt`, `StationNowPlaying.kt`, tests. Acceptance: the recorder's test
replays the shapes the existing `ArtworkLookupTest` and `EndOfTrackMarkerTest` already encode
(hit, miss, late cover, each fallback reason) and reads the resulting spans; a service run on
a device is **not** covered by the suite and is U10's. Must not touch: the scoring in
`ArtworkLookup.pick`, the timing constants.

**U7: Cast spans.** Goal: F4. After U2. Files: `playback/PlayerManager.kt`,
`CastStallWatchdog.kt`, `CastLiveEdgeNudge.kt`, a new pure `CastTransferRecorder`, tests.
Acceptance as U6, with a test for each end (`playing`, the watchdog's escalation, the session
ending) and one for a transfer where the nudge fired and audio followed (`playing`, INFO); the
Cast path is exercised on a phone with a receiver, which the suite cannot do (U10). Before
the change, the unit reads what a transfer records today (F4's query) and writes the answer
into F4 and the `field-logs` skill. Must not touch: `CastHandOverPolicy` semantics, the
`CAST_*` constants, `PlaybackMeter`'s judgements (if transfers are counted as stalls, that is
recorded, and changing it is a decision for the operator, R4).

**U8: cold-start trace.** Goal: F5. After U2. Files: `RetroFmApplication.kt`,
`RetroFmPlaybackService.kt` (the library callbacks), `PlayerManager.kt`, a new pure
`ColdStartRecorder`, tests. Acceptance: tests for a healthy start, a start with no
`get_children`, a process that never reaches playing, and a phone start where nobody asked for
audio (nothing emitted, neither span nor metric). Must not touch: the order of work in
`onCreate` (the car boot is time-sensitive; nothing here may add main-thread work).

**U9: dashboard (home-server, todo).** Goal: F8. After U10, whose device run is what puts data
from U5–U8 on the lab; a board cannot be accepted against an empty tenant.
Files: `clusters/base/telemetry/dashboards/` only. Acceptance: panels for connect time,
rebuffers, errors by reason, artwork lookup, now-playing apply, Cast transfer, cold start and
telemetry events render against the lab's `retro-fm` tenant; a panel with no data says so, and
the board states the source's `expect: on-demand`. No alert rules (D5).

**U10: field verification (chat).** After U5–U8 (before U9, which needs the data this puts on
the lab). Goal: every item above seen from a device, at each level.
A debug build pointed at the lab's native path, a minute of play and one Cast transfer on a
phone, and two car cold boots from the operator: one with Retro FM as the active source, and
one with another source active (U8's open assumption; a `no_children` there means the car
half of U8's judging has to change before the metric is trusted). For WARN, INFO and DEBUG in turn: which logs,
spans and metrics arrived, quoted from `telemetry-query` and Grafana (`traces-retro-fm`), and
the series count measured against D4's table. Acceptance is the operator's reading; a signal not
seen is recorded as *not shown*, not omitted. This is the unit that moves U6–U8 from
*substantive* to *wired*.

## After the units

On close: the decided half becomes ADRs (D1's level semantics binds this repository), the
working rules go to `AGENTS.md` (R2, R4 and R5 are the ones that pass silently), the
`field-logs` skill carries the tag and level taxonomy, the span list and the query table, and
the plan moves to `docs/planning/archive/`. Each unit updates the skill in its own commit, since
a change is not done until its doc surfaces move with it.

## Rejected, with the reason

- **Capturing `android.util.Log` / library logs.** Rejected by the existing design: ExoPlayer
  logs URIs and this CDN's carries a token (`field-logs`).
- **A second API next to Timber** (a structured-event wrapper). One definition, one place: the
  tree is the bridge, and attributes that matter go on spans and metrics, which have them
  natively. Re-open if U3 finds a field that cannot live anywhere else.
- **Spooling spans.** Spans are memory-only by decision (2026-12-04); U8 states the loss
  instead of changing it.
- **The SDK's stock exporters.** Redirect-following hides Access refusals (`field-logs`).
