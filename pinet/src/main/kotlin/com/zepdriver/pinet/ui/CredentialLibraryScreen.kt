package com.zepdriver.pinet.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.zepdriver.pinet.R
import com.zepdriver.pinet.data.CredentialView
import com.zepdriver.pinet.vm.PiNetViewModel

/**
 * Manage the credentials the app tries automatically when a Pi is found: turn the
 * sweep on or off, enable or disable each entry, delete the ones you added, and add
 * your own. Reached from the connect screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CredentialLibraryScreen(vm: PiNetViewModel, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val ui by vm.library.collectAsStateWithLifecycle()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.cred_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                    }
                },
            )
        },
    ) { padding ->
        ScreenColumn(Modifier.padding(padding).consumeWindowInsets(padding)) {
            SectionCard(null) {
                Hint(stringResource(R.string.cred_intro))
                SwitchRow(
                    label = stringResource(R.string.cred_autotry),
                    checked = ui.autoTryEnabled,
                    onCheckedChange = vm::setAutoTryEnabled,
                    hint = stringResource(R.string.cred_autotry_hint),
                )
            }

            SectionCard(stringResource(R.string.cred_list_title)) {
                if (ui.entries.isEmpty()) {
                    Hint(stringResource(R.string.cred_empty))
                } else {
                    ui.entries.forEachIndexed { index, entry ->
                        if (index > 0) HorizontalDivider()
                        CredentialRow(entry, vm)
                    }
                }
            }

            AddCredentialCard(vm)
        }
    }
}

@Composable
private fun CredentialRow(entry: CredentialView, vm: PiNetViewModel) {
    var confirmDelete by rememberSaveable(entry.id) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(entry.display, style = MaterialTheme.typography.bodyLarge)
            // Show the user name as a subtitle when a label is standing in as the title.
            if (entry.label != null) Hint(stringResource(R.string.cred_user_format, entry.username))
            if (entry.builtIn) Hint(stringResource(R.string.cred_builtin))
        }
        Switch(
            checked = entry.enabled,
            onCheckedChange = { vm.setCredentialEnabled(entry.id, it) },
        )
        if (!entry.builtIn) {
            IconButton(onClick = { confirmDelete = true }) {
                Icon(Icons.Default.Delete, stringResource(R.string.cred_delete))
            }
        }
    }
    if (confirmDelete) {
        ConfirmDialog(
            title = stringResource(R.string.cred_delete),
            text = stringResource(R.string.cred_delete_text, entry.display),
            confirmLabel = stringResource(R.string.cred_delete),
            onConfirm = {
                confirmDelete = false
                vm.removeCredential(entry.id)
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

@Composable
private fun AddCredentialCard(vm: PiNetViewModel) {
    var label by rememberSaveable { mutableStateOf("") }
    var user by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    SectionCard(stringResource(R.string.cred_add_title)) {
        TextInput(value = label, onValueChange = { label = it }, label = stringResource(R.string.cred_label))
        TextInput(value = user, onValueChange = { user = it }, label = stringResource(R.string.field_user))
        PasswordInput(value = password, onValueChange = { password = it }, label = stringResource(R.string.field_password))
        Button(
            onClick = {
                vm.addCredential(user, password, label)
                label = ""
                user = ""
                password = ""
            },
            enabled = user.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.cred_add)) }
    }
}
