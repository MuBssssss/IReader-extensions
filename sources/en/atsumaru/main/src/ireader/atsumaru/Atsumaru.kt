package ireader.atsumaru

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
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import tachiyomix.annotations.Extension
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Atsumaru's novel catalog is exposed through its public Typesense collection. Series details,
 * chapter ids, and readable paragraph text use the site's JSON API. The chapter-list endpoint
 * includes every scanlation group, so this source sorts chapters numerically ascending and drops
 * duplicate chapter numbers within each translation group while preserving other groups.
 */
@Extension
abstract class Atsumaru(deps: Dependencies) : SourceFactory(deps = deps) {

    override val lang: String get() = "en"
    override val baseUrl: String get() = SITE
    override val name: String get() = "Atsumaru"

    private val json = Json { ignoreUnknownKeys = true }

    override fun getFilters(): FilterList = listOf(
        Filter.Title(),
        // Typesense indexes contributor names in the combined `authors` field.
        Filter.Author("Author / Artist"),
        Filter.Sort(
            "Sort By",
            arrayOf("Most Viewed", "Trending", "Recently Added", "Top Rated", "Title"),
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
            SORT_VALUES[2]
        } else {
            SORT_VALUES[0]
        }
        return searchCatalog(query = "", creator = "", sortBy = sortBy, page = page)
    }

    override suspend fun getMangaList(filters: FilterList, page: Int): MangasPageInfo {
        val title = filters.filterIsInstance<Filter.Title>().firstOrNull()?.value?.trim().orEmpty()
        val creator = filters.filterIsInstance<Filter.Author>().firstOrNull()?.value?.trim().orEmpty()
        val sortIndex = filters.filterIsInstance<Filter.Sort>().firstOrNull()?.value?.index ?: 0
        return searchCatalog(
            query = title,
            creator = creator,
            sortBy = SORT_VALUES.getOrElse(sortIndex) { SORT_VALUES[0] },
            page = page,
        )
    }

