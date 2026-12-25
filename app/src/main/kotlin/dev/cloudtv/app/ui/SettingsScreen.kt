@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package dev.cloudtv.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import dev.cloudtv.app.AppSettings
import dev.cloudtv.app.R

/** One online account. [address] is null when it is not connected. */
data class AccountRow(val id: String, val name: Int, val icon: Int, val address: String?)

class SettingsActions(
    val back: () -> Unit = {},
    val name: (String) -> Unit = {},
    val idle: (Int) -> Unit = {},
    val disconnect: (id: String) -> Unit = {},
    /** Null where Android has no language setting for a single app. */
    val language: (() -> Unit)? = null,
)

private val IdleChoices = listOf(30 to R.string.idle_30, 60 to R.string.idle_60, 180 to R.string.idle_180, 0 to R.string.idle_never)

@Composable
fun SettingsScreen(
    name: String,
    defaultName: String,
    idleMinutes: Int,
    accounts: List<AccountRow>,
    version: String,
    actions: SettingsActions,
) {
    var licences by rememberSaveable { mutableStateOf(false) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings)) },
                navigationIcon = {
                    IconButton(actions.back) { Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back)) }
                },
            )
        },
    ) { inner ->
        Column(
            Modifier.padding(inner).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).widthIn(max = 640.dp),
            verticalArrangement = Arrangement.spacedBy(32.dp),
        ) {
            NameField(name, defaultName, actions.name)
            Section(R.string.settings_idle) {
                FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IdleChoices.forEach { (minutes, label) ->
                        FilterChip(
                            idleMinutes == minutes, { actions.idle(minutes) }, { Text(stringResource(label)) },
                            Modifier.semantics { role = Role.RadioButton },
                        )
                    }
                }
                Quiet(R.string.settings_idle_detail)
            }
            if (accounts.isNotEmpty()) Section(R.string.settings_accounts) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    accounts.forEachIndexed { index, account ->
                        GroupRow(
                            account.icon, stringResource(account.name), account.address ?: stringResource(R.string.not_connected),
                            groupShape(index, accounts.size), detailOnOneLine = true,
                        ) {
                            if (account.address != null) TextButton({ actions.disconnect(account.id) }) { Text(stringResource(R.string.disconnect)) }
                        }
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                val count = if (actions.language != null) 2 else 1
                actions.language?.let {
                    PlainRow(R.string.settings_language, R.string.settings_language_detail, groupShape(0, count), it)
                }
                PlainRow(R.string.settings_licences, null, groupShape(count - 1, count)) { licences = true }
            }
            Column(Modifier.padding(bottom = 32.dp).navigationBarsPadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Quiet(R.string.settings_about_network)
                Text(
                    stringResource(R.string.settings_version, version), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    if (licences) Licences { licences = false }
}

@Composable
private fun NameField(name: String, defaultName: String, save: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(name) }
    val focus = LocalFocusManager.current
    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it.take(AppSettings.MAX_NAME)
            save(text)
        },
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        label = { Text(stringResource(R.string.settings_name)) },
        placeholder = { Text(defaultName) },
        supportingText = { Text(stringResource(R.string.settings_name_detail)) },
        singleLine = true,
        shape = MaterialTheme.shapes.medium,
        keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions { focus.clearFocus() },
    )
}

@Composable
private fun Section(title: Int, content: @Composable () -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Text(stringResource(title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    content()
}

@Composable
private fun Quiet(text: Int) =
    Text(stringResource(text), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun PlainRow(title: Int, detail: Int?, shape: Shape, onClick: () -> Unit) =
    Surface(onClick, shape = shape, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            if (detail != null) Quiet(detail)
        }
    }

@Composable
private fun Licences(onDismiss: () -> Unit) {
    val resources = LocalResources.current
    val text = remember { resources.openRawResource(R.raw.licences).bufferedReader().use { it.readText() } }
    AlertDialog(
        onDismiss,
        confirmButton = { TextButton(onDismiss) { Text(stringResource(R.string.back)) } },
        title = { Text(stringResource(R.string.settings_licences)) },
        text = { Text(text, Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall) },
    )
}
