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

import io.github.sonic_liberation.spotify_gql_client.gql.AlbumResponseWrapper
import io.github.sonic_liberation.spotify_gql_client.gql.ArtistResponseWrapper
import io.github.sonic_liberation.spotify_gql_client.gql.BrowseSectionItem
import io.github.sonic_liberation.spotify_gql_client.gql.EntityResponseWrapper
import io.github.sonic_liberation.spotify_gql_client.gql.ListResponseWrapper
import io.github.sonic_liberation.spotify_gql_client.gql.PlaylistResponseWrapper
import io.github.sonic_liberation.spotify_gql_client.gql.ResponseWrapper
import io.github.sonic_liberation.spotify_gql_client.gql.SectionItemContent
import io.github.sonic_liberation.spotify_gql_client.gql.TrackResponseWrapper
import io.github.sonic_liberation.spotify_gql_client.gql.UnknownTypeResponseWrapper
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import org.spotube.plugin_interfaces.plugin_apis.metadata.album.MetadataAlbum
import org.spotube.plugin_interfaces.plugin_apis.metadata.album.MetadataAlbumType
import org.spotube.plugin_interfaces.plugin_apis.metadata.artist.MetadataArtist
import org.spotube.plugin_interfaces.plugin_apis.metadata.browse.MetadataBrowseItem
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.Thumbnail
import org.spotube.plugin_interfaces.plugin_apis.metadata.playlist.MetadataPlaylist
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack
import org.spotube.plugin_interfaces.plugin_apis.metadata.user.MetadataUser

// Hidden Spotify "Made For You" page (Daily Mixes, Discover Weekly, ...). The Library pulls
// Daily Mixes from here so they appear alongside saved playlists even when libraryV3 omits them.
internal const val MADE_FOR_YOU_PAGE_URI = "spotify:page:0JQ5DAt0tbjZptfcdMSKl3"

private val HTML_REGEX = Regex("<[^>]*>")

