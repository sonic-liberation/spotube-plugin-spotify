/*
 * Copyright (C) 2026 Sonic Liberation
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package io.github.sonic_liberation.spotube_plugin_spotify.plugin_apis.scrobble

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.spotube.plugin_interfaces.host_apis.HttpClientAPI
import org.spotube.plugin_interfaces.host_apis.HttpMethod
import org.spotube.plugin_interfaces.host_apis.HttpResponse
import org.spotube.plugin_interfaces.host_apis.PersistedStorageAPI
import org.spotube.plugin_interfaces.plugin_apis.scrobble.ScrobbleTrack
import kotlin.random.Random
import kotlin.time.Clock

/**
 * Reports a played track to Spotify the same way the official web player does.
 *
 * Spotify has no public scrobble endpoint. A play is recorded server-side when a registered
 * *track-playback* device reports playback state:
 *
 * 1. open the dealer WebSocket and read the `Spotify-Connection-Id`;
 * 2. `POST /track-playback/v1/devices` to register a playback device;
 * 3. send a `play` command for the track, which makes the dealer push a `replace_state`
 *    command containing the state machine (`state_machine_id`, states and tracks);
 * 4. `PUT /track-playback/v1/devices/{id}/state` for `before_track_load`, `started_playing`,
 *    `played_threshold_reached` (the 31 second stream threshold) and `track_data_finalized`.
 *
 * The device is registered once and stays connected (with dealer keep-alives) until [close] is
 * called, so it behaves like a real device in the account instead of appearing and disappearing
 * on every scrobble. Only the playback state is faked; the reported position never exceeds the
 * track's duration.
 *
 * The play is recorded at report time; [ScrobbleTrack.timestamp] is not used because Spotify's
 * playback protocol has no timestamp field. Spotify may substitute a different (playable) edition
 * of the requested track in some markets, which is expected.
 */
