package ireader.wetriedtls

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
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import tachiyomix.annotations.Extension
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant

/** IReader source for We Tried TLS novels, metadata, free/paid chapter lists, and Next.js chapter text. */
@Extension
abstract class WeTriedTls(deps: Dependencies) : SourceFactory(deps = deps) {

    override val lang: String get() = "en"
    override val baseUrl: String get() = SITE
    override val name: String get() = "We Tried TLS"

    private val json = Json { ignoreUnknownKeys = true }

    override fun getFilters(): FilterList = listOf(
        Filter.Title(),
        Filter.Select("Status", arrayOf("All", "Ongoing", "Completed", "Dropped", "Canceled")),
    )

    override fun getCommands(): CommandList = listOf(
        Command.Detail.Fetch(),
        Command.Chapter.Fetch(),
        Command.Content.Fetch(),
    )

    override fun getListings(): List<Listing> = listOf(Catalog())

    class Catalog : Listing("Catalog")

    override suspend fun getMangaList(sort: Listing?, page: Int): MangasPageInfo =
        loadCatalog(query = "", status = "", page = page)

    override suspend fun getMangaList(filters: FilterList, page: Int): MangasPageInfo {
        val query = filters.filterIsInstance<Filter.Title>().firstOrNull()?.value?.trim().orEmpty()
        val statusIndex = filters.filterIsInstance<Filter.Select>().firstOrNull()?.value ?: 0
        val status = STATUS_VALUES.getOrElse(statusIndex) { "" }
        return loadCatalog(query = query, status = status, page = page)
    }

    private suspend fun loadCatalog(query: String, status: String, page: Int): MangasPageInfo {
        val pageNumber = page.coerceAtLeast(1)
        val url = buildString {
            append("$API/query?query_string=").append(encode(query))
            append("&page=").append(pageNumber)
            if (status.isNotBlank()) append("&status=").append(encode(status))
        }
        val root = fetchJson(url, "novel catalog")
        val data = root["data"].asArray()
            ?: throw IllegalStateException("We Tried TLS returned an invalid catalog")
        val items = data.mapNotNull { entry ->
            val item = entry.asObject() ?: return@mapNotNull null
            val type = item["series_type"].asString()
            if (!type.isNullOrBlank() && !type.equals("Novel", ignoreCase = true)) return@mapNotNull null
            val slug = item["series_slug"].asString().orEmpty().trim()
            val title = item["title"].asString().orEmpty().decodeEntities().trim()
            if (slug.isBlank() || title.isBlank()) return@mapNotNull null
            MangaInfo(
                key = slug,
                title = title,
                cover = resolveUrl(item["thumbnail"].asString().orEmpty()),
            )
        }
        val lastPage = root["meta"].asObject()?.get("last_page").asInt()
        return MangasPageInfo(items, lastPage?.let { pageNumber < it } ?: (data.size >= DEFAULT_PAGE_SIZE))
    }

    override suspend fun getMangaDetails(manga: MangaInfo, commands: List<Command<*>>): MangaInfo {
        val slug = manga.key.trim().trim('/')
        val root = fetchJson("$API/series/${encodePath(slug)}", "novel details")
        val id = root["id"].asInt() ?: throw IllegalStateException("We Tried TLS returned no series id")
        val genres = root["tags"].asArray().orEmpty().mapNotNull { tag ->
            tag.asObject()?.get("name").asString()?.decodeEntities()?.takeIf(String::isNotBlank)
        }
        val status = fetchStatus(root["status"].asString().orEmpty())
        return manga.copy(
            key = slug,
            title = root["title"].asString()?.decodeEntities()?.takeIf(String::isNotBlank) ?: manga.title,
            author = root["author"].asString()?.decodeEntities().orEmpty(),
            description = root["description"].asString().orEmpty().stripHtml(),
            genres = genres,
            status = status,
            cover = resolveUrl(root["thumbnail"].asString().orEmpty()).ifBlank { manga.cover },
        ).also {
            // Storing the numeric API id in the key avoids an extra detail request for chapters.
            // The slug stays alongside it so the reader URL can be reconstructed exactly.
            require(id > 0)
        }
    }