private fun cleanText(text: String?): String? = text?.replace(HTML_REGEX, "")

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.intVal(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.objVal(key: String): JsonObject? = this[key] as? JsonObject

private fun JsonObject.arrVal(key: String): JsonArray? = this[key] as? JsonArray

private fun JsonObject.collectThumbnails(result: MutableList<Thumbnail>, depth: Int) {
    if (depth > 2 || result.isNotEmpty()) return

    fun addSources(sources: JsonArray?) {
        sources?.forEach { el ->
            val o = el as? JsonObject ?: return@forEach
            val url = o.str("url") ?: return@forEach
            val width = o.intVal("width") ?: o.intVal("maxWidth") ?: 0
            val height = o.intVal("height") ?: o.intVal("maxHeight") ?: 0
            result.add(Thumbnail(url, width, height))
        }
    }

    // Playlist/Album shape: images.items[0].sources[]
    objVal("images")?.arrVal("items")?.firstOrNull()?.let { it as? JsonObject }?.let { first ->
        addSources(first.arrVal("sources"))
    }
    // Album shape: coverArt.sources[]
    addSources(objVal("coverArt")?.arrVal("sources"))
    // Artist shape: visuals.avatarImage.sources[]
    addSources(objVal("visuals")?.objVal("avatarImage")?.arrVal("sources"))
    // Entity shape: visualIdentityTrait.squareCoverImage.image.data.sources[]
    objVal("visualIdentityTrait")?.let { vit ->
        val image = vit.objVal("squareCoverImage")?.objVal("image")
        if (result.isEmpty()) addSources(image?.objVal("data")?.arrVal("sources"))
        if (result.isEmpty()) addSources(image?.arrVal("sources"))
    }
    // Newer entities carry the typed playlist/album under typedEntity.
    objVal("typedEntity")?.collectThumbnails(result, depth + 1)
}

private fun JsonObject.thumbnailsFromJson(): List<Thumbnail> {
    val result = mutableListOf<Thumbnail>()
    collectThumbnails(result, 0)
    return result
}

private fun rawOwner(o: JsonObject): MetadataUser? {
    val owner = o.objVal("ownerV2")?.objVal("data") ?: return null
    val uri = owner.str("uri") ?: return null
    val username = owner.str("username") ?: ""
    return MetadataUser(
        id = username.ifEmpty { uri.removePrefix("spotify:user:") },
        username = username,
        displayName = owner.str("name") ?: "",
        thumbnails = owner.objVal("avatar")?.arrVal("sources")?.mapNotNull { el ->
            val src = el as? JsonObject ?: return@mapNotNull null
            val url = src.str("url") ?: return@mapNotNull null
            Thumbnail(url, src.intVal("width") ?: 0, src.intVal("height") ?: 0)
        }.orEmpty(),
        externalUri = uri,
    )
}

private fun rawEnvelopeToBrowseItems(root: JsonObject, depth: Int): List<MetadataBrowseItem> {
    if (depth > 4) return emptyList()

    val data = (root["data"] as? JsonObject) ?: root
    val out = mutableListOf<MetadataBrowseItem>()

    // ListResponseWrapper / EntityResponseWrapper containers:
    // { data: { items: { items: [ { entity: { ... } } ] } } }
    val entries = data.objVal("items")?.arrVal("items") ?: data.arrVal("items")
    if (entries != null) {
        for (entryEl in entries) {
            val entry = entryEl as? JsonObject ?: continue
            val inner = entry.objVal("entity")
                ?: entry.objVal("content")
                ?: entry.objVal("data")
                ?: entry
            out += rawEnvelopeToBrowseItems(inner, depth + 1)
        }
        if (out.isNotEmpty()) return out
    }

    val identity = data.objVal("identityTrait")
    val typed = data.objVal("typedEntity")
    val uri = data.str("uri")
        ?: identity?.str("uri")
        ?: root.str("_uri")
        ?: root.str("uri")
        ?: typed?.str("uri")
        ?: return out
    val name = data.str("name")
        ?: identity?.str("name")
        ?: typed?.str("name")
        ?: data.objVal("profile")?.str("name")
        ?: return out
    if (uri.isBlank() || name.isBlank()) return out

    val description = data.str("description") ?: identity?.str("description") ?: typed?.str("description")
    val thumbs = data.thumbnailsFromJson().ifEmpty { root.thumbnailsFromJson() }
    val hint = listOfNotNull(
        data.str("__typename"),
        root.str("__typename"),
        identity?.str("type"),
        data.objVal("entityTypeTrait")?.str("type"),
        typed?.str("__typename"),
        data.str("format"),
    ).joinToString(" ").lowercase()

    val item = when {
        uri.startsWith("spotify:playlist:") || hint.contains("playlist") -> {
            val trackCount = data.objVal("content")?.intVal("totalCount")
                ?: typed?.objVal("content")?.intVal("totalCount")
                ?: 0
            MetadataBrowseItem.Playlist(
                MetadataPlaylist(
                    id = uri.removePrefix("spotify:playlist:"),
                    title = name,
                    description = cleanText(description),
                    thumbnails = thumbs,
                    trackCount = trackCount,
                    externalUri = uri,
                    owner = rawOwner(data) ?: typed?.let { rawOwner(it) },
                )
            )
        }

        uri.startsWith("spotify:album:") || hint.contains("album") -> {
            MetadataBrowseItem.Album(
                MetadataAlbum.Basic(
                    id = uri.removePrefix("spotify:album:"),
                    title = name,
                    description = cleanText(description),
                    thumbnails = thumbs,
                    albumType = MetadataAlbumType.Album,
                    artists = emptyList(),
                    externalUri = uri,
                )
            )
        }

        uri.startsWith("spotify:artist:") || hint.contains("artist") -> {
            MetadataBrowseItem.Artist(
                MetadataArtist.Basic(
                    id = uri.removePrefix("spotify:artist:"),
                    name = name,
                    thumbnails = thumbs,
                    externalUri = uri,
                )
            )
        }

        else -> null
    }
    if (item != null) out.add(item)
    return out
}

private fun EntityResponseWrapper.toEntityBrowseItems(): List<MetadataBrowseItem> {
    val entity = data ?: return emptyList()
    val identity = entity.identityTrait
    val typed = entity.typedEntity
    val uri = wrapperUri
        ?: entity.uri
        ?: identity?.uri
        ?: typed?.str("uri")
        ?: return emptyList()
    val name = identity?.name
        ?: typed?.str("name")
        ?: return emptyList()
    if (name.isBlank()) return emptyList()

    val thumbs = entity.visualIdentityTrait?.squareCoverImage?.image?.data?.sources?.map { src ->
        Thumbnail(src.url, src.maxWidth ?: 0, src.maxHeight ?: 0)
    }.orEmpty().ifEmpty {
        typed?.thumbnailsFromJson().orEmpty()
    }
    val description = identity?.description ?: typed?.str("description")
    val hint = listOfNotNull(
        identity?.type,
        entity.entityTypeTrait?.type,
        typed?.str("__typename"),
    ).joinToString(" ").lowercase()

    return when {
        uri.startsWith("spotify:playlist:") || hint.contains("playlist") -> listOf(
            MetadataBrowseItem.Playlist(
                MetadataPlaylist(
                    id = uri.removePrefix("spotify:playlist:"),
                    title = name,
                    description = cleanText(description),
                    thumbnails = thumbs,
                    trackCount = typed?.objVal("content")?.intVal("totalCount") ?: 0,
                    externalUri = uri,
                    owner = typed?.let { rawOwner(it) },
                )
            )
        )

        uri.startsWith("spotify:album:") || hint.contains("album") -> listOf(
            MetadataBrowseItem.Album(
                MetadataAlbum.Basic(
                    id = uri.removePrefix("spotify:album:"),
                    title = name,
                    description = cleanText(description),
                    thumbnails = thumbs,
                    albumType = MetadataAlbumType.Album,
                    artists = emptyList(),
                    externalUri = uri,
                )
            )
        )

        uri.startsWith("spotify:artist:") || hint.contains("artist") -> listOf(
            MetadataBrowseItem.Artist(
                MetadataArtist.Basic(
                    id = uri.removePrefix("spotify:artist:"),
                    name = name,
                    thumbnails = thumbs,
                    externalUri = uri,
                )
            )
        )

        else -> emptyList()
    }
}

/**
 * Recover a playlist from a raw ResponseWrapper JSON object. Used when Spotify sends an
 * unfamiliar wrapper (or the typed model fails to decode) for an entry that is still a
 * perfectly normal playlist - e.g. Daily Mixes in the library or home shelves.
 */
fun rawJsonToMetadataPlaylist(raw: JsonObject): MetadataPlaylist? {
    val data = (raw["data"] as? JsonObject) ?: raw
    val identity = data.objVal("identityTrait")
    val uri = data.str("uri")
        ?: identity?.str("uri")
        ?: raw.str("_uri")
        ?: raw.str("uri")
        ?: return null
    if (!uri.startsWith("spotify:playlist:") && !uri.startsWith("spotify:collection:")) return null
    val name = data.str("name") ?: identity?.str("name") ?: return null
    if (name.isBlank()) return null
    return MetadataPlaylist(
        id = uri.removePrefix("spotify:playlist:"),
        title = name,
        description = cleanText(data.str("description") ?: identity?.str("description")),
        thumbnails = data.thumbnailsFromJson().ifEmpty { raw.thumbnailsFromJson() },
        trackCount = data.objVal("content")?.intVal("totalCount") ?: data.intVal("count") ?: 0,
        externalUri = uri,
        owner = rawOwner(data),
    )
}

fun ResponseWrapper.toBrowseItems(): List<MetadataBrowseItem> {
    return when (this) {
        is ListResponseWrapper -> data?.items?.items?.mapNotNull { it.entity }?.flatMap { it.toBrowseItems() }.orEmpty()
        is EntityResponseWrapper -> toEntityBrowseItems()
        is UnknownTypeResponseWrapper -> raw?.let { rawEnvelopeToBrowseItems(it, 0) }.orEmpty()
        else -> listOfNotNull(toKnownBrowseItem())
    }
}

private fun ResponseWrapper.toKnownBrowseItem(): MetadataBrowseItem? {
    return when (this) {
        is AlbumResponseWrapper -> {
            val uri = data?.uri ?: return null
            val name = data?.name ?: return null
            val thumbnails =
                data?.coverArt?.sources?.map {
                    Thumbnail(
                        it.url,
                        it.width ?: 0,
                        it.height ?: 0
                    )
                }
                    .orEmpty()

            MetadataBrowseItem.Album(
                MetadataAlbum.Basic(
                    id = uri.removePrefix("spotify:album:"),
                    title = name,
                    description = cleanText(data?.description),
                    thumbnails = thumbnails,
                    albumType = MetadataAlbumType.Album,
                    artists = data?.artists?.items?.mapNotNull {
                        MetadataArtist.Basic(
                            id = it.uri.removePrefix("spotify:artist:"),
                            name = it.profile?.name ?: return@mapNotNull null,
                            thumbnails = emptyList(),
                            externalUri = it.uri,
                        )
                    } ?: emptyList(),
                    externalUri = uri,
                )
            )
        }

        is PlaylistResponseWrapper -> {
            val uri = data?.uri ?: return null
            val name = data?.name ?: return null
            val thumbnails =
                data?.images?.items?.firstOrNull()?.sources?.map {
                    Thumbnail(
                        it.url,
                        it.width ?: 0,
                        it.height ?: 0
                    )
                }
                    .orEmpty()

            MetadataBrowseItem.Playlist(
                MetadataPlaylist(
                    id = uri.removePrefix("spotify:playlist:"),
                    title = name,
                    description = cleanText(data?.description),
                    thumbnails = thumbnails,
                    trackCount = data?.content?.totalCount ?: 0,
                    externalUri = uri,
                    owner = if (data?.ownerV2 != null) MetadataUser(
                        id = data?.ownerV2?.data?.uri?.removePrefix("spotify:user:") ?: "",
                        username = data?.ownerV2?.data?.username ?: "",
                        displayName = data?.ownerV2?.data?.name ?: "",
                        thumbnails = data?.ownerV2?.data?.avatar?.sources?.map {
                            Thumbnail(
                                it.url,
                                it.width ?: 0,
                                it.height ?: 0
                            )
                        }.orEmpty(),
                        externalUri = data?.ownerV2?.data?.uri ?: "",
                    ) else null,
                )
            )
        }

        is ArtistResponseWrapper -> {
            val uri = data?.uri ?: return null
            val name = data?.profile?.name ?: return null
            val thumbnails =
                data?.visuals?.avatarImage?.sources?.map {
                    Thumbnail(
                        it.url,
                        it.width ?: 0,
                        it.height ?: 0
                    )
                }
                    .orEmpty()

            MetadataBrowseItem.Artist(
                MetadataArtist.Basic(
                    id = uri.removePrefix("spotify:artist:"),
                    name = name,
                    thumbnails = thumbnails,
                    externalUri = uri,
                )
            )
        }

        is TrackResponseWrapper -> {
            val uri = data?.uri ?: return null
            val name = data?.name ?: return null
            val thumbnails =
                data?.albumOfTrack?.coverArt?.sources?.map {
                    Thumbnail(
                        it.url,
                        it.width ?: 0,
                        it.height ?: 0
                    )
                }
                    .orEmpty()
            val albumUri = data?.albumOfTrack?.uri ?: return null
            val albumName = data?.albumOfTrack?.name ?: return null

            MetadataBrowseItem.Track(
                MetadataTrack(
                    id = uri.removePrefix("spotify:track:"),
                    title = name,
                    artists = data?.artists?.items?.mapNotNull { artist ->
                        val artistUri = artist.uri
                        val artistName = artist.profile?.name ?: return@mapNotNull null

                        MetadataArtist.Basic(
                            id = artistUri.removePrefix("spotify:artist:"),
                            name = artistName,
                            thumbnails = emptyList(),
                            externalUri = artistUri,
                        )
                    }.orEmpty(),
                    album = MetadataAlbum.Detailed(
                        id = albumUri.removePrefix("spotify:album:"),
                        title = albumName,
                        description = null,
                        thumbnails = thumbnails,
                        albumType = MetadataAlbumType.Album,
                        artists = emptyList(),
                        externalUri = albumUri,
                        trackCount = data?.albumOfTrack?.tracks?.totalCount ?: 0,
                        genres = emptyList(),
                        releaseDate = data?.albumOfTrack?.date?.isoString
                    ),
                    externalUri = uri,
                    explicit = data?.contentRating?.label == "EXPLICIT",
                    isrcCode = null,
                    discNumber = data?.discNumber ?: 1,
                    durationMs = data?.duration?.totalMilliseconds
                        ?: data?.trackDuration?.totalMilliseconds ?: 0,
                    popularity = null,
                    trackNumber = data?.trackNumber ?: 0,
                    thumbnails = null,
                )
            )
        }

        else -> null
    }
}

fun BrowseSectionItem.toBrowseItems(): List<MetadataBrowseItem> {
    return content?.toBrowseItems().orEmpty()
}

fun SectionItemContent.toBrowseItems(): List<MetadataBrowseItem> {
    return content?.toBrowseItems().orEmpty()
}
