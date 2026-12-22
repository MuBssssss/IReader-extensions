package ireader.wtrlab

import com.fleeksoft.ksoup.Ksoup
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.utils.io.InternalAPI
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import tachiyomix.annotations.Extension
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * WTR-LAB defaults to English translation (`ai`, falling back to `webplus`) and only uses raw
 * `web` mode when explicitly requested. This source stores no credentials and leaves cookies to
 * the host app's client, so signing in or completing verification on wtr-lab.com in the browser
 * applies automatically.
 */
@Extension
abstract class WtrLab(deps: Dependencies) : SourceFactory(deps = deps) {

    override val lang: String get() = "en"
    override val baseUrl: String get() = SITE
    override val name: String get() = "WTR-LAB"

    private val json = Json { ignoreUnknownKeys = true }
    private var nextBuildId: String? = null
    private var cachedEncryptionKey: String? = null
    private var baggage = ""
    private var sentryTrace = ""

    override fun getFilters(): FilterList = listOf(
        Filter.Title(),
        Filter.Sort("Order By", arrayOf("Most Viewed", "Recently Updated", "Name", "Rating")),
        Filter.Select("Status", arrayOf("All", "Ongoing", "Completed", "Hiatus", "Dropped")),
        Filter.Group(
            GENRE_FILTER_NAME,
            GENRE_OPTIONS.map { Filter.Genre(it.name, allowsExclusion = true) },
        ),
        Filter.Select("Genre Match", arrayOf("Match all", "Match any")),
        Filter.Group(
            TAG_FILTER_NAME,
            TAG_OPTIONS.map { Filter.Check(it.name, allowsExclusion = true) },
        ),
        Filter.Select("Tag Match", arrayOf("Match all", "Match any")),
    )

    override fun getCommands(): CommandList = listOf(
        Command.Detail.Fetch(),
        Command.Chapter.Fetch(),
        Command.Content.Fetch(),
        Command.Content.LanguageVariant("Translation", arrayOf("AI", "Web+", "Web")),
    )

    override fun getListings(): List<Listing> = listOf(Popular(), Latest())

    class Popular : Listing("Popular")
    class Latest : Listing("Latest")

    override suspend fun getMangaList(sort: Listing?, page: Int): MangasPageInfo {
        val orderBy = if (sort?.name?.equals("Latest", ignoreCase = true) == true) "update" else "view"
        return loadNovelFinder(query = "", orderBy = orderBy, status = "all", page = page)
    }

    override suspend fun getMangaList(filters: FilterList, page: Int): MangasPageInfo {
        val query = filters.filterIsInstance<Filter.Title>().firstOrNull()?.value?.trim().orEmpty()
        val order = filters.filterIsInstance<Filter.Sort>().firstOrNull()?.value?.index ?: 0
        val status = filters.filterIsInstance<Filter.Select>().firstOrNull()?.value ?: 0
        val orderBy = ORDER_BY.getOrElse(order) { "view" }
        val statusValue = STATUS_VALUES.getOrElse(status) { "all" }
        return loadNovelFinder(query, orderBy, statusValue, page, filters)
    }

    private fun selectedFilterIds(
        filters: FilterList,
        groupName: String,
        options: List<CatalogFilterOption>,
        include: Boolean,
    ): List<String> {
        val group = filters.filterIsInstance<Filter.Group>()
            .firstOrNull { it.name == groupName } ?: return emptyList()
        return group.filters.filterIsInstance<Filter.Check>()
            .filter { if (include) it.value == true else it.value == false }
            .mapNotNull { selected -> options.firstOrNull { it.name == selected.name }?.id }
    }

    private fun selectedOperator(filters: FilterList, filterName: String): String {
        val index = filters.filterIsInstance<Filter.Select>()
            .firstOrNull { it.name == filterName }?.value ?: 0
        return if (index == 1) "or" else "and"
    }

