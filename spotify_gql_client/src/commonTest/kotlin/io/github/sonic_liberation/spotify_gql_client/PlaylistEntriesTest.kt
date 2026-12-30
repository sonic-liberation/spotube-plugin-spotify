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

package io.github.sonic_liberation.spotify_gql_client

import io.github.sonic_liberation.spotify_gql_client.gql.playlist.PlaylistClient
import io.github.sonic_liberation.spotify_gql_client.loader.ResourceLoader
import kotlinx.coroutines.test.runTest
import org.spotube.plugin_interfaces.host_apis.HttpClientAPI
import org.spotube.plugin_interfaces.host_apis.HttpMethod
import org.spotube.plugin_interfaces.host_apis.HttpResponse
import kotlin.test.Test
import kotlin.test.assertEquals

/** Answers each request with the next of [bodies], and remembers what was asked. */
private class Pages(private vararg val bodies: String) : HttpClientAPI {
    val asked = mutableListOf<String>()
    override suspend fun request(
        method: HttpMethod,
        url: String,
        requestHeaders: Map<String, String>?,
        body: String?,
    ): HttpResponse {
        asked += body.orEmpty()
        return HttpResponse(statusCode = 200, headers = emptyMap(), body = bodies[asked.size - 1])
    }
}

class PlaylistEntriesTest {
    private val page = ResourceLoader().readText("fetchPlaylist_200.json")
    private val track = "spotify:track:2Z8WuEywRWYTKe1NybPQEW"
    private val entry = "65366334663265623737346263353761"

    @Test
    fun `finds the entry id of a track, not the track id`() = runTest {
        // The fixture holds 25 of 50 entries, so there is a second page: the same track again, in another entry.
        val client = PlaylistClient(Pages(page, page.replace(entry, "second-page")))

        val found = client.findEntryUids("spotify:playlist:x", setOf(track))

        assertEquals(listOf(entry, "second-page"), found)
    }

    @Test
    fun `finds nothing for a track that isn't there`() = runTest {
        val client = PlaylistClient(Pages(page, page))

        assertEquals(emptyList(), client.findEntryUids("spotify:playlist:x", setOf("spotify:track:absent")))
    }
}
