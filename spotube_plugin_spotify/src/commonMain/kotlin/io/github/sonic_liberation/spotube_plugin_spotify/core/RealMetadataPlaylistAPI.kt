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
import org.spotube.plugin_interfaces.plugin_apis.metadata.playlist.MetadataPlaylist
import org.spotube.plugin_interfaces.plugin_apis.metadata.playlist.MetadataPlaylistAPI
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack
import org.spotube.plugin_interfaces.plugin_apis.metadata.user.MetadataUser
import io.github.sonic_liberation.spotify_gql_client.gql.EntityResponseWrapper
import io.github.sonic_liberation.spotify_gql_client.gql.LibraryPseudoPlaylistResponseWrapper
import io.github.sonic_liberation.spotify_gql_client.gql.Playlist
import io.github.sonic_liberation.spotify_gql_client.gql.PlaylistResponseWrapper
import io.github.sonic_liberation.spotify_gql_client.gql.SpotifyGQLClient
import io.github.sonic_liberation.spotify_gql_client.gql.Track
import io.github.sonic_liberation.spotify_gql_client.gql.UnknownTypeResponseWrapper
import org.spotube.plugin_interfaces.plugin_apis.metadata.browse.MetadataBrowseItem
import io.github.sonic_liberation.spotify_gql_client.gql.playlist.PlaylistItem

class RealMetadataPlaylistAPI(val spotifyGQLClient: SpotifyGQLClient) : MetadataPlaylistAPI {
    private var dailyMixCache: List<MetadataPlaylist>? = null
    private val playlistCache = HashMap<String, MetadataPlaylist>()

    private fun rememberPlaylist(playlist: MetadataPlaylist) {
        playlistCache[playlist.id] = playlist
    }

    /**
     * Daily Mixes live on Spotify's hidden "Made For You" page and are often absent from the
     * libraryV3 page even though Spotify shows them alongside saved playlists. Fetch them once
     * and let callers merge them into the list.
     */
    private suspend fun fetchDailyMixes(): List<MetadataPlaylist> {
        dailyMixCache?.let { return it }
        return try {
            val response = spotifyGQLClient.browse.browsePage(
                uri = MADE_FOR_YOU_PAGE_URI,
                pageOffset = 0,
                pageLimit = 1,
                sectionOffset = 0,
                sectionLimit = 10,
            ) ?: return emptyList()
            val sections = response.data.browse.sections?.items.orEmpty()
            val mixes = sections
                .flatMap { section -> section.sectionItems?.items?.flatMap { it.toBrowseItems() }.orEmpty() }
                .filterIsInstance<MetadataBrowseItem.Playlist>()
                .map { it.data }
                .filter { it.title.startsWith("Daily Mix", ignoreCase = true) }
                .distinctBy { it.id }
            // Keep the mixing known in the cache so getPlaylist() can reuse the title/artwork if
            // fetchPlaylist comes back sparse for a mix id.
            mixes.forEach { rememberPlaylist(it) }
            dailyMixCache = mixes
            println("Made For You daily mixes: " + mixes.joinToString { it.title })
            mixes
        } catch (e: Exception) {
            println("Made For You daily mix lookup failed: ${e.message}")
            emptyList()
        }
    }

    override suspend fun getPlaylist(id: String): MetadataPlaylist {
        val uri = "spotify:playlist:$id"
        val response = spotifyGQLClient.playlist.fetchPlaylist(uri)
            ?: return playlistCache[id] ?: throw Exception("Playlist not found: $id")
        val playlist = response.data.playlistV2.toMetadataPlaylist()
        // fetchPlaylist can come back with an empty name (e.g. for mixes/editorial lists);
        // fall back to the title we already know from the library/home listing.
        if (playlist.title.isBlank()) {
            playlistCache[id]?.let { known ->
                if (known.title.isNotBlank()) {
                    return known.copy(
                        description = playlist.description?.takeIf { it.isNotBlank() } ?: known.description,
                        thumbnails = playlist.thumbnails.ifEmpty { known.thumbnails },
                        trackCount = playlist.trackCount.takeIf { it > 0 } ?: known.trackCount,
                        owner = playlist.owner ?: known.owner,
                    )
                }
            }
        }
        rememberPlaylist(playlist)
        return playlist
    }

