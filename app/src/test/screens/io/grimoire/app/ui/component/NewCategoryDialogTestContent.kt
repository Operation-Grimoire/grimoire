package io.grimoire.app.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.grimoire.app.R

/**
 * The New category dialog's content without its Dialog window, built from the dialog's own title,
 * field, and buttons, where a focused text field never comes to rest in Robolectric.
 */
@Composable
internal fun NewCategoryDialogContent(
    onCreate: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state = rememberNewCategoryFormState(onCreate)
    Surface(
        shape = AlertDialogDefaults.shape,
        color = AlertDialogDefaults.containerColor,
        tonalElevation = AlertDialogDefaults.TonalElevation,
        modifier = modifier.widthIn(min = 280.dp, max = 560.dp),
    ) {
        Column(Modifier.padding(24.dp)) {
            Text(
                text = stringResource(R.string.library_new_category),
                style = MaterialTheme.typography.headlineSmall,
                color = AlertDialogDefaults.titleContentColor,
            )
            Spacer(Modifier.height(16.dp))
            NewCategoryNameField(state)
            Spacer(Modifier.height(24.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                NewCategoryBackButton(onDismiss)
                NewCategorySaveButton(state)
            }
        }
    }
}
