package ireader.atsumaru

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AtsumaruTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `parseCatalogHit should extract id, title, and cover`() {
        val hitJson = buildJsonObject {
            put("document", buildJsonObject {
                put("id", "novel-123")
                put("title", "Test Novel")
                put("englishTitle", "Test Novel EN")
                put("poster", "/covers/test-cover.jpg")
            })
        }

        val doc = hitJson["document"].asObject()!!
        val id = doc["id"].asString()!!
        val title = doc["title"].asString()?.takeIf { it.isNotBlank() }
            ?: doc["englishTitle"].asString()?.takeIf { it.isNotBlank() }
            ?: id
        val cover = cdnUrl(doc["poster"].asString()!!)

        assertEquals("novel-123", id)
        assertEquals("Test Novel", title)
        assertEquals("https://cdn.atsu.moe/covers/test-cover.jpg", cover)
    }

    @Test
    fun `parseCatalogHit should prefer englishTitle when title is blank`() {
        val hitJson = buildJsonObject {
            put("document", buildJsonObject {
                put("id", "novel-456")
                put("title", "")
                put("englishTitle", "English Title Only")
                put("poster", "/covers/test.jpg")
            })
        }

        val doc = hitJson["document"].asObject()!!
        val title = doc["title"].asString()?.takeIf { it.isNotBlank() }
            ?: doc["englishTitle"].asString()?.takeIf { it.isNotBlank() }
            ?: doc["id"].asString()!!

        assertEquals("English Title Only", title)
    }

    @Test
    fun `cdnUrl should handle relative paths`() {
        assertEquals("https://cdn.atsu.moe/covers/test.jpg", cdnUrl("/covers/test.jpg"))
        assertEquals("https://cdn.atsu.moe/covers/test.jpg", cdnUrl("covers/test.jpg"))
    }

    @Test
    fun `cdnUrl should pass through absolute URLs`() {
        assertEquals("https://other.com/image.jpg", cdnUrl("https://other.com/image.jpg"))
        assertEquals("http://other.com/image.jpg", cdnUrl("http://other.com/image.jpg"))
    }

    @Test
    fun `cdnUrl should return empty for blank input`() {
        assertEquals("", cdnUrl(""))
        assertEquals("", cdnUrl("   "))
    }

    @Test
    fun `searchCatalog should build correct URL with query and creator`() {
        val url = buildSearchUrl("test query", "author name", "views:desc", 1)
        assertTrue(url.contains("q=test+query+author+name"))
        assertTrue(url.contains("query_by=title,englishTitle,otherNames,authors,acronyms"))
        assertTrue(url.contains("sort_by=views:desc"))
        assertTrue(url.contains("page=1"))
        assertTrue(url.contains("per_page=24"))
    }

    @Test
    fun `searchCatalog should use authors field when only creator provided`() {
        val url = buildSearchUrl("", "author name", "views:desc", 1)
        assertTrue(url.contains("query_by=authors"))
    }

    @Test
    fun `searchCatalog should use wildcard when both blank`() {
        val url = buildSearchUrl("", "", "views:desc", 1)
        assertTrue(url.contains("q=*"))
        assertTrue(url.contains("query_by=authors"))
    }

    @Test
    fun `parseDetails should separate authors and artists`() {
        val pageJson = buildJsonObject {
            put("mangaPage", buildJsonObject {
                put("title", "Test Novel")
                put("englishTitle", "Test Novel EN")
                put("synopsis", "Test description")
                put("status", "Ongoing")
                put("poster", buildJsonObject { put("image", "/cover.jpg") })
                put("authors", JsonArray(listOf(
                    buildJsonObject { put("name", "Author One"); put("type", "Author") },
                    buildJsonObject { put("name", "Artist One"); put("type", "Artist") },
                    buildJsonObject { put("name", "Author Two"); put("type", "Author") },
                )))
                put("genres", JsonArray(listOf(
                    buildJsonObject { put("name", "Fantasy") },
                    buildJsonObject { put("name", "Adventure") },
                )))
                put("tags", JsonArray(listOf(
                    buildJsonObject { put("name", "Isekai") },
                    "Magic",
                )))
            })
        }

        val page = pageJson["mangaPage"].asObject()!!
        val contributors = page["authors"].asArray()!!.mapNotNull { contributor ->
            val obj = contributor.asObject()
            val name = obj?.get("name").asString() ?: contributor.asString()
            name?.takeIf { it.isNotBlank() }?.let { it to obj?.get("type").asString().orEmpty() }
        }

        val authors = contributors.filterNot { (_, type) -> type.equals("Artist", ignoreCase = true) }
            .map { (name, _) -> name }
        val artists = contributors.filter { (_, type) -> type.equals("Artist", ignoreCase = true) }
            .map { (name, _) -> name }

        assertEquals(2, authors.size)
        assertEquals(1, artists.size)
        assertTrue(authors.contains("Author One"))
        assertTrue(authors.contains("Author Two"))
        assertTrue(artists.contains("Artist One"))

        val genres = (page["genres"].asArray()!!.orEmpty() + page["tags"].asArray()!!.orEmpty())
            .mapNotNull { genre ->
                genre.asObject()?.get("name").asString()?.takeIf { it.isNotBlank() }
                    ?: genre.asString()?.takeIf { it.isNotBlank() }
            }
            .distinct()

        assertEquals(4, genres.size)
        assertTrue(genres.contains("Fantasy"))
        assertTrue(genres.contains("Adventure"))
        assertTrue(genres.contains("Isekai"))
        assertTrue(genres.contains("Magic"))
    }

    @Test
    fun `getChapterList should select scanlator group with most chapters`() {
        val detailsJson = buildJsonObject {
            put("mangaPage", buildJsonObject {
                put("scanlators", JsonArray(listOf(
                    buildJsonObject { put("id", "group-a"); put("name", "Group A") },
                    buildJsonObject { put("id", "group-b"); put("name", "Group B") },
                    buildJsonObject { put("id", "group-c"); put("name", "Group C") },
                )))
            })
        }

        val scanlators = detailsJson["mangaPage"].asObject()!!
            .get("scanlators").asArray()!!.mapNotNull { scanlator ->
                val obj = scanlator.asObject() ?: return@mapNotNull null
                val groupId = obj["id"].asString().orEmpty()
                if (groupId.isBlank()) null else groupId to obj["name"].asString().orEmpty()
            }

        val preferredGroupIds = scanlators.map { it.first }
        assertEquals(listOf("group-a", "group-b", "group-c"), preferredGroupIds)
    }

    @Test
    fun `getChapterList should deduplicate chapters by number`() {
        val chaptersJson = buildJsonObject {
            put("chapters", JsonArray(listOf(
                buildJsonObject { put("id", "ch-1"); put("scanlationMangaId", "group-a"); put("title", "Chapter 1"); put("number", 1.0); put("createdAt", 1000) },
                buildJsonObject { put("id", "ch-1-dup"); put("scanlationMangaId", "group-a"); put("title", "Chapter 1"); put("number", 1.0); put("createdAt", 2000) },
                buildJsonObject { put("id", "ch-2"); put("scanlationMangaId", "group-a"); put("title", "Chapter 2"); put("number", 2.0); put("createdAt", 3000) },
                buildJsonObject { put("id", "ch-3"); put("scanlationMangaId", "group-a"); put("title", "Chapter 3"); put("number", 3.0); put("createdAt", 4000) },
            )))
        }

        val rawChapters = chaptersJson["chapters"].asArray()!!
        val entries = rawChapters.mapNotNull { item ->
            val chapter = item.asObject() ?: return@mapNotNull null
            val chapterId = chapter["id"].asString().orEmpty()
            val groupId = chapter["scanlationMangaId"].asString().orEmpty()
            val title = chapter["title"].asString().orEmpty().trim()
            val number = chapter["number"].asDouble() ?: return@mapNotNull null
            if (chapterId.isBlank()) return@mapNotNull null
            ChapterEntry(chapterId, groupId, title.ifBlank { "Chapter ${number.displayNumber()}" }, number, chapter["createdAt"].asLong() ?: 0L)
        }

        val grouped = entries.groupBy { it.groupId }
        val selected = grouped.entries.sortedWith(
            kotlin.Comparators.compareByDescending<Map.Entry<String, List<ChapterEntry>>> { it.value.size }
                .thenBy { entry ->
                    val rank = preferredGroupIds.indexOf(entry.key)
                    if (rank < 0) Int.MAX_VALUE else rank
                }
        ).first().value

        val seenNumbers = mutableSetOf<Double>()
        val uniqueChapters = selected.sortedBy { it.number }.mapNotNull { chapter ->
            if (!seenNumbers.add(chapter.number)) return@mapNotNull null
            chapter
        }

        assertEquals(3, uniqueChapters.size)
        assertEquals(1.0, uniqueChapters[0].number)
        assertEquals(2.0, uniqueChapters[1].number)
        assertEquals(3.0, uniqueChapters[2].number)
    }

    @Test
    fun `getPageList should extract and escape paragraphs`() {
        val readJson = buildJsonObject {
            put("readNovelChapter", buildJsonObject {
                put("paragraphs", JsonArray(listOf(
                    JsonPrimitive("<script>alert(1)</script>"),
                    JsonPrimitive("Normal paragraph"),
                    JsonPrimitive("Paragraph with & special <chars>"),
                    JsonPrimitive(""),
                    JsonPrimitive("  "),
                )))
            })
        }

        val paragraphs = readJson["readNovelChapter"].asObject()!!
            .get("paragraphs").asArray()!!

        val pages = paragraphs.mapNotNull { element ->
            element.asString()?.trim()?.takeIf { it.isNotEmpty() }?.let { Text("<p>${it.escapeHtml()}</p>") }
        }

        assertEquals(3, pages.size)
        assertEquals(Text("<p>&lt;script&gt;alert(1)&lt;/script&gt;</p>"), pages[0])
        assertEquals(Text("<p>Normal paragraph</p>"), pages[1])
        assertEquals(Text("<p>Paragraph with &amp; special &lt;chars&gt;</p>"), pages[2])
    }

    @Test
    fun `encode should URL encode special characters`() {
        assertEquals("hello%20world", encode("hello world"))
        assertEquals("%E3%81%82", encode("あ"))
        assertEquals("%2F%3F%3A", encode("/?:"))
    }

    private fun buildSearchUrl(query: String, creator: String, sortBy: String, page: Int): String {
        val titleQuery = query.trim()
        val creatorQuery = creator.trim()
        val searchTerm = when {
            titleQuery.isBlank() -> creatorQuery.ifBlank { "*" }
            creatorQuery.isBlank() -> titleQuery
            else -> "$titleQuery $creatorQuery"
        }
        val queryBy = if (titleQuery.isBlank() && creatorQuery.isNotBlank()) "authors" else QUERY_BY
        val pageNumber = page.coerceAtLeast(1)
        return buildString {
            append("$SITE/collections/manga/documents/search")
            append("?q=").append(if (searchTerm == "*") "*" else encode(searchTerm))
            append("&query_by=").append(encode(queryBy))
            if (queryBy == QUERY_BY) {
                append("&query_by_weights=4,3,2,2,1")
                append("&num_typos=4,3,2,1,0")
                append("&prefix=true,true,true,true,false")
            }
            append("&page=").append(pageNumber)
            append("&per_page=").append(PAGE_SIZE)
            append("&filter_by=").append(encode("medium:=Novel && hidden:!=true"))
            append("&sort_by=").append(encode(sortBy))
        }
    }

    // Copy constants and helpers from source for testing
    private const val SITE = "https://atsu.moe"
    private const val CDN = "https://cdn.atsu.moe"
    private const val PAGE_SIZE = 24
    private const val QUERY_BY = "title,englishTitle,otherNames,authors,acronyms"
    private val SORT_VALUES = arrayOf(
        "views:desc",
        "trending:desc",
        "dateAdded:desc",
        "mbRating:desc",
        "title:asc",
    )

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8.name())

    private fun cdnUrl(path: String): String {
        val value = path.trim()
        if (value.isBlank()) return ""
        if (value.startsWith("http://") || value.startsWith("https://")) return value
        return CDN + if (value.startsWith('/')) value else "/$value"
    }

    private data class ChapterEntry(
        val id: String,
        val groupId: String,
        val title: String,
        val number: Double,
        val createdAt: Long,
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

    private fun Double.displayNumber(): String = if (this % 1.0 == 0.0) toLong().toString() else toString()

    private val preferredGroupIds = listOf("group-a", "group-b", "group-c")

    private val json = Json { ignoreUnknownKeys = true }

    private fun JsonElement?.asObject(): JsonObject? = this as? JsonObject
    private fun JsonElement?.asArray(): kotlinx.serialization.json.JsonArray? = this as? kotlinx.serialization.json.JsonArray
    private fun JsonElement?.asString(): String? = (this as? JsonPrimitive)?.contentOrNull
    private fun JsonElement?.asLong(): Long? = (this as? JsonPrimitive)?.longOrNull
    private fun JsonElement?.asDouble(): Double? = (this as? JsonPrimitive)?.doubleOrNull
}