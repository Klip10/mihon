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
import androidx.compose.runtime.mutableStateMapOf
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
        val compared = when {
            combined -> translations.filter { !it.isCurrent }
            other != null -> listOf(other)
            else -> emptyList()
        }
        if (compared.isEmpty()) {
            content(rememberPageCommentsState(repository, chapterUrl, pageNumber))
        } else {
            MatchedTranslations(repository, chapterUrl, pageNumber, compared) { pages ->
                if (combined) {
                    content(rememberCombinedCommentsState(repository, translations, chapterUrl, pageNumber, pages))
                } else {
                    val page = pages.getValue(compared.single().chapterUrl).coerceAtLeast(1)
                    content(rememberPageCommentsState(repository, compared.single().chapterUrl, page))
                }
            }
        }
    }
}

/**
 * Finds which page of each of [translations] matches [pageNumber], shows it with buttons to correct it, and gives
 * [content] those pages by chapter URL.
 */
@Composable
private fun ColumnScope.MatchedTranslations(
    repository: LibCommentsRepository,
    chapterUrl: String,
    pageNumber: Int,
    translations: List<Translation>,
    content: @Composable ColumnScope.(Map<String, Int>) -> Unit,
) {
    val autoOffsets by produceState<Map<String, Int>?>(null, chapterUrl, translations) {
        value = translations.associate { translation ->
            val offset = try {
                repository.getPageOffset(chapterUrl, translation.chapterUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                0
            }
            translation.chapterUrl to offset
        }
    }
    val manual = remember(chapterUrl) { mutableStateMapOf<String, Int>() }
    val offsets = autoOffsets
    if (offsets == null) {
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
    val pages = translations.associate { translation ->
        val shift = manual[translation.chapterUrl] ?: repository.manualShift(chapterUrl, translation.chapterUrl)
        translation.chapterUrl to pageNumber + offsets.getValue(translation.chapterUrl) + shift
    }
    translations.forEach { translation ->
        val page = pages.getValue(translation.chapterUrl)
        val shift = page - pageNumber
        fun correct(by: Int) {
            val current = manual[translation.chapterUrl] ?: repository.manualShift(chapterUrl, translation.chapterUrl)
            val newShift = current + by
            manual[translation.chapterUrl] = newShift
            repository.setManualShift(chapterUrl, translation.chapterUrl, newShift)
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 16.dp),
        ) {
            Text(
                text = buildString {
                    if (translations.size > 1) append("${translation.name}: ")
                    append(if (page >= 1) "их стр. $page" else "нет такой страницы")
                    if (shift != 0) append(" (сдвиг ${if (shift > 0) "+" else ""}$shift)")
                },
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { if (page > 0) correct(-1) }) { Text("−1") }
            TextButton(onClick = { correct(1) }) { Text("+1") }
        }
    }
    content(pages)
}