    override suspend fun getPlaylistTracks(
        id: String,
        pagination: PaginationStrategy?
    ): PaginationResult<MetadataTrack> {
        val paging = pagination.getOffsetOrDefault()
        val uri = "spotify:playlist:$id"
        val response = spotifyGQLClient.playlist.fetchPlaylist(
            uri = uri,
            offset = paging.offset,
            limit = paging.limit,
        ) ?: return PaginationResult(emptyList(), 0, null)

        val playlist = response.data.playlistV2
        val rawItems = playlist.content?.items.orEmpty()
        val items = ArrayList<MetadataTrack>(rawItems.size)
        rawItems.forEachIndexed { index, rawItem ->
            val itemV2 = rawItem.itemV2 ?: return@forEachIndexed
            // Some items in the playlist can be episodes or other non-track items, we need to filter them out
            val track = itemV2.takeIf { wrapper ->
                wrapper.__typename == "TrackResponseWrapper" && wrapper.data != null &&
                    wrapper.data?.__typename == "Track"
            }?.data?.toMetadataTrack() ?: return@forEachIndexed
            // Spotify's `content.items` does not always carry a trackNumber (mixes, algorithmic
            // playlists leave it null/0). Give every row its 1-based position in the playlist so
            // "counting numbers" in the UI and the tags written on download always line up.
            items.add(track.copy(trackNumber = track.trackNumber?.takeIf { it > 0 } ?: (paging.offset + index + 1)))
        }
        val totalCount = playlist.content?.totalCount ?: 0

        // Paginate on the raw page size so filtered-out entries don't end pagination early.
        val fetched = paging.offset + rawItems.size
        val nextPagination = when {
            rawItems.isEmpty() -> null
            totalCount > 0 -> if (fetched < totalCount) {
                PaginationStrategy.Offset(offset = fetched, limit = paging.limit)
            } else null
            rawItems.size >= paging.limit -> PaginationStrategy.Offset(offset = fetched, limit = paging.limit)
            else -> null
        }

        return PaginationResult(
            items = items,
            totalCount = totalCount,
            nextPagination = nextPagination,
        )
    }