    override suspend fun getChapterList(manga: MangaInfo, commands: List<Command<*>>): List<ChapterInfo> {
        val slug = manga.key.trim().trim('/')
        val detail = fetchJson("$API/series/${encodePath(slug)}", "novel details")
        val id = detail["id"].asInt()
            ?: throw IllegalStateException("We Tried TLS returned no series id")
        val chapters = mutableListOf<ChapterEntry>()
        var page = 1
        var lastPage = 1
        do {
            val root = fetchJson(
                "$API/chapters/$id?page=$page&perPage=$FREE_PAGE_SIZE&order=asc",
                "chapter list",
            )
            val data = root["data"].asArray()
                ?: throw IllegalStateException("We Tried TLS returned an invalid chapter list")
            lastPage = root["meta"].asObject()?.get("last_page").asInt() ?: 1
            data.forEach { entry ->
                parseChapterEntry(entry, locked = false)?.let(chapters::add)
            }
            page++
            if (page > MAX_CHAPTER_PAGES) break
        } while (page <= lastPage)

        // Paid chapters are optional. A failure here should not hide the working free list.
        runCatching {
            var paidPage = 1
            var paidLastPage = 1
            do {
                val root = fetchJson(
                    "$API/chapters/$id/paid?query=&page=$paidPage&perPage=$PAID_PAGE_SIZE&order=asc",
                    "paid chapter list",
                )
                val data = root["data"].asArray()
                    ?: throw IllegalStateException("We Tried TLS returned an invalid paid chapter list")
                paidLastPage = root["meta"].asObject()?.get("last_page").asInt() ?: 1
                data.forEach { entry -> parseChapterEntry(entry, locked = true)?.let(chapters::add) }
                paidPage++
            } while (paidPage <= paidLastPage && paidPage <= MAX_CHAPTER_PAGES)
        }

        return chapters
            .distinctBy { it.slug }
            .sortedBy { it.number }
            .map { chapter ->
                val displayName = if (chapter.locked) "🔒 ${chapter.name}" else chapter.name
                ChapterInfo(
                    key = "$slug|${chapter.slug}",
                    name = displayName,
                    number = chapter.number,
                    dateUpload = chapter.dateUpload,
                )
            }
    }

    override suspend fun getPageList(chapter: ChapterInfo, commands: List<Command<*>>): List<Page> {
        val parts = chapter.key.split('|', limit = 2)
        if (parts.size != 2) throw IllegalArgumentException("Invalid We Tried TLS chapter key")
        val url = "$SITE/series/${encodePath(parts[0])}/${encodePath(parts[1])}"
        val response = client.get(requestBuilder(url))
        val status = response.status.value
        if (status !in 200..299) {
            throw IllegalStateException("Failed to load chapter (HTTP $status)")
        }
        val html = response.bodyAsText()
        if (html.length > MAX_CHAPTER_PAGE_CHARS) {
            throw IllegalStateException("We Tried TLS returned an unexpectedly large chapter page")
        }
        if (html.contains("this chapter is premium!", ignoreCase = true)) {
            throw IllegalStateException(
                "This chapter is premium on We Tried TLS. Log in and unlock it on wetriedtls.com to read.",
            )
        }
        val pageTitle = Regex("(?is)<title[^>]*>(.*?)</title>").find(html)?.groupValues?.get(1).orEmpty()
        if (pageTitle.trim().startsWith("404", ignoreCase = true)) {
            throw IllegalStateException("This chapter is no longer available on We Tried TLS")
        }
        val body = extractChapterBody(html, chapter.name.removePrefix("🔒 "))
        if (body == null) {
            if (!html.contains("data-reader-article", ignoreCase = true) ||
                html.contains("log in to unlock", ignoreCase = true) ||
                html.contains("sign in to read", ignoreCase = true)
            ) {
                throw IllegalStateException(
                    "This chapter is locked or requires logging in on wetriedtls.com to read.",
                )
            }
            throw IllegalStateException("We Tried TLS returned no readable chapter text")
        }
        return listOf(Text(body))
    }

    private fun parseChapterEntry(element: JsonElement, locked: Boolean): ChapterEntry? {
        val chapter = element.asObject() ?: return null
        val slug = chapter["chapter_slug"].asString().orEmpty().trim()
        val chapterName = chapter["chapter_name"].asString().orEmpty().decodeEntities().trim()
        if (slug.isBlank() || chapterName.isBlank()) return null
        val title = chapter["chapter_title"].asString().orEmpty().decodeEntities().trim()
        val index = chapter["index"].asDouble() ?: return null
        val name = if (title.isBlank()) chapterName else "$chapterName: $title"
        return ChapterEntry(
            slug = slug,
            name = name,
            number = index.toFloat(),
            dateUpload = chapter["created_at"].asString().orEmpty().toEpochMillis(),
            locked = locked,
        )
    }

    private suspend fun fetchJson(url: String, label: String): JsonObject {
        val response = client.get(requestBuilder(url))
        if (response.status.value !in 200..299) {
            throw IllegalStateException("Failed to load $label (HTTP ${response.status.value})")
        }
        val body = response.bodyAsText()
        if (body.length > MAX_RESPONSE_CHARS) {
            throw IllegalStateException("We Tried TLS returned an unexpectedly large $label")
        }
        return runCatching { json.parseToJsonElement(body).asObject() }
            .getOrNull() ?: throw IllegalStateException("We Tried TLS returned invalid $label data")
    }

