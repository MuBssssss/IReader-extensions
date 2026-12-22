package ireader.fenrirrealm

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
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
import ireader.core.source.model.Text
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class FenrirRealmTest {

    private class TestFenrirRealm(deps: Dependencies) : FenrirRealm(deps)

    private fun createSource(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): FenrirRealm {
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
        return TestFenrirRealm(Dependencies(clients, prefs))
    }

    private fun MockRequestHandleScope.jsonResponse(
        body: String,
        status: HttpStatusCode = HttpStatusCode.OK,
    ): HttpResponseData = respond(
        content = body,
        status = status,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

    @Test
    fun `baseUrl uses verified fenrirealm host and Popular precedes Latest`() {
        val source = createSource { jsonResponse("{}") }
        assertEquals("https://fenrirealm.com", source.baseUrl)
        assertEquals(listOf("Popular", "Latest"), source.getListings().map { it.name })
    }

    @Test
    fun `details add Adult only when explicit adult metadata is present`() = runTest {
        val source = createSource { request ->
            when (request.url.encodedPath) {
                "/api/new/v2/series/explicit-series" -> jsonResponse(
                    """
                    {
                      "data": {
                        "slug": "explicit-series",
                        "title": "Explicit",
                        "content_rating": "18+",
                        "genres": [{"name": "Fantasy"}]
                      }
                    }
                    """.trimIndent(),
                )
                "/api/new/v2/series/safe-series" -> jsonResponse(
                    """
                    {
                      "data": {
                        "slug": "safe-series",
                        "title": "Safe",
                        "adult_content": false,
                        "genres": [{"name": "Fantasy"}]
                      }
                    }
                    """.trimIndent(),
                )
                else -> error("Unexpected request: ${request.url}")
            }
        }

        val explicit = source.getMangaDetails(MangaInfo(key = "explicit-series", title = "Explicit"), emptyList())
        assertEquals("https://fenrirealm.com/series/explicit-series", explicit.key)
        assertTrue("Adult" in explicit.genres)

        val safe = source.getMangaDetails(MangaInfo(key = "safe-series", title = "Safe"), emptyList())
        assertEquals("https://fenrirealm.com/series/safe-series", safe.key)
        assertFalse("Adult" in safe.genres)
    }

    @Test
    fun `catalog details and chapters use full URL keys and accept legacy bare slugs`() = runTest {
        val seenPaths = mutableListOf<String>()
        val source = createSource { request ->
            seenPaths.add(request.url.encodedPath)
            when (request.url.encodedPath) {
                "/api/new/v2/series" -> jsonResponse(
                    """
                    {
                      "data": [{"slug": "demo-novel", "title": "Demo Novel", "cover": "/img.jpg"}],
                      "meta": {"current_page": 1, "last_page": 1}
                    }
                    """.trimIndent(),
                )
                "/api/new/v2/series/demo-novel" -> jsonResponse(
                    """{"data": {"slug": "demo-novel", "title": "Demo Novel"}}""",
                )
                "/api/new/v2/series/demo-novel/chapters" -> jsonResponse(
                    """[{"slug": "demo-novel/ch-1", "uuid": "ch-uuid-1", "number": 1, "title": "Chapter 1"}]""",
                )
                else -> error("Unexpected request: ${request.url}")
            }
        }

        val fullUrl = "https://fenrirealm.com/series/demo-novel"
        val catalog = source.getMangaList(FenrirRealm.Popular(), 1)
        assertEquals(fullUrl, catalog.mangas.single().key)

        val detailsFromUrl = source.getMangaDetails(MangaInfo(key = fullUrl, title = "Demo"), emptyList())
        val detailsFromSlug = source.getMangaDetails(MangaInfo(key = "demo-novel", title = "Demo"), emptyList())
        assertEquals(fullUrl, detailsFromUrl.key)
        assertEquals(fullUrl, detailsFromSlug.key)

        val chaptersFromUrl = source.getChapterList(MangaInfo(key = fullUrl, title = "Demo"), emptyList())
        val chaptersFromSlug = source.getChapterList(MangaInfo(key = "demo-novel", title = "Demo"), emptyList())
        assertEquals(1, chaptersFromUrl.size)
        assertEquals(1, chaptersFromSlug.size)
    }

    @Test
    fun `read token POST sends direct JSON TextContent and captcha returns readable notice`() = runTest {
        var sawDirectTextContent = false
        var tokenHost = ""
        val source = createSource { request ->
            when {
                request.url.encodedPath == "/api/read-token" && request.method == HttpMethod.Get -> jsonResponse(
                    """{"active": false}""",
                )
                request.url.encodedPath == "/api/read-token" && request.method == HttpMethod.Post -> {
                    tokenHost = request.url.host
                    val body = request.body
                    sawDirectTextContent = body is TextContent &&
                        body.contentType.match(ContentType.Application.Json)
                    jsonResponse(
                        """{"message": "A captcha challenge is required to mint a read token."}""",
                        status = HttpStatusCode.Forbidden,
                    )
                }
                request.url.encodedPath == "/api/new/v2/chapters/ch-uuid" -> jsonResponse(
                    """{"content_format": "locked", "locked": {"price": 0}}""",
                )
                else -> error("Unexpected request: ${request.url}")
            }
        }

        val pages = source.getPageList(ChapterInfo(key = "slug/ch-1~~ch-uuid", name = "Chapter 1"), emptyList())
        val html = (pages.single() as Text).text

        assertEquals("fenrirealm.com", tokenHost)
        assertTrue(sawDirectTextContent)
        assertTrue(html.contains("Turnstile", ignoreCase = true) || html.contains("verification", ignoreCase = true))
        assertTrue(html.contains("fenrirealm.com", ignoreCase = true))
    }

    @Test
    fun `paid locked chapter returns readable unlock notice`() = runTest {
        val source = createSource { request ->
            when {
                request.url.encodedPath == "/api/read-token" -> jsonResponse(
                    """{"active": true, "token": "tok.payload", "expires_at": 9999999999}""",
                )
                request.url.encodedPath == "/api/new/v2/chapters/paid-uuid" -> jsonResponse(
                    """{"content_format": "locked", "locked": {"price": 15}}""",
                )
                else -> error("Unexpected request: ${request.url}")
            }
        }

        val pages = source.getPageList(ChapterInfo(key = "slug/ch-5~~paid-uuid", name = "Chapter 5"), emptyList())
        val html = (pages.single() as Text).text

        assertTrue(html.contains("paid", ignoreCase = true))
        assertTrue(html.contains("fenrirealm.com", ignoreCase = true))
    }

    @Test
    fun `browser cookie jar token is reused without POST or manual cookie header`() = runTest {
        var sawPost = false
        var chapterHadCookieHeader = false
        val source = createSource { request ->
            when {
                request.url.encodedPath == "/api/read-token" && request.method == HttpMethod.Get -> jsonResponse(
                    """{"active": true, "token": "tok.payload", "expires_at": 9999999999}""",
                )
                request.url.encodedPath == "/api/read-token" && request.method == HttpMethod.Post -> {
                    sawPost = true
                    jsonResponse("""{"active": false}""", status = HttpStatusCode.Forbidden)
                }
                request.url.encodedPath == "/api/new/v2/chapters/free-uuid" -> {
                    chapterHadCookieHeader = request.headers.contains(HttpHeaders.Cookie)
                    jsonResponse(
                        """{"content_format": "html", "content": "<p>Readable chapter content</p>"}""",
                    )
                }
                else -> error("Unexpected request: ${request.url}")
            }
        }

        val pages = source.getPageList(ChapterInfo(key = "slug/ch-1~~free-uuid", name = "Chapter 1"), emptyList())
        val html = (pages.single() as Text).text

        assertFalse(sawPost)
        assertFalse(chapterHadCookieHeader)
        assertTrue(html.contains("Readable chapter content"))
    }
}
