package com.sbkubric.robby.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.sbkubric.robby.R
import com.sbkubric.robby.applets.bridge.BridgeRecipients

@Composable
internal fun CallRecipientsField(directory: BridgeRecipients, value: String, onChange: (String) -> Unit) {
    Text(stringResource(R.string.calls_recipients), style = MaterialTheme.typography.titleSmall)
    if (directory.choices.isEmpty()) {
        CallError(R.string.calls_recipients_empty)
        return
    }
    val isSubset = value.startsWith(BridgeRecipients.ONLY)
    val selected = if (isSubset) directory.resolve(value) else emptySet()
    Column(Modifier.selectableGroup()) {
        ChoiceRow(stringResource(R.string.calls_recipients_all), value == BridgeRecipients.ALL) {
            onChange(BridgeRecipients.ALL)
        }
        ChoiceRow(stringResource(R.string.calls_recipients_only), isSubset) {
            if (!isSubset) onChange(BridgeRecipients.ONLY)
        }
    }
    if (isSubset) {
        directory.choices.forEach { account ->
            val checked = account.login in selected
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox) {
                    onChange(directory.only(if (it) selected + account.login else selected - account.login))
                },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked, onCheckedChange = null)
                Text(stringResource(R.string.calls_device_label, account.name, account.login))
            }
        }
    }
    if (directory.resolve(value).isEmpty()) {
        CallError(if (value.isEmpty() || value == BridgeRecipients.ONLY) R.string.calls_recipients_required else R.string.calls_recipients_stale)
    }
}