    override suspend fun savedPlaylists(pagination: PaginationStrategy?): PaginationResult<MetadataPlaylist> {
        val paging = pagination.getOffsetOrDefault()
        val response = spotifyGQLClient.library.playlists(
            offset = paging.offset,
            limit = paging.limit,
        ) ?: return PaginationResult(emptyList(), 0, null)

        val library = response.data.me?.libraryV3 ?: return PaginationResult(
            emptyList(),
            0,
            null
        )
        val rawItems = library.items

        val items = mutableListOf<MetadataPlaylist>()
        rawItems.forEach { libItem ->
            when (val itemWrapper = libItem.item) {
                is PlaylistResponseWrapper -> {
                    val itemData = itemWrapper.data ?: run {
                        println("[LibraryAPI] PlaylistResponseWrapper had no data; raw=${itemWrapper.toString().take(200)}")
                        return@forEach
                    }
                    val uri = itemData.uri
                    val id = uri.removePrefix("spotify:playlist:")
                    val thumbnails = itemData.images?.items.orEmpty()
                        .firstOrNull { !it.sources.isNullOrEmpty() }?.sources?.map {
                            Thumbnail(
                                it.url,
                                it.width ?: 0,
                                it.height ?: 0
                            )
                        }.orEmpty()
                    val ownerName = itemData.ownerV2?.data?.username ?: itemData.ownerV2?.data?.name ?: ""
                    val ownerUri = itemData.ownerV2?.data?.uri ?: ""
                    if (itemData.name.isBlank()) {
                        println("[LibraryAPI] Playlist wrapper without name (uri=$uri, raw=${itemWrapper.toString().take(200)})")
                    }
                    val mapped = MetadataPlaylist(
                        id = id,
                        title = itemData.name,
                        description = null,
                        thumbnails = thumbnails,
                        trackCount = itemData.content?.totalCount ?: 0,
                        externalUri = uri,
                        owner = if (ownerUri.isNotBlank() || ownerName.isNotBlank()) MetadataUser(
                            id = ownerName.ifBlank { ownerUri.removePrefix("spotify:user:") },
                            username = ownerName,
                            displayName = ownerName,
                            thumbnails = itemData.ownerV2?.data?.avatar?.sources?.map {
                                Thumbnail(
                                    it.url,
                                    it.width ?: 0,
                                    it.height ?: 0
                                )
                            }.orEmpty(),
                            externalUri = ownerUri,
                        ) else null,
                    )
                    rememberPlaylist(mapped)
                    items.add(mapped)
                }

                // Liked Songs is a pseudo-playlist (spotify:collection:tracks), not a real playlist,
                // so it has no PlaylistResponseWrapper and used to be dropped from the list.
                is LibraryPseudoPlaylistResponseWrapper -> {
                    val itemData = itemWrapper.data ?: return@forEach
                    val uri = itemData.uri.ifEmpty { itemWrapper.uri.orEmpty() }
                    val id = uri.removePrefix("spotify:playlist:")
                    val thumbnails = itemData.image?.sources?.map {
                        Thumbnail(
                            it.url,
                            it.width ?: 0,
                            it.height ?: 0
                        )
                    }.orEmpty()
                    val mapped = MetadataPlaylist(
                        id = id,
                        title = itemData.name,
                        description = null,
                        thumbnails = thumbnails,
                        trackCount = itemData.count,
                        externalUri = uri,
                        owner = null,
                    )
                    rememberPlaylist(mapped)
                    items.add(mapped)
                }

                // Newer Spotify library payloads wrap saved playlists in an Entity/List
                // wrapper, and an unfamiliar wrapper can still carry a plain playlist. Recover
                // it from the raw JSON instead of dropping the row.
                is EntityResponseWrapper -> {
                    itemWrapper.toBrowseItems()
                        .filterIsInstance<MetadataBrowseItem.Playlist>()
                        .firstOrNull()?.data?.let { rememberPlaylist(it); items.add(it) }
                        ?: println("[LibraryAPI] EntityResponseWrapper had no playlist: ${itemWrapper.wrapperUri}")
                }

                is UnknownTypeResponseWrapper -> {
                    val recovered = itemWrapper.raw?.let { rawJsonToMetadataPlaylist(it) }
                    if (recovered != null) {
                        rememberPlaylist(recovered)
                        items.add(recovered)
                    } else {
                        println("[LibraryAPI] Unmapped library item ${itemWrapper.__typename}: ${itemWrapper.raw?.toString()?.take(300)}")
                    }
                }

                else -> Unit
            }
        }

        // Append Daily Mixes on the first page if the library payload didn't include them.
        if (paging.offset == 0) {
            val existingIds = items.map { it.id }.toMutableSet()
            fetchDailyMixes().forEach { mix ->
                rememberPlaylist(mix)
                if (existingIds.add(mix.id)) items.add(mix)
            }
        }

        println("[LibraryAPI] savedPlaylists page offset=${paging.offset} raw=${rawItems.size} mapped=${items.size} total=${library.totalCount}")

        // Paginate on the raw server page size: unmapped entries (e.g. Liked Songs) must not
        // shorten the page, or `items.size < limit` ends pagination after the first page and
        // every playlist after it (including Daily Mixes) silently disappears.
        val fetched = paging.offset + rawItems.size
        val nextPagination = when {
            rawItems.isEmpty() -> null
            library.totalCount > 0 -> if (fetched < library.totalCount) {
                PaginationStrategy.Offset(offset = fetched, limit = paging.limit)
            } else null
            rawItems.size >= paging.limit -> PaginationStrategy.Offset(offset = fetched, limit = paging.limit)
            else -> null
        }

        return PaginationResult(
            items = items,
            totalCount = library.totalCount,
            nextPagination = nextPagination,
        )
    }

    override suspend fun isSavedPlaylists(ids: List<String>): List<Boolean> {
        if (ids.isEmpty()) return emptyList()
        val uris = ids.map { "spotify:playlist:$it" }
        val response = spotifyGQLClient.library.areEntitiesInLibrary(uris)
            ?: return ids.map { false }

        return response.data.lookup.map { it.data?.saved ?: false }
    }

    override suspend fun savePlaylists(ids: List<String>) {
        if (ids.isEmpty()) return
        val uris = ids.map { "spotify:playlist:$it" }
        spotifyGQLClient.playlist.followPlaylist(uris)
    }