    private suspend fun loadNovelFinder(
        query: String,
        orderBy: String,
        status: String,
        page: Int,
        filters: FilterList = emptyList(),
    ): MangasPageInfo {
        val pageNumber = page.coerceAtLeast(1)
        val params = mutableListOf(
            "orderBy=${encode(orderBy)}",
            "order=desc",
            "status=${encode(status)}",
            "release_status=all",
            "addition_age=all",
            "page=$pageNumber",
        )
        if (query.isNotBlank()) params.add("text=${encode(query)}")

        val includedGenres = selectedFilterIds(filters, GENRE_FILTER_NAME, GENRE_OPTIONS, include = true)
        val excludedGenres = selectedFilterIds(filters, GENRE_FILTER_NAME, GENRE_OPTIONS, include = false)
        val includedTags = selectedFilterIds(filters, TAG_FILTER_NAME, TAG_OPTIONS, include = true)
        val excludedTags = selectedFilterIds(filters, TAG_FILTER_NAME, TAG_OPTIONS, include = false)
        if (includedGenres.isNotEmpty()) {
            params.add("gi=${encode(includedGenres.joinToString(","))}")
            params.add("gc=${selectedOperator(filters, "Genre Match")}")
        }
        if (excludedGenres.isNotEmpty()) params.add("ge=${encode(excludedGenres.joinToString(","))}")
        if (includedTags.isNotEmpty()) {
            params.add("ti=${encode(includedTags.joinToString(","))}")
            params.add("tc=${selectedOperator(filters, "Tag Match")}")
        }
        if (excludedTags.isNotEmpty()) params.add("te=${encode(excludedTags.joinToString(","))}")

        val root = fetchFinder(params.joinToString("&"))
        val pageProps = root["pageProps"].asObject()
            ?: throw IllegalStateException("WTR-LAB returned an invalid novel finder page")
        val series = pageProps["series"].asArray()
            ?: throw IllegalStateException("WTR-LAB returned no novel results")
        val mangas = series.mapNotNull(::parseCatalogEntry).distinctBy { it.key }
        val total = pageProps["count"].asLong()
            ?: pageProps["count"].asString()?.trim()?.toLongOrNull()
        val lastPage = pageProps["meta"].asObject()?.get("last_page").asInt()
            ?: pageProps["lastPage"].asInt()
        val hasNext = when {
            total != null && total >= 0L -> pageNumber.toLong() * CATALOG_PAGE_SIZE < total
            lastPage != null -> pageNumber < lastPage
            else -> series.size >= CATALOG_PAGE_SIZE
        }
        return MangasPageInfo(mangas, hasNext)
    }

    private suspend fun fetchFinder(query: String): JsonObject {
        val buildId = getNextBuildId()
        val response = client.get(requestBuilder("$SITE/_next/data/$buildId/en/novel-finder.json?$query"))
        val finalResponse = if (response.status == HttpStatusCode.NotFound) {
            nextBuildId = null
            val refreshedId = getNextBuildId(forceRefresh = true)
            client.get(requestBuilder("$SITE/_next/data/$refreshedId/en/novel-finder.json?$query"))
        } else {
            response
        }
        if (finalResponse.status.value !in 200..299) {
            throw IllegalStateException("Failed to load novel finder (HTTP ${finalResponse.status.value})")
        }
        return parseJson(finalResponse.bodyAsText(), "novel finder")
    }

    override suspend fun getMangaDetails(manga: MangaInfo, commands: List<Command<*>>): MangaInfo {
        val (rawId, slug) = parseNovelKey(manga.key)
        val url = "$SITE/en/serie-$rawId/${encodePath(slug)}"
        val html = fetchText(url, "novel details")
        val document = Ksoup.parse(html)
        captureTrackingTokens(document)
        val nextData = document.selectFirst("#__NEXT_DATA__")?.html().orEmpty()
        val root = runCatching { json.parseToJsonElement(nextData).asObject() }.getOrNull()
        val pageProps = root?.get("props").asObject()?.get("pageProps").asObject()
        val serieData = pageProps?.get("serie").asObject()?.get("serie_data").asObject()
        val data = serieData?.get("data").asObject()

        val title = data?.get("title").asString().orEmpty().resolveTokens().ifBlank {
            document.selectFirst("h1.text-uppercase, h1.long-title, .title-wrap h1")?.text()?.trim().orEmpty()
        }.ifBlank { manga.title }
        val description = data?.get("description").asString().orEmpty().resolveTokens().ifBlank {
            document.selectFirst(".description, .desc-wrap .description, .lead")?.text()?.trim().orEmpty()
        }
        val author = data?.get("author").asString().orEmpty().resolveTokens().ifBlank {
            document.select("td").firstOrNull { it.text().contains("Author", ignoreCase = true) }
                ?.nextElementSibling()?.text()?.trim().orEmpty()
        }
        val cover = data?.get("image").asString().orEmpty().ifBlank {
            document.selectFirst(".image-wrap img, .img-wrap img")?.let {
                it.attr("src").ifBlank { it.attr("data-src") }
            }.orEmpty()
        }
        val genres = mutableListOf<String>()
        val ids = serieData?.get("genres").asArray().orEmpty().mapNotNull { it.asInt() }
        ids.forEach { id ->
            val idStr = id.toString()
            GENRE_NAMES_BY_ID[idStr]?.let(genres::add)
        }
        if (genres.isEmpty() && ids.isNotEmpty()) {
            document.select("a[href*='novel-list?genre=']").forEach { anchor ->
                val match = Regex("genre=(\\d+)").find(anchor.attr("href")) ?: return@forEach
                val id = match.groupValues[1].toIntOrNull() ?: return@forEach
                if (id in ids) anchor.text().trim().takeIf(String::isNotBlank)?.let(genres::add)
            }
        }
        pageProps?.get("tags").asArray().orEmpty().forEach { tag ->
            tag.asObject()?.get("title").asString()?.resolveTokens()?.toTitleCase()?.takeIf(String::isNotBlank)
                ?.let(genres::add)
        }
        val status = when (serieData?.get("status").asInt()) {
            0 -> MangaInfo.ONGOING
            1 -> MangaInfo.COMPLETED
            else -> statusFromApi(serieData?.get("status").asString().orEmpty()).takeIf { it != MangaInfo.UNKNOWN }
                ?: MangaInfo.parseStatus(
                    document.select("td").firstOrNull {
                        it.text().contains("Status", ignoreCase = true)
                    }?.nextElementSibling()?.text().orEmpty(),
                )
        }
        return manga.copy(
            key = "$SITE/en/serie-$rawId/${encodePath(slug)}",
            title = title,
            author = author,
            description = description.stripHtml(),
            genres = genres.distinct(),
            status = status,
            cover = resolveUrl(cover).ifBlank { manga.cover },
        )
    }

