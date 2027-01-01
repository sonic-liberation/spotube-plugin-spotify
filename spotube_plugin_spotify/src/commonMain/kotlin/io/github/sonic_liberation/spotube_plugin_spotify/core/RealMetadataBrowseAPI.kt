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
import org.spotube.plugin_interfaces.plugin_apis.metadata.browse.MetadataBrowseAPI
import org.spotube.plugin_interfaces.plugin_apis.metadata.browse.MetadataBrowseGenre
import org.spotube.plugin_interfaces.plugin_apis.metadata.browse.MetadataBrowseItem
import org.spotube.plugin_interfaces.plugin_apis.metadata.browse.MetadataBrowseSection
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.PaginationResult
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.PaginationStrategy
import io.github.sonic_liberation.spotify_gql_client.gql.BrowseSectionContainerWrapper
import io.github.sonic_liberation.spotify_gql_client.gql.HomeSectionItem
import io.github.sonic_liberation.spotify_gql_client.gql.SpotifyGQLClient
import io.github.sonic_liberation.spotify_gql_client.gql.SpotifyGQLBaseClient

class RealMetadataBrowseAPI(val spotifyGQLClient: SpotifyGQLClient) : MetadataBrowseAPI {
    private val spToken: String
        get() = SpotifyGQLBaseClient.credentials?.cookies?.firstOrNull { it.name == "sp_t" }?.value.orEmpty()

    companion object {
        private val HTML_REGEX = Regex("<[^>]*>")
    }

    /// Descriptions can contain HTML tags, which we want to remove.
    /// Example: `<a href=spotify:playlist:37i9dQZF1EIVLRVklebOIE>Twenty One Pilots</a>, <a href=spotify:playlist:37i9dQZF1EIZGIjaxNcp18>Foster The People</a>, <a href=spotify:playlist:37i9dQZF1EIVZK789cNw1H>Thomas Rhett</a> and more`
    private fun cleanDescription(description: String?): String? {
        return description?.replace(HTML_REGEX, "")
    }

    override suspend fun featured(): List<MetadataBrowseItem> {
        val response = spotifyGQLClient.browse.releases() ?: return emptyList()

        val feed = response.data?.whatsNewFeedItems
        return feed?.items?.flatMap { it.content.toBrowseItems() } ?: emptyList()
    }

    override suspend fun genres(): List<MetadataBrowseGenre> {
        val genres = mutableListOf(
            MetadataBrowseGenre(
                "home-genre",
                "All"
            )
        )
        val genresResponse = spotifyGQLClient.browse.browseAll(
            pageOffset = 0,
            pageLimit = 10,
            sectionOffset = 0,
            sectionLimit = 99,
        ) ?: return genres

        val browseItems = genresResponse.data.browseStart.sections?.items?.firstOrNull()?.sectionItems?.items
            ?: return genres

        browseItems.forEach { item ->
            val wrapper = item.content as? BrowseSectionContainerWrapper ?: return@forEach
            val title = wrapper.data?.data?.cardRepresentation?.title?.transformedLabel ?: return@forEach
            val uri = item.uri ?: return@forEach
            genres.add(MetadataBrowseGenre(id = uri, name = title))
        }

        return genres
    }

    override suspend fun list(
        genreId: String,
        pagination: PaginationStrategy?
    ): PaginationResult<MetadataBrowseSection> {
        if (genreId == "home-genre") {
            return homeFeed(pagination)
        }

        val paging = pagination.getOffsetOrDefault()
        val response = spotifyGQLClient.browse.browsePage(
            uri = genreId,
            pageOffset = paging.offset,
            pageLimit = paging.limit,
            sectionOffset = 0,
            sectionLimit = 10,
        ) ?: return PaginationResult(emptyList(), 0, null)

        val sections = response.data.browse.sections?.items ?: return PaginationResult(emptyList(), 0, null)
        val items = sections.mapNotNull { section ->
            val title = section.data?.title?.transformedLabel ?: return@mapNotNull null
            val sectionItems = section.sectionItems?.items?.flatMap { it.toBrowseItems() } ?: emptyList()
            MetadataBrowseSection(
                title = title,
                description = cleanDescription(section.data?.subtitle?.transformedLabel),
                items = sectionItems,
                moreLink = section.uri,
            )
        }

        return PaginationResult(
            items = items,
            totalCount = sections.size,
            nextPagination = null,
        )
    }

    override suspend fun sublist(
        genreId: String,
        sectionId: String,
        pagination: PaginationStrategy?
    ): PaginationResult<MetadataBrowseItem> {
        if (genreId == "home-genre") {
            return homeFeedSection(genreId, sectionId, pagination)
        }

        val paging = pagination.getOffsetOrDefault()
        val response = spotifyGQLClient.browse.browsePage(
            uri = genreId,
            pageOffset = 0,
            pageLimit = 10,
            sectionOffset = 0,
            sectionLimit = 99,
        ) ?: return PaginationResult(emptyList(), 0, null)

        val sections = response.data.browse.sections?.items ?: return PaginationResult(emptyList(), 0, null)
        val targetSection = sections.firstOrNull { it.uri == sectionId }
            ?: return PaginationResult(emptyList(), 0, null)

        val contentItems = targetSection.sectionItems?.items?.flatMap { it.toBrowseItems() } ?: emptyList()
        val paginatedItems = contentItems.drop(paging.offset).take(paging.limit)

        return PaginationResult(
            items = paginatedItems,
            totalCount = contentItems.size,
            nextPagination = if (paginatedItems.size < contentItems.size) paging.nextOffset(paginatedItems.size) else null,
        )
    }