    private fun extractChapterBody(pageHtml: String, chapterTitle: String): String? {
        val flight = extractFlightText(pageHtml)
        if (flight.isBlank()) return null
        val field = Regex("\\\"chapter_content\\\":\\\"((?:[^\\\"\\\\]|\\\\.)*)\\\"")
            .find(flight)?.groupValues?.get(1) ?: return null
        val contentReference = runCatching { json.decodeFromString<String>("\"$field\"") }
            .getOrNull() ?: return null

        val payload = if (contentReference.matches(Regex("\\$[0-9a-z]{1,4}"))) {
            val rowId = contentReference.drop(1)
            val row = Regex("\\n${Regex.escape(rowId)}:T([0-9a-f]+),").find(flight) ?: return null
            val byteLength = row.groupValues[1].toLongOrNull(16) ?: return null
            if (byteLength <= 0 || byteLength > MAX_CHAPTER_PAGE_CHARS) return null
            val start = row.range.last + 1
            sliceUtf8Bytes(flight, start, byteLength.toInt())
        } else if (contentReference.trimStart().startsWith('<')) {
            contentReference
        } else {
            return null
        }
        if (payload.isBlank()) return null

        val normalized = payload
            .replace("\\r\\n", "\n")
            .replace("\\n", "\n")
            .replace("\\r", "\n")
            .trim()
        val blocks = splitContentBlocks(normalized).toMutableList()
        val knownTitle = chapterTitle.trim().lowercase()
        fun isEdgeJunk(block: String): Boolean {
            if (block.contains("<img", ignoreCase = true)) return false
            val text = block.stripHtml().trim().lowercase()
            if (text.isBlank() || text == "= = =") return true
            if (text.startsWith("translator:") ||
                text.startsWith("editor:") ||
                text.startsWith("proofreader:") ||
                text.startsWith("typesetter:")
            ) {
                return true
            }
            if (text.contains("we tried translations") ||
                text.contains("dsc.gg") ||
                text.contains("join our discord")
            ) {
                return true
            }
            val inner = block.replace(Regex("(?is)^<p[^>]*>|</p>$"), "").trim()
            val isBoldOnly = Regex("(?is)^<strong>.*</strong>$").matches(inner)
            return isBoldOnly && knownTitle.isNotBlank() && text == knownTitle
        }
        while (blocks.isNotEmpty() && isEdgeJunk(blocks.first())) blocks.removeAt(0)
        while (blocks.isNotEmpty() && isEdgeJunk(blocks.last())) blocks.removeAt(blocks.lastIndex)
        if (blocks.isEmpty()) return null
        return sanitizeHtml(blocks.joinToString("\n")).takeIf(String::isNotBlank)
    }

    private fun extractFlightText(html: String): String {
        val scriptRegex = Regex(
            "self\\.__next_f\\.push\\(\\[1,\"([\\s\\S]*?)\"\\]\\)\\s*;?\\s*</script>",
            RegexOption.IGNORE_CASE,
        )
        return buildString {
            scriptRegex.findAll(html).forEach { match ->
                val decoded = runCatching {
                    json.decodeFromString<String>("\"${match.groupValues[1]}\"")
                }.getOrNull()
                if (decoded != null) append(decoded)
            }
        }
    }

    /** Slice a Next.js flight payload using its UTF-8 byte length, not UTF-16 character count. */
    private fun sliceUtf8Bytes(value: String, start: Int, byteLength: Int): String {
        var index = start
        var bytes = 0
        while (index < value.length && bytes < byteLength) {
            val codePoint = value.codePointAt(index)
            bytes += when {
                codePoint < 0x80 -> 1
                codePoint < 0x800 -> 2
                codePoint < 0x10000 -> 3
                else -> 4
            }
            index += Character.charCount(codePoint)
        }
        return if (bytes == byteLength) value.substring(start, index) else ""
    }

    private fun splitContentBlocks(html: String): List<String> {
        val blockRegex = Regex(
            "(?is)<p\\b[^>]*>.*?</p>|<h[1-6]\\b[^>]*>.*?</h[1-6]>|<figure\\b[^>]*>.*?</figure>|<img\\b[^>]*>",
        )
        val blocks = mutableListOf<String>()
        var last = 0
        blockRegex.findAll(html).forEach { match ->
            val gap = html.substring(last, match.range.first)
            if (gap.stripHtml().isNotBlank()) blocks.add(gap.trim())
            blocks.add(match.value)
            last = match.range.last + 1
        }
        val tail = html.substring(last)
        if (tail.stripHtml().isNotBlank()) blocks.add(tail.trim())
        if (blocks.isEmpty() && html.stripHtml().isNotBlank()) blocks.add(html.trim())
        return blocks
    }

