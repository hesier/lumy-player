package com.hesier.lumy.jellyfin

import com.hesier.lumy.core.MediaItem
import com.hesier.lumy.core.MediaType
import com.hesier.lumy.core.ServerKind
import com.hesier.lumy.core.ServerSession
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbyDetailTest {
    private val web = MockWebServer()
    private val client = JellyfinClient(JellyfinClientInfo("Lumy", "1", "dev1", "Box"))

    @After
    fun tearDown() = web.shutdown()

    private fun server(kind: ServerKind = ServerKind.EMBY) = JellyfinMediaServer(
        ServerSession(kind, "srv", "NAS", web.url("/emby").toString(), "tok", userId = "u1"),
        client,
    )

    private fun respond(json: String) = web.enqueue(MockResponse().setBody(json))

    private fun request() = web.takeRequest().requestUrl!!

    @Test
    fun episodeIncludesGuestStarsOnceInCreditsAndCards() = runBlocking {
        respond("""{"Id":"episode","Type":"Episode","People":[
            {"Id":"a","Name":"Alice","Type":"Actor"},
            {"Id":"b","Name":"Bob","Type":"GuestStar","Role":"Visitor"},
            {"Id":"a","Name":"Alice","Type":"GuestStar"}]}""")
        val detail = server().detail("episode")
        assertEquals(listOf("Alice", "Bob"), detail.cast)
        assertEquals(listOf("a", "b"), detail.people.map { it.id })
        assertEquals("Visitor", detail.people.last().summary)
    }

    @Test
    fun embyLoadsSeriesAndSeasonsWithoutIdsFilter() = runBlocking {
        val series = """{"Id":"show","Type":"Series"}"""
        respond(series)
        respond("""{"Items":[]}""")
        respond(series)
        respond("""{"Items":[{"Id":"season","Type":"Season"}]}""")
        val server = server()
        assertEquals("show", server.detail("show").item.id)
        assertEquals("season", server.children("show").single().id)
        val detail = request()
        assertEquals("/emby/Users/u1/Items/show", detail.encodedPath)
        assertTrue(detail.queryParameter("Fields")!!.contains("MediaSources"))
        assertEquals("/emby/Shows/NextUp", request().encodedPath)
        assertEquals(detail.encodedPath, request().encodedPath)
        assertEquals("/emby/Shows/show/Seasons", request().encodedPath)
    }

    @Test
    fun embyFallsBackToIdsOnMissingRoute() = runBlocking {
        web.enqueue(MockResponse().setResponseCode(404))
        respond("""{"Items":[{"Id":"movie","Type":"Movie"}]}""")
        assertEquals("movie", server().detail("movie").item.id)
        assertEquals("/emby/Users/u1/Items/movie", request().encodedPath)
        val fallback = request()
        assertEquals("/emby/Items", fallback.encodedPath)
        assertEquals("movie", fallback.queryParameter("Ids"))
    }

    @Test
    fun embyPropagatesAccessErrors() = runBlocking {
        web.enqueue(MockResponse().setResponseCode(403))
        val error = runCatching { server().detail("movie") }.exceptionOrNull()
        assertEquals(403, (error as JellyfinHttpException).code)
        assertEquals(1, web.requestCount)
    }

    @Test
    fun embySortsEpisodesWithoutSeriesId() = runBlocking {
        respond("""{"Id":"season","Type":"Season"}""")
        respond(
            """{"Items":[
                {"Id":"unknown","Type":"Episode"},
                {"Id":"c","Type":"Episode","ParentIndexNumber":2,"IndexNumber":1},
                {"Id":"b","Type":"Episode","ParentIndexNumber":1,"IndexNumber":2},
                {"Id":"a","Type":"Episode","ParentIndexNumber":1,"IndexNumber":1}
            ]}""",
        )
        assertEquals(listOf("a", "b", "c", "unknown"), server().children("season").map { it.id })
        assertEquals("/emby/Users/u1/Items/season", request().encodedPath)
        val list = request()
        assertEquals("/emby/Users/u1/Items", list.encodedPath)
        assertEquals("season", list.queryParameter("ParentId"))
        assertEquals("true", list.queryParameter("Recursive"))
        assertEquals("false", list.queryParameter("IsFolder"))
        assertEquals("Episode", list.queryParameter("IncludeItemTypes"))
        assertEquals("ParentIndexNumber,IndexNumber", list.queryParameter("SortBy"))
    }

    @Test
    fun embyRetriesEmptySeasonWithShowsRoute() = runBlocking {
        respond("""{"Id":"season","Type":"Season","ParentId":"show"}""")
        respond("""{"Items":[]}""")
        respond("""{"Items":[{"Id":"e","Type":"Episode"}]}""")
        assertEquals("e", server().children("season").single().id)
        request()
        request()
        val fallback = request()
        assertEquals("/emby/Shows/show/Episodes", fallback.encodedPath)
        assertEquals("season", fallback.queryParameter("SeasonId"))
    }

    @Test
    fun jellyfinKeepsIdsShowsAndServerOrder() = runBlocking {
        respond("""{"Items":[{"Id":"season","Type":"Season","SeriesId":"show"}]}""")
        respond("""{"Items":[{"Id":"b","Type":"Episode","IndexNumber":2},{"Id":"a","Type":"Episode","IndexNumber":1}]}""")
        val episodes = server(ServerKind.JELLYFIN).children("season")
        assertEquals(listOf("b", "a"), episodes.map { it.id })
        val parent = request()
        assertEquals("/emby/Items", parent.encodedPath)
        assertEquals("season", parent.queryParameter("Ids"))
        assertEquals("u1", parent.queryParameter("UserId"))
        val list = request()
        assertEquals("/emby/Shows/show/Episodes", list.encodedPath)
        assertEquals("season", list.queryParameter("SeasonId"))
    }

    private val current = MediaItem(
        "e3", MediaType.EPISODE, "Three", parentId = "s1", grandparentId = "show",
        seasonNumber = 1, episodeNumber = 3,
    )

    private fun episode(number: Int, season: Int = 1) =
        """{"Id":"e$number","Type":"Episode","ParentIndexNumber":$season,"IndexNumber":$number}"""

    private fun episodes(vararg rows: String) = respond("""{"Items":[${rows.joinToString()}]}""")

    @Test
    fun embyUsesServerPlacementOfSpecials() = runBlocking {
        respond("""{"Id":"s1","Type":"Season","SeriesId":"show"}""")
        episodes(episode(0, 0), episode(3), episode(4))
        episodes(episode(3), episode(4), episode(0, 0))
        val server = server()
        assertEquals(listOf("e3", "e4", "e0"), server.children("s1").map { it.id })
        request()
        request()
        assertEquals("s1", request().queryParameter("SeasonId"))
        episodes(episode(4), episode(0, 0))
        assertEquals("e0", server.nextEpisode(current.copy(id = "e4", episodeNumber = 4))?.id)
        episodes(episode(0, 0))
        assertEquals(null, server.nextEpisode(current.copy(id = "e0", seasonNumber = 0))?.id)
    }

    @Test
    fun embyKeepsCompleteListWhenAiringOrderIsPartial() = runBlocking {
        respond("""{"Id":"s1","Type":"Season","SeriesId":"show"}""")
        episodes(episode(3), episode(0, 0), episode(4))
        episodes(episode(3), episode(4))
        assertEquals(listOf("e3", "e0", "e4"), server().children("s1").map { it.id })
    }

    @Test
    fun embyRecoversMalformedOrMissingNextPageFromSeason() = runBlocking {
        val server = server()
        for (page in listOf(listOf(1, 2), listOf(4), listOf(3, 3), listOf(3, 5), listOf(3), emptyList())) {
            episodes(*page.map { episode(it) }.toTypedArray())
            episodes(episode(4), episode(3))
            assertEquals("e4", server.nextEpisode(current)?.id)
            assertEquals("e3", request().queryParameter("StartItemId"))
            assertEquals("s1", request().queryParameter("ParentId"))
        }
    }

    @Test
    fun embyCanFindNextWithoutSeriesId() = runBlocking {
        episodes(episode(3), episode(4))
        assertEquals("e4", server().nextEpisode(current.copy(grandparentId = null))?.id)
        assertEquals("s1", request().queryParameter("ParentId"))
    }

    @Test
    fun embySkipsEmptySeasonAfterMissingNextRoute() = runBlocking {
        web.enqueue(MockResponse().setResponseCode(404))
        episodes(episode(3))
        episodes(
            """{"Id":"s3","Type":"Season","IndexNumber":3}""",
            """{"Id":"s1","Type":"Season","IndexNumber":1}""",
            """{"Id":"s2","Type":"Season","IndexNumber":2}""",
        )
        episodes()
        web.enqueue(MockResponse().setResponseCode(404))
        episodes(episode(1, 3))
        assertEquals("e1", server().nextEpisode(current)?.id)
        assertEquals(6, web.requestCount)
    }

    @Test
    fun embyStopsAtEndAndDoesNotRepeatCurrentEpisode() = runBlocking {
        episodes(episode(3))
        episodes(episode(3), episode(3))
        episodes("""{"Id":"s1","Type":"Season","IndexNumber":1}""")
        assertEquals(null, server().nextEpisode(current))
        assertEquals(3, web.requestCount)
    }

    @Test
    fun embyDoesNotRetryForbiddenNextRequest() = runBlocking {
        web.enqueue(MockResponse().setResponseCode(403))
        val error = runCatching { server().nextEpisode(current) }.exceptionOrNull()
        assertEquals(403, (error as JellyfinHttpException).code)
        assertEquals(1, web.requestCount)
    }

    @Test
    fun jellyfinNextKeepsOriginalServerOrderAndSingleRequest() = runBlocking {
        episodes(episode(3), episode(5))
        assertEquals("e5", server(ServerKind.JELLYFIN).nextEpisode(current)?.id)
        val url = request()
        assertEquals("/emby/Shows/show/Episodes", url.encodedPath)
        assertEquals("e3", url.queryParameter("StartItemId"))
        assertEquals("2", url.queryParameter("Limit"))
        assertEquals(1, web.requestCount)
    }
}
