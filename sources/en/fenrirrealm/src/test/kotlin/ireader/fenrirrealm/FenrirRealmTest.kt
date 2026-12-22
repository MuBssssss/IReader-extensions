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
        assertTrue("Adult" in explicit.genres)

        val safe = source.getMangaDetails(MangaInfo(key = "safe-series", title = "Safe"), emptyList())
        assertFalse("Adult" in safe.genres)
    }

    @Test
    fun `read token POST sends direct JSON TextContent and captcha reports browser guidance`() = runTest {
        var sawDirectTextContent = false
        var tokenHost = ""
        val source = createSource { request ->
            when {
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

        val error = runCatching {
            source.getPageList(ChapterInfo(key = "slug/ch-1~~ch-uuid", name = "Chapter 1"), emptyList())
        }.exceptionOrNull()

        assertEquals("fenrirealm.com", tokenHost)
        assertTrue(sawDirectTextContent)
        assertTrue(error is IllegalStateException)
        assertTrue(error!!.message!!.contains("CAPTCHA", ignoreCase = true))
        assertTrue(error.message!!.contains("fenrirealm.com", ignoreCase = true))
    }

    @Test
    fun `paid locked chapter throws unlock message`() = runTest {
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

        val error = runCatching {
            source.getPageList(ChapterInfo(key = "slug/ch-5~~paid-uuid", name = "Chapter 5"), emptyList())
        }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertTrue(error!!.message!!.contains("paid", ignoreCase = true))
    }
}
