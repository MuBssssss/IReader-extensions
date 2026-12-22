package ireader.chikari

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import ireader.core.source.Dependencies
import ireader.core.source.SourceFactory
import ireader.core.source.model.ChapterInfo
import ireader.core.source.model.Command
import ireader.core.source.model.CommandList
import ireader.core.source.model.Filter
import ireader.core.source.model.FilterList
import ireader.core.source.model.Listing
import ireader.core.source.model.MangaInfo
import ireader.core.source.model.MangasPageInfo
import ireader.core.source.model.Page
import ireader.core.source.model.Text
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import tachiyomix.annotations.Extension
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant

/** IReader source for the text-novel catalog and reader APIs on chikari.moe. */
@Extension
abstract class Chikari(deps: Dependencies) : SourceFactory(deps = deps) {

    override val lang: String get() = "en"
    override val baseUrl: String get() = SITE
    override val name: String get() = "Chikari"

    private val json = Json { ignoreUnknownKeys = true }

    private val sortValues = arrayOf(
        "popular",
        "trending",
        "top_rated",
        "updated",
        "added",
        "most_bookmarked",
    )

    override fun getFilters(): FilterList = listOf(
        Filter.Title(),
        Filter.Sort(
            "Sort By",
            arrayOf("Popular", "Trending", "Top Rated", "Recently Updated", "Recently Added", "Most Bookmarked"),
        ),
        Filter.Group(
            GENRE_FILTER_NAME,
            GENRE_OPTIONS.map { (name, _) -> Filter.Genre(name, allowsExclusion = true) },
        ),
    )

    override fun getCommands(): CommandList = listOf(
        Command.Detail.Fetch(),
        Command.Chapter.Fetch(),
        Command.Content.Fetch(),
    )

    override fun getListings(): List<Listing> = listOf(Popular(), Latest())

    class Popular : Listing("Popular")
    class Latest : Listing("Latest")

    override suspend fun getMangaList(sort: Listing?, page: Int): MangasPageInfo {
        val sortBy = if (sort?.name?.equals("Latest", ignoreCase = true) == true) {
            "updated"
        } else {
            "popular"
        }
        return loadCatalog(query = "", sort = sortBy, page = page)
    }

    override suspend fun getMangaList(filters: FilterList, page: Int): MangasPageInfo {
        val query = filters.filterIsInstance<Filter.Title>().firstOrNull()?.value?.trim().orEmpty()
        val index = filters.filterIsInstance<Filter.Sort>().firstOrNull()?.value?.index ?: 0
        return loadCatalog(
            query = query,
            sort = sortValues.getOrElse(index) { "popular" },
            page = page,
            includedGenres = selectedGenreSlugs(filters, include = true),
            excludedGenres = selectedGenreSlugs(filters, include = false),
        )
    }

    private fun selectedGenreSlugs(filters: FilterList, include: Boolean): List<String> {
        val genreGroup = filters.filterIsInstance<Filter.Group>()
            .firstOrNull { it.name == GENRE_FILTER_NAME } ?: return emptyList()
        return genreGroup.filters.filterIsInstance<Filter.Check>()
            .filter { if (include) it.value == true else it.value == false }
            .mapNotNull { selected -> GENRE_OPTIONS.firstOrNull { it.first == selected.name }?.second }
    }

    private suspend fun loadCatalog(
        query: String,
        sort: String,
        page: Int,
        includedGenres: List<String> = emptyList(),
        excludedGenres: List<String> = emptyList(),
    ): MangasPageInfo {
        val pageSize = if (query.isBlank()) LIST_PAGE_SIZE else SEARCH_PAGE_SIZE
        val offset = (page.coerceAtLeast(1) - 1) * pageSize
        val url = buildString {
            append("$SITE/api/series?type=novel&sort=").append(encode(sort))
            append("&limit=").append(pageSize)
            append("&offset=").append(offset)
            includedGenres.forEach { append("&genre=").append(encode(it)) }
            excludedGenres.forEach { append("&genre_exclude=").append(encode(it)) }
            if (query.isNotBlank()) append("&q=").append(encode(query))
        }
        val root = fetchJson(url, "novel catalog")
        val items = root["items"].asArray()
            ?: throw IllegalStateException("Chikari returned an invalid novel catalog")
        val mangas = items.mapNotNull { item ->
            val obj = item.asObject() ?: return@mapNotNull null
            val slug = obj["slug"].asString().orEmpty()
            if (slug.isBlank()) return@mapNotNull null
            MangaInfo(
                key = slug,
                title = obj["title"].asString()?.takeIf(String::isNotBlank) ?: slug,
                genres = listOfNotNull("Adult".takeIf { obj["is_nsfw"].asBoolean() == true }),
                cover = resolveUrl(obj["cover_url"].asString().orEmpty()),
            )
        }
        val total = root["total"].asLong()
        val hasNext = total?.let { offset + mangas.size < it } ?: (mangas.size >= pageSize)
        return MangasPageInfo(mangas, hasNext)
    }

