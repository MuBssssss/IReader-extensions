package ireader.wtrlab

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
import ireader.core.source.model.Command
import ireader.core.source.model.Filter
import ireader.core.source.model.MangaInfo
import ireader.core.source.model.Text
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class WtrLabTest {

    private class TestWtrLab(deps: Dependencies) : WtrLab(deps)

    private fun createSource(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): WtrLab {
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
        return TestWtrLab(Dependencies(clients, prefs))
    }

    private fun MockRequestHandleScope.jsonResponse(
        body: String,
        status: HttpStatusCode = HttpStatusCode.OK,
    ): HttpResponseData = respond(
        content = body,
        status = status,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

    private fun MockRequestHandleScope.htmlResponse(body: String): HttpResponseData = respond(
        content = body,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Html.toString()),
    )

    private fun finderPayload(count: String, rows: Int): String {
        val series = (1..rows).joinToString(",") { idx ->
            """{"raw_id": ${1000 + idx}, "slug": "novel-$idx", "data": {"title": "Novel $idx", "image": ""}}"""
        }
        return """{"pageProps": {"count": "$count", "series": [$series]}}"""
    }

    @Test
    fun `finder paginates from string count with ten rows per page`() = runTest {
        val source = createSource { request ->
            when {
                request.url.encodedPath == "/en/novel-finder" ->
                    htmlResponse("""<html><script id="__NEXT_DATA__">{"buildId":"bid-1"}</script></html>""")
                request.url.encodedPath == "/_next/data/bid-1/en/novel-finder.json" -> {
                    val page = request.url.parameters["page"]?.toInt() ?: 1
                    jsonResponse(finderPayload(count = "15", rows = if (page == 1) 10 else 5))
                }
                else -> error("Unexpected request: ${request.url}")
            }
        }

        val page1 = source.getMangaList(WtrLab.Popular(), 1)
        assertEquals(10, page1.mangas.size)
        assertEquals("https://wtr-lab.com/en/serie-1001/novel-1", page1.mangas.first().key)
        assertTrue(page1.hasNextPage)

        val page2 = source.getMangaList(WtrLab.Popular(), 2)
        assertEquals(5, page2.mangas.size)
        assertFalse(page2.hasNextPage)
    }

    @Test
    fun `latest uses finder sorted by update and retries once on stale build id`() = runTest {
        val seenUrls = mutableListOf<String>()
        var buildFetchCount = 0
        val source = createSource { request ->
            seenUrls.add(request.url.toString())
            when (request.url.encodedPath) {
                "/en/novel-finder" -> {
                    buildFetchCount++
                    val id = if (buildFetchCount == 1) "old-bid" else "new-bid"
                    htmlResponse("""<html><script id="__NEXT_DATA__">{"buildId":"$id"}</script></html>""")
                }
                "/_next/data/old-bid/en/novel-finder.json" ->
                    jsonResponse("{}", status = HttpStatusCode.NotFound)
                "/_next/data/new-bid/en/novel-finder.json" ->
                    jsonResponse(finderPayload(count = "25", rows = 10))
                else -> error("Unexpected request: ${request.url}")
            }
        }

        val page = source.getMangaList(WtrLab.Latest(), 1)
        assertEquals(10, page.mangas.size)
        assertTrue(page.hasNextPage)
        assertEquals(2, buildFetchCount)
        assertTrue(seenUrls.any { it.contains("orderBy=update") })
        assertFalse(seenUrls.any { it.contains("/api/home/recent") })
    }

    @Test
    fun `chapter dates with space separator and short offset are parsed`() = runTest {
        val source = createSource {
            jsonResponse(
                """
                {
                  "chapters": [
                    {"order": 1, "title": "Opening", "updated_at": "2026-05-14 22:54:21.258+00"}
                  ]
                }
                """.trimIndent(),
            )
        }

        val chapters = source.getChapterList(MangaInfo(key = "42|demo", title = "Demo"), emptyList())
        assertEquals(Instant.parse("2026-05-14T22:54:21.258Z").toEpochMilli(), chapters.single().dateUpload)
    }

    @Test
    fun `details map numeric genre ids and title-case tags`() = runTest {
        val source = createSource {
            htmlResponse(
                """
                <html><body>
                  <script id="__NEXT_DATA__">{
                    "props": {
                      "pageProps": {
                        "serie": {
                          "serie_data": {
                            "genres": [1, 2, 9],
                            "status": 0,
                            "data": {"title": "Demo Novel", "author": "Alice", "description": "Hello"}
                          }
                        },
                        "tags": [{"title": "e-sports"}, {"title": "kingdom building"}]
                      }
                    }
                  }</script>
                </body></html>
                """.trimIndent(),
            )
        }

        val details = source.getMangaDetails(MangaInfo(key = "42|demo", title = "Demo"), emptyList())
        assertEquals("https://wtr-lab.com/en/serie-42/demo", details.key)
        assertEquals(
            listOf("Action", "Adult", "Fantasy", "E-Sports", "Kingdom Building"),
            details.genres,
        )
    }

    @Test
    fun `details and chapters accept both full URL keys and legacy keys`() = runTest {
        val seenPaths = mutableListOf<String>()
        val source = createSource { request ->
            seenPaths.add(request.url.encodedPath)
            when (request.url.encodedPath) {
                "/en/serie-42/demo" -> htmlResponse(
                    """
                    <html><body>
                      <script id="__NEXT_DATA__">{
                        "props": {
                          "pageProps": {
                            "serie": {
                              "serie_data": {
                                "status": 0,
                                "data": {"title": "Demo Novel", "author": "Alice", "description": "Hello"}
                              }
                            }
                          }
                        }
                      }</script>
                    </body></html>
                    """.trimIndent(),
                )
                "/api/chapters/42" -> jsonResponse(
                    """{"chapters": [{"order": 1, "title": "Opening"}]}""",
                )
                else -> error("Unexpected request: ${request.url}")
            }
        }

        val fullUrl = "https://wtr-lab.com/en/serie-42/demo"
        val detailsFromUrl = source.getMangaDetails(MangaInfo(key = fullUrl, title = "Demo"), emptyList())
        val detailsFromLegacy = source.getMangaDetails(MangaInfo(key = "42|demo", title = "Demo"), emptyList())
        val chaptersFromUrl = source.getChapterList(MangaInfo(key = fullUrl, title = "Demo"), emptyList())
        val chaptersFromLegacy = source.getChapterList(MangaInfo(key = "42|demo", title = "Demo"), emptyList())

        assertEquals(fullUrl, detailsFromUrl.key)
        assertEquals(fullUrl, detailsFromLegacy.key)
        assertEquals(1, chaptersFromUrl.size)
        assertEquals(1, chaptersFromLegacy.size)
        assertTrue("/en/serie-42/demo" in seenPaths)
        assertTrue("/api/chapters/42" in seenPaths)
    }

    @Test
    fun `adult genre stays in filters`() {
        val source = createSource { jsonResponse("{}") }
        val group = source.getFilters().filterIsInstance<Filter.Group>().first { it.name == "Genres" }
        assertTrue(group.filters.any { it.name == "Adult" })
    }

    @Test
    fun `no manual cookie or magic link commands are exposed`() {
        val source = createSource { jsonResponse("{}") }
        val commands = source.getCommands()
        assertFalse(commands.any { it is Command.Auth.Token })
        assertFalse(commands.any { it is Command.Auth.SessionCookie })
        val variant = commands.filterIsInstance<Command.Content.LanguageVariant>().single()
        assertEquals("AI", variant.options.first())
        assertEquals(listOf("AI", "Web+", "Web"), variant.options.toList())
    }

    @Test
    fun `default reader mode is ai with direct json text body`() = runTest {
        var sentPayload = ""
        var usedDirectTextContent = false
        var hadCookieHeader = false
        val source = createSource { request ->
            when (request.url.encodedPath) {
                "/en/" -> htmlResponse("<html></html>")
                "/api/reader/get" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    val body = request.body
                    usedDirectTextContent = body is TextContent &&
                        body.contentType.match(ContentType.Application.Json)
                    sentPayload = (body as? TextContent)?.text.orEmpty()
                    hadCookieHeader = request.headers.contains(HttpHeaders.Cookie)
                    jsonResponse(
                        """
                        {
                          "success": true,
                          "chapter": {"title": "Ch 1"},
                          "data": {"data": {"body": ["Hello reader"]}}
                        }
                        """.trimIndent(),
                    )
                }
                else -> error("Unexpected request: ${request.url}")
            }
        }

        val pages = source.getPageList(ChapterInfo(key = "42|demo|1", name = "Ch 1"), emptyList())
        assertTrue(usedDirectTextContent)
        assertTrue(sentPayload.contains("\"translate\":\"ai\""))
        assertFalse(hadCookieHeader)
        assertTrue((pages.single() as Text).text.contains("Hello reader"))
    }

    @Test
    fun `default reader tries ai then webplus without falling back to chinese web and returns notice`() = runTest {
        val triedModes = mutableListOf<String>()
        val modeRegex = Regex(""""translate"\s*:\s*"([^"]+)"""")
        val source = createSource { request ->
            when (request.url.encodedPath) {
                "/en/" -> htmlResponse("<html></html>")
                "/api/reader/get" -> {
                    val text = (request.body as? TextContent)?.text.orEmpty()
                    modeRegex.find(text)?.groupValues?.get(1)?.let(triedModes::add)
                    jsonResponse(
                        """
                        {
                          "success": false,
                          "requireTurnstile": true,
                          "error": "Verification required"
                        }
                        """.trimIndent(),
                        status = HttpStatusCode.Forbidden,
                    )
                }
                else -> error("Unexpected request: ${request.url}")
            }
        }

        val pages = source.getPageList(ChapterInfo(key = "42|demo|1", name = "Ch 1"), emptyList())
        val html = (pages.single() as Text).text

        assertEquals(listOf("ai", "webplus"), triedModes)
        assertFalse("web" in triedModes)
        assertTrue(html.contains("wtr-lab.com", ignoreCase = true))
        assertTrue(html.contains("verification", ignoreCase = true))
    }

    @Test
    fun `minified aes-gcm chunk key is extracted cached and decrypts chapter`() = runTest {
        val key = "IJAFUUxjM25hyzL2AZrn0wl7cESED6Ru"
        val iv = ByteArray(12) { (it + 1).toByte() }
        val plain = """["Decrypted paragraph one", "Decrypted paragraph two"]"""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key.toByteArray(StandardCharsets.UTF_8), "AES"),
            GCMParameterSpec(128, iv),
        )
        val raw = cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8))
        val ciphertext = raw.copyOfRange(0, raw.size - 16)
        val tag = raw.copyOfRange(raw.size - 16, raw.size)
        val b64 = Base64.getEncoder()
        val encrypted = "arr:${b64.encodeToString(iv)}:${b64.encodeToString(tag)}:${b64.encodeToString(ciphertext)}"

        var chunkFetches = 0
        val source = createSource { request ->
            when (request.url.encodedPath) {
                "/en/" -> htmlResponse("<html></html>")
                "/api/reader/get" -> jsonResponse(
                    """
                    {
                      "success": true,
                      "chapter": {"title": "Ch 1"},
                      "data": {"data": {"body": "$encrypted"}}
                    }
                    """.trimIndent(),
                )
                "/en/serie-42/demo/chapter-1",
                "/en/serie-42/demo/chapter-2",
                -> htmlResponse(
                    """<html><head><script src="/_next/static/chunks/sentry.js"></script></head>""" +
                        """<body><script src="/_next/static/chunks/reader.js"></script></body></html>""",
                )
                "/_next/static/chunks/sentry.js" -> respond(
                    content = """new TextEncoder().encode(e)""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/javascript"),
                )
                "/_next/static/chunks/reader.js" -> {
                    chunkFetches++
                    respond(
                        content = """let D=new TextEncoder;async function q(){""" +
                            """let e=D.encode("$key".slice(0,32));""" +
                            """return crypto.subtle.importKey("raw",e,{name:"AES-GCM"},!1,["decrypt"])}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/javascript"),
                    )
                }
                else -> error("Unexpected request: ${request.url}")
            }
        }

        val ch1 = source.getPageList(ChapterInfo(key = "42|demo|1", name = "Ch 1"), emptyList())
        val ch1Text = (ch1.single() as Text).text
        assertTrue(ch1Text.contains("Decrypted paragraph one"))
        assertTrue(ch1Text.contains("Decrypted paragraph two"))

        val ch2 = source.getPageList(ChapterInfo(key = "42|demo|2", name = "Ch 2"), emptyList())
        assertTrue((ch2.single() as Text).text.contains("Decrypted paragraph one"))
        assertEquals(1, chunkFetches)
    }
}
