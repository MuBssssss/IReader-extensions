package ireader.wetriedtls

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
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class WeTriedTlsTest {

    private class TestWeTriedTls(deps: Dependencies) : WeTriedTls(deps)

    private fun createSource(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): WeTriedTls {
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
        return TestWeTriedTls(Dependencies(clients, prefs))
    }

    @Test
    fun `catalog omits adult parameter and exposes single listing`() = runTest {
        var capturedUrl = ""
        val source = createSource { request ->
            capturedUrl = request.url.toString()
            respond(
                content = """
                {
                  "data": [
                    {
                      "series_type": "Novel",
                      "series_slug": "sample-novel",
                      "title": "Sample Novel",
                      "thumbnail": "https://cdn.example/cover.jpg"
                    }
                  ],
                  "meta": {"last_page": 2}
                }
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }

        assertEquals(listOf("Catalog"), source.getListings().map { it.name })
        val page = source.getMangaList(source.getListings().first(), 1)
        assertFalse(capturedUrl.contains("adult="))
        assertEquals(1, page.mangas.size)
        assertTrue(page.hasNextPage)
    }

    @Test
    fun `paid chapter HTML without reader article throws clear login error`() = runTest {
        val source = createSource {
            respond(
                content = """
                <html>
                  <head><title>Chapter 5</title></head>
                  <body><div>Log in to unlock this early-access chapter.</div></body>
                </html>
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Html.toString()),
            )
        }

        val error = runCatching {
            source.getPageList(ChapterInfo(key = "sample-novel|chapter-5", name = "Chapter 5"), emptyList())
        }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertTrue(error!!.message!!.contains("wetriedtls.com", ignoreCase = true))
        assertTrue(
            error.message!!.contains("login", ignoreCase = true) ||
                error.message!!.contains("logging in", ignoreCase = true),
        )
    }
}
