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
import org.spotube.plugin_interfaces.plugin_apis.metadata.artist.MetadataArtistAPI
import org.spotube.plugin_interfaces.plugin_apis.metadata.artist.MetadataArtistOverview
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.PaginationResult
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.PaginationStrategy
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.Thumbnail
import org.spotube.plugin_interfaces.plugin_apis.metadata.playlist.MetadataPlaylist
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack
import org.spotube.plugin_interfaces.plugin_apis.metadata.user.MetadataUser
import io.github.sonic_liberation.spotify_gql_client.gql.Artist
import io.github.sonic_liberation.spotify_gql_client.gql.ArtistResponseWrapper
import io.github.sonic_liberation.spotify_gql_client.gql.ReleaseItem
import io.github.sonic_liberation.spotify_gql_client.gql.SpotifyGQLClient
import io.github.sonic_liberation.spotify_gql_client.gql.TopTrack
import io.github.sonic_liberation.spotify_gql_client.gql.artist.ArtistResponse

class RealMetadataArtistAPI(val spotifyGQLClient: SpotifyGQLClient) : MetadataArtistAPI {
    // Small per-instance caches so a profile screen (overview, play, download, add-to-queue)
    // doesn't hit the artist + album endpoints repeatedly for the same data.
    private val artistCache = HashMap<String, ArtistResponse?>()
    private val albumCache = HashMap<String, io.github.sonic_liberation.spotify_gql_client.gql.album.GetAlbumResponse?>()

    private suspend fun fetchArtist(uri: String): ArtistResponse? {
        if (artistCache.containsKey(uri)) return artistCache[uri]
        val response = spotifyGQLClient.artist.getArtist(uri)
        artistCache[uri] = response
        return response
    }

    private suspend fun fetchAlbum(uri: String) = if (albumCache.containsKey(uri)) {
        albumCache[uri]
    } else {
        spotifyGQLClient.album.getAlbum(uri).also { albumCache[uri] = it }
    }

    override suspend fun getArtist(id: String): MetadataArtist.Detailed {
        val uri = "spotify:artist:$id"
        val response = fetchArtist(uri)
            ?: throw Exception("Artist not found: $id")
        return response.toMetadataArtistDetailed()
    }

    override suspend fun artistOverview(id: String): MetadataArtistOverview {
        val uri = "spotify:artist:$id"
        val response = fetchArtist(uri)
            ?: throw Exception("Artist not found: $id")

        val artist = response.data.artistUnion.toMetadataArtistDetailed()
        val top10Tracks = resolveTopTracks(response)

        val discography = response.data.artistUnion.discography
        val albums = discography?.popularReleasesAlbums?.items?.map { it.toMetadataAlbumDetailed() } ?: emptyList()

        val relatedArtistsItems = response.data.artistUnion.relatedContent?.relatedArtists?.items?.map {
            MetadataArtist.Basic(
                id = it.uri.removePrefix("spotify:artist:"),
                name = it.profile?.name ?: "",
                thumbnails = it.visuals?.avatarImage?.sources?.map { source ->
                    Thumbnail(source.url, source.height ?: 0, source.width ?: 0)
                }.orEmpty(),
                externalUri = it.uri,
            )
        } ?: emptyList()

        val featuredPlaylistsItems = response.data.artistUnion.relatedContent?.featuringV2?.items?.mapNotNull {
            val playlist = it.data ?: return@mapNotNull null
            MetadataPlaylist(
                id = playlist.uri.removePrefix("spotify:playlist:"),
                title = playlist.name,
                description = playlist.description,
                thumbnails = playlist.images?.items?.firstOrNull()?.sources?.map { source ->
                    Thumbnail(source.url, source.height ?: 0, source.width ?: 0)
                }.orEmpty(),
                trackCount = 0,
                externalUri = playlist.uri,
                owner = if (playlist.ownerV2 != null) MetadataUser(
                    id = playlist.ownerV2?.data?.uri?.removePrefix("spotify:user:") ?: "",
                    username = playlist.ownerV2?.data?.username ?: "",
                    displayName = playlist.ownerV2?.data?.name ?: "",
                    thumbnails = playlist.ownerV2?.data?.avatar?.sources?.map { source ->
                        Thumbnail(source.url, source.height ?: 0, source.width ?: 0)
                    }.orEmpty(),
                    externalUri = playlist.ownerV2?.data?.uri ?: "",
                ) else null,
            )
        } ?: emptyList()

        return MetadataArtistOverview(
            artist = artist,
            top10Tracks = top10Tracks,
            albums = PaginationResult(
                items = albums,
                totalCount = discography?.popularReleasesAlbums?.totalCount ?: albums.size,
                nextPagination = if (albums.isNotEmpty()) PaginationStrategy.Offset(offset = albums.size, limit = 20) else null,
            ),
            relatedArtists = PaginationResult(
                items = relatedArtistsItems,
                totalCount = relatedArtistsItems.size,
                nextPagination = if (relatedArtistsItems.isNotEmpty()) PaginationStrategy.Offset(offset = relatedArtistsItems.size, limit = 20) else null,
            ),
            featuredPlaylists = PaginationResult(
                items = featuredPlaylistsItems,
                totalCount = featuredPlaylistsItems.size,
                nextPagination = if (featuredPlaylistsItems.isNotEmpty()) PaginationStrategy.Offset(offset = featuredPlaylistsItems.size, limit = 20) else null,
            ),
        )
    }

