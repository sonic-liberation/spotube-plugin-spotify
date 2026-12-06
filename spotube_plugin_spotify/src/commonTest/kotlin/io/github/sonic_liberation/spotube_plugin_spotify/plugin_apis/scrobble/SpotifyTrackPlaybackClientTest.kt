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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.spotube.plugin_interfaces.host_apis.HttpClientAPI
import org.spotube.plugin_interfaces.host_apis.HttpMethod
import org.spotube.plugin_interfaces.host_apis.HttpResponse
import org.spotube.plugin_interfaces.host_apis.PersistedStorageAPI
import org.spotube.plugin_interfaces.plugin_apis.scrobble.ScrobbleTrack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SpotifyTrackPlaybackClientTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val requests = mutableListOf<RecordedRequest>()
    private var playCommandStatus = 200
    private var playCount = 0
    private var stateCount = 0

    private val connectionFrame =
        """{"type":"message","method":"PUT","uri":"hm://pusher/v1/connections/abc","headers":{"Spotify-Connection-Id":"conn-1"}}"""

    private fun commandFrame(play: Int) = """
        {"type":"message","uri":"hm://track-playback/v1/command","payloads":[{
          "type":"replace_state",
          "state_ref":{"state_index":0,"paused":false},
          "state_machine":{
            "state_machine_id":"sm-$play-0",
            "states":[
              {"state_id":"state-a-$play","track":0},
              {"state_id":"state-b-$play","track":1}
            ],
            "tracks":[
              {"metadata":{"uri":"spotify:track:aaa","duration":200000}},
              {"metadata":{"uri":"spotify:track:bbb","duration":180000}}
            ]
          }
        }]}
    """.trimIndent()

    private val transport = FakeTransport(connectionFrame)

    private val storage = object : PersistedStorageAPI {
        private val values = mutableMapOf<String, String>()
        override suspend fun putString(key: String, value: String) { values[key] = value }
        override suspend fun getString(key: String): String? = values[key]
        override suspend fun remove(key: String) { values.remove(key) }
        override suspend fun getKeys(): List<String> = values.keys.toList()
    }

    private val http = object : HttpClientAPI {
        override suspend fun request(
            method: HttpMethod,
            url: String,
            requestHeaders: Map<String, String>?,
            body: String?,
        ): HttpResponse {
            requests += RecordedRequest(method, url, requestHeaders.orEmpty(), body)
            return respond(method, url)
        }
    }

    private fun respond(method: HttpMethod, url: String): HttpResponse = when {
        url.startsWith("https://apresolve.spotify.com") -> ok(
            """{"dealer-g2":["dealer.example.com:443"],"spclient":["spclient.example.com:443"]}"""
        )

        url == "https://clienttoken.spotify.com/v1/clienttoken" -> ok(
            """{"granted_token":{"token":"client-token","expires_after_seconds":3600}}"""
        )

        method == HttpMethod.Post && url.endsWith("/track-playback/v1/devices") -> ok(
            """{"initial_seq_num":2,"effective_license":"tft"}"""
        )

        url.contains("/connect-state/v1/player/command/") -> {
            if (playCommandStatus == 200) {
                playCount++
                stateCount = 0
                transport.emit(commandFrame(playCount))
            }
            HttpResponse(
                statusCode = playCommandStatus,
                headers = emptyMap(),
                body = if (playCommandStatus == 200) """{"ack_id":"ack-$playCount"}""" else """{"error":"boom"}""",
            )
        }

        method == HttpMethod.Put && url.endsWith("/state") -> {
            stateCount++
            ok("""{"state_machine":{"state_machine_id":"sm-$playCount-$stateCount"}}""")
        }

        method == HttpMethod.Delete -> ok("{}")

        else -> throw IllegalStateException("unexpected request: $method $url")
    }

    private fun ok(body: String) = HttpResponse(statusCode = 200, headers = emptyMap(), body = body)

    private fun client(scope: CoroutineScope) = SpotifyTrackPlaybackClient(
        httpClient = http,
        storage = storage,
        webSocketTransport = transport,
        accessTokenProvider = { "access-token" },
        nowMillis = { 1_000L },
        scope = scope,
    )

    private fun track(durationMs: Long?) = ScrobbleTrack(
        timestamp = 1_700_000_000,
        trackId = "abc123",
        artistId = "artist",
        albumId = "album",
        trackName = "Track",
        artistName = "Artist",
        albumName = "Album",
        streamingProvider = "spotify",
        durationMs = durationMs,
    )

    private fun body(request: RecordedRequest): JsonObject =
        json.parseToJsonElement(request.body!!).jsonObject

    private fun stateRef(request: RecordedRequest): JsonObject =
        body(request)["state_ref"]!!.jsonObject

    private fun stateUpdates(): List<RecordedRequest> =
        requests.filter { it.method == HttpMethod.Put && it.url.endsWith("/state") }

    private fun registrations(): List<RecordedRequest> =
        requests.filter { it.method == HttpMethod.Post && it.url.endsWith("/track-playback/v1/devices") }

    private fun playCommands(): List<RecordedRequest> =
        requests.filter { it.url.contains("/connect-state/v1/player/command/") }

    @Test
    fun `scrobble registers once, reports the stream threshold and stays connected`() = runTest {
        val client = client(backgroundScope)
        client.scrobble(track(durationMs = 200_000))

        // Every request must be absolute: a bare host resolves to http://localhost in Ktor.
        assertTrue(requests.all { it.url.startsWith("https://") }, requests.joinToString { it.url })

        val registration = registrations().single()
        val device = body(registration)["device"]!!.jsonObject
        assertEquals("conn-1", body(registration)["connection_id"]!!.jsonPrimitive.content)

        // A stable, human-looking device name that doesn't advertise the app.
        val deviceName = device["name"]!!.jsonPrimitive.content
        assertNotEquals("Spotube", deviceName)
        assertTrue(Regex("""^[A-Z][a-z]+ [A-Z][a-z]+ \d{1,2}$""").matches(deviceName), deviceName)
        assertEquals(deviceName, storage.getString("spotify.scrobble.device_name"))

        val command = playCommands().single()
        assertEquals(
            "spotify:track:abc123",
            json.parseToJsonElement(command.body!!).jsonObject["command"]!!.jsonObject["context"]!!.jsonObject["uri"]!!.jsonPrimitive.content,
        )

        val updates = stateUpdates()
        assertEquals(
            listOf(
                "before_track_load", "started_playing", "played_threshold_reached", "track_data_finalized",
                "before_track_load", "started_playing", "pause",
            ),
            updates.map { body(it)["debug_source"]!!.jsonPrimitive.content },
        )

        // state_machine_id from the replace_state command is used first, then the server-issued
        // revision from each response is chained into the next update.
        assertEquals("sm-1-0", stateRef(updates[0])["state_machine_id"]!!.jsonPrimitive.content)
        updates.drop(1).forEachIndexed { index, request ->
            assertEquals("sm-1-${index + 1}", stateRef(request)["state_machine_id"]!!.jsonPrimitive.content)
        }

        val threshold = body(updates[2])
        assertEquals("state-a-1", stateRef(updates[2])["state_id"]!!.jsonPrimitive.content)
        assertTrue(threshold["sub_state"]!!.jsonObject["position"]!!.jsonPrimitive.long >= 31_000L)

        val finalized = body(updates[3])
        assertTrue(finalized["playback_stats"]!!.jsonObject["ms_played_per_audio_format"]!!.jsonObject.isNotEmpty())

        // The device stays registered until close(); no per-scrobble deregistration.
        assertTrue(requests.none { it.method == HttpMethod.Delete })

        client.close()
    }

    @Test
    fun `two scrobbles reuse one device and one dealer connection`() = runTest {
        val client = client(backgroundScope)
        client.scrobble(track(durationMs = 200_000))
        client.scrobble(track(durationMs = 200_000))

        assertEquals(1, transport.connectCount)
        assertEquals(1, registrations().size)
        assertEquals(2, playCommands().size)
        assertEquals(14, stateUpdates().size)
        assertEquals("sm-2-0", stateRef(stateUpdates()[7])["state_machine_id"]!!.jsonPrimitive.content)
        assertTrue(requests.none { it.method == HttpMethod.Delete })

        client.close()
    }

    @Test
    fun `scrobble reports a position past the thirty second threshold`() = runTest {
        client(backgroundScope).scrobble(track(durationMs = 400_000))

        val threshold = stateUpdates()
            .map { body(it) }
            .first { it["debug_source"]!!.jsonPrimitive.content == "played_threshold_reached" }

        // Half of 6m40s is 3m20s, below the four minute scrobble cap.
        assertEquals(200_000L, threshold["sub_state"]!!.jsonObject["position"]!!.jsonPrimitive.long)
    }

    @Test
    fun `scrobble reuses a cached client token`() = runTest {
        storage.putString("spotify.scrobble.client_token", "cached-token")
        storage.putString("spotify.scrobble.client_token_expiry", Long.MAX_VALUE.toString())

        client(backgroundScope).scrobble(track(durationMs = 200_000))

        assertTrue(requests.none { it.url.contains("clienttoken.spotify.com") })
        assertEquals("cached-token", registrations().single().headers["client-token"])
    }

    @Test
    fun `failed session reconnects once and releases the device`() = runTest {
        playCommandStatus = 500

        assertFailsWith<IllegalStateException> { client(backgroundScope).scrobble(track(durationMs = 200_000)) }

        assertEquals(2, transport.connectCount)
        assertTrue(transport.releaseCount >= 2)
        assertTrue(requests.none { it.method == HttpMethod.Delete })
    }

    private data class RecordedRequest(
        val method: HttpMethod,
        val url: String,
        val headers: Map<String, String>,
        val body: String?,
    )

    private class FakeTransport(private val connectionFrame: String) : WebSocketTransport {
        var connectCount = 0
        var releaseCount = 0
        private var flow: MutableSharedFlow<String>? = null

        override suspend fun connect(url: String): WebSocketSession {
            connectCount++
            val sessionFlow = MutableSharedFlow<String>(replay = 8, extraBufferCapacity = 64)
            flow = sessionFlow
            sessionFlow.tryEmit(connectionFrame)
            return object : WebSocketSession {
                override val messages: Flow<String> = sessionFlow

                override suspend fun send(text: String) = Unit
                override suspend fun close() { releaseCount++ }
                override fun release() { releaseCount++ }
            }
        }

        fun emit(text: String) {
            flow?.tryEmit(text)
        }
    }
}
