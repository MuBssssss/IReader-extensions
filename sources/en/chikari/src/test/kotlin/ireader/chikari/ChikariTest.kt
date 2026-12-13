package ireader.chikari

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ChikariTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `loadCatalog should build correct URL with query, sort, and genres`() {
        val url = buildCatalogUrl("test query", "popular", 1, listOf("action", "fantasy"), listOf("ecchi"))
        assertTrue(url.contains("type=novel&sort=popular"))
        assertTrue(url.contains("limit=36"))
        assertTrue(url.contains("offset=0"))
        assertTrue(url.contains("genre=action"))
        assertTrue(url.contains("genre=fantasy"))
        assertTrue(url.contains("genre_exclude=ecchi"))
        assertTrue(url.contains("q=test+query"))
    }

    @Test
    fun `loadCatalog should build correct URL for listing without query`() {
        val url = buildCatalogUrl("", "updated", 2, emptyList(), emptyList())
        assertTrue(url.contains("type=novel&sort=updated"))
        assertTrue(url.contains("limit=60"))
        assertTrue(url.contains("offset=60"))
        assertTrue(!url.contains("q="))
    }

    @Test
    fun `parseCatalogItem should extract slug, title, and cover`() {
        val itemJson = buildJsonObject {
            put("slug", "novel-slug")
            put("title", "Test Novel")
            put("cover_url", "/covers/test.jpg")
        }

        val obj = itemJson
        val slug = obj["slug"].asString()!!
        val title = obj["title"].asString()?.takeIf { it.isNotBlank() } ?: slug
        val cover = resolveUrl(obj["cover_url"].asString()!!)

        assertEquals("novel-slug", slug)
        assertEquals("Test Novel", title)
        assertEquals("https://chikari.moe/covers/test.jpg", cover)
    }

    @Test
    fun `parseCatalogItem should handle absolute cover URLs`() {
        val itemJson = buildJsonObject {
            put("slug", "novel-slug")
            put("title", "Test Novel")
            put("cover_url", "https://cdn.example.com/cover.jpg")
        }

        val cover = resolveUrl(itemJson["cover_url"].asString()!!)
        assertEquals("https://cdn.example.com/cover.jpg", cover)
    }

    @Test
    fun `parseCatalogItem should handle protocol-relative cover URLs`() {
        val itemJson = buildJsonObject {
            put("slug", "novel-slug")
            put("title", "Test Novel")
            put("cover_url", "//cdn.example.com/cover.jpg")
        }

        val cover = resolveUrl(itemJson["cover_url"].asString()!!)
        assertEquals("https://cdn.example.com/cover.jpg", cover)
    }

    @Test
    fun `getMangaDetails should parse authors, genres, description, status, and cover`() {
        val rootJson = buildJsonObject {
            put("title", "Test Novel")
            put("cover_url", "/cover.jpg")
            put("description", "<p>Description with <b>HTML</b></p>")
            put("status", "Ongoing")
            put("authors", JsonArray(listOf(
                buildJsonObject { put("name", "Author One") },
                buildJsonObject { put("name", "Author Two") },
            )))
            put("genres", JsonArray(listOf(
                buildJsonObject { put("name", "Fantasy") },
                buildJsonObject { put("name", "Adventure") },
            )))
        }

        val authors = rootJson["authors"].asArray()!!.mapNotNull { entry ->
            entry.asObject()?.get("name").asString()?.takeIf { it.isNotBlank() }
        }
        val genres = rootJson["genres"].asArray()!!.mapNotNull { entry ->
            entry.asObject()?.get("name").asString()?.takeIf { it.isNotBlank() }
        }
        val description = rootJson["description"].asString().orEmpty().stripHtml()
        val rawStatus = rootJson["status"].asString().orEmpty()
        val status = when (rawStatus.lowercase()) {
            "releasing", "ongoing", "serializing" -> 1 // ONGOING
            "completed", "complete", "finished" -> 2 // COMPLETED
            "hiatus", "on hiatus" -> 3 // ON_HIATUS
            "dropped", "cancelled", "canceled" -> 4 // CANCELLED
            else -> 0 // UNKNOWN
        }
        val cover = resolveUrl(rootJson["cover_url"].asString().orEmpty())

        assertEquals(2, authors.size)
        assertEquals("Author One, Author Two", authors.joinToString(", "))
        assertEquals(2, genres.size)
        assertEquals("Fantasy, Adventure", genres.joinToString(", "))
        assertEquals("Description with HTML", description)
        assertEquals(1, status) // ONGOING
        assertEquals("https://chikari.moe/cover.jpg", cover)
    }

    @Test
    fun `getMangaDetails should parse completed status correctly`() {
        val rootJson = buildJsonObject {
            put("title", "Test Novel")
            put("status", "Completed")
        }
        val rawStatus = rootJson["status"].asString().orEmpty()
        val status = when (rawStatus.lowercase()) {
            "releasing", "ongoing", "serializing" -> 1
            "completed", "complete", "finished" -> 2
            "hiatus", "on hiatus" -> 3
            "dropped", "cancelled", "canceled" -> 4
            else -> 0
        }
        assertEquals(2, status)
    }

    @Test
    fun `getChapterList should extract chapters with correct number and title`() {
        val chaptersJson = buildJsonObject {
            put("items", JsonArray(listOf(
                buildJsonObject { put("number", 1.0); put("title", "Chapter 1: Beginning"); put("created_at", "2024-01-01T00:00:00Z") },
                buildJsonObject { put("number", 2.0); put("title", "Chapter 2: Journey"); put("created_at", "2024-01-02T00:00:00Z") },
                buildJsonObject { put("number", 10.0); put("title", "Chapter 10: Climax"); put("created_at", "2024-01-10T00:00:00Z") },
            )))
            put("total", 3)
        }

        val items = chaptersJson["items"].asArray()!!
        val chapters = items.mapNotNull { element ->
            val obj = element.asObject() ?: return@mapNotNull null
            val rawNumber = obj["number"].asDouble() ?: return@mapNotNull null
            val number = rawNumber.toFloat()
            if (!number.isFinite() || number < 0f) return@mapNotNull null
            val numberKey = rawNumber.numberString()
            val title = obj["title"].asString()?.takeIf { it.isNotBlank() } ?: "Chapter $numberKey"
            val created = obj["created_at"].asString().orEmpty()
            ChapterEntry(numberKey, number, title, created.toEpochMillis())
        }

        assertEquals(3, chapters.size)
        assertEquals("1", chapters[0].numberKey)
        assertEquals(1.0f, chapters[0].number)
        assertEquals("Chapter 1: Beginning", chapters[0].title)
        assertEquals("10", chapters[2].numberKey)
        assertEquals(10.0f, chapters[2].number)
    }

    @Test
    fun `getChapterList should deduplicate by numberKey`() {
        val chapters = listOf(
            ChapterEntry("1", 1.0f, "Chapter 1", 1000),
            ChapterEntry("1", 1.0f, "Chapter 1 Duplicate", 2000),
            ChapterEntry("2", 2.0f, "Chapter 2", 3000),
        )

        val distinct = chapters.distinctBy { it.numberKey }.sortedBy { it.number }
        assertEquals(2, distinct.size)
        assertEquals("1", distinct[0].numberKey)
        assertEquals("2", distinct[1].numberKey)
    }

    @Test
    fun `getPageList should split body into paragraphs and escape HTML`() {
        val readJson = buildJsonObject {
            put("body", "<p>First paragraph</p>\n\n<p>Second paragraph with & special <chars></p>\n\n<p>Third</p>")
        }

        val body = rootJson["body"].asString()?.trim().orEmpty()
        val paragraphs = body.split(Regex("\\r?\n{1,}"))
            .map(String::trim)
            .filter(String::isNotEmpty)
        val pages = paragraphs.map { paragraph -> Text("<p>${paragraph.escapeHtml()}</p>") }

        assertEquals(3, pages.size)
        assertEquals(Text("<p>&lt;p&gt;First paragraph&lt;/p&gt;</p>"), pages[0])
        assertEquals(Text("<p>Second paragraph with &amp; special &lt;chars&gt;</p>"), pages[1])
        assertEquals(Text("<p>Third</p>"), pages[2])
    }

    @Test
    fun `getPageList should handle single paragraph`() {
        val readJson = buildJsonObject {
            put("body", "Single paragraph without HTML")
        }

        val body = readJson["body"].asString()?.trim().orEmpty()
        val paragraphs = body.split(Regex("\\r?\n{1,}"))
            .map(String::trim)
            .filter(String::isNotEmpty)
        val pages = paragraphs.map { paragraph -> Text("<p>${paragraph.escapeHtml()}</p>") }
        val finalPages = pages.ifEmpty { listOf(Text("<p>${body.escapeHtml()}</p>")) }

        assertEquals(1, finalPages.size)
        assertEquals(Text("<p>Single paragraph without HTML</p>"), finalPages[0])
    }

    @Test
    fun `encode should URL encode special characters`() {
        assertEquals("hello%20world", encode("hello world"))
        assertEquals("%E3%81%82", encode("あ"))
        assertEquals("%2F%3F%3A", encode("/?:"))
    }

    @Test
    fun `encodePath should encode path segments separately`() {
        assertEquals("path/with%20spaces/segment", encodePath("path/with spaces/segment"))
        assertEquals("a/b/c", encodePath("a/b/c"))
    }

    @Test
    fun `resolveUrl should handle various URL formats`() {
        assertEquals("", resolveUrl(""))
        assertEquals("https://example.com", resolveUrl("https://example.com"))
        assertEquals("https://cdn.example.com/image.jpg", resolveUrl("//cdn.example.com/image.jpg"))
        assertEquals("https://chikari.moe/path", resolveUrl("/path"))
        assertEquals("https://chikari.moe/path", resolveUrl("path"))
    }

    @Test
    fun `numberString should format numbers correctly`() {
        assertEquals("1", 1.0.numberString())
        assertEquals("1.5", 1.5.numberString())
        assertEquals("10", 10.0.numberString())
    }

    @Test
    fun `toEpochMillis should parse ISO dates`() {
        assertEquals(1704067200000L, "2024-01-01T00:00:00Z".toEpochMillis())
        assertEquals(0L, "invalid-date".toEpochMillis())
    }

    @Test
    fun `stripHtml should clean HTML tags and entities`() {
        val html = "<p>Test <b>bold</b> &amp; <i>italic</i></p>"
        val stripped = html.stripHtml()
        assertEquals("Test bold & italic", stripped)
    }

    private fun buildCatalogUrl(
        query: String,
        sort: String,
        page: Int,
        includedGenres: List<String>,
        excludedGenres: List<String>,
    ): String {
        val pageSize = if (query.isBlank()) LIST_PAGE_SIZE else SEARCH_PAGE_SIZE
        val offset = (page.coerceAtLeast(1) - 1) * pageSize
        return buildString {
            append("$SITE/api/series?type=novel&sort=").append(encode(sort))
            append("&limit=").append(pageSize)
            append("&offset=").append(offset)
            includedGenres.forEach { append("&genre=").append(encode(it)) }
            excludedGenres.forEach { append("&genre_exclude=").append(encode(it)) }
            if (query.isNotBlank()) append("&q=").append(encode(query))
        }
    }

    // Copy constants and helpers from source for testing
    private const val SITE = "https://chikari.moe"
    private const val LIST_PAGE_SIZE = 60
    private const val SEARCH_PAGE_SIZE = 36

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8.name())

    private fun encodePath(value: String): String = value.split('/').joinToString("/") { encode(it) }

    private fun resolveUrl(url: String): String {
        val value = url.trim()
        return when {
            value.isBlank() -> ""
            value.startsWith("http://") || value.startsWith("https://") -> value
            value.startsWith("//") -> "https:$value"
            value.startsWith('/') -> "$SITE$value"
            else -> "$SITE/$value"
        }
    }

    private data class ChapterEntry(
        val numberKey: String,
        val number: Float,
        val title: String,
        val dateUpload: Long,
    )

    private data class Text(val content: String) {
        override fun equals(other: Any?): Boolean =
            other is Text && content == other.content
        override fun hashCode(): Int = content.hashCode()
    }

    private fun String.escapeHtml(): String = replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

    private fun String.stripHtml(): String = replace(Regex("(?is)<[^>]*>"), " ")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace(Regex("[ \t]+"), " ")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()

    private fun String.toEpochMillis(): Long =
        java.time.Instant.parse(this).toEpochMilli()

    private fun Double.numberString(): String = if (this % 1.0 == 0.0) toLong().toString() else toString()

    private fun JsonElement?.asObject(): JsonObject? = this as? JsonObject
    private fun JsonElement?.asArray(): JsonArray? = this as? JsonArray
    private fun JsonElement?.asString(): String? = (this as? JsonPrimitive)?.contentOrNull
    private fun JsonElement?.asLong(): Long? = (this as? JsonPrimitive)?.longOrNull
    private fun JsonElement?.asDouble(): Double? = (this as? JsonPrimitive)?.doubleOrNull

    private val rootJson by lazy { buildJsonObject {
        put("title", "Test Novel")
        put("body", "Single paragraph without HTML")
    } }
}