class SpotifyTrackPlaybackClient(
    private val httpClient: HttpClientAPI,
    private val storage: PersistedStorageAPI,
    private val webSocketTransport: WebSocketTransport,
    private val accessTokenProvider: () -> String?,
    private val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val devicePlatformIdentifier: String = DEFAULT_PLATFORM_IDENTIFIER,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()

    // Long-lived across scrobbles: the dealer connection and the registered device.
    private var session: PlaybackSession? = null
    private var cachedHosts: CachedHosts? = null

    suspend fun scrobble(track: ScrobbleTrack) {
        require(track.trackId.isNotBlank()) { "A Spotify track id is required to scrobble" }

        // Serialise sessions: the dealer/device bookkeeping is stateful and two overlapping
        // plays on one device would race on the server-side state machine.
        mutex.withLock {
            try {
                playOnce(track)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Throwable) {
                // The dealer connection may have dropped while idle. Reconnect once.
                playOnce(track)
            }
        }
    }

    private suspend fun playOnce(track: ScrobbleTrack) {
        val active = ensureSession()
        try {
            play(active, track)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            resetSession()
            throw failure
        }
    }

    /** Tears the device down; called when the plugin/app shuts down. */
    fun close() {
        scope.cancel()
        resetSession()
    }

    // --- device lifecycle ---------------------------------------------------------

    private suspend fun ensureSession(): PlaybackSession {
        session?.takeIf { !it.closed }?.let { return it }
        resetSession()

        val accessToken = accessTokenProvider()?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Spotify is not logged in; cannot scrobble")
        val clientToken = resolveClientToken()
        val hosts = resolveHosts()
        val deviceName = deviceName()
        val deviceId = randomHex(DEVICE_ID_LENGTH)

        val webSocket = webSocketTransport.connect("wss://${hosts.dealer}/?access_token=$accessToken")
        val frames = Channel<JsonObject>(Channel.UNLIMITED)

        // The dealer flow is hot, so buffer frames as soon as the socket is up instead of
        // subscribing per wait — the replace_state command can arrive while we are still
        // handling the play command's HTTP response.
        val pumpJob = scope.launch {
            try {
                webSocket.messages.collect { raw ->
                    val frame = runCatching { json.parseToJsonElement(raw).asObject() }.getOrNull()
                        ?: return@collect
                    val uri = frame.string("uri").orEmpty()
                    if (uri.startsWith(PUSHER_CONNECTION_PREFIX) || uri.startsWith(TRACK_PLAYBACK_COMMAND_PREFIX)) {
                        frames.send(frame)
                    }
                }
            } finally {
                frames.close()
            }
        }

        val headers = apiHeaders(accessToken, clientToken)
        try {
            val connectionId = awaitConnectionId(frames)
            val registration = sendJson(
                method = HttpMethod.Post,
                url = "https://${hosts.spclient}/track-playback/v1/devices",
                headers = headers,
                body = registrationBody(deviceId, connectionId, deviceName),
            ).jsonBody()

            val active = PlaybackSession(
                deviceId = deviceId,
                connectionId = connectionId,
                hosts = hosts,
                headers = headers,
                webSocket = webSocket,
                frames = frames,
                pumpJob = pumpJob,
                sequenceNumber = registration.int("initial_seq_num") ?: 1,
                license = registration.string("effective_license") ?: DEFAULT_LICENSE,
            )
            active.keepAliveJob = scope.launch { keepAlive(active) }
            session = active
            return active
        } catch (failure: Throwable) {
            pumpJob.cancel()
            frames.close()
            runCatching { webSocket.release() }
            throw failure
        }
    }

    private fun resetSession() {
        val active = session ?: return
        session = null
        active.closed = true
        active.keepAliveJob?.cancel()
        active.pauseJob?.cancel()
        active.pumpJob.cancel()
        active.frames.close()
        runCatching { active.webSocket.release() }
    }

    /**
     * Pauses the device once the reported playback would plausibly reach the end of the track,
     * so it stops looking like an active player and the queue doesn't run away.
     */
    private fun scheduleAutoPause(session: PlaybackSession) {
        session.pauseJob?.cancel()
        val duration = session.lastDurationMs ?: 0L
        val position = session.lastPositionMs ?: 0L
        val remaining = if (duration > 0) (duration - position) else AUTO_PAUSE_FALLBACK_MS
        val delayMs = remaining.coerceIn(MIN_PLAYING_WINDOW_MS, MAX_PLAYING_WINDOW_MS)

        session.pauseJob = scope.launch {
            delay(delayMs)
            mutex.withLock {
                runCatching { pauseSession(session) }
            }
        }
    }

    private suspend fun pauseSession(session: PlaybackSession) {
        val stateMachineId = session.lastStateMachineId ?: return
        val stateId = session.lastStateId ?: return
        val positionMs = session.lastPositionMs ?: 0L
        val durationMs = session.lastDurationMs ?: 0L

        val response = sendJson(
            method = HttpMethod.Put,
            url = "https://${session.hosts.spclient}/track-playback/v1/devices/${session.deviceId}/state",
            headers = session.headers,
            body = buildJsonObject {
                put("seq_num", session.sequenceNumber++)
                putJsonObject("state_ref") {
                    put("state_machine_id", stateMachineId)
                    put("state_id", stateId)
                    put("paused", true)
                }
                putJsonObject("sub_state") {
                    put("playback_speed", 0)
                    put("position", positionMs)
                    if (durationMs > 0) put("duration", durationMs)
                    put("media_type", "AUDIO")
                    put("bitrate", DEFAULT_BITRATE)
                    put("audio_quality", "HIGH")
                    put("format", DEFAULT_AUDIO_FORMAT)
                    put("is_video_on", false)
                }
                put("previous_position", positionMs)
                put("debug_source", "pause")
            },
        ).jsonBody()
        response.obj("state_machine")?.string("state_machine_id")?.let { session.lastStateMachineId = it }
    }

    private suspend fun keepAlive(session: PlaybackSession) {
        while (true) {
            delay(KEEPALIVE_INTERVAL_MS)
            try {
                session.webSocket.send(PING_FRAME)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Throwable) {
                session.closed = true
                return
            }
        }
    }

    // --- playback -----------------------------------------------------------------

    private suspend fun play(session: PlaybackSession, track: ScrobbleTrack) {
        // Drop any command left over from an interrupted play so we can't report against a
        // stale state machine.
        while (session.frames.tryReceive().getOrNull() != null) {
            // drain
        }

        sendJson(
            method = HttpMethod.Post,
            url = "https://${session.hosts.spclient}/connect-state/v1/player/command/from/${session.deviceId}/to/${session.deviceId}",
            headers = session.headers + ("x-spotify-connection-id" to session.connectionId),
            body = playCommandBody(track, session.license),
        )

        val command = awaitCommand(session.frames)
        val stateMachine = command.obj("state_machine")
            ?: throw IllegalStateException("Spotify replace_state command has no state machine")
        val stateIndex = command.obj("state_ref")?.int("state_index") ?: 0

        val states = stateMachine.array("states")
            ?: throw IllegalStateException("Spotify state machine has no states")
        val machineTracks = stateMachine.array("tracks")
            ?: throw IllegalStateException("Spotify state machine has no tracks")

        val currentState = states.getOrNull(stateIndex)?.asObject()
            ?: throw IllegalStateException("Spotify state machine index $stateIndex is out of range")
        val currentStateId = currentState.string("state_id")
            ?: throw IllegalStateException("Spotify state machine state has no state_id")
        val currentDurationMs = trackDurationMs(machineTracks, currentState)
            ?: track.durationMs
            ?: 0L

        val nextState = states.getOrNull(stateIndex + 1)?.asObject()
        val nextStateId = nextState?.string("state_id")
        val nextDurationMs = nextState?.let { trackDurationMs(machineTracks, it) }

        var stateMachineId = stateMachine.string("state_machine_id")
            ?: throw IllegalStateException("Spotify state machine has no state_machine_id")

        val stateUrl = "https://${session.hosts.spclient}/track-playback/v1/devices/${session.deviceId}/state"

        suspend fun sendState(
            stateId: String,
            durationMs: Long?,
            debugSource: String,
            paused: Boolean,
            speed: Double,
            positionMs: Long,
            previousPositionMs: Long?,
            playbackStats: JsonObject? = null,
        ) {
            val body = buildJsonObject {
                put("seq_num", session.sequenceNumber++)
                putJsonObject("state_ref") {
                    put("state_machine_id", stateMachineId)
                    put("state_id", stateId)
                    put("paused", paused)
                }
                putJsonObject("sub_state") {
                    put("playback_speed", speed)
                    put("position", positionMs)
                    if (durationMs != null && durationMs > 0) put("duration", durationMs)
                    put("media_type", "AUDIO")
                    put("bitrate", DEFAULT_BITRATE)
                    put("audio_quality", "HIGH")
                    put("format", DEFAULT_AUDIO_FORMAT)
                    put("is_video_on", false)
                }
                if (previousPositionMs != null) put("previous_position", previousPositionMs)
                if (playbackStats != null) put("playback_stats", playbackStats)
                put("debug_source", debugSource)
            }

            val response = sendJson(HttpMethod.Put, stateUrl, session.headers, body).jsonBody()
            response.obj("state_machine")?.string("state_machine_id")?.let { stateMachineId = it }
        }

        val positionMs = streamPositionMs(track.durationMs ?: currentDurationMs.takeIf { it > 0 })

        sendState(currentStateId, currentDurationMs, "before_track_load", paused = false, speed = 0.0, positionMs = 0, previousPositionMs = null)
        sendState(currentStateId, currentDurationMs, "started_playing", paused = false, speed = 1.0, positionMs = 1_000, previousPositionMs = 1_000)

        if (positionMs >= MIN_STREAM_POSITION_MS) {
            // The web player's tracker fires at 31s and the client reports this exact debug source.
            // Spotify counts the play from it; a plain `progress` update only moves the resume point.
            sendState(currentStateId, currentDurationMs, "played_threshold_reached", paused = false, speed = 1.0, positionMs = positionMs, previousPositionMs = positionMs)
            sendState(
                currentStateId, currentDurationMs, "track_data_finalized", paused = false, speed = 1.0,
                positionMs = positionMs, previousPositionMs = positionMs,
                playbackStats = playbackStats(positionMs, currentDurationMs),
            )
        }

        if (nextStateId != null) {
            // Moving to the next state is what finalises the previous track for Spotify.
            sendState(nextStateId, nextDurationMs, "before_track_load", paused = false, speed = 0.0, positionMs = 0, previousPositionMs = positionMs)
            sendState(nextStateId, nextDurationMs, "started_playing", paused = false, speed = 1.0, positionMs = 1_000, previousPositionMs = 1_000)
        }

        // Leave the device playing, but only for as long as the track would still be running.
        // A device that stays "playing" forever becomes an active Connect player: Spotify starts
        // advancing its queue on its own and later updates target a stale state machine.
        session.lastStateMachineId = stateMachineId
        session.lastStateId = nextStateId ?: currentStateId
        session.lastDurationMs = nextDurationMs ?: currentDurationMs
        session.lastPositionMs = if (nextStateId != null) 1_000 else positionMs
        scheduleAutoPause(session)
    }

    // --- dealer frames ------------------------------------------------------------

    private suspend fun awaitConnectionId(frames: Channel<JsonObject>): String {
        val frame = awaitFrame(frames) { it.string("uri").orEmpty().startsWith(PUSHER_CONNECTION_PREFIX) }
        val headers = frame.obj("headers") ?: throw IllegalStateException("Spotify dealer connection frame has no headers")
        return headers.string("Spotify-Connection-Id")
            ?: headers.string("spotify-connection-id")
            ?: throw IllegalStateException("Spotify dealer did not provide a Spotify-Connection-Id")
    }

    private suspend fun awaitCommand(frames: Channel<JsonObject>): JsonObject {
        val frame = awaitFrame(frames) { it.string("uri").orEmpty().startsWith(TRACK_PLAYBACK_COMMAND_PREFIX) }
        val payload = frame.array("payloads")?.firstOrNull()?.asObject()
            ?: throw IllegalStateException("Spotify track-playback command has no payload")
        if (payload.string("type") != "replace_state") {
            throw IllegalStateException("Expected replace_state from Spotify, got ${payload.string("type")}")
        }
        return payload
    }

    private suspend fun awaitFrame(
        frames: Channel<JsonObject>,
        predicate: (JsonObject) -> Boolean,
    ): JsonObject = try {
        withTimeout(FRAME_TIMEOUT_MS) {
            var frame = frames.receive()
            while (!predicate(frame)) {
                frame = frames.receive()
            }
            frame
        }
    } catch (timeout: TimeoutCancellationException) {
        throw IllegalStateException("Timed out waiting for a Spotify dealer frame", timeout)
    }

    // --- requests -----------------------------------------------------------------

    private suspend fun sendJson(
        method: HttpMethod,
        url: String,
        headers: Map<String, String>,
        body: JsonObject,
    ): HttpResponse {
        val response = httpClient.request(method, url, headers, body.toString())
        if (response.statusCode !in 200..299) {
            throw IllegalStateException(
                "Spotify ${method.value} $url failed with HTTP ${response.statusCode}: " +
                    (response.body?.take(300) ?: "no response body")
            )
        }
        return response
    }

    private fun apiHeaders(accessToken: String, clientToken: String?): Map<String, String> = buildMap {
        put("Authorization", "Bearer $accessToken")
        put("Content-Type", "application/json")
        put("Accept", "application/json")
        put("App-Platform", "WebPlayer")
        put("Spotify-App-Version", WEB_PLAYER_APP_VERSION)
        if (!clientToken.isNullOrBlank()) put("client-token", clientToken)
    }

    private fun registrationBody(deviceId: String, connectionId: String, deviceName: String): JsonObject = buildJsonObject {
        putJsonObject("device") {
            put("brand", "spotify")
            putJsonObject("capabilities") {
                put("change_volume", true)
                put("enable_play_token", false)
                put("supports_file_media_type", true)
                put("play_token_lost_behavior", "pause")
                put("disable_connect", false)
                put("audio_podcasts", true)
                put("video_playback", false)
                put("manifest_formats", buildJsonArray {
                    MANIFEST_FORMATS.forEach { add(JsonPrimitive(it)) }
                })
                put("supports_preferred_media_type", true)
                put("supports_playback_offsets", true)
                put("supports_playback_speed", true)
            }
            put("device_id", deviceId)
            put("device_type", "computer")
            put("metadata", buildJsonObject {})
            put("model", "web_player")
            put("name", deviceName)
            put("platform_identifier", devicePlatformIdentifier)
            put("is_group", false)
            put("is_public", false)
            put("correlation_id", randomUuid())
            put("client_version", HARMONY_CLIENT_VERSION)
        }
        put("outro_endcontent_snooping", false)
        put("connection_id", connectionId)
        put("client_version", HARMONY_CLIENT_VERSION)
        put("volume", 65_535)
    }

    private fun playCommandBody(track: ScrobbleTrack, license: String): JsonObject {
        val contextUri = trackUri(track.trackId)
        return buildJsonObject {
            putJsonObject("command") {
                putJsonObject("context") {
                    put("uri", contextUri)
                    put("url", "context://$contextUri")
                    put("metadata", buildJsonObject {})
                }
                putJsonObject("play_origin") {
                    put("feature_identifier", "harmony")
                    put("feature_version", WEB_PLAYER_APP_VERSION)
                    put("referrer_identifier", "spotube")
                }
                putJsonObject("options") {
                    put("license", license)
                    put("skip_to", buildJsonObject {})
                    put("player_options_override", buildJsonObject {})
                }
                putJsonObject("logging_params") {
                    put("page_instance_ids", buildJsonArray {})
                    put("interaction_ids", buildJsonArray {})
                    put("command_id", randomHex(32))
                }
                put("endpoint", "play")
            }
        }
    }

    // --- client token / hosts -----------------------------------------------------

    private suspend fun resolveClientToken(): String? {
        val cached = storage.getString(CLIENT_TOKEN_KEY)
        val expiresAt = storage.getString(CLIENT_TOKEN_EXPIRY_KEY)?.toLongOrNull() ?: 0L
        if (!cached.isNullOrBlank() && expiresAt > nowMillis() + CLIENT_TOKEN_MARGIN_MS) return cached

        return try {
            val body = buildJsonObject {
                putJsonObject("client_data") {
                    put("client_version", WEB_PLAYER_APP_VERSION)
                    put("client_id", WEB_PLAYER_CLIENT_ID)
                    putJsonObject("js_sdk_data") {
                        put("device_brand", "unknown")
                        put("device_model", "unknown")
                        put("os", "unknown")
                        put("os_version", "unknown")
                        put("device_id", randomUuid())
                        put("device_type", "computer")
                    }
                }
            }
            val response = httpClient.request(
                method = HttpMethod.Post,
                url = CLIENT_TOKEN_URL,
                requestHeaders = mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
                body = body.toString(),
            )
            val granted = response.jsonBody().obj("granted_token") ?: return cached
            val token = granted.string("token") ?: return cached
            val ttlSeconds = granted.long("expires_after_seconds") ?: 0L
            storage.putString(CLIENT_TOKEN_KEY, token)
            storage.putString(CLIENT_TOKEN_EXPIRY_KEY, (nowMillis() + ttlSeconds * 1_000).toString())
            token
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            // The client token is an optimisation; registration still gets a chance without it.
            cached
        }
    }

    private suspend fun resolveHosts(): SpotifyHosts {
        cachedHosts?.takeIf { it.expiresAt > nowMillis() }?.let { return it.hosts }

        val response = httpClient.request(
            method = HttpMethod.Get,
            url = APRESOLVE_URL,
            requestHeaders = null,
            body = null,
        )
        if (response.statusCode !in 200..299) {
            throw IllegalStateException("Spotify apresolve failed with HTTP ${response.statusCode}")
        }
        val body = response.jsonBody()
        val dealer = body.array("dealer-g2")?.firstHost()
            ?: throw IllegalStateException("Spotify apresolve returned no dealer host")
        val spclient = body.array("spclient")?.firstHost()
            ?: throw IllegalStateException("Spotify apresolve returned no spclient host")

        val hosts = SpotifyHosts(dealer = dealer, spclient = spclient)
        cachedHosts = CachedHosts(hosts = hosts, expiresAt = nowMillis() + HOSTS_TTL_MS)
        return hosts
    }

    private fun JsonArray.firstHost(): String? = firstOrNull()
        ?.jsonPrimitive
        ?.contentOrNull
        ?.trim()
        ?.removeSuffix(":443")
        ?.takeIf { it.isNotEmpty() }

    // --- helpers ------------------------------------------------------------------

    /**
     * A stable, human-looking device name (the kind people give their speakers). Randomised
     * once per install so the device doesn't stand out or change between sessions.
     */
    private suspend fun deviceName(): String {
        storage.getString(DEVICE_NAME_KEY)?.takeIf { it.isNotBlank() }?.let { return it }
        val name = "${DEVICE_ADJECTIVES.random()} ${DEVICE_NOUNS.random()} ${Random.nextInt(10, 100)}"
        storage.putString(DEVICE_NAME_KEY, name)
        return name
    }

    private fun trackUri(trackId: String): String =
        if (trackId.startsWith("spotify:")) trackId else "spotify:track:$trackId"

    private fun trackDurationMs(tracks: JsonArray, state: JsonObject): Long? {
        val trackIndex = state.int("track") ?: return null
        val metadata = tracks.getOrNull(trackIndex)?.asObject()?.obj("metadata") ?: return null
        return metadata.long("duration")?.takeIf { it > 0 }
    }

    /**
     * Spotify counts a stream at 30 seconds. The host scrobbles at half the track duration
     * (capped at four minutes), so report roughly that much listening, but never less than the
     * stream threshold and never past the end of the track.
     */
    private fun streamPositionMs(durationMs: Long?): Long {
        val reported = durationMs
            ?.let { minOf(it / 2, MAX_SCROBBLE_THRESHOLD_MS) }
            ?.coerceAtLeast(MIN_STREAM_POSITION_MS)
            ?: MIN_STREAM_POSITION_MS

        return if (durationMs != null && durationMs > MIN_STREAM_POSITION_MS + 1_000) {
            reported.coerceAtMost(durationMs - 1_000)
        } else {
            reported
        }
    }

    /** Mirrors the web player's `track_data_finalized` stats payload closely enough for accounting. */
    private fun playbackStats(positionMs: Long, durationMs: Long): JsonObject = buildJsonObject {
        put("ms_total_est", if (durationMs > 0) durationMs else positionMs)
        put("ms_metadata_duration", 0)
        put("ms_manifest_latency", 50)
        put("ms_manifest_parse_latency", 0)
        put("ms_key_system_info_latency", 0)
        put("ms_latency", 400)
        put("ms_first_bytes_latency", 450)
        put("start_offset_ms", 0)
        put("ms_initial_buffering", 200)
        put("ms_initial_rebuffer", 200)
        put("ms_seek_rebuffering", 0)
        put("ms_stalled", 0)
        put("max_ms_seek_rebuffering", 0)
        put("max_ms_stalled", 0)
        put("n_stalls", 0)
        put("n_rendition_upgrade", 0)
        put("n_rendition_downgrade", 0)
        put("bps_bandwidth_max", 0)
        put("bps_bandwidth_min", 0)
        put("bps_bandwidth_avg", 0)
        put("audiocodec", "mp4")
        put("audio_start_bitrate", DEFAULT_BITRATE)
        put("video_start_bitrate", JsonNull)
        put("start_bitrate", DEFAULT_BITRATE)
        put("time_weighted_bitrate", 0)
        put("key_system", "widevine")
        put("ms_key_latency", 600)
        put("total_bytes", positionMs * DEFAULT_BITRATE / 8_000)
        put("local_time_ms", nowMillis())
        put("n_dropped_video_frames", 0)
        put("n_total_video_frames", 0)
        put("resolution_max", 0)
        put("resolution_min", 0)
        put("strategy", "MSE")
        putJsonObject("ms_played_per_surface") {}
        put("ms_played_visible", 0)
        putJsonObject("ms_played_per_audio_format") {
            put("mp4;$DEFAULT_BITRATE", positionMs)
            put("mp4a.40.2;$DEFAULT_BITRATE", positionMs)
        }
        putJsonObject("ms_played_per_video_format") {}
    }

    private fun randomHex(length: Int): String = buildString(length) {
        repeat(length) { append(HEX_DIGITS[Random.nextInt(HEX_DIGITS.length)]) }
    }

    private fun randomUuid(): String = listOf(8, 4, 4, 4, 12).joinToString("-") { randomHex(it) }

    private fun HttpResponse.jsonBody(): JsonObject = body
        ?.takeIf { it.isNotBlank() }
        ?.let { runCatching { json.parseToJsonElement(it).asObject() }.getOrNull() }
        ?: buildJsonObject {}

    private fun JsonElement?.asObject(): JsonObject? = this as? JsonObject
    private fun JsonObject.obj(key: String): JsonObject? = get(key).asObject()
    private fun JsonObject.array(key: String): JsonArray? = get(key) as? JsonArray
    private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(key: String): Int? = string(key)?.toIntOrNull()
    private fun JsonObject.long(key: String): Long? = string(key)?.toLongOrNull()

    private class PlaybackSession(
        val deviceId: String,
        val connectionId: String,
        val hosts: SpotifyHosts,
        val headers: Map<String, String>,
        val webSocket: WebSocketSession,
        val frames: Channel<JsonObject>,
        val pumpJob: Job,
        var sequenceNumber: Int,
        val license: String,
    ) {
        var keepAliveJob: Job? = null
        var pauseJob: Job? = null
        var lastStateMachineId: String? = null
        var lastStateId: String? = null
        var lastDurationMs: Long? = null
        var lastPositionMs: Long? = null
        var closed: Boolean = false
    }

    private data class SpotifyHosts(val dealer: String, val spclient: String)

    private data class CachedHosts(val hosts: SpotifyHosts, val expiresAt: Long)

    private companion object {
        const val APRESOLVE_URL = "https://apresolve.spotify.com/?type=dealer-g2&type=spclient"
        const val CLIENT_TOKEN_URL = "https://clienttoken.spotify.com/v1/clienttoken"
        const val CLIENT_TOKEN_KEY = "spotify.scrobble.client_token"
        const val CLIENT_TOKEN_EXPIRY_KEY = "spotify.scrobble.client_token_expiry"
        const val CLIENT_TOKEN_MARGIN_MS = 60_000L
        const val HOSTS_TTL_MS = 10 * 60 * 1000L

        const val PUSHER_CONNECTION_PREFIX = "hm://pusher/v1/connections/"
        const val TRACK_PLAYBACK_COMMAND_PREFIX = "hm://track-playback/v1/command"

        const val FRAME_TIMEOUT_MS = 20_000L

        const val DEVICE_ID_LENGTH = 40
        const val DEVICE_NAME_KEY = "spotify.scrobble.device_name"
        const val DEFAULT_LICENSE = "tft"
        const val DEFAULT_BITRATE = 128_000
        const val DEFAULT_AUDIO_FORMAT = 10

        const val MIN_STREAM_POSITION_MS = 31_000L
        const val MAX_SCROBBLE_THRESHOLD_MS = 4 * 60 * 1000L

        const val KEEPALIVE_INTERVAL_MS = 30_000L
        const val MIN_PLAYING_WINDOW_MS = 15_000L
        const val MAX_PLAYING_WINDOW_MS = 10 * 60 * 1000L
        const val AUTO_PAUSE_FALLBACK_MS = 45_000L
        const val PING_FRAME = """{"type":"ping"}"""

        // Values observed from the current web player; Spotify accepts them for track-playback.
        const val WEB_PLAYER_CLIENT_ID = "d8a5ed958d274c2e8ee717e6a4b0971d"
        const val WEB_PLAYER_APP_VERSION = "1.3.14.606.ga40084e7fa51"
        const val HARMONY_CLIENT_VERSION = "harmony:4.82.0-04bdb077a"
        const val DEFAULT_PLATFORM_IDENTIFIER = "web_player linux undefined;chrome 158.0.0.0;desktop"

        val MANIFEST_FORMATS = listOf(
            "file_ids_mp3",
            "file_urls_mp3",
            "manifest_urls_audio_ad",
            "file_urls_external",
            "file_ids_mp4",
        )

        val DEVICE_ADJECTIVES = listOf(
            "Mellow", "Rusty", "Sunny", "Velvet", "Cosmic", "Breezy", "Silent", "Amber",
            "Ivory", "Lunar", "Fuzzy", "Crimson", "Golden", "Quiet", "Wandering", "Hidden",
            "Electric", "Maple", "Drifting", "Copper",
        )

        val DEVICE_NOUNS = listOf(
            "Otter", "Lantern", "Falcon", "Willow", "Harbor", "Comet", "Meadow", "Sparrow",
            "Canyon", "Ember", "Pebble", "Voyager", "Hedgehog", "Beacon", "River", "Cedar",
            "Kestrel", "Dune", "Fjord", "Aurora",
        )

        const val HEX_DIGITS = "0123456789abcdef"
    }
}
