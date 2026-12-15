package mihon.feature.libcomments

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import eu.kanade.presentation.util.relativeTimeSpanString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Headers
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import kotlin.math.abs

/** Comments of a chapter page or a manga, with paging, sort and replies. */
@Stable
class PageCommentsState(
    val repository: LibCommentsRepository,
    val title: String,
    private val scope: CoroutineScope,
    private val preferences: CommentsPreferences,
    private val load: suspend (sort: CommentSort, listPage: Int) -> CommentsPage,
) {
    var sort by mutableStateOf(preferences.sort)
        private set
    val comments = mutableStateListOf<RootComment>()
    var isLoading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var hasNextPage by mutableStateOf(true)
        private set

    /** How many replies each expanded root shows; long threads open a few at a time. */
    val shownReplies = mutableStateMapOf<Long, Int>()

    private var listPage = 0
    private var loadJob: Job? = null

    fun changeSort(newSort: CommentSort) {
        if (newSort == sort) return
        sort = newSort
        preferences.sort = newSort
        reload()
    }

    fun reload() {
        loadJob?.cancel()
        isLoading = false
        comments.clear()
        shownReplies.clear()
        collapsed.clear()
        listPage = 0
        hasNextPage = true
        error = null
        loadMore()
    }

    fun loadMore() {
        if (isLoading || !hasNextPage) return
        isLoading = true
        loadJob = scope.launch {
            try {
                val result = load(sort, listPage + 1)
                listPage++
                comments.addAll(result.comments.filter { new -> comments.none { it.comment.id == new.comment.id } })
                hasNextPage = result.hasNextPage
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
                hasNextPage = false
            }
            isLoading = false
        }
    }

    fun toggleReplies(commentId: Long) {
        if (shownReplies.remove(commentId) == null) shownReplies[commentId] = REPLIES_STEP
    }

    /** Replies whose own answers are folded away by a tap on their thread line. */
    val collapsed = mutableStateMapOf<Long, Boolean>()

    fun collapseBranch(replyId: Long) {
        collapsed[replyId] = true
    }

    fun expandBranch(replyId: Long) {
        collapsed.remove(replyId)
    }

    fun showMoreReplies(commentId: Long) {
        shownReplies[commentId] = (shownReplies[commentId] ?: 0) + REPLIES_STEP
    }
}

@Composable
fun rememberPageCommentsState(
    repository: LibCommentsRepository,
    chapterUrl: String,
    pageNumber: Int,
): PageCommentsState {
    val scope = rememberCoroutineScope()
    val preferences = rememberCommentsPreferences()
    val state = remember(chapterUrl, pageNumber) {
        PageCommentsState(repository, "Комментарии · стр. $pageNumber", scope, preferences) { sort, listPage ->
            repository.getPageComments(chapterUrl, pageNumber, sort, listPage)
        }
    }
    LaunchedEffect(state) { state.reload() }
    return state
}

@Composable
fun rememberCombinedCommentsState(
    repository: LibCommentsRepository,
    translations: List<Translation>,
    chapterUrl: String,
    pageNumber: Int,
    pages: Map<String, Int>,
): PageCommentsState {
    val scope = rememberCoroutineScope()
    val preferences = rememberCommentsPreferences()
    val state = remember(translations, chapterUrl, pageNumber, pages) {
        val title = "Комментарии · стр. $pageNumber · все переводы"
        PageCommentsState(repository, title, scope, preferences) { sort, listPage ->
            repository.getCombinedPageComments(translations, chapterUrl, pageNumber, pages, sort, listPage)
        }
    }
    LaunchedEffect(state) { state.reload() }
    return state
}

@Composable
fun rememberMangaCommentsState(repository: LibCommentsRepository, mangaUrl: String): PageCommentsState {
    val scope = rememberCoroutineScope()
    val preferences = rememberCommentsPreferences()
    val state = remember(mangaUrl) {
        PageCommentsState(repository, "Комментарии к тайтлу", scope, preferences) { sort, listPage ->
            repository.getMangaComments(mangaUrl, sort, listPage)
        }
    }
    LaunchedEffect(state) { state.reload() }
    return state
}