    override suspend fun getArtistTop10Tracks(id: String): List<MetadataTrack> {
        val uri = "spotify:artist:$id"
        val response = fetchArtist(uri) ?: return emptyList()
        return resolveTopTracks(response)
    }

    /**
     * Spotify's artist payload does not always list the popular tracks as `discography.topTracks`
     * (some artists only expose a small discography, some use `discography.albums` / `singles`,
     * and a few have no discography at all). Build the list from whatever the payload has and
     * never drop a track just because its album/full payload is missing.
     */
    private suspend fun resolveTopTracks(response: ArtistResponse): List<MetadataTrack> {
        val discography = response.data.artistUnion.discography
        val fromTopTracks = discography?.topTracks?.items?.mapNotNull { it.track?.toMetadataTrack() }
            .orEmpty()
            .filter { it.id.isNotBlank() && it.title.isNotBlank() }
        if (fromTopTracks.isNotEmpty()) return fromTopTracks.take(10)

        // Fallback 1: flat release lists in the same payload. `albums`/`singles`/`compilations`
        // group entries are `{ releases: { items: [ReleaseItem] } }`; `popularReleasesAlbums`
        // and `latest` carry ReleaseItem fields directly.
        val discographyItems = ArrayList<ReleaseItem>()
        discography?.popularReleasesAlbums?.items?.let { discographyItems += it }
        for (section in listOfNotNull(discography?.albums, discography?.singles, discography?.compilations)) {
            for (entry in section.items) {
                entry.releases?.items?.let { discographyItems += it }
                entry.asReleaseItem()?.let { discographyItems += it }
            }
        }
        discography?.latest?.let { discographyItems += it }
        val tracks = ArrayList<MetadataTrack>()
        for (release in discographyItems.distinctBy { it.uri ?: it.id ?: it.name }) {
            val releaseUri = release.uri?.takeIf { it.startsWith("spotify:album:") }
                ?: release.id?.let { "spotify:album:$it" }
                ?: continue
            appendAlbumTracks(tracks, releaseUri)
            if (tracks.size >= 10) return tracks.take(10)
        }
        if (tracks.isNotEmpty()) return tracks

        // Fallback 2: no topTracks and no usable releases - pull the full discography page.
        val uri = response.data.artistUnion.uri
            ?: "spotify:artist:${response.data.artistUnion.id.orEmpty()}"
                .takeIf { response.data.artistUnion.id.orEmpty().isNotBlank() }
            ?: return emptyList()
        val all = try {
            spotifyGQLClient.artist.discographyAll(uri = uri, offset = 0, limit = 20)?.data?.artistUnion?.discography?.all
        } catch (e: Exception) {
            println("[ArtistAPI] discographyAll fallback failed: ${e.message}")
            null
        } ?: return emptyList()
        for (group in all.items) {
            for (release in group.releases?.items.orEmpty()) {
                val releaseUri = release.uri?.takeIf { it.startsWith("spotify:album:") }
                    ?: release.id?.let { "spotify:album:$it" }
                    ?: continue
                appendAlbumTracks(tracks, releaseUri)
                if (tracks.size >= 10) return tracks.take(10)
            }
        }
        return tracks
    }

