package mihon.feature.libcomments

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.concurrent.ConcurrentHashMap

/** Sites of the "Lib" group (MangaLib, HentaiLib, SlashLib) share one comments API. */
private val LIB_HOSTS = listOf("mangalib", "hentailib", "slashlib", "yaoilib")

// The extension's default API domain; its client adds the user's token only for requests to it.
private const val API_DOMAIN = "https://api.cdnlibs.org"

fun Source?.isLibSource(): Boolean {
    val source = this as? HttpSource ?: return false
    val host = runCatching { source.baseUrl.lowercase() }.getOrDefault("")
    return LIB_HOSTS.any { it in host || it in source.name.lowercase() }
}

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
    ): CommentsPage = getComments(
        postId = getChapterId(chapterUrl),
        postType = "chapter",
        sort = sort,
        listPage = listPage,
        pageNumber = pageNumber,
    )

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

    private suspend inline fun <reified T> get(url: String): T {
        val body = source.client.newCall(GET(url, source.headers)).awaitSuccess().use { it.body.string() }
        return json.decodeFromString(body)
    }

    private companion object {
        val chapterIds = ConcurrentHashMap<String, Long>()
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