@Composable
fun CommentsList(
    state: PageCommentsState,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
) {
    LazyColumn(modifier = modifier, contentPadding = contentPadding) {
        commentsItems(state)
    }
}

private fun LazyListScope.commentsItems(state: PageCommentsState) {
    item(key = "header") {
        CommentsHeader(state)
    }
    items(state.comments, key = { it.comment.id }) { root ->
        RootCommentItem(root, state)
    }
    item(key = "footer") {
        LaunchedEffect(state.comments.size) {
            if (state.comments.isNotEmpty()) state.loadMore()
        }
        CommentsFooter(state, showLoadMore = false)
    }
}

/**
 * Non-lazy comments for places that already scroll, like under a page. More are loaded on request, since a
 * footer that loads by being composed would fetch every page at once here.
 */
@Composable
fun CommentsColumn(state: PageCommentsState, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        CommentsHeader(state)
        state.comments.forEach { root ->
            key(root.comment.id) {
                RootCommentItem(root, state)
            }
        }
        CommentsFooter(state, showLoadMore = true)
    }
}

private const val REPLIES_STEP = 10

private val ROOT_AVATAR = 36.dp
private val REPLY_AVATAR = 28.dp
private val REPLY_INDENT = 30.dp
private val ITEM_START = 16.dp
private val ITEM_TOP = 8.dp

/** Center of the avatar of a comment at [depth], 0 being the root; tree lines run down from here. */
private fun avatarCenterX(depth: Int): Dp =
    if (depth == 0) ITEM_START + ROOT_AVATAR / 2 else ITEM_START + REPLY_INDENT * depth + REPLY_AVATAR / 2

@Composable
private fun RootCommentItem(root: RootComment, state: PageCommentsState) {
    val shown = state.shownReplies[root.comment.id]
    val lineColor = MaterialTheme.colorScheme.outline
    val rootId = root.comment.id
    Column {
        CommentItem(
            comment = root.comment,
            repository = state.repository,
            translation = root.translation,
            modifier = Modifier
                .drawBehind {
                    if (shown != null) drawLineDown(avatarCenterX(0), ITEM_TOP + ROOT_AVATAR, lineColor)
                }
                .threadLineTaps(listOf(avatarCenterX(0) to rootId).takeIf { shown != null }.orEmpty()) {
                    state.toggleReplies(rootId)
                },
        )
        if (root.replies.isNotEmpty()) {
            if (shown != null) {
                root.replies.take(shown)
                    .filter { reply -> reply.ancestors.none { state.collapsed[it] == true } }
                    .forEach { reply ->
                        ReplyItem(
                            reply = reply,
                            rootId = rootId,
                            hiddenAnswers = if (state.collapsed[reply.comment.id] == true) {
                                root.replies.count { reply.comment.id in it.ancestors }
                            } else {
                                0
                            },
                            state = state,
                            lineColor = lineColor,
                        )
                    }
            }
            Row(modifier = Modifier.padding(start = 52.dp)) {
                if (shown != null && shown < root.replies.size) {
                    TextButton(onClick = { state.showMoreReplies(rootId) }) {
                        Text("Ещё ответы (${root.replies.size - shown})")
                    }
                }
                TextButton(onClick = { state.toggleReplies(rootId) }) {
                    Text(if (shown != null) "Скрыть ответы" else "Показать ответы (${root.replies.size})")
                }
            }
        }
    }
}

/**
 * A reply with its tree lines. Tapping a line folds the branch it belongs to; the root's line folds all replies.
 * [hiddenAnswers] is how many answers under this reply are folded away, 0 when it isn't folded.
 */
