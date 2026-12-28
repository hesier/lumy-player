package com.hesier.lumy.jellyfin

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
}
