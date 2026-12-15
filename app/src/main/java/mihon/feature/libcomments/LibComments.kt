package mihon.feature.libcomments

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.graphics.createBitmap
import ca.mpreg.imagedecoder.ImageDecoder
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dispatcher
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import android.graphics.Color as AndroidColor

/** Sites of the "Lib" group (MangaLib, HentaiLib, SlashLib) share one comments API. */
private val LIB_HOSTS = listOf("mangalib", "hentailib", "slashlib", "yaoilib")

// The extension's default API domain; its client adds the user's token only for requests to it.
private const val API_DOMAIN = "https://api.cdnlibs.org"

fun Source?.isLibSource(): Boolean {
    val source = this as? HttpSource ?: return false
    val host = runCatching { source.baseUrl.lowercase() }.getOrDefault("")
    return LIB_HOSTS.any { it in host || it in source.name.lowercase() }
}

data class Translation(val name: String, val chapterUrl: String, val isCurrent: Boolean)

private const val PARALLEL_IMAGES = 4
private const val CACHE_TTL_MS = 10 * 60 * 1000L
private const val COMPARED_PAGES = 10

/** What pages are compared by: a perceptual hash of the art, which ignores small changes like text, and its shape. */
private class PageSignature(val hash: Long, val aspect: Double)

private val DCT_COS = Array(8) { u -> DoubleArray(32) { x -> cos((2 * x + 1) * u * PI / 64) } }

/** A pHash: the signs of the lowest frequencies of a 32x32 grey thumbnail against their median. */
private fun pageSignature(bytes: ByteArray): PageSignature? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= 128) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: decodeOtherFormat(bytes) ?: return null
    val aspect = bitmap.width.toDouble() / bitmap.height
    val thumb = Bitmap.createScaledBitmap(bitmap, 32, 32, true)
    val pixels = IntArray(32 * 32)
    thumb.getPixels(pixels, 0, 32, 0, 0, 32, 32)
    if (thumb !== bitmap) thumb.recycle()
    bitmap.recycle()
    val grey = DoubleArray(pixels.size) { luminance(pixels[it]).toDouble() }
    val frequencies = DoubleArray(64)
    for (v in 0 until 8) {
        for (u in 0 until 8) {
            var sum = 0.0
            for (y in 0 until 32) {
                val cosY = DCT_COS[v][y]
                for (x in 0 until 32) sum += grey[y * 32 + x] * DCT_COS[u][x] * cosY
            }
            frequencies[v * 8 + u] = sum
        }
    }
    // The first one is the page's overall brightness, which says nothing about what's drawn.
    val details = frequencies.drop(1)
    val median = details.sorted()[details.size / 2]
    var hash = 0L
    details.forEachIndexed { i, value -> if (value > median) hash = hash or (1L shl i) }
    return PageSignature(hash, aspect)
}

private fun pageDistance(a: PageSignature, b: PageSignature): Double =
    java.lang.Long.bitCount(a.hash xor b.hash) / 63.0 + abs(ln(a.aspect / b.aspect))

// Skipping a page costs less than pairing different art (about 0.5) and more than the same art (under 0.3).
private const val SKIP_PAGE_COST = 0.35
private const val SAME_PAGE_LIMIT = 0.3

/**
 * Lines two translations' pages up like a diff, so an extra cover or credits page on either side is skipped, and
 * returns how many pages the other is ahead: the most common shift among the pairs that clearly match.
 */