@Composable
private fun ReplyItem(
    reply: Reply,
    rootId: Long,
    hiddenAnswers: Int,
    state: PageCommentsState,
    lineColor: Color,
) {
    val folded = hiddenAnswers > 0
    val shownReply = if (folded) reply.copy(hasChildren = false) else reply
    // The owner of the line at each depth: the root at 0, then the replies this one hangs under, then itself.
    val owners = listOf(rootId) + reply.ancestors + reply.comment.id
    val lines = buildList {
        reply.continuedLevels.forEachIndexed { depth, continued ->
            if (continued) add(avatarCenterX(depth) to owners[depth])
        }
        add(avatarCenterX(reply.depth - 1) to owners[reply.depth - 1])
        if (shownReply.hasChildren) add(avatarCenterX(reply.depth) to reply.comment.id)
    }
    Column(
        modifier = Modifier
            .drawBehind { drawReplyConnectors(shownReply, lineColor) }
            .threadLineTaps(lines) { owner ->
                if (owner == rootId) state.toggleReplies(rootId) else state.collapseBranch(owner)
            },
    ) {
        CommentItem(
            comment = reply.comment,
            repository = state.repository,
            horizontalPadding = ITEM_START + REPLY_INDENT * reply.depth,
            avatarSize = REPLY_AVATAR,
            replyTo = reply.replyTo,
        )
        if (folded) {
            TextButton(
                onClick = { state.expandBranch(reply.comment.id) },
                modifier = Modifier.padding(start = ITEM_START + REPLY_INDENT * reply.depth),
            ) {
                Text("Развернуть ветку ($hiddenAnswers)")
            }
        }
    }
}

/** Calls [onTap] with the owner of the thread line tapped, if a tap lands close enough to one of [lines]. */
private fun Modifier.threadLineTaps(lines: List<Pair<Dp, Long>>, onTap: (Long) -> Unit): Modifier =
    if (lines.isEmpty()) {
        this
    } else {
        pointerInput(lines) {
            detectTapGestures { offset ->
                val slop = 12.dp.toPx()
                lines.minByOrNull { (x, _) -> abs(x.toPx() - offset.x) }
                    ?.takeIf { (x, _) -> abs(x.toPx() - offset.x) <= slop }
                    ?.let { (_, owner) -> onTap(owner) }
            }
        }
    }

private fun DrawScope.drawLineDown(x: Dp, fromY: Dp, color: Color) {
    drawLine(color, Offset(x.toPx(), fromY.toPx()), Offset(x.toPx(), size.height), strokeWidth = 1.5.dp.toPx())
}

/**
 * Tree lines for one reply row: lines of ancestors that continue below, an elbow from the parent into this
 * reply's avatar (straight through when siblings follow), and a line down to this reply's own answers.
 */
private fun DrawScope.drawReplyConnectors(reply: Reply, color: Color) {
    val stroke = 1.5.dp.toPx()
    reply.continuedLevels.forEachIndexed { index, continued ->
        if (continued) {
            val x = avatarCenterX(index).toPx()
            drawLine(color, Offset(x, 0f), Offset(x, size.height), strokeWidth = stroke)
        }
    }
    val x = avatarCenterX(reply.depth - 1).toPx()
    val avatarCenterY = (ITEM_TOP + REPLY_AVATAR / 2).toPx()
    val avatarLeft = (ITEM_START + REPLY_INDENT * reply.depth).toPx()
    val radius = 10.dp.toPx()
    val elbow = Path().apply {
        moveTo(x, 0f)
        lineTo(x, avatarCenterY - radius)
        quadraticTo(x, avatarCenterY, x + radius, avatarCenterY)
        lineTo(avatarLeft, avatarCenterY)
    }
    drawPath(elbow, color, style = Stroke(width = stroke))
    if (!reply.isLast) drawLine(color, Offset(x, 0f), Offset(x, size.height), strokeWidth = stroke)
    if (reply.hasChildren) drawLineDown(avatarCenterX(reply.depth), ITEM_TOP + REPLY_AVATAR, color)
}

