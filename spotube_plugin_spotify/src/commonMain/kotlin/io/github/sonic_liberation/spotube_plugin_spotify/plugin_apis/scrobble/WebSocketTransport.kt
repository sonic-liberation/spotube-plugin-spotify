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

import kotlinx.coroutines.flow.Flow

/**
 * The Spotify dealer connection is a WebSocket, and the play reporting flow depends on it:
 * the dealer hands out the `Spotify-Connection-Id` used when registering the playback device
 * and pushes the `replace_state` command that carries the state machine the client must report
 * against.
 *
 * `plugin_interfaces` does not expose a WebSocket host API yet, so the protocol client is written
 * against this narrow abstraction. Wiring it up later is a single adapter:
 *
 * ```kotlin
 * class HostWebSocketTransport(private val api: WebSocketAPI) : WebSocketTransport {
 *     override suspend fun connect(url: String): WebSocketSession { ... }
 * }
 * ```
 */
interface WebSocketTransport {
    suspend fun connect(url: String): WebSocketSession
}

interface WebSocketSession {
    /**
     * Text frames pushed by the server. Must be hot: collection starts when [WebSocketTransport.connect]
     * returns, and frames arriving while the caller performs HTTP work must not be dropped.
     */
    val messages: Flow<String>

    suspend fun send(text: String)

    /** Graceful close handshake. */
    suspend fun close()

    /** Non-suspending teardown, for shutdown paths that cannot await. */
    fun release()
}

/** Thrown when the host does not (yet) provide a WebSocket implementation. */
class WebSocketUnavailableException(message: String) : IllegalStateException(message)
