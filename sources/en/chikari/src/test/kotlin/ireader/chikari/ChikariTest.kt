package ireader.chikari

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import ireader.core.http.BrowserEngine
import ireader.core.http.CookieSynchronizer
import ireader.core.http.HttpClientsInterface
import ireader.core.http.NetworkConfig
import ireader.core.http.SSLConfiguration
import ireader.core.prefs.Preference
import ireader.core.prefs.PreferenceStore
import ireader.core.source.Dependencies
import ireader.core.source.model.ChapterInfo
import ireader.core.source.model.MangaInfo
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class ChikariTest {

    private class TestChikari(deps: Dependencies) : Chikari(deps)

    private fun createSource(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): Chikari {
        val httpClient = HttpClient(MockEngine(handler))
        val clients = object : HttpClientsInterface {
            override val default: HttpClient = httpClient
            override val cloudflareClient: HttpClient = httpClient
            override val config: NetworkConfig = NetworkConfig()
            override val browser: BrowserEngine
                get() = error("BrowserEngine not used")
            override val sslConfig: SSLConfiguration
                get() = error("SSLConfiguration not used")
            override val cookieSynchronizer: CookieSynchronizer
                get() = error("CookieSynchronizer not used")
        }
        val prefs = Proxy.newProxyInstance(
            PreferenceStore::class.java.classLoader,
            arrayOf(PreferenceStore::class.java),
        ) { _, method, args ->
            if (method.returnType == Preference::class.java) {
                val defaultValue = args?.getOrNull(1)
                Proxy.newProxyInstance(
                    Preference::class.java.classLoader,
                    arrayOf(Preference::class.java),
                ) { _, prefMethod, _ ->
                    when (prefMethod.name) {
                        "get", "defaultValue" -> defaultValue
                        "isSet" -> false
                        else -> error("Unexpected Preference call: ${prefMethod.name}")
                    }
                }
            } else {
                error("Unexpected PreferenceStore call: ${method.name}")
            }
        } as PreferenceStore
        return TestChikari(Dependencies(clients, prefs))
    }

    private fun MockRequestHandleScope.jsonResponse(body: String): HttpResponseData = respond(
        content = body,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

    @Test
    fun `listings put Popular first and Latest second`() {
        val source = createSource { jsonResponse("{}") }
        assertEquals(listOf("Popular", "Latest"), source.getListings().map { it.name })
    }

    @Test
    fun `catalog and details label is_nsfw and include non-spoiler tags only`() = runTest {
        val source = createSource { request ->
            when {
                request.url.encodedPath.contains("/api/series") -> jsonResponse(
                    """
                    {
                      "total": 2,
                      "items": [
                        {"slug": "adult-book", "title": "Adult Book", "is_nsfw": true, "cover_url": "/a.jpg"},
                        {"slug": "clean-book", "title": "Clean Book", "is_nsfw": false, "cover_url": "/c.jpg"}
                      ]
                    }
                    """.trimIndent(),
                )
                request.url.encodedPath.contains("/api/novels/adult-book") -> jsonResponse(
                    """
                    {
                      "title": "Adult Book",
                      "is_nsfw": true,
                      "authors": [{"name": "Jane Doe"}],
                      "genres": [{"name": "Fantasy"}],
                      "tags": [
                        {"name": "Alchemy", "is_spoiler": false},
                        {"name": "Secret Ending", "is_spoiler": true},
                        {"name": "Plot Twist", "spoiler": true}
                      ],
                      "status": "releasing"
                    }
                    """.trimIndent(),
                )
                else -> error("Unexpected request: ${request.url}")
            }
        }

        val list = source.getMangaList(source.getListings().first(), 1)
        assertTrue("Adult" in list.mangas[0].genres)
        assertFalse("Adult" in list.mangas[1].genres)

        val details = source.getMangaDetails(MangaInfo(key = "adult-book", title = "Adult Book"), emptyList())
        assertEquals(listOf("Fantasy", "Alchemy", "Adult"), details.genres)
    }

    @Test
    fun `locked chapter throws clear error before rendering content`() = runTest {
        val source = createSource { request ->
            when {
                request.url.encodedPath.endsWith("/chapters") -> jsonResponse(
                    """
                    {
                      "total": 1,
                      "items": [
                        {"number": 5, "title": "Paid Ch", "is_locked": true, "created_at": "2026-01-01T00:00:00Z"}
                      ]
                    }
                    """.trimIndent(),
                )
                request.url.encodedPath.endsWith("/read") -> jsonResponse(
                    """
                    {
                      "is_locked": true,
                      "body": "teaser text"
                    }
                    """.trimIndent(),
                )
                else -> error("Unexpected request: ${request.url}")
            }
        }

        val chapters = source.getChapterList(MangaInfo(key = "test-novel", title = "Test"), emptyList())
        assertTrue(chapters.single().name.startsWith("🔒 "))

        val error = runCatching {
            source.getPageList(ChapterInfo(key = "test-novel|5", name = "Paid Ch"), emptyList())
        }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertTrue(error!!.message!!.contains("locked", ignoreCase = true))
    }
}
