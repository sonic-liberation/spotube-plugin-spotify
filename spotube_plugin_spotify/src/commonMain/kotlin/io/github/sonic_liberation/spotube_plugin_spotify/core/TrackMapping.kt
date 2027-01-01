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

import io.github.sonic_liberation.spotify_gql_client.gql.AlbumOfTrack
import io.github.sonic_liberation.spotify_gql_client.gql.ArtistList
import io.github.sonic_liberation.spotify_gql_client.gql.ContentRating
import io.github.sonic_liberation.spotify_gql_client.gql.CoverArt
import io.github.sonic_liberation.spotify_gql_client.gql.ImageSource
import io.github.sonic_liberation.spotify_gql_client.gql.ImageSourceV2
import io.github.sonic_liberation.spotify_gql_client.gql.PlaylistImages
import io.github.sonic_liberation.spotify_gql_client.gql.TrackDuration
import org.spotube.plugin_interfaces.plugin_apis.metadata.album.MetadataAlbum
import org.spotube.plugin_interfaces.plugin_apis.metadata.album.MetadataAlbumType
import org.spotube.plugin_interfaces.plugin_apis.metadata.artist.MetadataArtist
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.Thumbnail
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack

// Image fields arrive in a few shapes: some payloads put width/height while others only carry
// maxWidth/maxHeight, and blank URLs occasionally sit next to usable sources. Normalise all of
// them in one place so artwork is never silently dropped by a mapping site.
internal fun List<ImageSource>.toThumbnails(): List<Thumbnail> = mapNotNull { source ->
    val url = source.url
    if (url.isBlank()) null else Thumbnail(
        url = url,
        width = source.width?.takeIf { it > 0 } ?: source.maxWidth?.takeIf { it > 0 } ?: 0,
        height = source.height?.takeIf { it > 0 } ?: source.maxHeight?.takeIf { it > 0 } ?: 0,
    )
}

// ImageV2 always carries maxWidth/maxHeight only (entity cover art in home/library entities).
internal fun List<ImageSourceV2>.toThumbnails(): List<Thumbnail> = mapNotNull { source ->
    val url = source.url
    if (url.isBlank()) null else Thumbnail(
        url = url,
        width = source.maxWidth?.takeIf { it > 0 } ?: 0,
        height = source.maxHeight?.takeIf { it > 0 } ?: 0,
    )
}

internal fun CoverArt?.toThumbnails(): List<Thumbnail> = this?.sources?.toThumbnails().orEmpty()

internal fun PlaylistImages?.toThumbnails(): List<Thumbnail> = this?.items.orEmpty()
    .asSequence()
    .map { it.sources.toThumbnails() }
    .firstOrNull { it.isNotEmpty() }
    .orEmpty()

/**
 * Single place that turns a track payload shared by liked tracks, artist top tracks and
 * playlist entries into a [MetadataTrack]. Keeping the mapping in one function guarantees every
 * list that shows a track exposes the same album artwork and artist data - a missing thumbnail
 * on `MetadataTrack.thumbnails` (as opposed to `track.album.thumbnails`) is what left rows
 * without cover art in Spotube.
 */
internal fun buildMetadataTrack(
    uri: String,
    name: String,
    duration: TrackDuration?,
    trackNumber: Int?,
    discNumber: Int?,
    artists: ArtistList?,
    albumOfTrack: AlbumOfTrack?,
    contentRating: ContentRating?,
    playcount: String? = null,
): MetadataTrack {
    val albumUri = albumOfTrack?.uri ?: ""
    val albumId = albumOfTrack?.id?.takeIf { it.isNotBlank() }
        ?: albumUri.removePrefix("spotify:album:")
    val artistItems = artists?.items.orEmpty()
    val albumArtists = albumOfTrack?.artists?.items.orEmpty()
    val sourceArtists = if (artistItems.isNotEmpty()) artistItems else albumArtists
    // Spotify's getTrack returns `firstArtist` (usually empty) while albumOfTrack.artists holds
    // the real credits; discordant/featured acts appear only on `artists`.
    val combined = LinkedHashMap<String, MetadataArtist.Basic>()
    for (a in artistItems + albumArtists) {
        val id = a.uri.removePrefix("spotify:artist:")
        val label = a.profile?.name ?: ""
        if (id.isNotEmpty() && label.isNotEmpty() && id !in combined) {
            combined[id] = MetadataArtist.Basic(
                id = id,
                name = label,
                thumbnails = emptyList(),
                externalUri = a.uri,
            )
        }
    }
    val coverThumbnails = albumOfTrack?.coverArt.toThumbnails()

    return MetadataTrack(
        id = uri.removePrefix("spotify:track:"),
        title = name,
        durationMs = duration?.totalMilliseconds ?: 0L,
        // Spotify sometimes omits/nullifies trackNumber for algorithmic contexts (Daily Mix,
        // Radio, ...). Playlists assign the 1-based position right after mapping; everything
        // else keeps Spotify's number.
        trackNumber = trackNumber,
        discNumber = discNumber ?: 1,
        artists = combined.values.toList(),
        album = MetadataAlbum.Detailed(
            id = albumId,
            title = albumOfTrack?.name ?: "",
            description = null,
            thumbnails = coverThumbnails,
            albumType = when (albumOfTrack?.type?.uppercase()) {
                "SINGLE" -> MetadataAlbumType.Single
                "COMPILATION" -> MetadataAlbumType.Collection
                else -> MetadataAlbumType.Album
            },
            artists = albumArtists.mapNotNull { a ->
                val id = a.uri.removePrefix("spotify:artist:")
                val label = a.profile?.name ?: ""
                if (id.isEmpty() || label.isEmpty()) null else MetadataArtist.Basic(
                    id = id,
                    name = label,
                    thumbnails = emptyList(),
                    externalUri = a.uri,
                )
            },
            externalUri = albumUri.ifEmpty { null },
            releaseDate = albumOfTrack?.date?.isoString,
            genres = emptyList(),
            trackCount = albumOfTrack?.tracks?.totalCount ?: 0,
        ),
        explicit = contentRating?.label?.let { it != "NONE" && it != "" } ?: false,
        popularity = playcount?.toIntOrNull(),
        isrcCode = null,
        externalUri = uri,
        // Spotube's artwork model reads MetadataTrack.thumbnails first; album covers double as
        // track artwork, so mirror them here and nothing else has to fall back to the album.
        thumbnails = coverThumbnails,
    )
}