    private suspend fun appendAlbumTracks(target: MutableList<MetadataTrack>, releaseUri: String) {
        // Missing/throwing album pages must not abort the rest of the artist's discography.
        val album = try {
            fetchAlbum(releaseUri)?.data?.albumUnion
        } catch (e: Exception) {
            println("[ArtistAPI] album lookup failed for $releaseUri: ${e.message}")
            null
        } ?: return
        for (item in album.tracksV2?.items.orEmpty()) {
            val t = item.track ?: continue
            if (t.name.isBlank() || t.uri.isBlank()) continue
            val track = trackFromAlbumTrack(t, album)
            if (target.none { it.id == track.id }) target.add(track)
        }
    }

    private fun trackFromAlbumTrack(
        t: io.github.sonic_liberation.spotify_gql_client.gql.TrackV2,
        album: io.github.sonic_liberation.spotify_gql_client.gql.Album,
    ): MetadataTrack {
        val albumUri = album.uri
        val albumName = album.name
        val albumType = when (album.type?.uppercase()) {
            "SINGLE" -> MetadataAlbumType.Single
            "COMPILATION" -> MetadataAlbumType.Collection
            else -> MetadataAlbumType.Album
        }
        val cover = album.coverArt?.sources?.map { Thumbnail(it.url, it.width ?: 0, it.height ?: 0) }.orEmpty()
        val albumArtists = album.artists?.items?.mapNotNull { a ->
            val label = a.profile?.name ?: return@mapNotNull null
            if (a.uri.isBlank() || label.isBlank()) null else MetadataArtist.Basic(
                id = a.uri.removePrefix("spotify:artist:"),
                name = label,
                thumbnails = emptyList(),
                externalUri = a.uri,
            )
        }.orEmpty()
        val trackArtists = t.artists?.items?.mapNotNull { a ->
            val label = a.profile?.name ?: return@mapNotNull null
            if (a.uri.isBlank() || label.isBlank()) null else MetadataArtist.Basic(
                id = a.uri.removePrefix("spotify:artist:"),
                name = label,
                thumbnails = emptyList(),
                externalUri = a.uri,
            )
        }.orEmpty()
        val artists = (trackArtists + albumArtists).distinctBy { it.id }
        return MetadataTrack(
            id = t.uri.removePrefix("spotify:track:"),
            title = t.name,
            durationMs = t.duration?.totalMilliseconds ?: 0L,
            trackNumber = t.trackNumber ?: 0,
            discNumber = t.discNumber ?: 0,
            artists = artists,
            album = MetadataAlbum.Detailed(
                id = albumUri.removePrefix("spotify:album:"),
                title = albumName,
                description = null,
                thumbnails = cover,
                albumType = albumType,
                artists = artists,
                externalUri = albumUri,
                releaseDate = album.date?.isoString,
                genres = emptyList(),
                trackCount = album.tracksV2?.totalCount ?: 0,
            ),
            explicit = t.contentRating?.label?.let { it != "NONE" && it != "" } ?: false,
            popularity = null,
            isrcCode = null,
            externalUri = t.uri,
            thumbnails = cover,
        )
    }

    override suspend fun relatedArtists(
        id: String,
        pagination: PaginationStrategy?
    ): PaginationResult<MetadataArtist.Basic> {
        val paging = pagination.getOffsetOrDefault()
        val uri = "spotify:artist:$id"
        val response = spotifyGQLClient.artist.relatedArtists(uri)
            ?: return PaginationResult(emptyList(), 0, null)

        val allItems = response.data.artistUnion.relatedContent?.relatedArtists?.items?.map {
            MetadataArtist.Basic(
                id = it.uri.removePrefix("spotify:artist:"),
                name = it.profile?.name ?: "",
                thumbnails = it.visuals?.avatarImage?.sources?.map { source ->
                    Thumbnail(source.url, source.height ?: 0, source.width ?: 0)
                }.orEmpty(),
                externalUri = it.uri,
            )
        } ?: emptyList()

        val paginatedItems = allItems.drop(paging.offset).take(paging.limit)

        return PaginationResult(
            items = paginatedItems,
            totalCount = allItems.size,
            nextPagination = paging.nextOffset(paginatedItems.size),
        )
    }

