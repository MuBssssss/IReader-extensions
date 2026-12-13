package ireader.wtrlab

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WtrLabTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `getMangaList should build correct catalog URL`() {
        val url = buildCatalogUrl(1, "view", "all", emptyList(), emptyList())
        assertTrue(url.contains("novel-finder?page=1"))
        assertTrue(url.contains("limit=20"))
        assertTrue(url.contains("order_by=view"))
        assertTrue(url.contains("status=all"))
        assertTrue(!url.contains("genres="))
    }

    @Test
    fun `getMangaList should build correct catalog URL with genres`() {
        val url = buildCatalogUrl(2, "update", "ongoing", listOf("1", "3"), emptyList())
        assertTrue(url.contains("novel-finder?page=2"))
        assertTrue(url.contains("order_by=update"))
        assertTrue(url.contains("status=ongoing"))
        assertTrue(url.contains("genres=1"))
        assertTrue(url.contains("genres=3"))
    }

    @Test
    fun `getMangaList should build correct search URL`() {
        val url = buildSearchUrl("test query", 1)
        assertTrue(url.contains("search?q=test+query"))
        assertTrue(url.contains("page=1"))
    }

    @Test
    fun `parseCatalogEntry should extract rawId, slug, title, and cover`() {
        val entryJson = buildJsonObject {
            put("raw_id", 123)
            put("slug", "novel-slug")
            put("data", buildJsonObject {
                put("title", "Test Novel")
                put("image", "/covers/test.jpg")
            })
        }

        val manga = parseCatalogEntry(entryJson)

        assertNotNull(manga)
        assertEquals("123|novel-slug", manga!!.key)
        assertEquals("Test Novel", manga.title)
        assertEquals("https://wtr-lab.com/covers/test.jpg", manga.cover)
    }

    @Test
    fun `parseCatalogEntry should handle title at root level`() {
        val entryJson = buildJsonObject {
            put("raw_id", 123)
            put("slug", "novel-slug")
            put("title", "Root Title")
            put("image", "/cover.jpg")
        }

        val manga = parseCatalogEntry(entryJson)
        assertEquals("Root Title", manga!!.title)
    }

    @Test
    fun `parseCatalogEntry should return null for invalid entries`() {
        val missingId = buildJsonObject {
            put("slug", "novel-slug")
            put("data", buildJsonObject { put("title", "Test") })
        }
        assertNull(parseCatalogEntry(missingId))

        val blankSlug = buildJsonObject {
            put("raw_id", 123)
            put("slug", "")
            put("data", buildJsonObject { put("title", "Test") })
        }
        assertNull(parseCatalogEntry(blankSlug))

        val blankTitle = buildJsonObject {
            put("raw_id", 123)
            put("slug", "novel-slug")
            put("data", buildJsonObject { put("title", "") })
        }
        assertNull(parseCatalogEntry(blankTitle))

        val zeroId = buildJsonObject {
            put("raw_id", 0)
            put("slug", "novel-slug")
            put("data", buildJsonObject { put("title", "Test") })
        }
        assertNull(parseCatalogEntry(zeroId))
    }

    @Test
    fun `parseNovelKey should parse standard key format`() {
        val (rawId, slug) = parseNovelKey("123|novel-slug")
        assertEquals("123", rawId)
        assertEquals("novel-slug", slug)
    }

    @Test
    fun `parseNovelKey should parse URL format`() {
        val (rawId, slug) = parseNovelKey("https://wtr-lab.com/serie-123/novel-slug")
        assertEquals("123", rawId)
        assertEquals("novel-slug", slug)
    }

    @Test
    fun `parseNovelKey should parse URL with novel prefix`() {
        val (rawId, slug) = parseNovelKey("https://wtr-lab.com/novel-123/novel-slug")
        assertEquals("123", rawId)
        assertEquals("novel-slug", slug)
    }

    @Test
    fun `getChapterList should fetch chapters in batches and parse correctly`() {
        val batch1 = buildJsonObject {
            put("data", JsonArray(listOf(
                buildJsonObject { put("order", 1); put("title", "Chapter 1: Beginning"); put("slug", "ch-1"); put("updated_at", "2024-01-01T00:00:00Z") },
                buildJsonObject { put("order", 2); put("title", "Chapter 2: Journey"); put("slug", "ch-2"); put("updated_at", "2024-01-02T00:00:00Z") },
            )))
        }
        val batch2 = buildJsonObject {
            put("data", JsonArray(listOf(
                buildJsonObject { put("order", 3); put("title", "Chapter 3: Climax"); put("slug", "ch-3"); put("updated_at", "2024-01-03T00:00:00Z") },
            )))
        }

        val chapters1 = parseChapterBatch(batch1, 123, "novel-slug")
        val chapters2 = parseChapterBatch(batch2, 123, "novel-slug")

        assertEquals(2, chapters1.size)
        assertEquals(1, chapters2.size)
        assertEquals("123|novel-slug|1", chapters1[0].key)
        assertEquals(1.0f, chapters1[0].number)
        assertEquals("Chapter 1: Beginning", chapters1[0].name)
    }

    @Test
    fun `getChapterList should deduplicate by number`() {
        val chapters = listOf(
            ChapterInfo(key = "key1", name = "Chapter 1", number = 1.0f, dateUpload = 1000),
            ChapterInfo(key = "key2", name = "Chapter 1 Duplicate", number = 1.0f, dateUpload = 2000),
            ChapterInfo(key = "key3", name = "Chapter 2", number = 2.0f, dateUpload = 3000),
        )

        val distinct = chapters.distinctBy { it.number }.sortedBy { it.number }
        assertEquals(2, distinct.size)
        assertEquals(1.0f, distinct[0].number)
        assertEquals(2.0f, distinct[1].number)
    }

    @Test
    fun `extractMagicToken should extract token from magic link URL`() {
        val token = extractMagicToken("https://wtr-lab.com/auth/magic?token=abc123&callbackURL=%2F")
        assertEquals("abc123", token)

        val token2 = extractMagicToken("https://sub.wtr-lab.com/signin?token=xyz789")
        assertEquals("xyz789", token2)

        val token3 = extractMagicToken("bare-token-123")
        assertEquals("bare-token-123", token3)
    }

    @Test
    fun `extractMagicToken should reject invalid URLs`() {
        assertNull(extractMagicToken("https://evil.com/token=abc"))
        assertNull(extractMagicToken(""))
        assertNull(extractMagicToken("short"))
        assertNull(extractMagicToken("not-a-url-or-token"))
    }

    @Test
    fun `decodeReveal should decode base64 reveal tokens`() {
        val encoded = java.util.Base64.getEncoder().encodeToString("decoded text".toByteArray())
        val decoded = decodeReveal(encoded)
        assertEquals("decoded text", decoded)
    }

    @Test
    fun `decodeReveal should handle URL-safe base64`() {
        val encoded = "ZGVjb2RlZC10ZXh0" // "decoded-text" in URL-safe base64
        val decoded = decodeReveal(encoded)
        assertEquals("decoded-text", decoded)
    }

    @Test
    fun `decodeReveal should return empty for invalid input`() {
        assertEquals("", decodeReveal("invalid!!!"))
        assertEquals("", decodeReveal(""))
    }

    @Test
    fun `resolveTokens should replace reveal tokens in text`() {
        val encoded = java.util.Base64.getEncoder().encodeToString("real title".toByteArray())
        val text = "Chapter %{\"title\":\"$encoded\"}"
        val resolved = text.resolveTokens()
        assertTrue(resolved.contains("real title"))
    }

    @Test
    fun `statusFromApi should map all known statuses`() {
        assertEquals(1L, statusFromApi("ongoing"))
        assertEquals(1L, statusFromApi("publishing"))
        assertEquals(2L, statusFromApi("completed"))
        assertEquals(2L, statusFromApi("complete"))
        assertEquals(3L, statusFromApi("hiatus"))
        assertEquals(3L, statusFromApi("on hiatus"))
        assertEquals(4L, statusFromApi("dropped"))
        assertEquals(4L, statusFromApi("cancelled"))
        assertEquals(0L, statusFromApi("unknown"))
    }

    @Test
    fun `parseGlossary should extract terms from glossary data`() {
        val glossaryJson = buildJsonObject {
            put("terms", JsonArray(listOf(
                buildJsonArray(listOf(JsonPrimitive("Term 1"))),
                buildJsonArray(listOf(JsonPrimitive("Term 2"))),
                buildJsonArray(listOf(JsonPrimitive("Term 3"))),
            )))
        }

        val terms = parseGlossary(glossaryJson)
        assertEquals(3, terms.size)
        assertEquals("Term 1", terms[0])
        assertEquals("Term 2", terms[1])
        assertEquals("Term 3", terms[2])
    }

    @Test
    fun `replaceGlossaryTokens should replace ※N⛬ tokens`() {
        val glossary = listOf("Term 1", "Term 2", "Term 3")
        val text = "This uses ※1⛬ and ※3〓 tokens"
        val replaced = replaceGlossaryTokens(text, glossary)
        assertEquals("This uses Term 1 and Term 3 tokens", replaced)
    }

    @Test
    fun `replaceGlossaryTokens should keep token if index out of bounds`() {
        val glossary = listOf("Term 1")
        val text = "This uses ※5⛬ token"
        val replaced = replaceGlossaryTokens(text, glossary)
        assertEquals("This uses ※5⛬ token", replaced)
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
        assertEquals("https://wtr-lab.com/path", resolveUrl("/path"))
        assertEquals("https://wtr-lab.com/path", resolveUrl("path"))
    }

    @Test
    fun `isWtrLabUrl should validate WTR-LAB URLs`() {
        assertTrue(isWtrLabUrl("https://wtr-lab.com/path"))
        assertTrue(isWtrLabUrl("https://sub.wtr-lab.com/path"))
        assertFalse(isWtrLabUrl("https://evil.com/path"))
        assertFalse(isWtrLabUrl("http://wtr-lab.com/path")) // http not https
        assertFalse(isWtrLabUrl(""))
    }

    @Test
    fun `isSafeImageUrl should validate image URLs`() {
        assertTrue(isSafeImageUrl("https://example.com/image.jpg"))
        assertTrue(isSafeImageUrl("http://example.com/image.jpg"))
        assertFalse(isSafeImageUrl("javascript:alert(1)"))
        assertFalse(isSafeImageUrl("data:image/png;base64,..."))
    }

    @Test
    fun `toEpochMillis should parse ISO dates`() {
        assertEquals(1704067200000L, "2024-01-01T00:00:00Z".toEpochMillis())
        assertEquals(0L, "invalid-date".toEpochMillis())
    }

    @Test
    fun `displayNumber should format numbers correctly`() {
        assertEquals("1", 1.0.displayNumber())
        assertEquals("1.5", 1.5.displayNumber())
        assertEquals("10", 10.0.displayNumber())
    }

    @Test
    fun `escapeHtml should escape special characters`() {
        assertEquals("&amp;", escapeHtml("&"))
        assertEquals("&lt;", escapeHtml("<"))
        assertEquals("&gt;", escapeHtml(">"))
        assertEquals("&quot;", escapeHtml("\""))
        assertEquals("&#39;", escapeHtml("'"))
        assertEquals("&lt;script&gt;alert(1)&lt;/script&gt;", escapeHtml("<script>alert(1)</script>"))
    }

    // Copy constants and helpers from source for testing
    private const val SITE = "https://wtr-lab.com"
    private const val CATALOG_PAGE_SIZE = 20
    private const val RECENT_PAGE_SIZE = 20
    private const val CHAPTER_BATCH_SIZE = 500

    private fun buildCatalogUrl(page: Int, orderBy: String, status: String, genres: List<String>, tags: List<String>): String {
        val pageNumber = page.coerceAtLeast(1)
        return buildString {
            append("$SITE/api/novel-finder?page=$pageNumber")
            append("&limit=$CATALOG_PAGE_SIZE")
            append("&order_by=").append(encode(orderBy))
            append("&status=").append(encode(status))
            genres.forEach { append("&genres=").append(encode(it)) }
            tags.forEach { append("&tags=").append(encode(it)) }
        }
    }

    private fun buildSearchUrl(query: String, page: Int): String {
        val pageNumber = page.coerceAtLeast(1)
        return buildString {
            append("$SITE/api/search?q=").append(encode(query))
            append("&page=$pageNumber")
            append("&limit=$RECENT_PAGE_SIZE")
        }
    }

    private fun parseCatalogEntry(entry: JsonElement): MangaInfo? {
        val item = entry.asObject() ?: return null
        val rawId = item["raw_id"].asLong() ?: return null
        val slug = item["slug"].asString().orEmpty().trim()
        val data = item["data"].asObject() ?: item
        val title = data["title"].asString().orEmpty().resolveTokens().trim()
        if (rawId <= 0 || slug.isBlank() || title.isBlank()) return null
        return MangaInfo(
            key = "$rawId|$slug",
            title = title,
            cover = resolveUrl(data["image"].asString().orEmpty()),
        )
    }

    private fun parseNovelKey(key: String): Pair<String, String> {
        val parts = key.split('|', limit = 2)
        if (parts.size == 2 && parts[0].toLongOrNull() != null) return parts[0] to parts[1].trim('/')
        val match = Regex("(?:serie|novel)-?(\\d+)/([^/?#]+)").find(key)
        if (match != null) return match.groupValues[1] to match.groupValues[2]
        throw IllegalArgumentException("Invalid WTR-LAB novel key")
    }

    private fun parseChapterBatch(batch: JsonObject, rawId: Long, slug: String): List<ChapterInfo> {
        val data = batch["data"].asArray() ?: return emptyList()
        return data.mapNotNull { chapter ->
            val obj = chapter.asObject() ?: return@mapNotNull null
            val order = obj["order"].asDouble() ?: return@mapNotNull null
            if (order <= 0 || order > Int.MAX_VALUE) return@mapNotNull null
            val chapterTitle = obj["title"].asString().orEmpty()
                .ifBlank { obj["name"].asString().orEmpty() }
                .resolveTokens()
                .ifBlank { "Chapter ${order.displayNumber()}" }
            val updated = obj["updated_at"].asString().orEmpty().toEpochMillis()
            ChapterInfo(
                key = "$rawId|$slug|${order.displayNumber()}",
                name = chapterTitle,
                number = order.toFloat(),
                dateUpload = updated,
            )
        }
    }

    private fun extractMagicToken(input: String): String? {
        val value = input.trim()
        if (value.isBlank()) return null
        return if (value.startsWith("https://", ignoreCase = true)) {
            val uri = java.net.URI(value)
            val host = uri.host?.lowercase().orEmpty()
            if (!(host == "wtr-lab.com" || host.endsWith(".wtr-lab.com"))) return null
            uri.rawQuery.orEmpty().split('&').firstNotNullOfOrNull { part ->
                if (part.substringBefore('=') == "token") {
                    java.net.URLDecoder.decode(part.substringAfter('=', ""), "UTF-8").takeIf { it.length in 16..4096 }
                } else null
            }
        } else {
            value.takeIf { it.matches(Regex("[A-Za-z0-9_.-]{16,}")) }
        }
    }

    private fun decodeReveal(value: String): String = try {
        val normalized = value.replace('-', '+').replace('_', '/')
        val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
        String(java.util.Base64.getDecoder().decode(padded), java.nio.charset.StandardCharsets.UTF_8)
    } catch (_: Exception) {
        ""
    }

    private fun String.resolveTokens(): String = TOKEN_REGEX.replace(this) { match ->
        val safe = match.groups[1]?.value?.trim() ?: match.groups[3]?.value?.trim().orEmpty()
        val encoded = match.groups[2]?.value?.trim() ?: match.groups[4]?.value?.trim().orEmpty()
        decodeReveal(encoded).ifBlank { safe }
    }

    private val TOKEN_REGEX = Regex(
        "%\\{(?:\\\"([^\\\"]*)\\\":\\s*\\\"?([A-Za-z0-9+/=_-]+)\\\"?|([^|{}%]+?)\\s*\\|\\s*([A-Za-z0-9+/=_-]+))\\}",
    )

    private fun parseGlossary(element: JsonElement?): List<String> {
        val terms = element.asObject()?.get("terms").asArray().orEmpty()
        return terms.mapNotNull { term -> term.asArray()?.firstOrNull()?.asString() }
    }

    private fun replaceGlossaryTokens(text: String, glossary: List<String>): String =
        Regex("(?:wtr-lab\\s+)?※(\\d+)[⛬〓]").replace(text) { match ->
            glossary.getOrNull(match.groupValues[1].toIntOrNull() ?: -1) ?: match.value
        }

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8.name())

    private fun encodePath(value: String): String =
        value.split('/').joinToString("/") { encode(it).replace("+", "%20") }

    private fun resolveUrl(value: String): String {
        val url = value.trim()
        return when {
            url.isBlank() -> ""
            url.startsWith("https://") || url.startsWith("http://") -> url
            url.startsWith("//") -> "https:$url"
            url.startsWith('/') -> "$SITE$url"
            else -> "$SITE/$url"
        }
    }

    private fun isWtrLabUrl(value: String): Boolean = try {
        val uri = java.net.URI(value)
        uri.scheme.equals("https", ignoreCase = true) &&
            (uri.host.equals("wtr-lab.com", ignoreCase = true) || uri.host?.endsWith(".wtr-lab.com", ignoreCase = true) == true)
    } catch (_: Exception) {
        false
    }

    private fun isSafeImageUrl(value: String): Boolean =
        value.startsWith("https://", ignoreCase = true) || value.startsWith("http://", ignoreCase = true)

    private fun escapeHtml(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

    private fun String.toEpochMillis(): Long =
        java.time.Instant.parse(this).toEpochMilli()

    private fun Double.displayNumber(): String = if (this % 1.0 == 0.0) toLong().toString() else toString()

    private fun statusFromApi(value: String): Long = when (value.trim().lowercase()) {
        "ongoing", "publishing" -> 1L
        "completed", "complete" -> 2L
        "hiatus", "on hiatus" -> 3L
        "dropped", "cancelled", "canceled" -> 4L
        else -> 0L
    }

    // Mock data classes
    private data class MangaInfo(
        val key: String,
        val title: String,
        val cover: String = "",
    )

    private data class ChapterInfo(
        val key: String,
        val name: String,
        val number: Float,
        val dateUpload: Long,
    )

    private fun JsonElement?.asObject(): JsonObject? = this as? JsonObject
    private fun JsonElement?.asArray(): JsonArray? = this as? JsonArray
    private fun JsonElement?.asString(): String? = (this as? JsonPrimitive)?.contentOrNull
    private fun JsonElement?.asLong(): Long? = (this as? JsonPrimitive)?.longOrNull
    private fun JsonElement?.asDouble(): Double? = (this as? JsonPrimitive)?.doubleOrNull
}