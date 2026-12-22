package ireader.fenrirrealm

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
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
import kotlinx.coroutines.CancellationException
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
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** FenrirRealm novel source with the site's read-token and encrypted-chapter protocol. */
@Extension
abstract class FenrirRealm(private val deps: Dependencies) : SourceFactory(deps = deps) {

    override val lang: String get() = "en"
    override val baseUrl: String get() = SITE
    override val id: Long get() = 84L
    override val name: String get() = "Fenrir Realm"

    private val json = Json { ignoreUnknownKeys = true }
    private var cachedReadToken: CachedReadToken? = null
    private var lastTokenRequestStatus: Int? = null
    private var lastTokenErrorMessage: String? = null

    private val sortValues = arrayOf("popular", "latest", "updated")
    private val statusValues = arrayOf("", "on-going", "completed", "hiatus", "on-hold", "dropped")

    override fun getFilters(): FilterList = listOf(
        Filter.Title(),
        Filter.Sort("Sort By", arrayOf("Popular", "Latest", "Updated")),
        Filter.Select("Status", arrayOf("Any", "Ongoing", "Completed", "Hiatus", "On Hold", "Dropped")),
        Filter.Group(
            GENRE_FILTER_NAME,
            GENRE_OPTIONS.map { (name, _) -> Filter.Genre(name) },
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
        val sortBy = if (sort?.name?.equals("Latest", ignoreCase = true) == true) "latest" else "popular"
        return loadSeries(page, sortBy, "", "", emptyList())
    }

    override suspend fun getMangaList(filters: FilterList, page: Int): MangasPageInfo {
        val query = filters.filterIsInstance<Filter.Title>().firstOrNull()?.value?.trim().orEmpty()
        val sortIndex = filters.filterIsInstance<Filter.Sort>().firstOrNull()?.value?.index ?: 0
        val statusIndex = filters.filterIsInstance<Filter.Select>().firstOrNull()?.value ?: 0
        return loadSeries(
            page = page,
            sort = sortValues.getOrElse(sortIndex) { "popular" },
            search = query,
            status = statusValues.getOrElse(statusIndex) { "" },
            genres = selectedGenreIds(filters),
        )
    }

    private fun selectedGenreIds(filters: FilterList): List<String> {
        val group = filters.filterIsInstance<Filter.Group>()
            .firstOrNull { it.name == GENRE_FILTER_NAME } ?: return emptyList()
        val selectedNames = group.filters.filterIsInstance<Filter.Check>()
            .filter { it.value == true }
            .map { it.name }
            .toSet()
        return GENRE_OPTIONS.filter { it.first in selectedNames }.map { it.second }
    }

    private suspend fun loadSeries(
        page: Int,
        sort: String,
        search: String,
        status: String,
        genres: List<String>,
    ): MangasPageInfo {
        val pageNumber = page.coerceAtLeast(1)
        val url = buildString {
            append("$API/series?page=").append(pageNumber)
            append("&per_page=").append(PAGE_SIZE)
            append("&sort=").append(encode(sort))
            if (status.isNotBlank()) append("&statuses%5B%5D=").append(encode(status))
            genres.forEach { append("&genres%5B%5D=").append(encode(it)) }
            if (search.isNotBlank()) append("&search=").append(encode(search))
        }

        var primaryError: Exception? = null
        var primaryPage: MangasPageInfo? = null
        try {
            val root = fetchJson(url, "novel catalog")
            val items = root.catalogItems()
            if (items != null) {
                val mangas = items.mapNotNull { it.catalogObject()?.toMangaInfo() }
                    .filter { it.key.isNotBlank() && it.title.isNotBlank() }
                primaryPage = root.toCatalogPage(mangas, pageNumber)
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            primaryError = error
        }

        // The v2 listing response has changed shape more than once. On an
        // unfiltered catalog/search request, retry the legacy filter endpoint
        // before reporting an empty page; it returns the same series records.
        if (primaryPage?.mangas.orEmpty().isEmpty() && status.isBlank() && genres.isEmpty()) {
            val fallback = loadLegacyCatalog(search, pageNumber)
            if (fallback != null && fallback.mangas.isNotEmpty()) return fallback
            if (primaryPage == null && fallback != null) return fallback
        }

        if (primaryPage != null) return primaryPage
        if (primaryError != null) {
            throw IllegalStateException("FenrirRealm's catalog endpoints returned no usable series data", primaryError)
        }
        throw IllegalStateException("FenrirRealm returned an unexpected novel catalog response")
    }

    private suspend fun loadLegacyCatalog(search: String, page: Int): MangasPageInfo? {
        val terms = linkedSetOf(search.trim())
        if (page == 1 && search.isNotBlank()) {
            val words = search.trim().split(Regex("\\s+"))
            words.firstOrNull { it.length > 3 }?.let(terms::add)
        }

        for (term in terms) {
            val url = buildString {
                append("$SITE/api/series/filter?page=").append(page)
                append("&per_page=").append(PAGE_SIZE)
                append("&search=").append(encode(term))
            }
            val root = try {
                fetchJson(url, "legacy novel catalog")
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                continue
            }
            val items = root.catalogItems() ?: continue
            val mangas = items.mapNotNull { it.catalogObject()?.toMangaInfo() }
                .filter { it.key.isNotBlank() && it.title.isNotBlank() }
            val pageInfo = root.toCatalogPage(mangas, page)
            if (mangas.isNotEmpty() || term == terms.last()) return pageInfo
        }
        return null
    }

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

    private fun JsonElement.toCatalogPage(mangas: List<MangaInfo>, requestedPage: Int): MangasPageInfo {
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

    private fun JsonElement.catalogObject(): JsonObject? {
        val item = asObject() ?: return null
        return item["series"].asObject()
            ?: item["novel"].asObject()
            ?: item["attributes"].asObject()
            ?: item["data"].asObject()
            ?: item
    }

    override suspend fun getMangaDetails(manga: MangaInfo, commands: List<Command<*>>): MangaInfo {
        val slug = extractSeriesSlug(manga.key)
        val root = fetchJson("$API/series/${encodePath(slug)}", "novel details").asObject()
            ?: throw IllegalStateException("FenrirRealm returned invalid novel details")
        val data = root["data"].asObject()
        val series = data?.get("series").asObject() ?: data ?: root
        return series.toMangaInfo(fallbackKey = slug, fallbackTitle = manga.title).copy(
            cover = series["cover"].asString().orEmpty().let(::resolveUrl).ifBlank { manga.cover },
        )
    }

    override suspend fun getChapterList(manga: MangaInfo, commands: List<Command<*>>): List<ChapterInfo> {
        val novelSlug = extractSeriesSlug(manga.key)
        if (novelSlug.isBlank()) return emptyList()
        val response = fetchJson("$API/series/${encodePath(novelSlug)}/chapters", "chapter list")
        val chapters = response.asArray()
            ?: response.asObject()?.get("data").asArray()
            ?: response.asObject()?.get("chapters").asArray()
            ?: throw IllegalStateException("FenrirRealm returned an invalid chapter list")

        return chapters.mapNotNull { item ->
            val chapter = item.asObject() ?: return@mapNotNull null
            val number = chapter["number"].asDouble()
                ?: ChapterInfo.extractChapterNumber(chapter["title"].asString().orEmpty()).toDouble().takeIf { it >= 0 }
                ?: return@mapNotNull null
            val chapterSlug = chapter["slug"].asString().orEmpty().ifBlank { "chapter-${number.displayNumber()}" }
            val group = chapter["group"].asObject()
            val groupIndex = group?.get("index").asInt()
            val groupSlug = group?.get("slug").asString().orEmpty()
            val path = buildString {
                append(novelSlug)
                if (groupIndex != null && groupSlug.isNotBlank()) append('/').append(groupSlug)
                append('/').append(chapterSlug)
            }.normalizeSlugPath()
            val target = chapter["uuid"].asString()?.takeIf(String::isNotBlank)
                ?: chapter["id"].asString()?.takeIf(String::isNotBlank)
            val key = if (target.isNullOrBlank()) path else "$path~~$target"
            val locked = chapter["locked"].asObject()?.get("price").asDouble()?.let { it > 0.0 } == true
            val title = chapter["title"].asString().orEmpty().trim()
            val defaultTitle = "Chapter ${number.displayNumber()}"
            val cleanTitle = title.replace(Regex("(?i)^chapter\\s+\\d+\\s*[.:—-]?\\s*"), "").trim()
            val name = buildString {
                if (locked) append("🔒 ")
                if (groupIndex != null) append("Vol ").append(groupIndex).append(' ')
                append(defaultTitle)
                if (title.isNotBlank() && !title.equals(defaultTitle, true) && cleanTitle.isNotBlank()) {
                    append(" - ").append(cleanTitle)
                }
            }
            ChapterInfo(
                key = key,
                name = name,
                number = (number + (groupIndex ?: 0) * 10_000.0).toFloat(),
                dateUpload = chapter["created_at"].asString().orEmpty().toEpochMillis(),
            )
        }.sortedBy { it.number }
    }

    override suspend fun getPageList(chapter: ChapterInfo, commands: List<Command<*>>): List<Page> {
        val keyParts = chapter.key.split("~~", limit = 2)
        val chapterId = keyParts.getOrNull(1)?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("FenrirRealm did not provide a chapter API id")
        val numericId = chapterId.toLongOrNull()
        val apiUrl = "$API/chapters/${encodePath(chapterId)}"

        if (getCachedReadToken(numericId) == null) getReadToken(numericId)
        var response = fetchChapter(apiUrl, manualCookieToken())
        captureReadTokenHeader(response, numericId)
        if (response.status.value == 403 && mintReadToken(chapterId, numericId)) {
            response = fetchChapter(apiUrl, manualCookieToken())
            captureReadTokenHeader(response, numericId)
        }
        val html = chapterStatusNotice(response.status.value) ?: run {
            val chapterData = response.bodyAsText().toJsonObject("chapter content")
            captureReadTokenHeader(response, chapterData.chapterCid())
            resolveChapterHtml(chapterData, chapterId, numericId, apiUrl)
        }
        return listOf(Text(html))
    }

    private suspend fun resolveChapterHtml(
        initialData: JsonObject,
        chapterId: String,
        numericId: Long?,
        apiUrl: String,
    ): String {
        var chapterData = initialData
        if (chapterData["content_format"].asString() == "locked") {
            if (isPaidChapter(chapterData)) return PAID_CHAPTER_NOTICE
            val remintTarget = remintTargetOf(chapterData, chapterId)
            val remintCid = chapterData.chapterCid() ?: numericId
            if (mintReadToken(remintTarget, remintCid)) {
                val retry = fetchChapter(apiUrl, manualCookieToken())
                captureReadTokenHeader(retry, remintCid)
                if (retry.status.value in 200..299) {
                    chapterData = retry.bodyAsText().toJsonObject("chapter content")
                    captureReadTokenHeader(retry, chapterData.chapterCid())
                }
            }
        }

        val format = chapterData["content_format"].asString().orEmpty()
        return when (format) {
            "encrypted" -> resolveEncryptedChapterHtml(chapterData, chapterId, apiUrl)
            "locked" -> if (isCaptchaRequired()) TURNSTILE_NOTICE else LOCKED_CHAPTER_NOTICE
            else -> {
                val content = chapterData["content"].asString()
                    ?: chapterData["content"].asArray()?.joinToString("\n") { it.asString().orEmpty() }
                    ?: error("FenrirRealm returned no chapter content")
                check(content.isNotBlank()) { "FenrirRealm returned an empty chapter" }
                formatChapterContent(content, format)
            }
        }
    }

    private suspend fun resolveEncryptedChapterHtml(
        chapterData: JsonObject,
        chapterId: String,
        apiUrl: String,
    ): String {
        val cid = chapterData.chapterCid()
        val initialContent = getReadToken(cid)?.let { decryptWithToken(chapterData, it) }
        return if (!initialContent.isNullOrBlank()) {
            formatChapterContent(initialContent, format = "json")
        } else {
            val remintTarget = remintTargetOf(chapterData, chapterId)
            val retry = if (mintReadToken(remintTarget, cid)) fetchChapter(apiUrl, manualCookieToken()) else null
            val retryContent = if (retry != null && retry.status.value in 200..299) {
                extractRetryEncryptedContent(retry)
            } else {
                null
            }
            when {
                retry?.status?.value == 429 -> RATE_LIMITED_NOTICE
                retryContent.isNullOrBlank() -> TURNSTILE_NOTICE
                else -> formatChapterContent(retryContent, format = "json")
            }
        }
    }

    private suspend fun extractRetryEncryptedContent(retry: HttpResponse): String? {
        val retryData = retry.bodyAsText().toJsonObject("chapter content")
        captureReadTokenHeader(retry, retryData.chapterCid())
        return if (retryData["content_format"].asString() == "encrypted") {
            getReadToken(retryData.chapterCid())?.let { decryptWithToken(retryData, it) }
        } else {
            retryData["content"].asString()
        }
    }

    private fun chapterStatusNotice(status: Int): String? = when (status) {
        429 -> RATE_LIMITED_NOTICE
        401, 503 -> TURNSTILE_NOTICE
        403 -> if (isCaptchaRequired()) TURNSTILE_NOTICE else BLOCKED_403_NOTICE
        in 200..299 -> null
        else -> error("Failed to load FenrirRealm chapter (HTTP $status)")
    }

    private fun isPaidChapter(chapterData: JsonObject): Boolean {
        val price = chapterData["locked"].asObject()?.get("price").asDouble() ?: 0.0
        val boughtAt = chapterData["bought"].asObject()?.get("bought_at").asString()
        val bypass = chapterData["bypass"].asBoolean() == true
        return price > 0 && boughtAt.isNullOrBlank() && !bypass
    }

    private fun remintTargetOf(chapterData: JsonObject, fallback: String): String =
        chapterData["remint_chapter_uuid"].asString()
            ?: chapterData["remint_chapter_id"].asString()
            ?: chapterData["uuid"].asString()
            ?: chapterData["id"].asString()
            ?: fallback

    private fun extractSeriesSlug(key: String): String {
        val trimmed = key.trim()
        val match = Regex("/series/([^/?#]+)").find(trimmed)
        return (match?.groupValues?.get(1) ?: trimmed.substringBefore('?').substringBefore('#')).trim('/')
    }

    private suspend fun fetchJson(url: String, label: String): JsonElement {
        val response = client.get(requestBuilder(url))
        if (response.status.value !in 200..299) {
            throw IllegalStateException("Failed to load FenrirRealm $label (HTTP ${response.status.value})")
        }
        val body = response.bodyAsText()
        if (body.length > MAX_RESPONSE_CHARS) {
            throw IllegalStateException("FenrirRealm returned an unexpectedly large $label")
        }
        return runCatching { json.parseToJsonElement(body) }
            .getOrNull() ?: throw IllegalStateException("FenrirRealm returned invalid $label data")
    }

    private suspend fun fetchChapter(url: String, token: String?): HttpResponse {
        val request = requestBuilder(url) {
            append(HttpHeaders.UserAgent, getUserAgent())
            append(HttpHeaders.Accept, "application/json")
            append("X-Accepts-Encrypted-Content", "3")
            if (!token.isNullOrBlank()) append(HttpHeaders.Cookie, "fr_read=$token")
        }
        return client.get(request)
    }

    private suspend fun getReadToken(chapterId: Long?): String? {
        getCachedReadToken(chapterId)?.let { return it }
        val active = manualCookieToken()
        val request = requestBuilder("$SITE/api/read-token") {
            append(HttpHeaders.UserAgent, getUserAgent())
            append(HttpHeaders.Accept, "application/json")
            if (!active.isNullOrBlank()) append(HttpHeaders.Cookie, "fr_read=$active")
        }
        val response = client.get(request)
        if (response.status.value !in 200..299) {
            lastTokenRequestStatus = response.status.value
            return null
        }
        val root = response.bodyAsText().toJsonObjectOrNull() ?: return null
        val token = root["token"].asString().orEmpty()
        if (root["active"].asBoolean() != true || token.isBlank()) return null
        val expiresAt = root["expires_at"].asLong()
        setReadToken(token, expiresAt, chapterId, fromCookieJar = active.isNullOrBlank())
        return activeToken()
    }

    @OptIn(InternalAPI::class)
    private suspend fun mintReadToken(chapterTarget: String?, chapterId: Long?): Boolean {
        lastTokenRequestStatus = null
        lastTokenErrorMessage = null
        val payload = buildJsonObject {
            if (!chapterTarget.isNullOrBlank()) put("chapter_id", chapterTarget)
        }.toString()
        suspend fun send(existingToken: String?): HttpResponse {
            val request = requestBuilder("$SITE/api/read-token") {
                append(HttpHeaders.UserAgent, getUserAgent())
                append(HttpHeaders.Accept, "application/json")
                if (!existingToken.isNullOrBlank()) append(HttpHeaders.Cookie, "fr_read=$existingToken")
            }.apply {
                method = HttpMethod.Post
                body = TextContent(payload, ContentType.Application.Json)
            }
            return client.post(request)
        }

        val existingToken = manualCookieToken()
        var response = send(existingToken)
        if (response.status.value !in 200..299 && !existingToken.isNullOrBlank()) {
            cachedReadToken = null
            response = send(null)
        }
        val responseText = response.bodyAsText()
        if (response.status.value !in 200..299) {
            lastTokenRequestStatus = response.status.value
            lastTokenErrorMessage = responseText.toJsonObjectOrNull()?.let { obj ->
                obj["message"].asString() ?: obj["error"].asString()
            } ?: responseText.take(240)
            return false
        }
        val root = responseText.toJsonObjectOrNull() ?: return false
        val token = root["token"].asString().orEmpty()
        if (root["active"].asBoolean() != true || token.isBlank()) return false
        val expiresAt = root["expires_at"].asLong()
        setReadToken(token, expiresAt, chapterId)
        lastTokenRequestStatus = null
        lastTokenErrorMessage = null
        return true
    }

    private fun isCaptchaRequired(): Boolean {
        val message = lastTokenErrorMessage?.lowercase().orEmpty()
        return message.contains("captcha") ||
            message.contains("turnstile") ||
            message.contains("challenge") ||
            message.contains("verification required")
    }

    private fun setReadToken(token: String, expiresAt: Long?, chapterId: Long?, fromCookieJar: Boolean = false) {
        val claims = tokenClaims(token)
        val expires = expiresAt?.takeIf { it > 0 }
            ?: claims.expiresAt
            ?: (System.currentTimeMillis() / 1000L + 300)
        cachedReadToken = CachedReadToken(
            value = token,
            expiresAt = expires,
            chapterId = claims.chapterId ?: chapterId,
            fromCookieJar = fromCookieJar,
        )
    }

    private fun manualCookieToken(): String? = if (cachedReadToken?.fromCookieJar == true) null else activeToken()

    private fun activeToken(): String? {
        val cached = cachedReadToken ?: return null
        if (cached.expiresAt * 1000L - System.currentTimeMillis() < 5_000L) {
            cachedReadToken = null
            return null
        }
        return cached.value
    }

    private fun getCachedReadToken(chapterId: Long?): String? {
        val token = activeToken() ?: return null
        val cached = cachedReadToken ?: return null
        if (chapterId != null && cached.chapterId != null && cached.chapterId != chapterId) return null
        return token
    }

    private fun captureReadTokenHeader(response: HttpResponse, chapterId: Long?) {
        val issued = response.headers["X-Read-Token-Issued"] ?: return
        val expiry = response.headers["X-Read-Token-Expires-At"]?.toLongOrNull()
        setReadToken(issued, expiry, chapterId)
    }

    private fun tokenClaims(token: String): TokenClaims = runCatching {
        val payloadPart = token.substringBefore('.')
        val normalized = payloadPart.replace('-', '+').replace('_', '/')
        val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
        val payload = String(Base64.getDecoder().decode(padded), StandardCharsets.UTF_8).toJsonObjectOrNull()
            ?: return TokenClaims()
        TokenClaims(
            versionId = payload["vid"].asString().orEmpty(),
            chapterId = payload["cid"].asLong()?.takeIf { it > 0 },
            expiresAt = payload["exp"].asLong()?.takeIf { it > 0 },
        )
    }.getOrDefault(TokenClaims())

    private fun decryptWithToken(chapter: JsonObject, token: String): String? = runCatching {
        val isV2 = chapter["content_scheme"].asString() == "fragmented-v2"
        val claims = tokenClaims(token)
        val cid = chapter.chapterCid()
        val target = cid?.toString()
            ?: chapter["uuid"].asString()
            ?: chapter["id"].asString().orEmpty()
        val fragments = chapter["content"].asArray()?.mapNotNull { it.asString() }
        val encrypted = if (fragments != null) {
            unshuffleFragments(
                fragments,
                if (isV2) {
                    "$token:${claims.versionId}:$target:$FRAG_SALT_V2"
                } else {
                    "$token:$target:$FRAG_SALT_V1"
                },
            )
        } else {
            chapter["content"].asString().orEmpty()
        }
        if (encrypted.isBlank()) return null
        val raw = Base64.getDecoder().decode(encrypted)
        if (raw.size <= IV_SIZE + GCM_TAG_SIZE) return null
        val keySeed = if (isV2 && claims.versionId.isNotBlank()) {
            "$token:${claims.versionId}:$target:$CONTENT_SALT_V2"
        } else {
            "$token:$target:$CONTENT_SALT_V1"
        }
        val key = MessageDigest.getInstance("SHA-256").digest(keySeed.toByteArray(StandardCharsets.UTF_8))
        val iv = raw.copyOfRange(0, IV_SIZE)
        val cipherTextWithTag = raw.copyOfRange(IV_SIZE, raw.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        String(cipher.doFinal(cipherTextWithTag), StandardCharsets.UTF_8)
    }.getOrNull()

    private fun unshuffleFragments(fragments: List<String>, seed: String): String {
        if (fragments.size < 2) return fragments.firstOrNull().orEmpty()
        val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(StandardCharsets.UTF_8))
        val buffer = ByteBuffer.wrap(digest).order(ByteOrder.LITTLE_ENDIAN)
        val state = LongArray(4) { buffer.int.toLong() and UINT32_MASK }
        val permutation = IntArray(fragments.size) { it }
        for (index in fragments.lastIndex downTo 1) {
            val swap = (nextXorshift128(state) % (index + 1)).toInt()
            val tmp = permutation[index]
            permutation[index] = permutation[swap]
            permutation[swap] = tmp
        }
        val restored = arrayOfNulls<String>(fragments.size)
        fragments.forEachIndexed { index, fragment -> restored[permutation[index]] = fragment }
        return restored.joinToString("") { it.orEmpty() }
    }

    private fun nextXorshift128(state: LongArray): Long {
        val t = state[0].toInt()
        var r = t xor (t shl 11)
        r = r xor (r ushr 8)
        val o = state[3].toInt()
        state[0] = state[1]
        state[1] = state[2]
        state[2] = state[3]
        val next = o xor (o ushr 19) xor r
        state[3] = next.toLong() and UINT32_MASK
        return state[3]
    }

    private fun formatChapterContent(content: String, format: String): String {
        val tipTap = runCatching { formatTipTap(content.toJsonObjectOrNull()) }.getOrNull()
        if (!tipTap.isNullOrBlank()) return stripInvisibleChars(tipTap)
        if (format == "text") {
            return content.split(Regex("\\r?\\n")).filter(String::isNotBlank)
                .joinToString("\n") { "<p>${it.trim().escapeHtml()}</p>" }
        }
        return stripInvisibleChars(sanitizeHtml(content))
    }

    private fun formatTipTap(root: JsonObject?): String? {
        root ?: return null
        val type = root["type"].asString()
        if (type != "doc" && type != "systemWindow") return null
        val nodes = root["content"].asArray().orEmpty()
        return nodes.mapNotNull { nodeElement ->
            val node = nodeElement.asObject() ?: return@mapNotNull null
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
                else -> null
            }
        }.joinToString("\n")
    }

    private fun renderMarkedText(text: String, marks: JsonArray?): String {
        var result = text.escapeHtml()
        marks.orEmpty().forEach { element ->
            val mark = element.asObject() ?: return@forEach
            when (mark["type"].asString()) {
                "bold" -> result = "<b>$result</b>"
                "italic" -> result = "<i>$result</i>"
                "underline" -> result = "<u>$result</u>"
                "strike" -> result = "<s>$result</s>"
                "link" -> {
                    val href = mark["attrs"].asObject()?.get("href").asString().orEmpty()
                    if (href.startsWith("http://") || href.startsWith("https://")) {
                        result = "<a href=\"${href.escapeHtml()}\">$result</a>"
                    }
                }
            }
        }
        return result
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
            val value = match.groupValues[2].trim('"', '\'')
            if (value.startsWith("javascript:", true) || value.startsWith("vbscript:", true)) "" else match.value
        }
        return clean
    }

    private fun stripInvisibleChars(value: String): String =
        value.replace(Regex("[\\u200B-\\u200D\\uFEFF\\u200E\\u200F\\u202A-\\u202E]"), "")

    private fun JsonObject.toMangaInfo(fallbackKey: String = "", fallbackTitle: String = ""): MangaInfo {
        val series = this["series"].asObject()
            ?: this["novel"].asObject()
            ?: this["attributes"].asObject()
            ?: this["data"].asObject()
            ?: this
        val user = series["user"].asObject()
        val authorValue = series["author"]
        val contributors = series["authors"].asArray().orEmpty().mapNotNull { contributor ->
            val obj = contributor.asObject()
            val name = obj?.get("name").asString() ?: contributor.asString()
            name?.takeIf(String::isNotBlank)?.let { it to obj?.get("type").asString().orEmpty() }
        }
        val author = user?.get("name").asString()
            ?: user?.get("username").asString()
            ?: authorValue.asString()
            ?: authorValue.asObject()?.get("name").asString()
            ?: contributors.filterNot { (_, type) -> type.equals("Artist", ignoreCase = true) }
                .joinToString(", ") { it.first }
        val artist = series["artist"].asString()
            ?: contributors.filter { (_, type) -> type.equals("Artist", ignoreCase = true) }
                .joinToString(", ") { it.first }
        val genres = (series["genres"].asArray().orEmpty() + series["tags"].asArray().orEmpty())
            .mapNotNull { genre ->
                genre.asObject()?.get("name").asString()?.takeIf(String::isNotBlank)
                    ?: genre.asString()?.takeIf(String::isNotBlank)
            }
            .let { if (series.hasAdultRating()) it + "Adult" else it }
            .distinct()
        val statusText = series["status"].asString().orEmpty()
        val status = when (statusText.lowercase()) {
            "on-going", "ongoing", "publishing", "releasing" -> MangaInfo.ONGOING
            "completed", "complete", "finished" -> MangaInfo.COMPLETED
            "hiatus", "on-hold", "on hold" -> MangaInfo.ON_HIATUS
            "dropped", "cancelled", "canceled" -> MangaInfo.CANCELLED
            else -> MangaInfo.UNKNOWN
        }
        val coverObject = series["cover"].asObject()
        val coverPath = series["cover"].asString()
            ?: series["cover_url"].asString()
            ?: series["thumbnail"].asString()
            ?: series["thumbnail_url"].asString()
            ?: series["image"].asString()
            ?: coverObject?.get("url").asString()
            ?: coverObject?.get("image").asString().orEmpty()
        val key = series["slug"].asString()?.takeIf(String::isNotBlank)
            ?: series["series_slug"].asString()?.takeIf(String::isNotBlank)
            ?: series["novel_slug"].asString()?.takeIf(String::isNotBlank)
            ?: series["path"].asString()?.takeIf(String::isNotBlank)
            ?: series["id"].asString()?.takeIf(String::isNotBlank)
            ?: fallbackKey
        val title = series["title"].asString()?.takeIf(String::isNotBlank)
            ?: series["name"].asString()?.takeIf(String::isNotBlank)
            ?: fallbackTitle
        val description = series["description"].asString()
            ?: series["summary"].asString()
            ?: series["synopsis"].asString().orEmpty()
        val fullKey = when {
            key.isBlank() -> ""
            key.startsWith("http://") || key.startsWith("https://") -> key
            else -> "$SITE/series/${key.trim('/')}"
        }
        return MangaInfo(
            key = fullKey,
            title = title,
            author = author,
            artist = artist,
            description = description.stripHtml(),
            genres = genres,
            status = status,
            cover = resolveUrl(coverPath),
        )
    }

    private fun JsonObject.hasAdultRating(): Boolean {
        if (this["adult_content"].asBoolean() == true ||
            this["is_adult"].asBoolean() == true ||
            this["nsfw"].asBoolean() == true
        ) {
            return true
        }
        val rating = this["content_rating"].asString()?.trim()?.lowercase().orEmpty()
        return rating in ADULT_RATINGS
    }

    private fun resolveUrl(value: String): String {
        val path = value.trim()
        return when {
            path.isBlank() -> ""
            path.startsWith("http://") || path.startsWith("https://") -> path
            path.startsWith("//") -> "https:$path"
            path.startsWith('/') -> "$SITE$path"
            else -> "$SITE/$path"
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name())
    private fun encodePath(value: String): String = value.split('/').joinToString("/") { encode(it) }

    private data class CachedReadToken(
        val value: String,
        val expiresAt: Long,
        val chapterId: Long?,
        val fromCookieJar: Boolean = false,
    )
    private data class TokenClaims(val versionId: String = "", val chapterId: Long? = null, val expiresAt: Long? = null)

    companion object {
        private const val SITE = "https://fenrirealm.com"
        private const val API = "$SITE/api/new/v2"
        private const val GENRE_FILTER_NAME = "Genres"
        private const val PAGE_SIZE = 20
        private const val MAX_RESPONSE_CHARS = 16_000_000
        private val ADULT_RATINGS = setOf("adult", "18+", "r18", "r-18", "explicit", "nsfw", "mature")
        private const val TURNSTILE_NOTICE =
            "<p><strong>FenrirRealm requires browser verification (Cloudflare Turnstile).</strong></p>" +
                "<p>Tap the link icon on the novel page to open fenrirealm.com in Kototoro's browser, " +
                "open a chapter to complete the verification check, then reload this chapter.</p>"
        private const val PAID_CHAPTER_NOTICE =
            "<p><strong>This FenrirRealm chapter is paid.</strong></p>" +
                "<p>Unlock it on fenrirealm.com in the browser, then reload this chapter.</p>"
        private const val LOCKED_CHAPTER_NOTICE =
            "<p><strong>FenrirRealm chapter remains locked.</strong></p>" +
                "<p>Open fenrirealm.com in Kototoro's browser to verify or unlock it, then reload this chapter.</p>"
        private const val BLOCKED_403_NOTICE =
            "<p><strong>FenrirRealm blocked the chapter request (HTTP 403).</strong></p>" +
                "<p>Tap the link icon on the novel page to open fenrirealm.com in Kototoro's browser and retry.</p>"
        private const val RATE_LIMITED_NOTICE =
            "<p><strong>FenrirRealm rate limited chapter reading.</strong></p>" +
                "<p>Wait a moment, then reload this chapter.</p>"
        private val GENRE_OPTIONS = listOf(
            "Action" to "1",
            "Adult" to "2",
            "Adventure" to "3",
            "Comedy" to "4",
            "Drama" to "5",
            "Ecchi" to "6",
            "Fantasy" to "7",
            "Gender Bender" to "8",
            "Harem" to "9",
            "Historical" to "10",
            "Horror" to "11",
            "Josei" to "12",
            "Martial Arts" to "13",
            "Mature" to "14",
            "Mecha" to "15",
            "Mystery" to "16",
            "Psychological" to "17",
            "Romance" to "18",
            "School Life" to "19",
            "Sci-fi" to "20",
            "Seinen" to "21",
            "Shoujo" to "22",
            "Shoujo Ai" to "23",
            "Shounen" to "24",
            "Shounen Ai" to "25",
            "Slice of Life" to "26",
            "Smut" to "27",
            "Sports" to "28",
            "Supernatural" to "29",
            "Tragedy" to "30",
            "Wuxia" to "31",
            "Xianxia" to "32",
            "Xuanhuan" to "33",
            "Yaoi" to "34",
            "Yuri" to "35",
        )
        private const val IV_SIZE = 12
        private const val GCM_TAG_SIZE = 16
        private const val CONTENT_SALT_V1 = "fr-content-v1"
        private const val FRAG_SALT_V1 = "fr-frag-v1"
        private const val CONTENT_SALT_V2 = "fr-content-v2"
        private const val FRAG_SALT_V2 = "fr-frag-v2"
        private const val UINT32_MASK = 0xffff_ffffL
    }
}

private fun JsonElement?.asObject(): JsonObject? = this as? JsonObject
private fun JsonElement?.asArray(): JsonArray? = this as? JsonArray
private fun JsonElement?.asString(): String? = (this as? JsonPrimitive)?.contentOrNull
private fun JsonElement?.asInt(): Int? = (this as? JsonPrimitive)?.intOrNull
private fun JsonElement?.asLong(): Long? = (this as? JsonPrimitive)?.longOrNull
private fun JsonElement?.asDouble(): Double? = (this as? JsonPrimitive)?.doubleOrNull
private fun JsonElement?.asBoolean(): Boolean? = (this as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()
private fun String.toJsonObjectOrNull(): JsonObject? = runCatching {
    Json.parseToJsonElement(this).asObject()
}.getOrNull()
private fun String.toJsonObject(label: String): JsonObject = toJsonObjectOrNull()
    ?: throw IllegalStateException("FenrirRealm returned invalid $label data")
private fun JsonObject.chapterCid(): Long? = this["content_cid"].asLong()?.takeIf { it > 0 }
    ?: this["id"].asLong()?.takeIf { it > 0 }
private fun String.toEpochMillis(): Long = runCatching { Instant.parse(this).toEpochMilli() }.getOrDefault(0L)
private fun Double.displayNumber(): String = if (this % 1.0 == 0.0) toLong().toString() else toString()
private fun String.normalizeSlugPath(): String = replace(Regex("^([^/]+)/([^/]+)/\\2/")) { match ->
    "${match.groupValues[1]}/${match.groupValues[2]}/"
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
    .replace(Regex("[ \\t]+"), " ")
    .trim()
