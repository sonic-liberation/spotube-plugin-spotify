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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.PaginationResult
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.PaginationStrategy
import org.spotube.plugin_interfaces.plugin_apis.metadata.playlist.MetadataPlaylist
import org.spotube.plugin_interfaces.plugin_apis.metadata.playlist.MetadataPlaylistAPI
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack
import org.spotube.plugin_interfaces.plugin_apis.metadata.user.MetadataUser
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
    // Cross-page dedupe: the host appends pages without deduping and keys rows by playlist id,
    // so a playlist repeated by Spotify (or a Daily Mix that also appears in a later page) would
    // otherwise produce duplicate rows and duplicate LazyColumn keys.
    private val librarySeenIds = mutableSetOf<String>()

    private fun rememberPlaylist(playlist: MetadataPlaylist) {
        playlistCache[playlist.id] = playlist
    }

    /**
     * Detail responses are sometimes sparser than the listing (e.g. an editorial playlist whose
     * fetchPlaylist payload omits images or description) and vice versa. Always merge the two so
     * a fetched title never wipes out the cover we already know (and a fetched cover fills in a
     * listing with no artwork).
     */
    private fun mergePlaylist(
        fetched: MetadataPlaylist,
        known: MetadataPlaylist?,
        fallbackId: String = "",
        fallbackUri: String = "",
    ): MetadataPlaylist {
        return fetched.copy(
            id = fetched.id.takeIf { it.isNotBlank() }
                ?: known?.id?.takeIf { it.isNotBlank() }
                ?: fallbackId,
            title = fetched.title.takeIf { it.isNotBlank() } ?: known?.title.orEmpty(),
            description = fetched.description?.takeIf { it.isNotBlank() } ?: known?.description,
            thumbnails = fetched.thumbnails.ifEmpty { known?.thumbnails.orEmpty() },
            trackCount = fetched.trackCount.takeIf { it > 0 } ?: known?.trackCount ?: 0,
            externalUri = fetched.externalUri?.takeIf { it.isNotBlank() }
                ?: known?.externalUri?.takeIf { it.isNotBlank() }
                ?: fallbackUri,
            owner = fetched.owner ?: known?.owner,
        )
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
        val known = playlistCache[id]
        val response = try {
            spotifyGQLClient.playlist.fetchPlaylist(uri)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            known?.let { return it }
            throw e
        } ?: return known ?: throw Exception("Playlist not found: $id")
        val playlist = response.data.playlistV2.toMetadataPlaylist()
        val merged = mergePlaylist(playlist, known, fallbackId = id, fallbackUri = uri)
        rememberPlaylist(merged)
        return merged
    }

    /**
     * Library listings often omit cover art (or even the display name) for a few entries, while
     * `fetchPlaylist` has them. Refresh only the items that need it, with small bounded
     * concurrency so a library page with many bare entries still loads promptly.
     */
    private suspend fun enrichPlaylists(items: List<MetadataPlaylist>): List<MetadataPlaylist> {
        val needsDetail = items.filter { item ->
            item.externalUri?.startsWith("spotify:playlist:") == true &&
                item.id.isNotBlank() &&
                !item.id.contains(':') &&
                (item.thumbnails.isEmpty() || item.title.isBlank())
        }
        if (needsDetail.isEmpty()) return items
        val resolved = HashMap<String, MetadataPlaylist>()
        needsDetail.chunked(4).forEach { chunk ->
            coroutineScope {
                chunk.map { playlist ->
                    async {
                        try {
                            val uri = playlist.externalUri?.takeIf { it.isNotBlank() }
                                ?: return@async null
                            val known = playlistCache[playlist.id] ?: playlist
                            val fetched = spotifyGQLClient.playlist.fetchPlaylist(uri)
                                ?.data?.playlistV2?.toMetadataPlaylist()
                                ?: return@async null
                            val merged = mergePlaylist(
                                fetched = fetched,
                                known = known,
                                fallbackId = playlist.id,
                                fallbackUri = uri,
                            )
                            rememberPlaylist(merged)
                            playlist.id to merged
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            println("[LibraryAPI] Playlist detail lookup failed for ${playlist.id}: ${e.message}")
                            null
                        }
                    }
                }.awaitAll().filterNotNull().forEach { (id, playlist) -> resolved[id] = playlist }
            }
        }
        if (resolved.isEmpty()) return items
        return items.map { item -> resolved[item.id] ?: item }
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

        if (paging.offset == 0) librarySeenIds.clear()
        val items = mutableListOf<MetadataPlaylist>()

        fun addPlaylist(mapped: MetadataPlaylist?) {
            if (mapped == null) return
            val normalized = if (mapped.id.isBlank()) {
                mapped.copy(id = mapped.externalUri?.removePrefix("spotify:playlist:").orEmpty())
            } else mapped
            if (normalized.id.isBlank() || !librarySeenIds.add(normalized.id)) return
            // Liked Songs (spotify:collection:tracks) is rendered by the host as its own
            // dedicated card backed by savedTracks; exposing it as a playlist row duplicates
            // the card and the row cannot be opened as a real playlist id.
            if (normalized.id.startsWith("collection:") ||
                normalized.externalUri?.startsWith("spotify:collection:") == true
            ) return
            rememberPlaylist(normalized)
            items.add(normalized)
        }

        rawItems.forEach { libItem ->
            when (val itemWrapper = libItem.item) {
                is PlaylistResponseWrapper -> {
                    val itemData = itemWrapper.data
                    if (itemData == null) {
                        // The typed wrapper lost its data (or Spotify sent a null data body). The
                        // wrapper still carries `_uri`; keep the row so detail enrichment can
                        // restore title/cover instead of the playlist vanishing from the library.
                        val uri = itemWrapper.wrapperUri.orEmpty()
                        val id = uri.removePrefix("spotify:playlist:")
                        println("[LibraryAPI] PlaylistResponseWrapper had no data (uri=$uri)")
                        if (uri.startsWith("spotify:playlist:") && id.isNotBlank()) {
                            addPlaylist(MetadataPlaylist(
                                id = id,
                                title = "",
                                description = null,
                                thumbnails = emptyList(),
                                trackCount = 0,
                                externalUri = uri,
                                owner = null,
                            ))
                        }
                        return@forEach
                    }
                    val uri = itemData.uri.takeIf { it.isNotBlank() }
                        ?: itemWrapper.wrapperUri.orEmpty()
                    val id = uri.removePrefix("spotify:playlist:")
                    if (id.isBlank()) {
                        println("[LibraryAPI] Playlist wrapper without uri (name=${itemData.name})")
                        return@forEach
                    }
                    val ownerData = itemData.ownerV2?.data
                    val ownerName = ownerData?.username?.takeIf { it.isNotBlank() }
                        ?: ownerData?.name.orEmpty()
                    val ownerUri = ownerData?.uri.orEmpty()
                    if (itemData.name.isBlank()) {
                        println("[LibraryAPI] Playlist wrapper without name (uri=$uri)")
                    }
                    addPlaylist(MetadataPlaylist(
                        id = id,
                        title = itemData.name,
                        description = cleanText(itemData.description),
                        thumbnails = itemData.images.toThumbnails(),
                        trackCount = itemData.content?.totalCount ?: 0,
                        externalUri = uri,
                        owner = if (ownerData != null && (ownerUri.isNotBlank() || ownerName.isNotBlank())) MetadataUser(
                            id = ownerName.ifBlank { ownerUri.removePrefix("spotify:user:") },
                            username = ownerName,
                            displayName = ownerData.name.ifBlank { ownerName },
                            thumbnails = ownerData.avatar?.sources.orEmpty().toThumbnails(),
                            externalUri = ownerUri,
                        ) else null,
                    ))
                }

                // Liked Songs is a pseudo-playlist (spotify:collection:tracks), not a real
                // playlist. The host renders it as a dedicated LikedTracksCard (backed by
                // metadataTrackAPI.savedTracks), so intentionally skip it here.
                is LibraryPseudoPlaylistResponseWrapper -> Unit

                // Newer Spotify library payloads wrap saved playlists in an Entity/List
                // wrapper, and an unfamiliar wrapper can still carry a plain playlist. Recover
                // it from the wrapper/raw JSON instead of silently dropping the row.
                else -> {
                    val recovered = itemWrapper?.toBrowseItems()
                        ?.filterIsInstance<MetadataBrowseItem.Playlist>()
                        ?.firstOrNull()?.data
                        ?: (itemWrapper as? UnknownTypeResponseWrapper)?.raw?.let { rawJsonToMetadataPlaylist(it) }
                    if (recovered != null) {
                        addPlaylist(recovered)
                    } else if (itemWrapper != null) {
                        println("[LibraryAPI] Unmapped library item ${itemWrapper.__typename}" +
                            ((itemWrapper as? UnknownTypeResponseWrapper)?.raw?.let { ": ${it.toString().take(300)}" } ?: ""))
                    }
                }
            }
        }

        // Append Daily Mixes on the first page if the library payload didn't include them.
        if (paging.offset == 0) {
            fetchDailyMixes().forEach { mix -> addPlaylist(mix) }
        }

        // Fill missing artwork/title from the playlist detail endpoint before returning the page.
        val enriched = enrichPlaylists(items).filter { it.title.isNotBlank() }

        println("[LibraryAPI] savedPlaylists page offset=${paging.offset} raw=${rawItems.size} mapped=${enriched.size} total=${library.totalCount}")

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
            items = enriched,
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
        // image on a later slot; take the first image that actually has a non-blank source and
        // omit blank owner links so rows keep a presentable title + artwork.
        return MetadataPlaylist(
            id = uri.removePrefix("spotify:playlist:"),
            title = name,
            description = cleanText(description),
            thumbnails = images.toThumbnails(),
            trackCount = content?.totalCount ?: 0,
            externalUri = uri,
            owner = ownerV2?.data?.let { owner ->
                val username = owner.username.ifBlank { owner.name }
                MetadataUser(
                    id = username.ifBlank { owner.uri.removePrefix("spotify:user:") },
                    username = username,
                    displayName = owner.name.ifBlank { username },
                    thumbnails = owner.avatar?.sources.orEmpty().toThumbnails(),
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