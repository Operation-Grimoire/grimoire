package io.grimoire.app.ui.component

import io.grimoire.ui.icon.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.ui.screen.library.HiddenCategoriesUnlock
import io.grimoire.app.ui.screen.library.HiddenCategoriesUnlockButton
import io.grimoire.app.ui.screen.library.HiddenCategoriesUnlockForm
import io.grimoire.app.ui.screen.library.rememberHiddenCategoriesUnlockState

/**
 * Selection dialog for moving [count] novels to a category. Tap a row to apply. When
 * [showCurrent] is true, the row matching [currentCategoryId] (or the default category if it is
 * null) carries a check.
 *
 * Pass [unlock] while hidden categories are locked: the last row then swaps this dialog to the
 * PIN step and back, instead of stacking a second dialog on it. [onUnlockClick] is the older
 * form, where the caller shows its own unlock dialog.
 *
 * A dialog, not a bottom sheet: the list is lazy and height-capped, and it can
 * be opened from inside other sheets (the quick view) without stacking scrims.
 */
@Composable
fun MoveToCategorySheet(
    categories: List<CategoryEntity>,
    count: Int,
    onSelect: (Long?) -> Unit,
    onDismiss: () -> Unit,
    currentCategoryId: Long? = null,
    showCurrent: Boolean = false,
    onUnlockClick: (() -> Unit)? = null,
    unlock: HiddenCategoriesUnlock? = null,
) {
    var unlocking by rememberSaveable { mutableStateOf(false) }
    if (unlocking && unlock != null) {
        val state = rememberHiddenCategoriesUnlockState(unlock, onUnlocked = { unlocking = false })
        AlertDialog(
            onDismissRequest = { unlocking = false },
            title = { Text(stringResource(R.string.unlock_hidden_categories)) },
            text = { HiddenCategoriesUnlockForm(state, unlock.biometricEnabled) },
            confirmButton = { HiddenCategoriesUnlockButton(state) },
            dismissButton = {
                TextButton(onClick = { unlocking = false }) { Text(stringResource(R.string.action_back)) }
            },
        )
        return
    }

    val currentCategoryLabel = stringResource(R.string.current_category)
    val openUnlock = if (unlock != null) ({ unlocking = true }) else onUnlockClick
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.move_to_category_title)) },
        text = {
            Column {
                if (count > 1) {
                    Text(
                        text = pluralStringResource(R.plurals.novel_count, count, count),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(categories, key = { it.id }) { cat ->
                        val targetId = if (cat.isDefault) null else cat.id
                        val isCurrent = showCurrent && (
                            if (cat.isDefault) currentCategoryId == null
                            else currentCategoryId == cat.id
                        )
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            headlineContent = { Text(cat.name) },
                            trailingContent = if (isCurrent) {
                                {
                                    Icon(
                                        AppIcons.Check,
                                        contentDescription = currentCategoryLabel,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            } else null,
                            modifier = Modifier.clickable { onSelect(targetId) },
                        )
                    }
                    if (openUnlock != null) {
                        item(key = "unlock") {
                            ListItem(
                                colors = ListItemDefaults.colors(
                                    containerColor = Color.Transparent,
                                    headlineColor = MaterialTheme.colorScheme.primary,
                                ),
                                headlineContent = { Text(stringResource(R.string.unlock_hidden_categories)) },
                                modifier = Modifier.clickable { openUnlock() },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}
