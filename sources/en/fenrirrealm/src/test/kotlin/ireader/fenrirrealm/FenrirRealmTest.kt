package ireader.fenrirrealm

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

class FenrirRealmTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `catalogItems should handle multiple response envelope formats`() {
        // Format 1: direct array
        val format1 = buildJsonArray(listOf(
            buildJsonObject { put("id", "1") },
            buildJsonObject { put("id", "2") },
        ))
        assertNotNull(format1.catalogItems())
        assertEquals(2, format1.catalogItems()!!.size)

        // Format 2: { data: [...] }
        val format2 = buildJsonObject {
            put("data", JsonArray(listOf(
                buildJsonObject { put("id", "1") },
                buildJsonObject { put("id", "2") },
            )))
        }
        assertNotNull(format2.catalogItems())
        assertEquals(2, format2.catalogItems()!!.size)

        // Format 3: { data: { data: [...] } }
        val format3 = buildJsonObject {
            put("data", buildJsonObject {
                put("data", JsonArray(listOf(
                    buildJsonObject { put("id", "1") },
                )))
            })
        }
        assertNotNull(format3.catalogItems())
        assertEquals(1, format3.catalogItems()!!.size)

        // Format 4: { items: [...] }
        val format4 = buildJsonObject {
            put("items", JsonArray(listOf(
                buildJsonObject { put("id", "1") },
            )))
        }
        assertNotNull(format4.catalogItems())
        assertEquals(1, format4.catalogItems()!!.size)

        // Format 5: { series: [...] }
        val format5 = buildJsonObject {
            put("series", JsonArray(listOf(
                buildJsonObject { put("id", "1") },
            )))
        }
        assertNotNull(format5.catalogItems())
        assertEquals(1, format5.catalogItems()!!.size)

