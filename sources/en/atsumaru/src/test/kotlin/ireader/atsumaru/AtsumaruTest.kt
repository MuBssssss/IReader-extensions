package ireader.atsumaru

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
import ireader.core.source.model.MangaInfo
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class AtsumaruTest {

    private class TestAtsumaru(deps: Dependencies) : Atsumaru(deps)

    private fun createSource(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): Atsumaru {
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
        return TestAtsumaru(Dependencies(clients, prefs))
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
    fun `catalog and details label adult entries as Adult`() = runTest {
        val source = createSource { request ->
            val path = request.url.encodedPath
            when {
                path.contains("/collections/manga/documents/search") -> jsonResponse(
                    """
                    {
                      "found": 2,
                      "hits": [
                        {"document": {"id": "a1", "title": "Adult Novel", "isAdult": true, "poster": "/a.jpg"}},
                        {"document": {"id": "s1", "title": "Safe Novel", "isAdult": false, "poster": "/s.jpg"}}
                      ]
                    }
                    """.trimIndent(),
                )
                path.contains("/api/manga/page") -> {
                    val id = request.url.parameters["id"]
                    if (id == "a1") {
                        jsonResponse(
                            """
                            {
                              "mangaPage": {
                                "title": "Adult Novel",
                                "isAdult": true,
                                "genres": [{"name": "Fantasy"}, {"name": "Adult"}],
                                "tags": [{"name": "Magic"}]
                              }
                            }
                            """.trimIndent(),
                        )
                    } else {
                        jsonResponse(
                            """
                            {
                              "mangaPage": {
                                "title": "Safe Novel",
                                "isAdult": false,
                                "genres": [{"name": "Adventure"}],
                                "tags": []
                              }
                            }
                            """.trimIndent(),
                        )
                    }
                }
                else -> error("Unexpected request: ${request.url}")
            }
        }

        val page = source.getMangaList(source.getListings().first(), 1)
        assertTrue("Adult" in page.mangas[0].genres)
        assertFalse("Adult" in page.mangas[1].genres)

        val adultDetails = source.getMangaDetails(MangaInfo(key = "a1", title = "Adult Novel"), emptyList())
        assertEquals(listOf("Fantasy", "Adult", "Magic"), adultDetails.genres)

        val safeDetails = source.getMangaDetails(MangaInfo(key = "s1", title = "Safe Novel"), emptyList())
        assertEquals(listOf("Adventure"), safeDetails.genres)
    }

    @Test
    fun `chapters sort ascending and dedupe within each group only`() = runTest {
        val source = createSource { request ->
            val path = request.url.encodedPath
            when {
                path.contains("/api/manga/page") -> jsonResponse(
                    """
                    {
                      "mangaPage": {
                        "scanlators": [
                          {"id": "g1", "name": "Group One"},
                          {"id": "g2", "name": "Group Two"}
                        ]
                      }
                    }
                    """.trimIndent(),
                )
                path.contains("/api/manga/allChapters") -> jsonResponse(
                    """
                    {
                      "chapters": [
                        {"id": "c10", "scanlationMangaId": "g1", "title": "Ch 10", "number": 10, "createdAt": 100},
                        {"id": "c2a", "scanlationMangaId": "g1", "title": "Ch 2", "number": 2, "createdAt": 20},
                        {"id": "c2dup", "scanlationMangaId": "g1", "title": "Ch 2 dup", "number": 2, "createdAt": 21},
                        {"id": "c2g2", "scanlationMangaId": "g2", "title": "Ch 2 G2", "number": 2, "createdAt": 22},
                        {"id": "c1", "scanlationMangaId": "g1", "title": "Ch 1", "number": 1, "createdAt": 10}
                      ]
                    }
                    """.trimIndent(),
                )
                else -> error("Unexpected request: ${request.url}")
            }
        }

        val chapters = source.getChapterList(MangaInfo(key = "novel-1", title = "Novel"), emptyList())
        assertEquals(
            listOf("novel-1|c1", "novel-1|c2a", "novel-1|c2g2", "novel-1|c10"),
            chapters.map { it.key },
        )
        assertEquals(
            listOf("Group One", "Group One", "Group Two", "Group One"),
            chapters.map { it.scanlator },
        )
    }
}