    private fun sanitizeHtml(html: String): String {
        var clean = html.replace(
            Regex(
                "(?is)<(script|iframe|object|embed|form|input|textarea|select|button|style|link|meta|base|noscript)\\b[^>]*>.*?</\\1\\s*>",
            ),
            "",
        )
        clean = clean.replace(
            Regex(
                "(?is)</?(script|iframe|object|embed|form|input|textarea|select|button|style|link|meta|base|noscript)\\b[^>]*>",
            ),
            "",
        )
        clean = clean.replace(
            Regex("(?i)\\s+on[a-z]+\\s*=\\s*(\"[^\"]*\"|'[^']*'|[^\\s\"'=<>`]+)"),
            "",
        )
        val urlAttribute = Regex("(?i)\\s(href|src|action)\\s*=\\s*(\"[^\"]*\"|'[^']*'|[^\\s\"'=<>`]+)")
        clean = urlAttribute.replace(clean) { match ->
            val raw = match.groupValues[2].trim('"', '\'')
            if (isScriptUrl(raw)) "" else match.value
        }
        return clean
    }

    private fun isScriptUrl(value: String): Boolean {
        val decoded = value
            .replace(Regex("(?i)&colon;?"), ":")
            .replace(Regex("(?i)&#x([0-9a-f]+);?")) { m ->
                m.groupValues[1].toIntOrNull(16)?.toChar()?.toString().orEmpty()
            }
            .replace(Regex("&#(\\d+);?")) { m ->
                m.groupValues[1].toIntOrNull()?.toChar()?.toString().orEmpty()
            }
            .replace(Regex("[\\s\\u0000-\\u001f\\u007f]+"), "")
        return decoded.startsWith("javascript:", ignoreCase = true) ||
            decoded.startsWith("vbscript:", ignoreCase = true)
    }

    private fun fetchStatus(value: String): Long = when (value.trim().lowercase()) {
        "ongoing" -> MangaInfo.ONGOING
        "completed", "complete" -> MangaInfo.COMPLETED
        "hiatus", "on hiatus" -> MangaInfo.ON_HIATUS
        "dropped" -> MangaInfo.CANCELLED
        "canceled", "cancelled" -> MangaInfo.CANCELLED
        else -> MangaInfo.UNKNOWN
    }

    private fun resolveUrl(value: String): String {
        val url = value.trim()
        return when {
            url.isBlank() -> ""
            url.startsWith("http://") || url.startsWith("https://") -> url
            url.startsWith("//") -> "https:$url"
            url.startsWith('/') -> "$SITE$url"
            else -> "$SITE/$url"
        }
    }

    private data class ChapterEntry(
        val slug: String,
        val name: String,
        val number: Float,
        val dateUpload: Long,
        val locked: Boolean,
    )

    companion object {
        private const val SITE = "https://wetriedtls.com"
        private const val API = "https://api.wetriedtls.com"
        private const val DEFAULT_PAGE_SIZE = 24
        private const val FREE_PAGE_SIZE = 500
        private const val PAID_PAGE_SIZE = 1000
        private const val MAX_CHAPTER_PAGES = 200
        private const val MAX_RESPONSE_CHARS = 8_000_000
        private const val MAX_CHAPTER_PAGE_CHARS = 24_000_000
        private val STATUS_VALUES = arrayOf("", "Ongoing", "Completed", "Dropped", "Canceled")

        private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name())

        private fun encodePath(value: String): String = value.split('/').joinToString("/") { encode(it) }
    }
}

private fun JsonElement?.asObject(): JsonObject? = this as? JsonObject
private fun JsonElement?.asArray(): JsonArray? = this as? JsonArray
private fun JsonElement?.asString(): String? = (this as? JsonPrimitive)?.contentOrNull
private fun JsonElement?.asInt(): Int? = (this as? JsonPrimitive)?.intOrNull
private fun JsonElement?.asDouble(): Double? = (this as? JsonPrimitive)?.doubleOrNull
private fun String.decodeEntities(): String = replace("&nbsp;", " ")
    .replace("&amp;", "&")
    .replace("&lt;", "<")
    .replace("&gt;", ">")
    .replace("&quot;", "\"")
    .replace("&#0?39;", "'")
    .replace("&rsquo;", "'")
    .replace("&lsquo;", "'")
    .replace("&rdquo;", "\"")
    .replace("&ldquo;", "\"")
    .replace("&mdash;", "—")
    .replace(Regex("&#(\\d+);")) { match ->
        match.groupValues[1].toIntOrNull()?.toChar()?.toString().orEmpty()
    }
private fun String.stripHtml(): String = decodeEntities()
    .replace(Regex("(?is)<[^>]+>"), " ")
    .replace(Regex("[ \\t]+"), " ")
    .replace(Regex("\\n{3,}"), "\n\n")
    .trim()
private fun String.toEpochMillis(): Long = runCatching { Instant.parse(this).toEpochMilli() }.getOrDefault(0L)