@Composable
private fun CommentsFooter(state: PageCommentsState, showLoadMore: Boolean) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        when {
            state.isLoading -> CircularProgressIndicator(modifier = Modifier.size(24.dp))
            state.error != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(state.error!!, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = state::reload) { Text("Повторить") }
            }
            state.comments.isEmpty() -> Text(
                "Комментариев пока нет",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            showLoadMore && state.hasNextPage -> TextButton(onClick = state::loadMore) {
                Text("Ещё комментарии")
            }
        }
    }
}

@Composable
private fun CommentsHeader(state: PageCommentsState) {
    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(
            text = state.title,
            style = MaterialTheme.typography.titleMedium,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = state.sort == CommentSort.Popular,
                onClick = { state.changeSort(CommentSort.Popular) },
                label = { Text("Популярные") },
            )
            FilterChip(
                selected = state.sort == CommentSort.New,
                onClick = { state.changeSort(CommentSort.New) },
                label = { Text("Новые") },
            )
        }
    }
}

/** Tapping the avatar briefly shows the gender set in the user's profile, or a dash when it isn't set. */
@Composable
private fun GenderAvatar(
    avatarRequest: ImageRequest,
    userId: Long?,
    repository: LibCommentsRepository,
    size: Dp,
) {
    val scope = rememberCoroutineScope()
    var badge by remember { mutableStateOf<Gender?>(null) }
    var showing by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(enabled = userId != null) {
                if (userId == null || showing) return@clickable
                showing = true
                scope.launch {
                    badge = try {
                        repository.getUserGender(userId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Gender.Unknown
                    }
                    delay(1500)
                    showing = false
                    badge = null
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        AsyncImage(
            model = avatarRequest,
            contentDescription = null,
            modifier = Modifier.matchParentSize(),
        )
        if (showing) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(Color.Black.copy(alpha = 0.6f)),
                contentAlignment = Alignment.Center,
            ) {
                when (badge) {
                    null -> CircularProgressIndicator(modifier = Modifier.size(16.dp), color = Color.White)
                    Gender.Male -> Text("♂", color = Color(0xFF64B5F6), style = MaterialTheme.typography.titleLarge)
                    Gender.Female -> Text("♀", color = Color(0xFFF48FB1), style = MaterialTheme.typography.titleLarge)
                    Gender.Unknown -> Text("—", color = Color.White, style = MaterialTheme.typography.titleLarge)
                }
            }
        }
    }
}

