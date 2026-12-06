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
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import org.spotube.plugin_interfaces.host_apis.WebSocketAPI
import org.spotube.plugin_interfaces.host_apis.WebSocketFrame

/**
 * Adapts the host's [WebSocketAPI] to the narrow [WebSocketTransport] the track-playback client
 * needs. The host buffers frames until collection begins, which is exactly what the dealer
 * handshake requires.
 */
class HostWebSocketTransport(
    private val api: WebSocketAPI,
) : WebSocketTransport {
    override suspend fun connect(url: String): WebSocketSession {
        val rawSession = api.connect(url = url)
        return object : WebSocketSession {
            override val messages: Flow<String> = rawSession.incomingFlow()
                .filterIsInstance<WebSocketFrame.Text>()
                .map { it.text }

            override suspend fun send(text: String) {
                rawSession.send(WebSocketFrame.Text(text))
            }

            override suspend fun close() {
                runCatching { rawSession.closeSession() }
                rawSession.close()
            }

            override fun release() {
                rawSession.close()
            }
        }
    }
}
