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

import org.spotube.plugin_interfaces.plugin_apis.scrobble.ScrobbleAPI
import org.spotube.plugin_interfaces.plugin_apis.scrobble.ScrobbleTrack

/** Reports plays to Spotify through the web player's track-playback protocol. */
class RealScrobbleAPI(
    private val client: SpotifyTrackPlaybackClient,
) : ScrobbleAPI {
    override suspend fun scrobble(track: ScrobbleTrack) = client.scrobble(track)

    /** The device is kept registered while the app runs; tear it down when the service closes. */
    override fun close() = client.close()
}
