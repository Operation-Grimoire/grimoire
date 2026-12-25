package io.grimoire.app.ui.component

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.grimoire.app.R
import io.grimoire.app.data.local.entity.CategoryEntity

/** What the database calls the built-in category until the user names it. English in every language, and never shown. */
private const val ORIGINAL_NAME = "Default"

/**
 * The name to show for a category, everywhere in the app. Novels without a category are in the
 * built-in one, and that is what it is called ([uncategorized]) as long as the user has not named it.
 * The stored name stays what it is, for backups too.
 */
internal fun CategoryEntity.shownName(uncategorized: String): String =
    if (isDefault && name == ORIGINAL_NAME) uncategorized else name

@Composable
internal fun CategoryEntity.shownName(): String = shownName(stringResource(R.string.category_uncategorized))

/**
 * The name to store when [typed] is saved in a field that started with [shown], or null when there is
 * nothing to store. A field that was left as it was must not make a name out of a translated word.
 */
internal fun changedCategoryName(typed: String, shown: String): String? =
    typed.trim().takeIf { it.isNotEmpty() && it != shown.trim() }