    override suspend fun getChapterList(manga: MangaInfo, commands: List<Command<*>>): List<ChapterInfo> {
        val (rawId, slug) = parseNovelKey(manga.key)
        val chapters = mutableListOf<ChapterInfo>()
        var start = 1
        while (chapters.size < MAX_CHAPTERS) {
            val end = start + CHAPTER_BATCH_SIZE - 1
            val root = fetchJson(
                "$SITE/api/chapters/${encodePath(rawId)}?start=$start&end=$end",
                "chapter list",
            )
            val data = root["chapters"].asArray()
                ?: root["data"].asObject()?.get("chapters").asArray()
                ?: throw IllegalStateException("WTR-LAB returned an invalid chapter list")
            if (data.isEmpty()) break
            data.forEach { item ->
                val chapter = item.asObject() ?: return@forEach
                val order = chapter["order"].asDouble() ?: return@forEach
                if (order <= 0 || order > Int.MAX_VALUE) return@forEach
                val chapterTitle = chapter["title"].asString().orEmpty()
                    .ifBlank { chapter["name"].asString().orEmpty() }
                    .resolveTokens()
                    .ifBlank { "Chapter ${order.displayNumber()}" }
                val updated = chapter["updated_at"].asString().orEmpty().toEpochMillis()
                chapters.add(
                    ChapterInfo(
                        key = "$rawId|$slug|${order.displayNumber()}",
                        name = chapterTitle,
                        number = order.toFloat(),
                        dateUpload = updated,
                    ),
                )
            }
            if (data.size < CHAPTER_BATCH_SIZE) break
            start = end + 1
        }
        return chapters.distinctBy { it.number }.sortedBy { it.number }
    }