private fun alignPages(mine: List<PageSignature?>, theirs: List<PageSignature?>): Int {
    val n = mine.size
    val m = theirs.size
    if (n == 0 || m == 0) return 0
    val distance = Array(n) { i ->
        DoubleArray(m) { j ->
            val a = mine[i]
            val b = theirs[j]
            if (a == null || b == null) SKIP_PAGE_COST else pageDistance(a, b)
        }
    }
    val cost = Array(n + 1) { DoubleArray(m + 1) }
    for (i in 1..n) cost[i][0] = i * SKIP_PAGE_COST
    for (j in 1..m) cost[0][j] = j * SKIP_PAGE_COST
    for (i in 1..n) {
        for (j in 1..m) {
            cost[i][j] = minOf(
                cost[i - 1][j - 1] + distance[i - 1][j - 1],
                cost[i - 1][j] + SKIP_PAGE_COST,
                cost[i][j - 1] + SKIP_PAGE_COST,
            )
        }
    }
    val shifts = mutableListOf<Int>()
    var i = n
    var j = m
    while (i > 0 && j > 0) {
        when (cost[i][j]) {
            cost[i - 1][j - 1] + distance[i - 1][j - 1] -> {
                if (distance[i - 1][j - 1] < SAME_PAGE_LIMIT) shifts += j - i
                i--
                j--
            }
            cost[i - 1][j] + SKIP_PAGE_COST -> i--
            else -> j--
        }
    }
    return shifts.groupingBy { it }.eachCount()
        .maxWithOrNull(compareBy<Map.Entry<Int, Int>> { it.value }.thenByDescending { abs(it.key) })
        ?.key
        ?: 0
}

/** Formats Android can't decode itself, like AVIF on older versions, through the reader's own decoder. */
private fun decodeOtherFormat(bytes: ByteArray): Bitmap? = try {
    ImageDecoder.open(ByteArrayInputStream(bytes)).use { decoder ->
        if (decoder.isHdr) return null
        decoder.decode(null, (decoder.width / 64).coerceAtLeast(1)).use { frame ->
            createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888).also {
                frame.image.rewind()
                it.copyPixelsFromBuffer(frame.image)
            }
        }
    }
} catch (e: Exception) {
    null
}

private fun luminance(color: Int): Int =
    (AndroidColor.red(color) * 299 + AndroidColor.green(color) * 587 + AndroidColor.blue(color) * 114) / 1000

enum class Gender { Male, Female, Unknown }

enum class CommentSort(val apiValue: String) {
    Popular("votes_up"),
    New("id"),
}

data class LibComment(
    val id: Long,
    val userId: Long?,
    val userName: String,
    val avatarUrl: String?,
    val html: String,
    val likes: Int,
    val dislikes: Int,
    val createdAtMillis: Long,
)

/**
 * A reply placed in its thread, with what's needed to draw tree connectors: [depth] 1 answers the root,
 * [isLast] it is the last answer to its parent, [hasChildren] answers to it follow, and [continuedLevels] holds
 * whether each ancestor (depth 1 first) still has answers after this one, so its line runs past this reply.
 */
data class Reply(
    val comment: LibComment,
    val depth: Int,
    val isLast: Boolean,
    val hasChildren: Boolean,
    val continuedLevels: List<Boolean>,
    /** Whom it answers, only when that is deeper than shown and so not the comment it hangs under. */
    val replyTo: String?,
    /** IDs of the replies it hangs under, depth 1 first; the root isn't included. */
    val ancestors: List<Long>,
)

data class RootComment(
    val comment: LibComment,
    val replies: List<Reply>,
    /** The translation it was left on, set only where several translations' comments are mixed. */
    val translation: String? = null,
)

data class CommentsPage(
    val comments: List<RootComment>,
    val hasNextPage: Boolean,
)

/**
 * Loads comments through the extension's own client, so its token and Site-Id headers are reused.
 */
class LibCommentsRepository(private val source: HttpSource) {

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * The extension's client without its interceptors: they hold API calls to one a second, so comments queued
     * behind page loads. The user's token, which one of them added, is added here from the extension's settings.
     */
    private val apiClient by lazy {
        source.client.newBuilder()
            .apply { interceptors().clear() }
            .addInterceptor { chain ->
                val request = chain.request().newBuilder()
                    .apply { authorization()?.let { header("Authorization", it) } }
                    .build()
                chain.proceed(request)
            }
            .dispatcher(Dispatcher().apply { maxRequestsPerHost = 3 })
            .build()
    }