    private suspend fun homeFeed(pagination: PaginationStrategy?): PaginationResult<MetadataBrowseSection> {
        val paging = pagination.getOffsetOrDefault()
        val response = spotifyGQLClient.browse.home(
            spT = spToken,
            sectionItemsLimit = paging.limit,
        ) ?: return PaginationResult(emptyList(), 0, null)

        val home = response.data.home
        val sections = home.sectionContainer?.sections?.items ?: return PaginationResult(
            emptyList(),
            0,
            null
        )
        val allSections = sections.mapNotNull { it.toBrowseSection() }
        println("Home feed sections: " + sections.joinToString { s ->
            (s.data?.__typename ?: "?") + ":" + (s.data?.title?.transformedLabel ?: "-") + "(" +
                (s.sectionItems?.items?.size ?: 0) + ")"
        })

        // Drop every "Made For You" shelf from Home. Spotify names the shelf after the account
        // ("Made For You", "Made For <name>"), and it is usually where the Daily Mixes live - the
        // user explicitly does not want those rows on Home, so filter them out (by title prefix)
        // before returning. Other shelves/kinds keep rendering as before.
        fun isMadeForYouSection(section: MetadataBrowseSection): Boolean {
            val key = section.title
                .replace(HTML_REGEX, "")
                .replace(Regex("\\s+"), " ")
                .trim()
                .lowercase()
            if (key.startsWith("made for you")) return true
            // A localised shelf is only removed when it actually holds Daily Mix / Discover Weekly
            // mixes (set below), so an unrelated editorial row is never dropped.
            // Localised shelves: "Für dich gemacht" (de), "Pour vous" (fr), "Para ti" (es),
            // "Para você" (pt), "Для вас" (ru) etc. Only treat them as the Made For You row if
            // the row actually contains Daily Mix playlists (so a normal editorial shelf is safe).
            val looksLikeMadeFor = key.contains("für dich") || key.contains("pour vous") ||
                key.startsWith("para ti") || key.startsWith("para você") || key.startsWith("para voce") ||
                key.startsWith("для вас") || key.startsWith("per te") || key.startsWith("voor jou") ||
                key.startsWith("senin için")
            if (!looksLikeMadeFor) return false
            return section.items.any { item ->
                val p = (item as? MetadataBrowseItem.Playlist)?.data ?: return@any false
                p.title.startsWith("Daily Mix", ignoreCase = true) ||
                    p.title.equals("Discover Weekly", ignoreCase = true)
            }
        }

        val items = allSections.filterNot(::isMadeForYouSection)
        if (items.size != allSections.size) {
            println("Home feed: removed ${allSections.size - items.size} Made For You section(s)")
        }

        return PaginationResult(
            items = items,
            totalCount = items.size,
            nextPagination = null,
        )
    }

    private suspend fun homeFeedSection(
        genreId: String,
        sectionId: String,
        pagination: PaginationStrategy?
    ): PaginationResult<MetadataBrowseItem> {
        val uri = if (sectionId.startsWith("spotify:")) sectionId else "spotify:section:$sectionId"
        val paging = pagination.getOffsetOrDefault()

        val response = spotifyGQLClient.browse.section(
            uri = uri,
            spT = spToken,
            sectionItemsOffset = paging.offset,
            sectionItemsLimit = paging.limit,
        ) ?: return PaginationResult(emptyList(), 0, null)

        val homeSection = response.data.homeSections
        val firstSection = homeSection.sections.firstOrNull()
            ?: return PaginationResult(emptyList(), 0, null)

        val contentItems =
            firstSection.sectionItems?.items?.flatMap { it.toBrowseItems() }.orEmpty()
        val rawCount = firstSection.sectionItems?.items?.size ?: 0
        val totalCount = firstSection.sectionItems?.totalCount?.takeIf { it > 0 } ?: rawCount
        val fetched = paging.offset + rawCount
        val nextPagination = when {
            rawCount == 0 -> null
            totalCount > 0 && fetched < totalCount -> PaginationStrategy.Offset(offset = fetched, limit = paging.limit)
            totalCount <= 0 && rawCount >= paging.limit -> PaginationStrategy.Offset(offset = fetched, limit = paging.limit)
            else -> null
        }

        return PaginationResult(
            items = contentItems,
            totalCount = totalCount,
            nextPagination = nextPagination,
        )
    }

    private fun HomeSectionItem.toBrowseSection(): MetadataBrowseSection? {
        // Every section type gets a title from its own data; an unknown template still has a
        // title + items we can render, so don't drop the whole section (that silently hid
        // whole shelves, e.g. mix rows, whenever Spotify added a new home section type).
        val titleText = data?.title?.transformedLabel ?: return null
        val subtitleText = data?.subtitle?.transformedLabel
        val contentItems = sectionItems?.items?.flatMap { it.toBrowseItems() }.orEmpty()

        return MetadataBrowseSection(
            title = titleText,
            description = cleanDescription(subtitleText),
            items = contentItems,
            moreLink = uri,
        )
    }
}