    @OptIn(InternalAPI::class)
    override suspend fun getPageList(chapter: ChapterInfo, commands: List<Command<*>>): List<Page> {
        val parts = chapter.key.split('|', limit = 3)
        if (parts.size != 3) throw IllegalArgumentException("Invalid WTR-LAB chapter key")
        val rawId = parts[0].toLongOrNull() ?: throw IllegalArgumentException("Invalid WTR-LAB novel id")
        val chapterNo = parts[2].toDoubleOrNull() ?: throw IllegalArgumentException("Invalid WTR-LAB chapter number")
        ensureTrackingTokens()

        val chapterUrl = "$SITE/en/serie-$rawId/${encodePath(parts[1])}/chapter-${chapterNo.displayNumber()}"
        val preferredIndex = commands.filterIsInstance<Command.Content.LanguageVariant>().firstOrNull()?.value ?: 0
        val preferred = TRANSLATION_MODES.getOrElse(preferredIndex) { "ai" }
        val modes = readerModesFor(preferred)
        val attempts = mutableListOf<String>()
        var parsedRoot: JsonObject? = null
        var content: JsonObject? = null
        var usedMode = ""
        var needsVerification = false

        for (mode in modes) {
            val payload = buildJsonObject {
                put("translate", mode)
                put("language", "en")
                put("raw_id", rawId)
                put("chapter_no", chapterNo)
                put("retry", false)
                put("force_retry", false)
            }.toString()
            val request = requestBuilder("$SITE/api/reader/get") {
                append(HttpHeaders.UserAgent, getUserAgent())
                append(HttpHeaders.Accept, "application/json")
                append(HttpHeaders.Referrer, chapterUrl)
                if (baggage.isNotBlank()) append("baggage", baggage)
                if (sentryTrace.isNotBlank()) append("sentry-trace", sentryTrace)
            }.apply {
                method = HttpMethod.Post
                body = TextContent(payload, ContentType.Application.Json)
            }
            val response = client.post(request)
            val responseText = response.bodyAsText()
            val root = runCatching { json.parseToJsonElement(responseText).asObject() }.getOrNull()
            if (root == null) {
                attempts.add("$mode: HTTP ${response.status.value}, non-JSON response")
                continue
            }
            parsedRoot = root
            val serverError = root["error"].asString() ?: root["message"].asString()
            if (response.status.value !in 200..299 ||
                root["success"].asBoolean() == false ||
                !serverError.isNullOrBlank()
            ) {
                if (isVerificationOrLoginError(response.status.value, root, serverError)) {
                    needsVerification = true
                }
                attempts.add(
                    "$mode: HTTP ${response.status.value}${serverError?.let {
                        " — ${it.take(160)}"
                    }.orEmpty()}",
                )
                continue
            }
            val resolved = resolveReaderContent(root)
            if (resolved == null || resolved["body"] == null) {
                attempts.add("$mode: no chapter content returned")
                continue
            }
            content = resolved
            usedMode = mode
            break
        }

        val readerContent = content ?: return listOf(Text(readerFailureNotice(needsVerification, attempts)))
        var body = readerContent["body"]
        if (body == null) throw IllegalStateException("WTR-LAB returned no chapter body")
        if (body is JsonPrimitive &&
            body.contentOrNull.orEmpty().let { it.startsWith("arr:") || it.startsWith("str:") }
        ) {
            body = decryptWithKeyRetry(body.contentOrNull.orEmpty(), chapterUrl)
        }
        val glossary = parseGlossary(readerContent["glossary_data"])
        val chapterTitle = parsedRoot?.get("chapter").asObject()?.get("title").asString()
            ?: readerContent["title"].asString()
            ?: chapter.name
        val decryptedMarkup = (body as? JsonPrimitive)?.contentOrNull?.let(::formatDecryptedJson)
        val html = decryptedMarkup ?: renderReaderBody(body, readerContent["images"].asArray(), chapterTitle, glossary)
        if (html.isBlank()) throw IllegalStateException("WTR-LAB returned an empty chapter")
        val notice = if (usedMode.isBlank()) "" else "<p><small>Translation: ${escapeHtml(usedMode)}</small></p>"
        return listOf(Text(notice + html))
    }

    private fun readerModesFor(preferred: String): List<String> = when (preferred) {
        "web" -> listOf("web")
        "webplus" -> listOf("webplus", "ai")
        else -> listOf("ai", "webplus")
    }

    private fun isVerificationOrLoginError(status: Int, root: JsonObject, serverError: String?): Boolean {
        val msg = serverError?.lowercase().orEmpty()
        return root["requireTurnstile"].asBoolean() == true ||
            status in setOf(HTTP_UNAUTHORIZED, HTTP_FORBIDDEN) ||
            msg.contains("turnstile") ||
            msg.contains("logged in") ||
            msg.contains("login")
    }

    private fun readerFailureNotice(needsVerification: Boolean, attempts: List<String>): String {
        val details = escapeHtml(attempts.joinToString("; ").take(MAX_ERROR_DETAIL_CHARS))
        return if (needsVerification) {
            "<p><strong>WTR-LAB requires signing in or completing verification on wtr-lab.com " +
                "to read this chapter in English.</strong></p>" +
                "<p>Tap the link icon on the novel page to open wtr-lab.com in Kototoro's browser, " +
                "sign in or complete the check, then reload this chapter.</p>" +
                if (details.isNotBlank()) "<p><small>$details</small></p>" else ""
        } else {
            "<p><strong>WTR-LAB could not load this chapter in English.</strong></p>" +
                if (details.isNotBlank()) "<p><small>$details</small></p>" else ""
        }
    }

    private suspend fun resolveReaderContent(root: JsonObject): JsonObject? {
        val data = root["data"].asObject()
        val inline = data?.get("data").asObject()
            ?: data?.takeIf { it["body"] != null }
            ?: root.takeIf { it["body"] != null }
        if (inline != null && inline["body"] != null) return inline

        val contentUrl = root["content_url"].asString()
            ?: data?.get("content_url").asString()
            ?: data?.get("data").asObject()?.get("content_url").asString()
            ?: return null
        val absolute = resolveUrl(contentUrl)
        if (!isWtrLabUrl(absolute)) throw IllegalStateException("WTR-LAB returned an unsafe content URL")
        val request = requestBuilder(absolute) {
            append(HttpHeaders.UserAgent, getUserAgent())
            append(HttpHeaders.Accept, "application/json")
        }
        val response = client.get(request)
        if (response.status.value !in 200..299) return null
        val body = response.bodyAsText()
        if (body.length > MAX_READER_RESPONSE_CHARS) throw IllegalStateException("WTR-LAB chapter payload is too large")
        val payload = runCatching { json.parseToJsonElement(body).asObject() }.getOrNull() ?: return null
        return payload["data"].asObject()?.get("data").asObject()
            ?: payload["data"].asObject()?.takeIf { it["body"] != null }
            ?: payload.takeIf { it["body"] != null }
    }

    private suspend fun ensureTrackingTokens() {
        if (baggage.isNotBlank() && sentryTrace.isNotBlank()) return
        try {
            val html = fetchText("$SITE/en/", "WTR-LAB request metadata")
            captureTrackingTokens(Ksoup.parse(html))
        } catch (_: Exception) {
            // The reader endpoint may still work without Sentry's tracing headers.
        }
    }

    private fun captureTrackingTokens(document: com.fleeksoft.ksoup.nodes.Document) {
        baggage = document.selectFirst("meta[name=baggage]")?.attr("content").orEmpty()
        sentryTrace = document.selectFirst("meta[name=sentry-trace]")?.attr("content").orEmpty()
    }

    private suspend fun decryptWithKeyRetry(encrypted: String, chapterUrl: String): JsonElement {
        val hadCache = cachedEncryptionKey != null
        val key = fetchWtrEncryptionKey(chapterUrl, forceRefresh = false)
        decryptWtrBody(encrypted, key)?.let { return it }
        if (hadCache) {
            val refreshed = fetchWtrEncryptionKey(chapterUrl, forceRefresh = true)
            decryptWtrBody(encrypted, refreshed)?.let { return it }
        }
        throw IllegalStateException("WTR-LAB returned encrypted chapter text that could not be decrypted")
    }

    private suspend fun fetchWtrEncryptionKey(chapterUrl: String, forceRefresh: Boolean = false): String {
        if (!forceRefresh) cachedEncryptionKey?.let { return it }
        val pageRequest = requestBuilder(chapterUrl) {
            append(HttpHeaders.UserAgent, getUserAgent())
            append(HttpHeaders.Accept, "text/html,application/xhtml+xml")
        }
        val pageResponse = client.get(pageRequest)
        if (pageResponse.status.value !in 200..299) {
            throw IllegalStateException(
                "Could not load WTR-LAB chapter page to decrypt the text (HTTP ${pageResponse.status.value})",
            )
        }
        val document = Ksoup.parse(pageResponse.bodyAsText())
        val scriptUrls = document.select("script[src]").map { it.attr("src") }.distinct()
        for (src in scriptUrls) {
            val scriptUrl = resolveUrl(src)
            if (!isWtrLabUrl(scriptUrl)) continue
            val scriptRequest = requestBuilder(scriptUrl) {
                append(HttpHeaders.UserAgent, getUserAgent())
                append(HttpHeaders.Accept, "*/*")
            }
            val response = client.get(scriptRequest)
            if (response.status.value !in 200..299) continue
            val key = extractEncryptionKey(response.bodyAsText())
            if (key != null) {
                cachedEncryptionKey = key
                return key
            }
        }
        throw IllegalStateException("Could not find WTR-LAB's chapter decryption key")
    }

    private fun extractEncryptionKey(source: String): String? =
        LEGACY_KEY_REGEX.find(source)?.groupValues?.get(1)?.take(AES_KEY_LENGTH)
            ?: MINIFIED_KEY_REGEX.takeIf { source.contains("AES-GCM") && source.contains("importKey") }
                ?.find(source)
                ?.groupValues
                ?.get(1)
                ?.take(AES_KEY_LENGTH)

    private fun decryptWtrBody(encrypted: String, key: String): JsonElement? = runCatching {
        val isArray = encrypted.startsWith("arr:")
        val payload = when {
            isArray -> encrypted.removePrefix("arr:")
            encrypted.startsWith("str:") -> encrypted.removePrefix("str:")
            else -> return null
        }
        val parts = payload.split(':')
        require(parts.size == 3) { "Invalid encrypted WTR-LAB payload" }
        val iv = Base64.getDecoder().decode(parts[0])
        val tag = Base64.getDecoder().decode(parts[1])
        val ciphertext = Base64.getDecoder().decode(parts[2])
        val combined = ciphertext + tag
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key.take(32).toByteArray(StandardCharsets.UTF_8), "AES"),
            GCMParameterSpec(128, iv),
        )
        val decoded = String(cipher.doFinal(combined), StandardCharsets.UTF_8)
        if (isArray) json.parseToJsonElement(decoded) else JsonPrimitive(decoded)
    }.getOrNull()

    private fun renderReaderBody(
        body: JsonElement,
        imagesElement: JsonArray?,
        title: String,
        glossary: List<String>,
    ): String {
        val paragraphs = when (body) {
            is JsonArray -> body.mapNotNull { it.asString() }
            is JsonPrimitive -> body.contentOrNull.orEmpty().split('\n')
            else -> emptyList()
        }
        if (paragraphs.isEmpty()) return ""
        val images = imagesElement.orEmpty().mapNotNull { it.asString() }
        var imageIndex = 0
        return buildString {
            val safeTitle = title.resolveTokens().trim()
            if (safeTitle.isNotBlank()) append("<h3>${escapeHtml(safeTitle)}</h3>")
            paragraphs.forEach { rawLine ->
                var line = rawLine.resolveTokens()
                if (glossary.isNotEmpty()) {
                    line = replaceGlossaryTokens(line, glossary)
                }
                if (line.isBlank()) return@forEach
                val split = Regex("(?i)(\\[\\s*image\\s*\\])").split(line)
                val tokens = Regex("(?i)\\[\\s*image\\s*\\]").findAll(line).map { it.value }.toList()
                val paragraph = StringBuilder()
                split.forEachIndexed { index, chunk ->
                    if (chunk.isNotEmpty()) paragraph.append(escapeHtml(chunk))
                    if (index < tokens.size) {
                        val source = images.getOrNull(imageIndex++)
                        val imageUrl = source?.let(::resolveUrl)?.takeIf(::isSafeImageUrl)
                        if (imageUrl != null) {
                            paragraph.append("<img src=\"${escapeHtml(imageUrl)}\" />")
                        } else {
                            paragraph.append("[image]")
                        }
                    }
                }
                if (paragraph.isNotBlank()) append("<p>").append(paragraph).append("</p>")
            }
            while (imageIndex < images.size) {
                val imageUrl = resolveUrl(images[imageIndex++]).takeIf(::isSafeImageUrl) ?: continue
                append("<p><img src=\"${escapeHtml(imageUrl)}\" /></p>")
            }
        }
    }

    private suspend fun getNextBuildId(forceRefresh: Boolean = false): String {
        if (!forceRefresh) nextBuildId?.let { return it }
        val html = fetchText("$SITE/en/novel-finder", "novel finder")
        val nextData = Ksoup.parse(html).selectFirst("#__NEXT_DATA__")?.html().orEmpty()
        val root = runCatching { json.parseToJsonElement(nextData).asObject() }.getOrNull()
        val buildId = root?.get("buildId").asString()
            ?: throw IllegalStateException("Could not find WTR-LAB's novel-finder build id")
        nextBuildId = buildId
        return buildId
    }

    private suspend fun fetchJson(url: String, label: String): JsonObject = parseJson(fetchText(url, label), label)

    private fun parseJson(body: String, label: String): JsonObject {
        if (body.length > MAX_READER_RESPONSE_CHARS) {
            throw IllegalStateException("WTR-LAB returned an unexpectedly large $label")
        }
        return runCatching { json.parseToJsonElement(body).asObject() }
            .getOrNull() ?: throw IllegalStateException("WTR-LAB returned invalid $label data")
    }

    private suspend fun fetchText(url: String, label: String): String {
        val response = client.get(requestBuilder(url))
        if (response.status.value !in 200..299) {
            throw IllegalStateException("Failed to load $label (HTTP ${response.status.value})")
        }
        val body = response.bodyAsText()
        if (body.length > MAX_READER_RESPONSE_CHARS) {
            throw IllegalStateException("WTR-LAB returned an unexpectedly large $label")
        }
        return body
    }

    private fun parseCatalogEntry(entry: JsonElement): MangaInfo? {
        val item = entry.asObject() ?: return null
        val rawId = item["raw_id"].asLong() ?: return null
        val slug = item["slug"].asString().orEmpty().trim()
        val data = item["data"].asObject() ?: item
        val title = data["title"].asString().orEmpty().resolveTokens().trim()
        if (rawId <= 0 || slug.isBlank() || title.isBlank()) return null
        return MangaInfo(
            key = "$SITE/en/serie-$rawId/${encodePath(slug)}",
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

    private fun parseGlossary(element: JsonElement?): List<String> {
        val terms = element.asObject()?.get("terms").asArray().orEmpty()
        return terms.mapNotNull { term -> term.asArray()?.firstOrNull()?.asString() }
    }

    private fun replaceGlossaryTokens(text: String, glossary: List<String>): String =
        Regex("(?:wtr-lab\\s+)?※(\\d+)[⛬〓]").replace(text) { match ->
            glossary.getOrNull(match.groupValues[1].toIntOrNull() ?: -1) ?: match.value
        }

    private fun String.resolveTokens(): String = TOKEN_REGEX.replace(this) { match ->
        val safe = match.groups[1]?.value?.trim() ?: match.groups[3]?.value?.trim().orEmpty()
        val encoded = match.groups[2]?.value?.trim() ?: match.groups[4]?.value?.trim().orEmpty()
        decodeReveal(encoded).ifBlank { safe }
    }

    private fun decodeReveal(value: String): String = runCatching {
        val normalized = value.replace('-', '+').replace('_', '/')
        val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
        String(Base64.getDecoder().decode(padded), StandardCharsets.UTF_8)
    }.getOrDefault("")

    private fun statusFromApi(value: String): Long = when (value.trim().lowercase()) {
        "ongoing", "publishing" -> MangaInfo.ONGOING
        "completed", "complete" -> MangaInfo.COMPLETED
        "hiatus", "on hiatus" -> MangaInfo.ON_HIATUS
        "dropped", "cancelled", "canceled" -> MangaInfo.CANCELLED
        else -> MangaInfo.UNKNOWN
    }

    private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name())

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

    private fun isWtrLabUrl(value: String): Boolean = runCatching {
        val uri = URI(value)
        uri.scheme.equals("https", ignoreCase = true) &&
            (
                uri.host.equals("wtr-lab.com", ignoreCase = true) ||
                    uri.host?.endsWith(".wtr-lab.com", ignoreCase = true) == true
                )
    }.getOrDefault(false)

    private fun isSafeImageUrl(value: String): Boolean =
        value.startsWith("https://", ignoreCase = true) || value.startsWith("http://", ignoreCase = true)

    private fun formatDecryptedJson(content: String): String? = runCatching {
        val root = json.parseToJsonElement(content).asObject() ?: return null
        val type = root["type"].asString()
        if (type != "doc" && type != "systemWindow") return null
        root["content"].asArray().orEmpty().joinToString("\n") { nodeElement ->
            val node = nodeElement.asObject() ?: return@joinToString ""
            val inner = node["content"].asArray().orEmpty().joinToString("") { childElement ->
                val child = childElement.asObject() ?: return@joinToString ""
                when (child["type"].asString()) {
                    "text" -> renderMarkedText(child["text"].asString().orEmpty(), child["marks"].asArray())
                    "hardBreak" -> "<br>"
                    else -> ""
                }
            }
            when (node["type"].asString()) {
                "paragraph" -> "<p>$inner</p>"
                "heading" -> {
                    val level = node["attrs"].asObject()?.get("level").asInt()?.coerceIn(1, 6) ?: 1
                    "<h$level>$inner</h$level>"
                }
                else -> ""
            }
        }
    }.getOrNull()

    private fun renderMarkedText(text: String, marks: JsonArray?): String {
        var rendered = escapeHtml(text)
        marks.orEmpty().forEach { markElement ->
            val mark = markElement.asObject() ?: return@forEach
            when (mark["type"].asString()) {
                "bold" -> rendered = "<b>$rendered</b>"
                "italic" -> rendered = "<i>$rendered</i>"
                "underline" -> rendered = "<u>$rendered</u>"
                "strike" -> rendered = "<s>$rendered</s>"
                "link" -> {
                    val href = mark["attrs"].asObject()?.get("href").asString().orEmpty()
                    if (href.startsWith("https://") || href.startsWith("http://")) {
                        rendered = "<a href=\"${escapeHtml(href)}\">$rendered</a>"
                    }
                }
            }
        }
        return rendered
    }

    private fun escapeHtml(value: String): String = value
        .replace("&", "&amp;")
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
        .replace(Regex("[ \\t]+"), " ")
        .trim()

    private fun String.toTitleCase(): String = trim().split(Regex("\\s+")).joinToString(" ") { word ->
        word.split('-').joinToString("-") { part ->
            part.lowercase().replaceFirstChar { ch -> ch.titlecase() }
        }
    }

    private fun String.toEpochMillis(): Long {
        val trimmed = trim()
        if (trimmed.isBlank()) return 0L
        val normalized = trimmed
            .replace(' ', 'T')
            .replace(Regex("([+-]\\d{2})$"), "$1:00")
        return runCatching { OffsetDateTime.parse(normalized).toInstant().toEpochMilli() }
            .recoverCatching { Instant.parse(trimmed).toEpochMilli() }
            .getOrDefault(0L)
    }

    private fun Double.displayNumber(): String = if (this % 1.0 == 0.0) toLong().toString() else toString()

    private fun JsonElement?.asObject(): JsonObject? = this as? JsonObject
    private fun JsonElement?.asArray(): JsonArray? = this as? JsonArray
    private fun JsonElement?.asString(): String? = (this as? JsonPrimitive)?.contentOrNull
    private fun JsonElement?.asInt(): Int? = (this as? JsonPrimitive)?.intOrNull
    private fun JsonElement?.asLong(): Long? = (this as? JsonPrimitive)?.longOrNull
    private fun JsonElement?.asDouble(): Double? = (this as? JsonPrimitive)?.doubleOrNull
    private fun JsonElement?.asBoolean(): Boolean? = (this as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

    private data class CatalogFilterOption(val name: String, val id: String)

    companion object {
        private const val SITE = "https://wtr-lab.com"
        private const val GENRE_FILTER_NAME = "Genres"
        private const val TAG_FILTER_NAME = "Tags"
        private const val CATALOG_PAGE_SIZE = 10
        private const val CHAPTER_BATCH_SIZE = 500
        private const val MAX_CHAPTERS = 100_000
        private const val MAX_READER_RESPONSE_CHARS = 24_000_000
        private val ORDER_BY = arrayOf("view", "update", "name", "rating")
        private val STATUS_VALUES = arrayOf("all", "ongoing", "completed", "hiatus", "dropped")
        private val GENRE_OPTIONS = listOf(
            CatalogFilterOption("Action", "1"),
            CatalogFilterOption("Adult", "2"),
            CatalogFilterOption("Adventure", "3"),
            CatalogFilterOption("Comedy", "4"),
            CatalogFilterOption("Drama", "5"),
            CatalogFilterOption("Ecchi", "6"),
            CatalogFilterOption("Erciyuan", "7"),
            CatalogFilterOption("Fan-Fiction", "8"),
            CatalogFilterOption("Fantasy", "9"),
            CatalogFilterOption("Game", "10"),
            CatalogFilterOption("Gender-Bender", "11"),
            CatalogFilterOption("Harem", "12"),
            CatalogFilterOption("Historical", "13"),
            CatalogFilterOption("Horror", "14"),
            CatalogFilterOption("Josei", "15"),
            CatalogFilterOption("Martial-Arts", "16"),
            CatalogFilterOption("Mature", "17"),
            CatalogFilterOption("Mecha", "18"),
            CatalogFilterOption("Military", "19"),
            CatalogFilterOption("Mystery", "20"),
            CatalogFilterOption("Psychological", "21"),
            CatalogFilterOption("Romance", "22"),
            CatalogFilterOption("School-Life", "23"),
            CatalogFilterOption("Sci-Fi", "24"),
            CatalogFilterOption("Seinen", "25"),
            CatalogFilterOption("Shoujo", "26"),
            CatalogFilterOption("Shoujo-Ai", "27"),
            CatalogFilterOption("Shounen", "28"),
            CatalogFilterOption("Shounen-Ai", "29"),
            CatalogFilterOption("Slice-Of-Life", "30"),
            CatalogFilterOption("Smut", "31"),
            CatalogFilterOption("Sports", "32"),
            CatalogFilterOption("Supernatural", "33"),
            CatalogFilterOption("Tragedy", "34"),
            CatalogFilterOption("Urban-Life", "35"),
            CatalogFilterOption("Wuxia", "36"),
            CatalogFilterOption("Xianxia", "37"),
            CatalogFilterOption("Xuanhuan", "38"),
            CatalogFilterOption("Yaoi", "39"),
            CatalogFilterOption("Yuri", "40"),
        )

        // A compact, useful subset of the site's much larger tag taxonomy.
        private val TAG_OPTIONS = listOf(
            CatalogFilterOption("Academy", "5"),
            CatalogFilterOption("Alchemy", "27"),
            CatalogFilterOption("Alternate World", "30"),
            CatalogFilterOption("Assassins", "61"),
            CatalogFilterOption("Betrayal", "83"),
            CatalogFilterOption("Cultivation", "169"),
            CatalogFilterOption("Demons", "191"),
            CatalogFilterOption("Dragons", "216"),
            CatalogFilterOption("Dungeons", "221"),
            CatalogFilterOption("Evolution", "248"),
            CatalogFilterOption("Farming", "266"),
            CatalogFilterOption("Game Elements", "297"),
            CatalogFilterOption("Genius Protagonist", "306"),
            CatalogFilterOption("Gods", "316"),
            CatalogFilterOption("Guilds", "322"),
            CatalogFilterOption("Hidden Abilities", "341"),
            CatalogFilterOption("Kingdom Building", "379"),
            CatalogFilterOption("Level System", "390"),
            CatalogFilterOption("Magic", "410"),
            CatalogFilterOption("Magic Beasts", "411"),
            CatalogFilterOption("Monsters", "452"),
            CatalogFilterOption("Necromancer", "478"),
            CatalogFilterOption("Overpowered Protagonist", "506"),
            CatalogFilterOption("Reincarnation", "578"),
            CatalogFilterOption("Ruthless Protagonist", "595"),
            CatalogFilterOption("Secret Identity", "608"),
            CatalogFilterOption("Survival", "692"),
            CatalogFilterOption("System", "696"),
            CatalogFilterOption("Time Travel", "710"),
            CatalogFilterOption("Transmigration", "717"),
            CatalogFilterOption("Weak to Strong", "750"),
            CatalogFilterOption("Yandere", "760"),
            CatalogFilterOption("Zombies", "765"),
            CatalogFilterOption("Adventurers", "22"),
            CatalogFilterOption("Royalty", "594"),
            CatalogFilterOption("Sword Wielder", "695"),
            CatalogFilterOption("Sword And Magic", "694"),
            CatalogFilterOption("Age Regression", "25"),
            CatalogFilterOption("Apocalypse", "47"),
            CatalogFilterOption("Beast Companions", "78"),
        )
        private val GENRE_NAMES_BY_ID = GENRE_OPTIONS.associate { it.id to it.name }
        private val TRANSLATION_MODES = arrayOf("ai", "webplus", "web")
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val MAX_ERROR_DETAIL_CHARS = 400
        private const val AES_KEY_LENGTH = 32
        private val LEGACY_KEY_REGEX = Regex("""TextEncoder\(\)\.encode\("([^"]{32,})"\)""")
        private val MINIFIED_KEY_REGEX = Regex(
            """[A-Za-z_${'$'}][\w${'$'}]*\.encode\("([^"]{32,})"[^)]{0,32}\)""",
        )
        private val TOKEN_REGEX = Regex(
            "%\\{(?:\"([^\"]*)\":\\s*\"?([A-Za-z0-9+/=_-]+)\"?|([^|{}%]+?)\\s*\\|\\s*([A-Za-z0-9+/=_-]+))\\}",
        )
    }
}