    override suspend fun getMangaDetails(manga: MangaInfo, commands: List<Command<*>>): MangaInfo {
        val slug = manga.key.trim().trim('/')
        val root = fetchJson("$SITE/api/novels/${encodePath(slug)}", "novel details")
        val authors = root["authors"].asArray().orEmpty().mapNotNull { entry ->
            entry.asObject()?.get("name").asString()?.takeIf(String::isNotBlank)
        }
        val genres = root["genres"].asArray().orEmpty().mapNotNull { entry ->
            entry.asObject()?.get("name").asString()?.takeIf(String::isNotBlank)
        }
        val tags = root["tags"].asArray().orEmpty().mapNotNull { entry ->
            val obj = entry.asObject() ?: return@mapNotNull null
            if (obj["is_spoiler"].asBoolean() == true || obj["spoiler"].asBoolean() == true) {
                return@mapNotNull null
            }
            obj["name"].asString()?.takeIf(String::isNotBlank)
        }
        val allGenres = (genres + tags + listOfNotNull("Adult".takeIf { root["is_nsfw"].asBoolean() == true }))
            .distinct()
        val description = root["description"].asString().orEmpty().stripHtml()
        val rawStatus = root["status"].asString().orEmpty()
        val status = when (rawStatus.lowercase()) {
            "releasing", "ongoing", "serializing" -> MangaInfo.ONGOING
            "completed", "complete", "finished" -> MangaInfo.COMPLETED
            "hiatus", "on hiatus" -> MangaInfo.ON_HIATUS
            "dropped", "cancelled", "canceled" -> MangaInfo.CANCELLED
            else -> MangaInfo.UNKNOWN
        }
        return manga.copy(
            title = root["title"].asString()?.takeIf(String::isNotBlank) ?: manga.title,
            author = authors.joinToString(", "),
            description = description,
            genres = allGenres,
            status = status,
            cover = resolveUrl(root["cover_url"].asString().orEmpty()).ifBlank { manga.cover },
        )
    }

    override suspend fun getChapterList(manga: MangaInfo, commands: List<Command<*>>): List<ChapterInfo> {
        val slug = manga.key.trim().trim('/')
        if (slug.isBlank()) return emptyList()

        val chapters = mutableListOf<ChapterEntry>()
        var offset = 0
        var reportedTotal: Long? = null
        for (ignored in 0 until MAX_CHAPTER_PAGES) {
            val url = "$SITE/api/novels/${encodePath(slug)}/chapters?order=asc&limit=$CHAPTER_PAGE_SIZE&offset=$offset"
            val root = fetchJson(url, "chapter list")
            val items = root["items"].asArray()
                ?: throw IllegalStateException("Chikari returned an invalid chapter list")
            reportedTotal = root["total"].asLong() ?: reportedTotal
            if (items.isEmpty()) break
            items.forEach { element ->
                val obj = element.asObject() ?: return@forEach
                val rawNumber = obj["number"].asDouble() ?: return@forEach
                val number = rawNumber.toFloat()
                if (!number.isFinite() || number < 0f) return@forEach
                val numberKey = rawNumber.numberString()
                val locked = obj["is_locked"].asBoolean() == true || obj["locked"].asBoolean() == true
                val rawTitle = obj["title"].asString()?.takeIf(String::isNotBlank)
                    ?: "Chapter $numberKey"
                val title = if (locked) "🔒 $rawTitle" else rawTitle
                val created = obj["created_at"].asString().orEmpty()
                chapters.add(
                    ChapterEntry(
                        numberKey = numberKey,
                        number = number,
                        title = title,
                        dateUpload = created.toEpochMillis(),
                    ),
                )
            }
            offset += items.size
            if (items.size < CHAPTER_PAGE_SIZE) break
            if (reportedTotal != null && offset >= reportedTotal) break
        }

        return chapters
            .distinctBy { it.numberKey }
            .sortedBy { it.number }
            .map { chapter ->
                ChapterInfo(
                    key = "$slug|${chapter.numberKey}",
                    name = chapter.title,
                    number = chapter.number,
                    dateUpload = chapter.dateUpload,
                )
            }
    }