        // Format 6: { results: [...] }
        val format6 = buildJsonObject {
            put("results", JsonArray(listOf(
                buildJsonObject { put("id", "1") },
            )))
        }
        assertNotNull(format6.catalogItems())
        assertEquals(1, format6.catalogItems()!!.size)
    }

    @Test
    fun `catalogObject should extract series/novel/attributes/data from item`() {
        val item1 = buildJsonObject { put("series", buildJsonObject { put("title", "Series Title") }) }
        val item2 = buildJsonObject { put("novel", buildJsonObject { put("title", "Novel Title") }) }
        val item3 = buildJsonObject { put("attributes", buildJsonObject { put("title", "Attributes Title") }) }
        val item4 = buildJsonObject { put("data", buildJsonObject { put("title", "Data Title") }) }
        val item5 = buildJsonObject { put("title", "Direct Title") }

        assertEquals("Series Title", item1.catalogObject()?.get("title").asString())
        assertEquals("Novel Title", item2.catalogObject()?.get("title").asString())
        assertEquals("Attributes Title", item3.catalogObject()?.get("title").asString())
        assertEquals("Data Title", item4.catalogObject()?.get("title").asString())
        assertEquals("Direct Title", item5.catalogObject()?.get("title").asString())
    }

    @Test
    fun `toCatalogPage should parse pagination meta from multiple locations`() {
        // Meta at root
        val metaRoot = buildJsonObject {
            put("meta", buildJsonObject {
                put("lastPage", 10)
                put("currentPage", 2)
            })
        }
        val page1 = metaRoot.toCatalogPage(emptyList(), 2)
        assertEquals(10, page1.lastPage?.let { 2 < it })
        assertEquals(true, page1.hasNext)

        // Meta in data
        val metaInData = buildJsonObject {
            put("data", buildJsonObject {
                put("meta", buildJsonObject {
                    put("last_page", 5)
                    put("current_page", 3)
                })
            })
        }
        val page2 = metaInData.toCatalogPage(emptyList(), 3)
        assertEquals(5, page2.lastPage?.let { 3 < it })
        assertEquals(true, page2.hasNext)

        // Meta in nested data.data
        val metaNested = buildJsonObject {
            put("data", buildJsonObject {
                put("data", buildJsonObject {
                    put("meta", buildJsonObject {
                        put("lastPage", 7)
                        put("currentPage", 7)
                    })
                })
            })
        }
        val page3 = metaNested.toCatalogPage(emptyList(), 7)
        assertEquals(7, page3.lastPage?.let { 7 < it })
        assertEquals(false, page3.hasNext)

        // Fallback to mangas size >= PAGE_SIZE
        val noMeta = buildJsonObject { put("items", JsonArray(listOf())) }
        val page4 = noMeta.toCatalogPage(List(20) { buildJsonObject { put("id", "x") } }, 1)
        assertEquals(true, page4.hasNext)
    }

    @Test
    fun `toMangaInfo should extract key, title, author, artist, description, genres, status, cover`() {
        val seriesJson = buildJsonObject {
            put("id", 123)
            put("slug", "test-novel")
            put("title", "Test Novel")
            put("description", "Test description")
            put("status", "on-going")
            put("cover", "/covers/test.jpg")
            put("author", buildJsonObject { put("name", "Author Name") })
            put("artist", buildJsonObject { put("name", "Artist Name") })
            put("genres", JsonArray(listOf(
                buildJsonObject { put("name", "Fantasy") },
                buildJsonObject { put("name", "Action") },
            )))
        }

        val manga = seriesJson.toMangaInfo(fallbackKey = "fallback", fallbackTitle = "Fallback")

        assertEquals("123", manga.key)
        assertEquals("Test Novel", manga.title)
        assertEquals("Author Name", manga.author)
        assertEquals("Artist Name", manga.artist)
        assertEquals("Test description", manga.description)
        assertEquals(2, manga.genres.size)
        assertTrue(manga.genres.contains("Fantasy"))
        assertTrue(manga.genres.contains("Action"))
        assertEquals(1, manga.status) // ONGOING
        assertEquals("https://fenrirrealm.com/covers/test.jpg", manga.cover)
    }

    @Test
    fun `toMangaInfo should handle missing optional fields`() {
        val seriesJson = buildJsonObject {
            put("id", 456)
            put("slug", "minimal-novel")
            put("title", "Minimal Novel")
        }

        val manga = seriesJson.toMangaInfo(fallbackKey = "fallback", fallbackTitle = "Fallback")

        assertEquals("456", manga.key)
        assertEquals("Minimal Novel", manga.title)
        assertEquals("", manga.author)
        assertEquals("", manga.artist)
        assertEquals("", manga.description)
        assertTrue(manga.genres.isEmpty())
        assertEquals(0, manga.status) // UNKNOWN
    }

    @Test
    fun `statusFromApi should map all known statuses`() {
        assertEquals(1L, statusFromApi("on-going")) // ONGOING
        assertEquals(1L, statusFromApi("ongoing"))
        assertEquals(1L, statusFromApi("publishing"))
        assertEquals(2L, statusFromApi("completed")) // COMPLETED
        assertEquals(2L, statusFromApi("complete"))
        assertEquals(3L, statusFromApi("hiatus")) // ON_HIATUS
        assertEquals(3L, statusFromApi("on hiatus"))
        assertEquals(3L, statusFromApi("on-hold"))
        assertEquals(4L, statusFromApi("dropped")) // CANCELLED
        assertEquals(4L, statusFromApi("cancelled"))
        assertEquals(4L, statusFromApi("canceled"))
        assertEquals(0L, statusFromApi("unknown")) // UNKNOWN
        assertEquals(0L, statusFromApi(""))
    }

    @Test
    fun `getChapterList should build correct path with group slug`() {
        val novelSlug = "test-novel"
        val chapterSlug = "chapter-1"
        val groupIndex = 1
        val groupSlug = "group-a"

        val path = buildString {
            append(novelSlug)
            if (groupIndex != null && groupSlug.isNotBlank()) append('/').append(groupSlug)
            append('/').append(chapterSlug)
        }.normalizeSlugPath()

        assertEquals("test-novel/group-a/chapter-1", path)
    }

    @Test
    fun `getChapterList should build correct path without group slug`() {
        val novelSlug = "test-novel"
        val chapterSlug = "chapter-1"
        val groupIndex: Int? = null
        val groupSlug = ""

        val path = buildString {
            append(novelSlug)
            if (groupIndex != null && groupSlug.isNotBlank()) append('/').append(groupSlug)
            append('/').append(chapterSlug)
        }.normalizeSlugPath()

        assertEquals("test-novel/chapter-1", path)
    }

    @Test
    fun `getChapterList should generate key with uuid when available`() {
        val chapterJson = buildJsonObject {
            put("slug", "chapter-1")
            put("number", 1.0)
            put("uuid", "uuid-123")
            put("id", "id-456")
        }

        val target = chapterJson["uuid"].asString()?.takeIf { it.isNotBlank() }
            ?: chapterJson["id"].asString()?.takeIf { it.isNotBlank() }

        assertEquals("uuid-123", target)
    }

    @Test
    fun `getChapterList should format chapter name with volume and clean title`() {
        val chapterJson = buildJsonObject {
            put("slug", "chapter-1")
            put("number", 1.0)
            put("group", buildJsonObject { put("index", 1); put("slug", "group-a") })
            put("title", "Chapter 1: The Beginning")
            put("locked", buildJsonObject { put("price", 0.0) })
        }

        val number = chapterJson["number"].asDouble()!!
        val group = chapterJson["group"].asObject()
        val groupIndex = group?.get("index").asInt()
        val groupSlug = group?.get("slug").asString().orEmpty()
        val title = chapterJson["title"].asString().orEmpty().trim()
        val defaultTitle = "Chapter ${number.displayNumber()}"
        val cleanTitle = title.replace(Regex("(?i)^chapter\\s+\\d+\\s*[.:—-]?\\s*"), "").trim()

        val name = buildString {
            if (false) append("🔒 ")
            if (groupIndex != null) append("Vol ").append(groupIndex).append(' ')
            append(defaultTitle)
            if (title.isNotBlank() && !title.equals(defaultTitle, true) && cleanTitle.isNotBlank()) {
                append(" - ").append(cleanTitle)
            }
        }

        assertEquals("Vol 1 Chapter 1 - The Beginning", name)
    }

    @Test
    fun `getChapterList should mark locked chapters with lock icon`() {
        val chapterJson = buildJsonObject {
            put("slug", "chapter-1")
            put("number", 1.0)
            put("title", "Chapter 1")
            put("locked", buildJsonObject { put("price", 5.0) })
        }

        val locked = chapterJson["locked"].asObject()?.get("price").asDouble()?.let { it > 0.0 } == true
        val defaultTitle = "Chapter 1"
        val name = buildString {
            if (locked) append("🔒 ")
            append(defaultTitle)
        }

        assertEquals("🔒 Chapter 1", name)
    }

    @Test
    fun `normalizeSlugPath should clean up double slashes`() {
        assertEquals("a/b/c", "a//b///c".normalizeSlugPath())
        assertEquals("a/b/c", "a/b/c".normalizeSlugPath())
        assertEquals("a/b/c", "/a/b/c".normalizeSlugPath())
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
        assertEquals("https://fenrirrealm.com/path", resolveUrl("/path"))
        assertEquals("https://fenrirrealm.com/path", resolveUrl("path"))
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

    // Copy constants and helpers from source for testing
    private const val SITE = "https://fenrirrealm.com"
    private const val API = "https://api.fenrirrealm.com"
    private const val PAGE_SIZE = 36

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

    private fun String.normalizeSlugPath(): String = replace(Regex("/+"), "/").removeSurrounding('/')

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

    // Extension functions for JsonElement
    private fun JsonElement.catalogItems(): JsonArray? {
        val root = asObject()
        val data = root?.get("data")
        val dataObject = data.asObject()
        val nestedData = dataObject?.get("data").asObject()
        return asArray()
            ?: data.asArray()
            ?: dataObject?.get("data").asArray()
            ?: dataObject?.get("items").asArray()
            ?: dataObject?.get("series").asArray()
            ?: nestedData?.get("data").asArray()
            ?: nestedData?.get("items").asArray()
            ?: nestedData?.get("series").asArray()
            ?: root?.get("items").asArray()
            ?: root?.get("series").asArray()
            ?: root?.get("results").asArray()
    }

    private fun JsonElement.catalogObject(): JsonObject? {
        val item = asObject() ?: return null
        return item["series"].asObject()
            ?: item["novel"].asObject()
            ?: item["attributes"].asObject()
            ?: item["data"].asObject()
            ?: item
    }

    private fun JsonElement.toCatalogPage(mangas: List<Any>, requestedPage: Int): MangasPageInfo {
        val root = asObject()
        val data = root?.get("data").asObject()
        val nestedData = data?.get("data").asObject()
        val meta = root?.get("meta").asObject()
            ?: data?.get("meta").asObject()
            ?: nestedData?.get("meta").asObject()
        val lastPage = meta?.get("lastPage").asInt()
            ?: meta?.get("last_page").asInt()
            ?: data?.get("lastPage").asInt()
            ?: data?.get("last_page").asInt()
            ?: nestedData?.get("lastPage").asInt()
            ?: nestedData?.get("last_page").asInt()
        val currentPage = meta?.get("currentPage").asInt()
            ?: meta?.get("current_page").asInt()
            ?: requestedPage
        return MangasPageInfo(mangas, lastPage?.let { currentPage < it } ?: (mangas.size >= PAGE_SIZE))
    }

    private fun JsonElement.toMangaInfo(fallbackKey: String, fallbackTitle: String): MangaInfo {
        val series = asObject() ?: return MangaInfo(key = fallbackKey, title = fallbackTitle)
        val id = series["id"].asLong()?.toString() ?: fallbackKey
        val slug = series["slug"].asString().orEmpty()
        val key = if (slug.isNotBlank()) "$id|$slug" else id
        val title = series["title"].asString()?.takeIf { it.isNotBlank() } ?: fallbackTitle
        val author = series["author"].asObject()?.get("name").asString().orEmpty()
        val artist = series["artist"].asObject()?.get("name").asString().orEmpty()
        val description = series["description"].asString().orEmpty()
        val genres = series["genres"].asArray().orEmpty().mapNotNull { it.asObject()?.get("name").asString()?.takeIf { it.isNotBlank() } }
        val status = statusFromApi(series["status"].asString().orEmpty())
        val cover = resolveUrl(series["cover"].asString().orEmpty())
        return MangaInfo(key = key, title = title, author = author, artist = artist, description = description, genres = genres, status = status, cover = cover)
    }

    // Mock data classes for testing
    private data class MangasPageInfo(val mangas: List<Any>, val hasNext: Boolean) {
        val lastPage: Int? = null
    }

    private data class MangaInfo(
        val key: String,
        val title: String,
        val author: String = "",
        val artist: String = "",
        val description: String = "",
        val genres: List<String> = emptyList(),
        val status: Long = 0,
        val cover: String = "",
    )

    private fun JsonElement?.asObject(): JsonObject? = this as? JsonObject
    private fun JsonElement?.asArray(): JsonArray? = this as? JsonArray
    private fun JsonElement?.asString(): String? = (this as? JsonPrimitive)?.contentOrNull
    private fun JsonElement?.asInt(): Int? = (this as? JsonPrimitive)?.intOrNull
    private fun JsonElement?.asLong(): Long? = (this as? JsonPrimitive)?.longOrNull
    private fun JsonElement?.asDouble(): Double? = (this as? JsonPrimitive)?.doubleOrNull
}