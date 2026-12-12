package mihon.feature.libcomments

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

/**
 * Comments of a page with a chip per translation of the chapter, when translations keep their own comments.
 * Another translation's page is matched through [LibCommentsRepository.getPageOffset] and can be nudged by hand.
 */
@Composable
fun TranslationComments(
    repository: LibCommentsRepository,
    chapterUrl: String,
    pageNumber: Int,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.(PageCommentsState) -> Unit,
) {
    val translations by produceState(emptyList<Translation>(), chapterUrl) {
        value = try {
            repository.getTranslations(chapterUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }
    val preferences = rememberCommentsPreferences()
    var picked by remember { mutableStateOf(preferences.translation) }
    val other = translations.firstOrNull { !it.isCurrent && it.name == picked }
    val combined = picked == CommentsPreferences.TRANSLATION_ALL && translations.size > 1
    fun pick(choice: String) {
        picked = choice
        preferences.translation = choice
    }
    // Never shrink while switching or reloading, so the page above doesn't jump back into view.
    val density = LocalDensity.current
    var minHeight by remember(chapterUrl, pageNumber) { mutableStateOf(0.dp) }

    Column(
        modifier = modifier
            .heightIn(min = minHeight)
            .onSizeChanged { size ->
                val height = with(density) { size.height.toDp() }
                if (height > minHeight) minHeight = height
            },
    ) {
        if (translations.size > 1) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            ) {
                FilterChip(
                    selected = combined,
                    onClick = { pick(CommentsPreferences.TRANSLATION_ALL) },
                    label = { Text("Все вместе") },
                )
                translations.forEach { translation ->
                    FilterChip(
                        selected = if (translation.isCurrent) other == null && !combined else other == translation,
                        onClick = {
                            val choice = if (translation.isCurrent) {
                                CommentsPreferences.TRANSLATION_CURRENT
                            } else {
                                translation.name
                            }
                            pick(choice)
                        },
                        label = {
                            Text(if (translation.isCurrent) "${translation.name} · этот" else translation.name)
                        },
                    )
                }
            }
        }
        if (combined) {
            content(rememberCombinedCommentsState(repository, translations, chapterUrl, pageNumber))
        } else if (other == null) {
            content(rememberPageCommentsState(repository, chapterUrl, pageNumber))
        } else {
            OtherTranslationComments(repository, chapterUrl, other, pageNumber, content)
        }
    }
}

@Composable
private fun ColumnScope.OtherTranslationComments(
    repository: LibCommentsRepository,
    chapterUrl: String,
    other: Translation,
    pageNumber: Int,
    content: @Composable ColumnScope.(PageCommentsState) -> Unit,
) {
    val offset by produceState<Int?>(null, other.chapterUrl) {
        value = try {
            repository.getPageOffset(chapterUrl, other.chapterUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            0
        }
    }
    var manualShift by remember(other.chapterUrl) { mutableIntStateOf(0) }
    val autoOffset = offset
    if (autoOffset == null) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(16.dp),
        ) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp))
            Text(
                text = "Сопоставляю страницы переводов…",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(start = 12.dp),
            )
        }
        return
    }
    val shift = autoOffset + manualShift
    val theirPage = (pageNumber + shift).coerceAtLeast(1)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(horizontal = 16.dp),
    ) {
        Text(
            text = buildString {
                append("Их стр. $theirPage")
                if (shift != 0) append(" (сдвиг ${if (shift > 0) "+" else ""}$shift)")
            },
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = { if (theirPage > 1) manualShift-- }) { Text("−1") }
        TextButton(onClick = { manualShift++ }) { Text("+1") }
    }
    content(rememberPageCommentsState(repository, other.chapterUrl, theirPage))
}
