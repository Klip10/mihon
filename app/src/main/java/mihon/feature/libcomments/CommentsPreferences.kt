package mihon.feature.libcomments

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

/** Remembers the comment sort and which translation's comments are shown, across pages, chapters and launches. */
class CommentsPreferences(context: Context) {

    private val preferences = context.getSharedPreferences("lib_comments", Context.MODE_PRIVATE)

    var sort: CommentSort
        get() = CommentSort.entries.firstOrNull { it.name == preferences.getString(SORT, null) } ?: CommentSort.Popular
        set(value) = preferences.edit().putString(SORT, value.name).apply()

    /** [TRANSLATION_CURRENT], [TRANSLATION_ALL], or the name of the team picked. */
    var translation: String
        get() = preferences.getString(TRANSLATION, null) ?: TRANSLATION_CURRENT
        set(value) = preferences.edit().putString(TRANSLATION, value).apply()

    companion object {
        const val TRANSLATION_CURRENT = "\u0000current"
        const val TRANSLATION_ALL = "\u0000all"
        private const val SORT = "sort"
        private const val TRANSLATION = "translation"
    }
}

@Composable
fun rememberCommentsPreferences(): CommentsPreferences {
    val context = LocalContext.current.applicationContext
    return remember(context) { CommentsPreferences(context) }
}