    override suspend fun featuredPlaylists(
        id: String,
        pagination: PaginationStrategy?
    ): PaginationResult<MetadataPlaylist> {
        val paging = pagination.getOffsetOrDefault()
        val uri = "spotify:artist:$id"
        val response = spotifyGQLClient.artist.featuredPlaylists(uri)
            ?: return PaginationResult(emptyList(), 0, null)

        val allItems = response.data.artistUnion.relatedContent?.featuringV2?.items?.mapNotNull {
            val playlist = it.data ?: return@mapNotNull null
            MetadataPlaylist(
                id = playlist.uri.removePrefix("spotify:playlist:"),
                title = playlist.name,
                description = playlist.description,
                thumbnails = playlist.images?.items?.firstOrNull()?.sources?.map { source ->
                    Thumbnail(source.url, source.height ?: 0, source.width ?: 0)
                }.orEmpty(),
                trackCount = 0,
                externalUri = playlist.uri,
                owner = if (playlist.ownerV2 != null) MetadataUser(
                    id = playlist.ownerV2?.data?.uri?.removePrefix("spotify:user:") ?: "",
                    username = playlist.ownerV2?.data?.username ?: "",
                    displayName = playlist.ownerV2?.data?.name ?: "",
                    thumbnails = playlist.ownerV2?.data?.avatar?.sources?.map { source ->
                        Thumbnail(source.url, source.height ?: 0, source.width ?: 0)
                    }.orEmpty(),
                    externalUri = playlist.ownerV2?.data?.uri ?: "",
                ) else null,
            )
        } ?: emptyList()

        val paginatedItems = allItems.drop(paging.offset).take(paging.limit)

        return PaginationResult(
            items = paginatedItems,
            totalCount = allItems.size,
            nextPagination = paging.nextOffset(paginatedItems.size),
        )
    }

    override suspend fun getArtistAlbums(
        id: String,
        pagination: PaginationStrategy?
    ): PaginationResult<MetadataAlbum.Detailed> {
        val paging = pagination.getOffsetOrDefault()
        val uri = "spotify:artist:$id"
        val response = spotifyGQLClient.artist.discographyAll(
            uri = uri,
            offset = paging.offset,
            limit = paging.limit,
        ) ?: return PaginationResult(emptyList(), 0, null)

        val discography = response.data.artistUnion.discography?.all
            ?: return PaginationResult(emptyList(), 0, null)

        val items = discography.items.flatMap { it.releases?.items ?: emptyList() }
            .map { it.toMetadataAlbumDetailed() }
        val totalCount = discography.totalCount

        // Spotify's API for artist albums doesn't support pagination in the traditional sense.
        return PaginationResult(
            items = items,
            totalCount = totalCount,
            nextPagination = null,
        )
    }