@Composable
private fun CommentItem(
    comment: LibComment,
    repository: LibCommentsRepository,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = ITEM_START,
    avatarSize: Dp = ROOT_AVATAR,
    replyTo: String? = null,
    translation: String? = null,
) {
    val imageHeaders = repository.imageHeaders
    val context = LocalContext.current
    val avatarRequest = remember(comment.avatarUrl) {
        ImageRequest.Builder(context)
            .data(comment.avatarUrl)
            .httpHeaders(imageHeaders.toNetworkHeaders())
            .build()
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = horizontalPadding, end = 16.dp, top = ITEM_TOP, bottom = 8.dp),
    ) {
        GenderAvatar(avatarRequest, comment.userId, repository, avatarSize)
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            val dateColor = MaterialTheme.colorScheme.onSurfaceVariant
            val dateFont = MaterialTheme.typography.labelSmall.fontSize
            if (replyTo != null) {
                Text(
                    text = "↪ $replyTo",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            // One text, so a long name wraps whole and the date follows it instead of floating beside it.
            Text(
                text = buildAnnotatedString {
                    append(comment.userName)
                    append("  ")
                    withStyle(SpanStyle(color = dateColor, fontSize = dateFont)) {
                        append(relativeTimeSpanString(comment.createdAtMillis))
                        if (translation != null) append(" · $translation")
                    }
                },
                style = MaterialTheme.typography.labelLarge,
            )
            CommentText(comment.html, imageHeaders)
            Text(
                text = "▲ ${comment.likes}   ▼ ${comment.dislikes}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

private const val SPOILER_SCHEME = "spoiler:"
private const val HIDE_SPOILER_SCHEME = "hidespoiler:"

// Relative image paths in comments point at the site's image host.
private const val IMAGE_BASE_URL = "https://cover.imglib.info/"

private class CommentContent(val text: AnnotatedString, val images: List<String>)

/**
 * Hides the site's spoiler blocks behind a tappable label until the reader opens them, and shows the
 * comment's images under its text, since text can't hold them.
 */
@Composable
private fun CommentText(html: String, imageHeaders: Headers) {
    var revealed by remember(html) { mutableStateOf(emptySet<Int>()) }
    val uriHandler = LocalUriHandler.current
    val hiddenStyle = SpanStyle(
        color = MaterialTheme.colorScheme.onTertiaryContainer,
        background = MaterialTheme.colorScheme.tertiaryContainer,
    )
    val content = remember(html, revealed, hiddenStyle) {
        val body = Jsoup.parseBodyFragment(html, IMAGE_BASE_URL).body()
        body.select(".spoiler-node")
            .filter { spoiler -> spoiler.parents().none { it.hasClass("spoiler-node") } }
            .forEachIndexed { i, spoiler ->
                if (i in revealed) {
                    // Still a link, so a tap hides it again.
                    val link = Element("a").attr("href", "$HIDE_SPOILER_SCHEME$i")
                    link.appendChildren(spoiler.childNodes())
                    spoiler.replaceWith(link)
                } else {
                    val title = spoiler.attr("data-spoiler-text").ifBlank { "Спойлер" }
                    spoiler.replaceWith(
                        Element("a").attr("href", "$SPOILER_SCHEME$i").text("\u00A0$title\u00A0"),
                    )
                }
            }
        val images = body.select("img").mapNotNull { img ->
            img.absUrl("src").takeIf { it.isNotBlank() }.also { img.remove() }
        }
        body.select("p").filter { !it.hasText() && it.children().isEmpty() }.forEach { it.remove() }
        val text = AnnotatedString.fromHtml(
            htmlString = body.html(),
            linkStyles = TextLinkStyles(style = hiddenStyle),
            linkInteractionListener = { link ->
                val url = (link as? LinkAnnotation.Url)?.url ?: return@fromHtml
                val shown = url.removePrefix(SPOILER_SCHEME).toIntOrNull()
                val hidden = url.removePrefix(HIDE_SPOILER_SCHEME).toIntOrNull()
                if (url.startsWith(SPOILER_SCHEME) && shown != null) {
                    revealed = revealed + shown
                } else if (url.startsWith(HIDE_SPOILER_SCHEME) && hidden != null) {
                    revealed = revealed - hidden
                } else {
                    uriHandler.openUri(url)
                }
            },
        )
        CommentContent(text.subSequence(0, text.text.trimEnd().length), images)
    }
    if (content.text.isNotEmpty()) {
        Text(text = content.text, style = MaterialTheme.typography.bodyMedium)
    }
    val context = LocalContext.current
    content.images.forEach { url ->
        val request = remember(url) {
            ImageRequest.Builder(context)
                .data(url)
                .httpHeaders(imageHeaders.toNetworkHeaders())
                .build()
        }
        AsyncImage(
            model = request,
            contentDescription = null,
            contentScale = ContentScale.Fit,
            alignment = Alignment.CenterStart,
            modifier = Modifier
                .padding(top = 4.dp)
                .heightIn(max = 280.dp)
                .clip(RoundedCornerShape(8.dp)),
        )
    }
}

private fun Headers.toNetworkHeaders(): NetworkHeaders =
    NetworkHeaders.Builder()
        .apply { forEach { (name, value) -> set(name, value) } }
        .build()

/** Pure black themes would leave comments on black, which reads poorly under pages; lift them to a dark grey. */
@Composable
fun commentsBackgroundColor(): Color {
    val colors = MaterialTheme.colorScheme
    return if (colors.surface.luminance() < 0.02f) Color(0xFF1E1F22) else colors.surfaceContainerHigh
}