    private suspend fun searchCatalog(query: String, creator: String, sortBy: String, page: Int): MangasPageInfo {
        val titleQuery = query.trim()
        val creatorQuery = creator.trim()
        val searchTerm = when {
            titleQuery.isBlank() -> creatorQuery.ifBlank { "*" }
            creatorQuery.isBlank() -> titleQuery
            else -> "$titleQuery $creatorQuery"
        }
        val queryBy = if (titleQuery.isBlank() && creatorQuery.isNotBlank()) "authors" else QUERY_BY
        val pageNumber = page.coerceAtLeast(1)
        val url = buildString {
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
        val root = fetchJson(url, "novel catalog")
        val hits = root["hits"].asArray()
            ?: throw IllegalStateException("Atsumaru returned an invalid novel catalog")
        val mangas = hits.mapNotNull { hit ->
            val doc = hit.asObject()?.get("document").asObject() ?: return@mapNotNull null
            val id = doc["id"].asString().orEmpty()
            if (id.isBlank()) return@mapNotNull null
            MangaInfo(
                key = id,
                title = doc["title"].asString()?.takeIf(String::isNotBlank)
                    ?: doc["englishTitle"].asString()?.takeIf(String::isNotBlank)
                    ?: id,
                genres = listOfNotNull("Adult".takeIf { doc["isAdult"].isTrue() }),
                cover = cdnUrl(doc["poster"].asString().orEmpty()),
            )
        }
        val found = root["found"].asInt()
        val hasNext = found?.let { it > pageNumber * PAGE_SIZE } ?: (hits.size >= PAGE_SIZE)
        return MangasPageInfo(mangas, hasNext)
    }

    override suspend fun getMangaDetails(manga: MangaInfo, commands: List<Command<*>>): MangaInfo =
        parseDetails(manga.key, fetchDetails(manga.key))

    private suspend fun fetchDetails(id: String): JsonObject =
        fetchJson("$SITE/api/manga/page?id=${encode(id)}", "novel details")

    private fun parseDetails(id: String, root: JsonObject): MangaInfo {
        val page = root["mangaPage"].asObject()
            ?: throw IllegalStateException("Atsumaru returned no novel details")
        val poster = page["poster"].asObject()
        val contributors = page["authors"].asArray().orEmpty().mapNotNull { contributor ->
            val obj = contributor.asObject()
            val name = obj?.get("name").asString() ?: contributor.asString()
            name?.takeIf(String::isNotBlank)?.let { it to obj?.get("type").asString().orEmpty() }
        }
        val authors = contributors.filterNot { (_, type) -> type.equals("Artist", ignoreCase = true) }
            .map { (name, _) -> name }
        val artists = contributors.filter { (_, type) -> type.equals("Artist", ignoreCase = true) }
            .map { (name, _) -> name }
        val genres = (page["genres"].asArray().orEmpty() + page["tags"].asArray().orEmpty())
            .mapNotNull { genre ->
                genre.asObject()?.get("name").asString()?.takeIf(String::isNotBlank)
                    ?: genre.asString()?.takeIf(String::isNotBlank)
            }
            .let { if (page["isAdult"].isTrue()) it + "Adult" else it }
            .distinct()
        return MangaInfo(
            key = id,
            title = page["title"].asString()?.takeIf(String::isNotBlank)
                ?: page["englishTitle"].asString()?.takeIf(String::isNotBlank)
                ?: id,
            author = authors.joinToString(", "),
            artist = artists.joinToString(", "),
            description = page["synopsis"].asString().orEmpty(),
            genres = genres,
            status = MangaInfo.parseStatus(page["status"].asString().orEmpty()),
            cover = cdnUrl(poster?.get("image").asString().orEmpty()),
        )
    }

    override suspend fun getChapterList(manga: MangaInfo, commands: List<Command<*>>): List<ChapterInfo> {
        val id = manga.key.trim().ifBlank { return emptyList() }
        val details = fetchDetails(id)
        val scanlators = details["mangaPage"].asObject()
            ?.get("scanlators").asArray().orEmpty()
            .mapNotNull { scanlator ->
                val obj = scanlator.asObject() ?: return@mapNotNull null
                val groupId = obj["id"].asString().orEmpty()
                if (groupId.isBlank()) null else groupId to obj["name"].asString().orEmpty()
            }
        val preferredGroupIds = scanlators.map { it.first }
        val scanlatorNames = scanlators.toMap()
        val root = fetchJson("$SITE/api/manga/allChapters?mangaId=${encode(id)}", "chapter list")
        val rawChapters = root["chapters"].asArray()
            ?: throw IllegalStateException("Atsumaru returned an invalid chapter list")

        val entries = rawChapters.mapNotNull { item ->
            val chapter = item.asObject() ?: return@mapNotNull null
            val chapterId = chapter["id"].asString().orEmpty()
            val groupId = chapter["scanlationMangaId"].asString().orEmpty()
            val title = chapter["title"].asString().orEmpty().trim()
            val number = chapter["number"].asDouble()
                ?: ChapterInfo.extractChapterNumber(title).takeIf { it >= 0f }?.toDouble()
                ?: return@mapNotNull null
            if (chapterId.isBlank()) return@mapNotNull null
            ChapterEntry(
                id = chapterId,
                groupId = groupId,
                title = title.ifBlank { "Chapter ${number.displayNumber()}" },
                number = number,
                createdAt = chapter["createdAt"].asLong() ?: 0L,
            )
        }
        if (entries.isEmpty()) return emptyList()

        val seenGroupChapters = mutableSetOf<Pair<String, Double>>()
        return entries
            .sortedWith(
                compareBy<ChapterEntry> { it.number }
                    .thenBy { entry ->
                        val rank = preferredGroupIds.indexOf(entry.groupId)
                        if (rank < 0) Int.MAX_VALUE else rank
                    }
                    .thenBy { it.groupId },
            )
            .mapNotNull { chapter ->
                if (!seenGroupChapters.add(chapter.groupId to chapter.number)) return@mapNotNull null
                ChapterInfo(
                    key = "$id|${chapter.id}",
                    name = chapter.title,
                    number = chapter.number.toFloat(),
                    dateUpload = chapter.createdAt,
                    scanlator = scanlatorNames[chapter.groupId].orEmpty(),
                )
            }
    }

    override suspend fun getPageList(chapter: ChapterInfo, commands: List<Command<*>>): List<Page> {
        val parts = chapter.key.split('|', limit = 2)
        if (parts.size != 2) throw IllegalArgumentException("Invalid Atsumaru chapter key")
        val root = fetchJson(
            "$SITE/api/read/novelChapter?mangaId=${encode(parts[0])}&chapterId=${encode(parts[1])}",
            "chapter content",
        )
        val paragraphs = root["readNovelChapter"].asObject()
            ?.get("paragraphs").asArray()
            ?: throw IllegalStateException("Atsumaru returned no chapter text")
        val pages = paragraphs.mapNotNull { element ->
            element.asString()?.trim()?.takeIf(String::isNotEmpty)?.let { Text("<p>${it.escapeHtml()}</p>") }
        }
        if (pages.isEmpty()) throw IllegalStateException("Atsumaru returned an empty chapter")
        return pages
    }

    private suspend fun fetchJson(url: String, label: String): JsonObject {
        val response = client.get(requestBuilder(url))
        if (response.status.value !in 200..299) {
            throw IllegalStateException("Failed to load $label (HTTP ${response.status.value})")
        }
        val body = response.bodyAsText()
        if (body.length > MAX_RESPONSE_CHARS) {
            throw IllegalStateException("Atsumaru returned an unexpectedly large $label")
        }
        return runCatching { json.parseToJsonElement(body).asObject() }
            .getOrNull() ?: throw IllegalStateException("Atsumaru returned invalid $label data")
    }

    private data class ChapterEntry(
        val id: String,
        val groupId: String,
        val title: String,
        val number: Double,
        val createdAt: Long,
    )

    companion object {
        private const val SITE = "https://atsu.moe"
        private const val CDN = "https://cdn.atsu.moe"
        private const val PAGE_SIZE = 24
        private const val MAX_RESPONSE_CHARS = 8_000_000
        private const val QUERY_BY = "title,englishTitle,otherNames,authors,acronyms"
        private val SORT_VALUES = arrayOf(
            "views:desc",
            "trending:desc",
            "dateAdded:desc",
            "mbRating:desc",
            "title:asc",
        )

        private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name())

        private fun cdnUrl(path: String): String {
            val value = path.trim()
            if (value.isBlank()) return ""
            if (value.startsWith("http://") || value.startsWith("https://")) return value
            return CDN + if (value.startsWith('/')) value else "/$value"
        }
    }
}

private fun JsonElement?.asObject(): JsonObject? = this as? JsonObject
private fun JsonElement?.asArray(): JsonArray? = this as? JsonArray
private fun JsonElement?.asString(): String? = (this as? JsonPrimitive)?.contentOrNull
private fun JsonElement?.asInt(): Int? = (this as? JsonPrimitive)?.intOrNull
private fun JsonElement?.asLong(): Long? = (this as? JsonPrimitive)?.longOrNull
private fun JsonElement?.asDouble(): Double? = (this as? JsonPrimitive)?.doubleOrNull
private fun JsonElement?.isTrue(): Boolean =
    (this as? JsonPrimitive)?.contentOrNull?.equals("true", ignoreCase = true) == true
private fun String.escapeHtml(): String = replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")
    .replace("'", "&#39;")
private fun Double.displayNumber(): String = if (this % 1.0 == 0.0) toLong().toString() else toString()
