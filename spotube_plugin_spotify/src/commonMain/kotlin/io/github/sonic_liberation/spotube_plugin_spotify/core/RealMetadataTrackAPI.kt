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



package io.github.sonic_liberation.spotube_plugin_spotify.core

import org.spotube.plugin_interfaces.plugin_apis.metadata.album.MetadataAlbum
import org.spotube.plugin_interfaces.plugin_apis.metadata.album.MetadataAlbumType
import org.spotube.plugin_interfaces.plugin_apis.metadata.artist.MetadataArtist
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.PaginationResult
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.PaginationStrategy
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.Thumbnail
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrackAPI
import io.github.sonic_liberation.spotify_gql_client.gql.SpotifyGQLClient
import io.github.sonic_liberation.spotify_gql_client.gql.UserLibraryTrackResponse
import io.github.sonic_liberation.spotify_gql_client.gql.tracks.GetTrackResponse

class RealMetadataTrackAPI(val spotifyGQLClient: SpotifyGQLClient) : MetadataTrackAPI {
    override suspend fun getTrack(id: String): MetadataTrack {
        val uri = "spotify:track:$id"
        val response = spotifyGQLClient.tracks.getTrack(uri)
            ?: throw Exception("Track not found: $id")
        return response.toMetadataTrack()
    }

    override suspend fun savedTracks(pagination: PaginationStrategy?): PaginationResult<MetadataTrack> {
        val paging = pagination.getOffsetOrDefault()
        val response = spotifyGQLClient.library.savedTracks(
            offset = paging.offset,
            limit = paging.limit,
        ) ?: return PaginationResult(emptyList(), 0, null)

        val library = response.data.me.library?.tracks ?: return PaginationResult(emptyList(), 0, null)
        val pageItems = library.items
        // Some library entries can be missing track data (local/unavailable tracks); filter them
        // out, but paginate on the raw server page so filtered entries don't stall the next offset.
        val items = pageItems.mapNotNull { it.toMetadataTrack() }
        val totalCount = library.totalCount
        val fetched = paging.offset + pageItems.size
        val nextPagination = when {
            pageItems.isEmpty() -> null
            totalCount > 0 -> if (fetched < totalCount) {
                PaginationStrategy.Offset(offset = fetched, limit = paging.limit)
            } else null
            pageItems.size >= paging.limit -> PaginationStrategy.Offset(offset = fetched, limit = paging.limit)
            else -> null
        }

        return PaginationResult(
            items = items,
            totalCount = totalCount,
            nextPagination = nextPagination,
        )
    }

    override suspend fun isSavedTracks(ids: List<String>): List<Boolean> {
        if (ids.isEmpty()) return emptyList()
        val uris = ids.map { "spotify:track:$it" }
        val response = spotifyGQLClient.tracks.areTracksSaved(uris) ?: return ids.map { false }

        return response.data.lookup.map { it.data.isCurated }
    }

    override suspend fun saveTracks(ids: List<String>) {
        if (ids.isEmpty()) return
        val uris = ids.map { "spotify:track:$it" }
        spotifyGQLClient.tracks.saveTracks(uris)
    }

    override suspend fun removeSavedTracks(ids: List<String>) {
        if (ids.isEmpty()) return
        val uris = ids.map { "spotify:track:$it" }
        spotifyGQLClient.tracks.unsaveTracks(uris)
    }

    override suspend fun recommendationsBasedOnTracks(
        seedTrackIds: List<String>,
        limit: Int
    ): List<MetadataTrack> {
        if (seedTrackIds.isEmpty()) return emptyList()

        val radioResponse = spotifyGQLClient.tracks.radioPlaylist(seedTrackIds.first())
            ?: return emptyList()

        val playlistUri = radioResponse.mediaItems.firstOrNull()?.uri ?: return emptyList()
        val playlist = spotifyGQLClient.playlist.fetchPlaylist(playlistUri, limit)
            ?: return emptyList()

        return playlist.data.playlistV2.content?.items
            ?.mapNotNull { it.itemV2?.data?.toMetadataTrack() }.orEmpty()
    }

    private fun UserLibraryTrackResponse.toMetadataTrack(): MetadataTrack? {
        val trackWrapper = track ?: return null
        val trackData = trackWrapper.data ?: return null
        // fetchLibraryTracks puts the URI on the wrapper (`track._uri`), not inside
        // `track.data` (which has no `uri` field). Reading trackData.uri gave "" and
        // filtered out every liked track even though totalCount was correct.
        val uri = listOfNotNull(
            trackWrapper.uri,
            trackData.uri.takeIf { it.isNotEmpty() },
            trackData.id?.let { "spotify:track:$it" },
        ).firstOrNull { it.startsWith("spotify:track:") } ?: return null
        return buildMetadataTrack(
            uri = uri,
            name = trackData.name,
            duration = trackData.duration,
            trackNumber = trackData.trackNumber,
            discNumber = trackData.discNumber,
            artists = trackData.artists,
            albumOfTrack = trackData.albumOfTrack,
            contentRating = trackData.contentRating,
        )
    }

    private fun GetTrackResponse.toMetadataTrack(): MetadataTrack {
        val track = data.trackUnion
        val album = track.albumOfTrack
        val albumArtists = album.artists?.items ?: track.artists?.items.orEmpty()
        // getTrack can return an empty firstArtist and no artists at all; when that happens fall
        // back to the album credits (or drop the credits) instead of emitting a blank artist row.
        val artistItems = buildList {
            for (a in track.firstArtist?.items.orEmpty()) {
                val uri = a.uri
                val label = a.profile?.name
                if (!uri.isNullOrBlank() && !label.isNullOrBlank()) {
                    add(MetadataArtist.Basic(uri.removePrefix("spotify:artist:"), label, emptyList(), uri))
                }
            }
            if (isEmpty()) {
                for (a in albumArtists) {
                    val uri = a.uri
                    val label = a.profile?.name
                    if (!uri.isNullOrBlank() && !label.isNullOrBlank()) {
                        add(MetadataArtist.Basic(uri.removePrefix("spotify:artist:"), label, emptyList(), uri))
                    }
                }
            }
        }
        val albumModels = albumArtists.mapNotNull { a ->
            val uri = a.uri
            val label = a.profile?.name
            if (!uri.isNullOrBlank() && !label.isNullOrBlank()) {
                MetadataArtist.Basic(uri.removePrefix("spotify:artist:"), label, emptyList(), uri)
            } else null
        }
        val thumbnails = album.coverArt?.sources?.map { Thumbnail(it.url, it.width ?: 0, it.height ?: 0) }.orEmpty()
        return MetadataTrack(
            id = track.id,
            title = track.name,
            durationMs = track.duration.totalMilliseconds,
            trackNumber = track.trackNumber,
            discNumber = track.discNumber,
            artists = artistItems,
            album = MetadataAlbum.Detailed(
                id = album.id,
                title = album.name,
                description = null,
                thumbnails = thumbnails,
                albumType = when (album.type.uppercase()) {
                    "SINGLE" -> MetadataAlbumType.Single
                    "COMPILATION" -> MetadataAlbumType.Collection
                    else -> MetadataAlbumType.Album
                },
                artists = albumModels,
                externalUri = album.uri,
                releaseDate = album.date?.isoString,
                genres = emptyList(),
                trackCount = album.tracks?.totalCount ?: 0,
            ),
            explicit = track.contentRating.label.let { it != "NONE" && it != "" },
            popularity = track.playcount?.toIntOrNull(),
            isrcCode = null,
            externalUri = track.uri,
            thumbnails = thumbnails,
        )
    }

}