    override suspend fun savedArtists(pagination: PaginationStrategy?): PaginationResult<MetadataArtist.Detailed> {
        val paging = pagination.getOffsetOrDefault()
        val response = spotifyGQLClient.library.artists(
            offset = paging.offset,
            limit = paging.limit,
        ) ?: return PaginationResult(emptyList(), 0, null)

        val library = response.data.me?.libraryV3 ?: return PaginationResult(
            emptyList(),
            0,
            null
        )

        val rawItems = library.items
        val items = rawItems.mapNotNull { libItem ->
            val itemData = when (val itemWrapper = libItem.item) {
                is ArtistResponseWrapper -> itemWrapper.data
                else -> null
            } ?: return@mapNotNull null
            val uri = itemData.uri
            val id = uri.removePrefix("spotify:artist:")

            MetadataArtist.Detailed(
                id = id,
                name = itemData.profile?.name ?: "",
                thumbnails = itemData.visuals?.avatarImage?.sources?.map {
                    Thumbnail(
                        it.url,
                        it.width ?: 0,
                        it.height ?: 0
                    )
                }.orEmpty(),
                externalUri = uri,
                genres = emptyList(),
                biography = null,
                followersCount = null,
            )
        }

        // Paginate on the raw server page size; filtered/unmapped entries must not stall paging.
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

    override suspend fun isSavedArtists(ids: List<String>): List<Boolean> {
        if (ids.isEmpty()) return emptyList()
        val uris = ids.map { "spotify:artist:$it" }
        val response = spotifyGQLClient.library.areEntitiesInLibrary(uris)
            ?: return ids.map { false }

        return response.data.lookup.map { it.data?.saved ?: false }
    }

    override suspend fun saveArtists(ids: List<String>) {
        if (ids.isEmpty()) return
        val uris = ids.map { "spotify:artist:$it" }
        spotifyGQLClient.artist.follow(uris)
    }

    override suspend fun removeSavedArtists(ids: List<String>) {
        if (ids.isEmpty()) return
        val uris = ids.map { "spotify:artist:$it" }
        spotifyGQLClient.artist.unfollow(uris)
    }

    private fun ArtistResponse.toMetadataArtistDetailed(): MetadataArtist.Detailed {
        return data.artistUnion.toMetadataArtistDetailed()
    }

    private fun Artist.toMetadataArtistDetailed(): MetadataArtist.Detailed {
        return MetadataArtist.Detailed(
            id = id ?: "",
            name = profile?.name ?: "",
            thumbnails = visuals?.avatarImage?.sources?.map {
                Thumbnail(
                    it.url,
                    it.height ?: 0,
                    it.width ?: 0
                )
            }.orEmpty(),
            externalUri = sharingInfo?.shareUrl,
            genres = emptyList(),
            biography = profile?.biography?.text,
            followersCount = stats?.followers,
        )
    }

    private fun TopTrack.toMetadataTrack(): MetadataTrack {
        val albumData = albumOfTrack
        val albumUri = albumData?.uri ?: ""
        val cover = albumData?.coverArt?.sources?.map {
            Thumbnail(
                it.url,
                it.height ?: 0,
                it.width ?: 0
            )
        }.orEmpty()
        val artistItems = artists?.items?.map { artist ->
            MetadataArtist.Basic(
                id = artist.uri.removePrefix("spotify:artist:"),
                name = artist.profile?.name ?: "",
                thumbnails = emptyList(),
                externalUri = artist.uri,
            )
        }.orEmpty()
        return MetadataTrack(
            id = id.ifEmpty { uri.removePrefix("spotify:track:") },
            title = name,
            durationMs = duration?.totalMilliseconds ?: 0,
            trackNumber = trackNumber,
            discNumber = discNumber,
            artists = artistItems,
            album = MetadataAlbum.Detailed(
                id = albumUri.removePrefix("spotify:album:"),
                title = albumData?.name ?: "",
                description = null,
                thumbnails = cover,
                albumType = MetadataAlbumType.Album,
                artists = emptyList(),
                externalUri = albumUri.ifEmpty { null },
                releaseDate = null,
                genres = emptyList(),
                trackCount = 0,
            ),
            explicit = contentRating?.label?.let { it != "NONE" } ?: false,
            popularity = playcount?.toIntOrNull(),
            isrcCode = null,
            externalUri = uri,
            thumbnails = cover,
        )
    }

    private fun ReleaseItem.toMetadataAlbumDetailed(): MetadataAlbum.Detailed {
        return MetadataAlbum.Detailed(
            id = id ?: "",
            title = name ?: "",
            description = null,
            thumbnails = coverArt?.sources?.map { Thumbnail(it.url, it.height ?: 0, it.width ?: 0) }
                .orEmpty(),
            albumType = when (type?.uppercase()) {
                "SINGLE" -> MetadataAlbumType.Single
                "COMPILATION" -> MetadataAlbumType.Collection
                else -> MetadataAlbumType.Album
            },
            artists = artists?.items?.map { artist ->
                MetadataArtist.Basic(
                    id = artist.uri.removePrefix("spotify:artist:"),
                    name = artist.profile?.name ?: "",
                    thumbnails = emptyList(),
                    externalUri = artist.uri,
                )
            }.orEmpty(),
            externalUri = uri,
            releaseDate = date?.isoString,
            genres = emptyList(),
            trackCount = tracks?.totalCount ?: 0,
        )
    }
}