    override suspend fun removeSavedPlaylists(ids: List<String>) {
        if (ids.isEmpty()) return
        val uris = ids.map { "spotify:playlist:$it" }
        spotifyGQLClient.playlist.unfollowPlaylist(uris)
    }

    override suspend fun createPlaylist(
        name: String,
        description: String?,
        isPublic: Boolean,
        isCollaborating: Boolean,
        imageBase64: String,
        trackIds: List<String>
    ): MetadataPlaylist {
        val createResponse = spotifyGQLClient.playlist.createPlaylist(
            name = name,
            description = description,
        ) ?: throw Exception("Failed to create playlist")

        val uri = createResponse.uri
        val id = uri.removePrefix("spotify:playlist:")

        spotifyGQLClient.playlist.followPlaylist(listOf(uri))

        val userProfile = spotifyGQLClient.user.profileAttributes()
            ?: throw Exception("Failed to get user profile")
        val userId = userProfile.data.me.profile.username

        spotifyGQLClient.playlist.changePermission(
            userId = userId,
            playlistUri = uri,
            isPublic = isPublic,
        )

        return getPlaylist(id)
    }

    override suspend fun updatePlaylist(
        id: String,
        name: String?,
        description: String?,
        isPublic: Boolean?,
        isCollaborating: Boolean?,
        imageBase64: String?,
        trackIds: List<String>?
    ): MetadataPlaylist {
        spotifyGQLClient.playlist.updatePlaylist(
            id = id,
            name = name,
            description = description,
        )

        if (isPublic != null) {
            val userProfile = spotifyGQLClient.user.profileAttributes()
                ?: throw Exception("Failed to get user profile")
            val userId = userProfile.data.me.profile.username
            val uri = "spotify:playlist:$id"

            spotifyGQLClient.playlist.changePermission(
                userId = userId,
                playlistUri = uri,
                isPublic = isPublic,
            )
        }

        return getPlaylist(id)
    }

    override suspend fun deletePlaylist(id: String) {
        return removeSavedPlaylists(listOf(id))
    }

    override suspend fun addTracksToPlaylist(
        playlistId: String,
        trackIds: List<String>
    ) {
        if (trackIds.isEmpty()) return
        val playlistUri = "spotify:playlist:$playlistId"
        val trackUris = trackIds.map { "spotify:track:$it" }
        spotifyGQLClient.playlist.addTracksToPlaylist(
            playlistUri = playlistUri,
            trackUris = trackUris,
        )
    }

    override suspend fun removeTracksFromPlaylist(
        playlistId: String,
        trackIds: List<String>
    ) {
        if (trackIds.isEmpty()) return
        val playlistUri = "spotify:playlist:$playlistId"

        spotifyGQLClient.playlist.removeTracksFromPlaylist(
            playlistUri = playlistUri,
            uids = trackIds,
        )
    }

    private fun Playlist.toMetadataPlaylist(): MetadataPlaylist {
        // Some playlist payloads (notably older / sparse ones) have no `ownerV2` or only an
        // image on the second slot; take the first image that actually has sources and omit
        // blank owner links so rows keep a presentable title + artwork.
        val thumbs = images?.items.orEmpty()
            .firstOrNull { !it.sources.isNullOrEmpty() }?.sources?.map {
                Thumbnail(it.url, it.width ?: 0, it.height ?: 0)
            }.orEmpty()
        return MetadataPlaylist(
            id = uri.removePrefix("spotify:playlist:"),
            title = name,
            description = description,
            thumbnails = thumbs,
            trackCount = content?.totalCount ?: 0,
            externalUri = uri,
            owner = ownerV2?.data?.let { owner ->
                MetadataUser(
                    id = owner.username,
                    username = owner.username,
                    displayName = owner.name,
                    thumbnails = owner.avatar?.sources?.map {
                        Thumbnail(
                            it.url,
                            it.width ?: 0,
                            it.height ?: 0
                        )
                    }.orEmpty(),
                    externalUri = owner.uri,
                )
            },
        )
    }
}

fun Track.toMetadataTrack(): MetadataTrack {
    return buildMetadataTrack(
        uri = uri,
        name = name,
        duration = duration ?: trackDuration,
        trackNumber = trackNumber,
        discNumber = discNumber,
        artists = artists,
        albumOfTrack = albumOfTrack,
        contentRating = contentRating,
        playcount = playcount,
    )
}