    private fun authorization(): String? {
        val preferences = Injekt.get<Application>().getSharedPreferences("source_${source.id}", Context.MODE_PRIVATE)
        preferences.getString("bearer_token", null)?.takeIf { it.isNotBlank() }?.let { return "Bearer $it" }
        val store = preferences.getString("TokenStore", null) ?: return null
        return runCatching {
            val token = json.parseToJsonElement(store).jsonObject.getValue("token").jsonObject
            val type = token.getValue("token_type").jsonPrimitive.content
            "$type ${token.getValue("access_token").jsonPrimitive.content}"
        }.getOrNull()
    }

    /**
     * Starts loading what the comments of a page will show, following the remembered sort and translation, so they
     * are ready when the reader gets to them.
     */
    fun prefetch(chapterUrl: String, pageNumber: Int, preferences: CommentsPreferences) {
        val sort = preferences.sort
        val choice = preferences.translation
        prefetchScope.launch {
            try {
                val translations = if (choice == CommentsPreferences.TRANSLATION_CURRENT) {
                    emptyList()
                } else {
                    getTranslations(chapterUrl)
                }
                val other = translations.firstOrNull { !it.isCurrent && it.name == choice }
                when {
                    choice == CommentsPreferences.TRANSLATION_ALL && translations.isNotEmpty() -> {
                        val pages = translations.filter { !it.isCurrent }
                            .associate { it.chapterUrl to matchingPage(chapterUrl, pageNumber, it) }
                        getCombinedPageComments(translations, chapterUrl, pageNumber, pages, sort, 1)
                    }
                    other != null -> {
                        val page = matchingPage(chapterUrl, pageNumber, other)
                        if (page >= 1) getPageComments(other.chapterUrl, page, sort, 1)
                    }
                    else -> getPageComments(chapterUrl, pageNumber, sort, 1)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Best effort: opening the comments loads them again and shows the error.
            }
        }
    }

    // The image host refuses requests that don't look like they come from the site.
    val imageHeaders: Headers by lazy {
        source.headers.newBuilder()
            .set("Referer", "${source.baseUrl}/")
            .set("Accept", "image/avif,image/webp,image/*,*/*;q=0.8")
            .build()
    }

    /** [pageNumber] is the 1-based page of the chapter the comments belong to. */
    suspend fun getPageComments(
        chapterUrl: String,
        pageNumber: Int,
        sort: CommentSort,
        listPage: Int,
    ): CommentsPage {
        suspend fun load() = getComments(
            postId = getChapterId(chapterUrl),
            postType = "chapter",
            sort = sort,
            listPage = listPage,
            pageNumber = pageNumber,
        )
        if (listPage != 1) return load()
        // First pages are shared with prefetching, and reused for a while when coming back to a page.
        val now = System.currentTimeMillis()
        val entry = commentCache.compute("$chapterUrl|$pageNumber|$sort") { _, cached ->
            if (cached != null && now - cached.first < CACHE_TTL_MS && !cached.second.isCancelled) {
                cached
            } else {
                now to prefetchScope.async { load() }
            }
        }!!
        return entry.second.await()
    }

    /** [mangaUrl] is the extension's manga URL, `/<id>--<slug>`. */
    suspend fun getMangaComments(mangaUrl: String, sort: CommentSort, listPage: Int): CommentsPage {
        val mangaId = mangaUrl.trim('/').substringBefore("--").toLongOrNull()
            ?: throw IllegalArgumentException("Не удалось определить ID тайтла")
        return getComments(postId = mangaId, postType = "manga", sort = sort, listPage = listPage, pageNumber = null)
    }

    private suspend fun getComments(
        postId: Long,
        postType: String,
        sort: CommentSort,
        listPage: Int,
        pageNumber: Int?,
    ): CommentsPage {
        val url = "$API_DOMAIN/api/comments".toHttpUrl().newBuilder()
            .addQueryParameter("post_id", postId.toString())
            .addQueryParameter("post_type", postType)
            .addQueryParameter("sort_by", sort.apiValue)
            .addQueryParameter("sort_type", "desc")
            .addQueryParameter("page", listPage.toString())
            .apply { pageNumber?.let { addQueryParameter("post_page", it.toString()) } }
            .build()
        val response = get<CommentsResponse>(url.toString())
        val repliesByRoot = response.data.replies.groupBy { it.rootId }
        return CommentsPage(
            comments = response.data.root.map { root ->
                RootComment(
                    comment = root.toLibComment(),
                    replies = threadReplies(root, repliesByRoot[root.id].orEmpty()),
                )
            },
            hasNextPage = response.meta.hasNextPage,
        )
    }

    suspend fun getUserGender(userId: Long): Gender {
        genders[userId]?.let { return it }
        val label = get<UserResponse>("$API_DOMAIN/api/user/$userId?fields[]=gender").data.gender?.label.orEmpty()
        return when {
            label.startsWith("Муж", ignoreCase = true) -> Gender.Male
            label.startsWith("Жен", ignoreCase = true) -> Gender.Female
            else -> Gender.Unknown
        }.also { genders[userId] = it }
    }

    private suspend fun getChapterId(chapterUrl: String): Long {
        chapterIds[chapterUrl]?.let { return it }
        return get<ChapterResponse>("$API_DOMAIN/api/manga$chapterUrl").data.id
            .also { chapterIds[chapterUrl] = it }
    }

    /**
     * The translations of [chapterUrl]'s chapter whose comments are kept apart, the current one marked; empty when
     * there is only one, or all share their comments.
     */
    suspend fun getTranslations(chapterUrl: String): List<Translation> {
        val url = "https://host$chapterUrl".toHttpUrl()
        val slug = url.pathSegments.firstOrNull() ?: return emptyList()
        val number = url.queryParameter("number")
        val volume = url.queryParameter("volume")
        val currentBranch = url.queryParameter("branch_id")
        fun find(chapters: List<ChaptersResponse.ChapterDto>) =
            chapters.firstOrNull { it.number == number && it.volume == volume }
        val chapter = chapterLists[slug]?.let(::find)
            ?: find(get<ChaptersResponse>("$API_DOMAIN/api/manga/$slug/chapters").data.also { chapterLists[slug] = it })
            ?: return emptyList()
        if (chapter.branches.size < 2) return emptyList()
        val translations = chapter.branches.map { branch ->
            val branchParam = branch.branchId?.let { "branch_id=$it&" }.orEmpty()
            Translation(
                name = branch.teams.firstOrNull()?.name ?: branch.user?.username ?: "Перевод",
                chapterUrl = "/$slug/chapter?${branchParam}volume=$volume&number=$number",
                isCurrent = branch.branchId?.toString() == currentBranch,
            )
        }.let { list ->
            if (list.none { it.isCurrent }) list.mapIndexed { i, t -> t.copy(isCurrent = i == 0) } else list
        }
        val distinct = translations.distinctBy { getChapterId(it.chapterUrl) }
        return if (distinct.size < 2) emptyList() else distinct
    }

    /**
     * Comments of every translation in [translations] merged in [sort] order and tagged with their translation:
     * the current one's for [pageNumber], the others' for the page [pages] gives them by chapter URL.
     */
    suspend fun getCombinedPageComments(
        translations: List<Translation>,
        chapterUrl: String,
        pageNumber: Int,
        pages: Map<String, Int>,
        sort: CommentSort,
        listPage: Int,
    ): CommentsPage {
        val results = translations.map { translation ->
            val page = (if (translation.isCurrent) pageNumber else pages[translation.chapterUrl])
                ?.takeIf { it >= 1 }
                ?: return@map CommentsPage(emptyList(), hasNextPage = false)
            val url = if (translation.isCurrent) chapterUrl else translation.chapterUrl
            val result = getPageComments(url, page, sort, listPage)
            result.copy(comments = result.comments.map { it.copy(translation = translation.name) })
        }
        val merged = results.flatMap { it.comments }.let { comments ->
            when (sort) {
                CommentSort.Popular -> comments.sortedByDescending { it.comment.likes }
                CommentSort.New -> comments.sortedByDescending { it.comment.createdAtMillis }
            }
        }
        return CommentsPage(merged, hasNextPage = results.any { it.hasNextPage })
    }

    /** The page of [other] that matches [pageNumber] of [chapterUrl], with the reader's own correction. */
    suspend fun matchingPage(chapterUrl: String, pageNumber: Int, other: Translation): Int =
        pageNumber + getPageOffset(chapterUrl, other.chapterUrl) + manualShift(chapterUrl, other.chapterUrl)

    /** The reader's correction to the automatic match between two translations, kept while the app runs. */
    fun manualShift(chapterUrl: String, otherUrl: String): Int = manualShifts["$chapterUrl|$otherUrl"] ?: 0

    fun setManualShift(chapterUrl: String, otherUrl: String, shift: Int) {
        manualShifts["$chapterUrl|$otherUrl"] = shift
    }

    /**
     * How many pages [otherUrl] is ahead of [chapterUrl], found by lining up their first pages by their art:
     * translators add or drop cover and credits pages, and the art is the same under different text.
     */
    suspend fun getPageOffset(chapterUrl: String, otherUrl: String): Int = offsets.getOrPut("$chapterUrl|$otherUrl") {
        coroutineScope {
            val mine = async { pageSignatures(chapterUrl) }
            val theirs = async { pageSignatures(otherUrl) }
            val (a, b) = mine.await() to theirs.await()
            withContext(Dispatchers.Default) { alignPages(a, b) }
        }
    }

    // Images go around the extension's client too, which takes three a second, so pages download in parallel.
    private val imageClient by lazy {
        source.client.newBuilder()
            .apply { interceptors().clear() }
            .dispatcher(Dispatcher().apply { maxRequestsPerHost = PARALLEL_IMAGES })
            .build()
    }

    private suspend fun pageSignatures(chapterUrl: String): List<PageSignature?> = coroutineScope {
        val chapter = SChapter.create().apply {
            url = chapterUrl
            // Extensions read the name too, e.g. to spot paid chapters.
            name = ""
        }
        source.getPageList(chapter).take(COMPARED_PAGES).map { page ->
            async {
                try {
                    val imageUrl = page.imageUrl ?: source.getImageUrl(page)
                    val bytes = imageClient.newCall(GET(imageUrl, imageHeaders)).awaitSuccess().use { it.body.bytes() }
                    withContext(Dispatchers.Default) { pageSignature(bytes) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            }
        }.awaitAll()
    }

    private suspend inline fun <reified T> get(url: String): T {
        val body = apiClient.newCall(GET(url, source.headers)).awaitSuccess().use { it.body.string() }
        return json.decodeFromString(body)
    }

    private companion object {
        val chapterIds = ConcurrentHashMap<String, Long>()
        val commentCache = ConcurrentHashMap<String, Pair<Long, Deferred<CommentsPage>>>()
        val prefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val chapterLists = ConcurrentHashMap<String, List<ChaptersResponse.ChapterDto>>()
        val offsets = ConcurrentHashMap<String, Int>()
        val manualShifts = ConcurrentHashMap<String, Int>()
        val genders = ConcurrentHashMap<Long, Gender>()
    }
}

/** Deeper answers line up at this depth, like on the site, so replies keep a readable width. */
const val MAX_REPLY_DEPTH = 3

/**
 * Orders a root's replies as a thread, each answer right under what it answers and in time order. The site sends
 * them flat; ones whose parent is missing (deleted) hang off the root. Below [MAX_REPLY_DEPTH] a whole branch is
 * listed at that depth in reading order.
 */
private fun threadReplies(root: CommentDto, replies: List<CommentDto>): List<Reply> {
    val ids = replies.mapTo(HashSet()) { it.id }
    val children = replies
        .sortedBy { it.createdAt }
        .groupBy { reply -> reply.parentId?.takeIf { it in ids && it != reply.id } ?: root.id }
    val visited = HashSet<Long>()
    fun branch(parentId: Long): List<CommentDto> = children[parentId].orEmpty()
        .filter { visited.add(it.id) }
        .flatMap { listOf(it) + branch(it.id) }

    val names = (replies + root).associate { it.id to it.user?.username.orEmpty() }
    val result = mutableListOf<Reply>()
    fun visit(parentId: Long, depth: Int, continued: List<Boolean>, ancestors: List<Long>) {
        val shown = if (depth < MAX_REPLY_DEPTH) {
            children[parentId].orEmpty().filter { visited.add(it.id) }
        } else {
            branch(parentId)
        }
        shown.forEachIndexed { i, reply ->
            val isLast = i == shown.lastIndex
            val hasChildren = depth < MAX_REPLY_DEPTH && !children[reply.id].isNullOrEmpty()
            val realParent = reply.parentId?.takeIf { it in ids } ?: root.id
            result += Reply(
                comment = reply.toLibComment(),
                depth = depth,
                isLast = isLast,
                hasChildren = hasChildren,
                continuedLevels = continued,
                replyTo = names[realParent].takeIf { realParent != parentId },
                ancestors = ancestors,
            )
            if (depth < MAX_REPLY_DEPTH) visit(reply.id, depth + 1, continued + !isLast, ancestors + reply.id)
        }
    }
    visit(root.id, 1, emptyList(), emptyList())
    return result
}

@Serializable
private class ChaptersResponse(val data: List<ChapterDto>) {
    @Serializable
    class ChapterDto(val number: String? = null, val volume: String? = null, val branches: List<Branch> = emptyList())

    @Serializable
    class Branch(
        @SerialName("branch_id") val branchId: Int? = null,
        val teams: List<Team> = emptyList(),
        val user: User? = null,
    )

    @Serializable
    class Team(val name: String = "")

    @Serializable
    class User(val username: String = "")
}

@Serializable
private class UserResponse(val data: UserDto) {
    @Serializable
    class UserDto(val gender: GenderDto? = null)

    @Serializable
    class GenderDto(val label: String? = null)
}

@Serializable
private class ChapterResponse(val data: ChapterDto) {
    @Serializable
    class ChapterDto(val id: Long)
}

@Serializable
private class CommentsResponse(val data: Data, val meta: Meta) {
    @Serializable
    class Data(val root: List<CommentDto> = emptyList(), val replies: List<CommentDto> = emptyList())

    @Serializable
    class Meta(@SerialName("has_next_page") val hasNextPage: Boolean = false)
}

@Serializable
private class CommentDto(
    val id: Long,
    @SerialName("root_id") val rootId: Long? = null,
    @SerialName("parent_comment") val parentId: Long? = null,
    val comment: String = "",
    @SerialName("created_at_ts") val createdAt: Long = 0,
    val user: User? = null,
    val votes: Votes? = null,
) {
    @Serializable
    class User(val id: Long? = null, val username: String = "", val avatar: Avatar? = null)

    @Serializable
    class Avatar(val url: String? = null)

    @Serializable
    class Votes(val up: Int = 0, val down: Int = 0)

    fun toLibComment() = LibComment(
        id = id,
        userId = user?.id,
        userName = user?.username.orEmpty(),
        avatarUrl = user?.avatar?.url,
        html = comment,
        likes = votes?.up ?: 0,
        dislikes = votes?.down ?: 0,
        createdAtMillis = createdAt,
    )
}