    override suspend fun getPageList(chapter: ChapterInfo, commands: List<Command<*>>): List<Page> {
        val parts = chapter.key.split('|', limit = 2)
        if (parts.size != 2) throw IllegalArgumentException("Invalid Chikari chapter key")
        val url = "$SITE/api/novels/${encodePath(parts[0])}/chapters/${encodePath(parts[1])}/read"
        val root = fetchJson(url, "chapter content")
        val isLocked = root["is_locked"].asBoolean() == true ||
            root["locked"].asBoolean() == true ||
            root["is_premium"].asBoolean() == true
        if (isLocked) {
            throw IllegalStateException(
                "This Chikari chapter is locked. Unlock it on chikari.moe to read.",
            )
        }
        val body = root["body"].asString()?.trim().orEmpty()
        if (body.isBlank()) throw IllegalStateException("Chikari returned an empty chapter")
        val paragraphs = body.split(Regex("\\r?\\n{1,}"))
            .map(String::trim)
            .filter(String::isNotEmpty)
        val pages = paragraphs.map { paragraph -> Text("<p>${paragraph.escapeHtml()}</p>") }
        return pages.ifEmpty { listOf(Text("<p>${body.escapeHtml()}</p>")) }
    }

    private suspend fun fetchJson(url: String, label: String): JsonObject {
        val response = client.get(requestBuilder(url))
        if (response.status.value !in 200..299) {
            throw IllegalStateException("Failed to load $label (HTTP ${response.status.value})")
        }
        val body = response.bodyAsText()
        if (body.length > MAX_RESPONSE_CHARS) {
            throw IllegalStateException("Chikari returned an unexpectedly large $label")
        }
        return runCatching { json.parseToJsonElement(body).asObject() }
            .getOrNull() ?: throw IllegalStateException("Chikari returned invalid $label data")
    }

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

    private data class ChapterEntry(val numberKey: String, val number: Float, val title: String, val dateUpload: Long)

    companion object {
        private const val SITE = "https://chikari.moe"
        private const val GENRE_FILTER_NAME = "Genres"
        private const val LIST_PAGE_SIZE = 60
        private const val SEARCH_PAGE_SIZE = 36
        private const val CHAPTER_PAGE_SIZE = 500
        private const val MAX_CHAPTER_PAGES = 200
        private const val MAX_RESPONSE_CHARS = 8_000_000
        private val GENRE_OPTIONS = listOf(
            "Action" to "action",
            "Adventure" to "adventure",
            "Comedy" to "comedy",
            "Drama" to "drama",
            "Ecchi" to "ecchi",
            "Fantasy" to "fantasy",
            "Gender Bender" to "gender_bender",
            "Harem" to "harem",
            "Historical" to "historical",
            "Horror" to "horror",
            "Josei" to "josei",
            "Martial Arts" to "martial_arts",
            "Mature" to "mature",
            "Mecha" to "mecha",
            "Mystery" to "mystery",
            "Psychological" to "psychological",
            "Romance" to "romance",
            "School Life" to "school_life",
            "Sci-Fi" to "sci-fi",
            "Seinen" to "seinen",
            "Shoujo" to "shoujo",
            "Shoujo Ai" to "shoujo_ai",
            "Shounen" to "shounen",
            "Shounen Ai" to "shounen_ai",
            "Slice of Life" to "slice_of_life",
            "Sports" to "sports",
            "Supernatural" to "supernatural",
            "Tragedy" to "tragedy",
            "Yaoi" to "yaoi",
            "Yuri" to "yuri",
        )

        private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name())

        private fun encodePath(value: String): String = value.split('/').joinToString("/") { encode(it) }
    }
}

private fun JsonElement?.asObject(): JsonObject? = this as? JsonObject
private fun JsonElement?.asArray(): JsonArray? = this as? JsonArray
private fun JsonElement?.asString(): String? = (this as? JsonPrimitive)?.contentOrNull
private fun JsonElement?.asLong(): Long? = (this as? JsonPrimitive)?.longOrNull
private fun JsonElement?.asDouble(): Double? = (this as? JsonPrimitive)?.doubleOrNull
private fun JsonElement?.asBoolean(): Boolean? = (this as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()
private fun String.stripHtml(): String = replace(Regex("(?is)<[^>]*>"), " ")
    .replace("&nbsp;", " ")
    .replace("&amp;", "&")
    .replace("&lt;", "<")
    .replace("&gt;", ">")
    .replace("&quot;", "\"")
    .replace("&#39;", "'")
    .replace(Regex("[ \\t]+"), " ")
    .replace(Regex("\\n{3,}"), "\n\n")
    .trim()
private fun String.escapeHtml(): String = replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")
    .replace("'", "&#39;")
private fun String.toEpochMillis(): Long = runCatching { Instant.parse(this).toEpochMilli() }.getOrDefault(0L)
private fun Double.numberString(): String = if (this % 1.0 == 0.0) toLong().toString() else toString()
