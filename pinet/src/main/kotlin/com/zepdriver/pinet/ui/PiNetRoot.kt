package com.zepdriver.pinet.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.zepdriver.pinet.R
import com.zepdriver.pinet.vm.HostKeyPrompt
import com.zepdriver.pinet.vm.PiNetViewModel
import com.zepdriver.pinet.vm.SessionUi

enum class Screen(@StringRes val title: Int, @DrawableRes val icon: Int?) {
    OVERVIEW(R.string.tab_overview, null),
    WIFI(R.string.tab_wifi, R.drawable.ic_wifi),
    ACCESS_POINT(R.string.tab_ap, R.drawable.ic_access_point),
    ADDRESSES(R.string.tab_addresses, R.drawable.ic_addresses),
    PORTAL(R.string.tab_portal, R.drawable.ic_portal),

    /** Reached from the top bar, not a tab. */
    QUICK_SETUP(R.string.quick_title, R.drawable.ic_quick),
}

@Composable
fun PiNetRoot(vm: PiNetViewModel) {
    val session by vm.session.collectAsStateWithLifecycle()
    val prompt by vm.hostKeyPrompt.collectAsStateWithLifecycle()
    PiNetTheme {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            val current = session
            if (current == null) {
                var showLibrary by rememberSaveable { mutableStateOf(false) }
                if (showLibrary) {
                    CredentialLibraryScreen(vm, onBack = { showLibrary = false })
                } else {
                    ConnectScreen(vm, onManageCredentials = { showLibrary = true })
                }
            } else {
                SessionScreen(vm, current)
            }
        }
        prompt?.let { HostKeyDialog(it, vm::answerHostKey) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SessionScreen(vm: PiNetViewModel, ui: SessionUi) {
    var screen by rememberSaveable { mutableStateOf(Screen.OVERVIEW) }
    var confirmSignOut by rememberSaveable { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }

    BackHandler(enabled = screen != Screen.OVERVIEW) { screen = Screen.OVERVIEW }

    val notice = ui.notice
    LaunchedEffect(notice) {
        if (notice != null && !notice.isError) {
            snackbar.showSnackbar(notice.text)
            vm.dismissNotice()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(screen.title), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(ui.title, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                navigationIcon = {
                    if (screen == Screen.QUICK_SETUP) {
                        IconButton(onClick = { screen = Screen.OVERVIEW }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                        }
                    }
                },
                actions = {
                    IconButton(onClick = { screen = Screen.QUICK_SETUP }) {
                        Icon(painterResource(R.drawable.ic_quick), stringResource(R.string.quick_title))
                    }
                    IconButton(onClick = vm::refresh, enabled = !ui.loading) {
                        Icon(Icons.Default.Refresh, stringResource(R.string.refresh))
                    }
                    IconButton(onClick = { confirmSignOut = true }) {
                        Icon(Icons.AutoMirrored.Filled.ExitToApp, stringResource(R.string.sign_out))
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                for (tab in Screen.entries.filter { it != Screen.QUICK_SETUP }) {
                    NavigationBarItem(
                        selected = screen == tab,
                        onClick = { screen = tab },
                        icon = {
                            if (tab.icon == null) Icon(Icons.Default.Home, null) else Icon(painterResource(tab.icon), null)
                        },
                        label = { Text(stringResource(tab.title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize()) {
            if (ui.lost) LostBanner(ui, vm)
            if (ui.busy != null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(
                    ui.busy,
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            val data = ui.data
            PullToRefreshBox(isRefreshing = ui.loading, onRefresh = vm::refresh, modifier = Modifier.fillMaxSize()) {
                if (data == null) {
                    // Scrollable even when empty, so pull-to-refresh still works.
                    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.Center) {
                        if (ui.loading) CircularProgressIndicator() else Text(stringResource(R.string.nothing_loaded))
                    }
                } else {
                    when (screen) {
                        Screen.OVERVIEW -> OverviewScreen(ui, data, vm) { screen = Screen.QUICK_SETUP }
                        Screen.WIFI -> WifiScreen(ui, data, vm)
                        Screen.ACCESS_POINT -> AccessPointScreen(ui, data, vm)
                        Screen.ADDRESSES -> AddressesScreen(ui, data, vm)
                        Screen.PORTAL -> PortalScreen(ui, data, vm)
                        Screen.QUICK_SETUP -> QuickSetupScreen(ui, data, vm)
                    }
                }
            }
        }
    }

    if (notice != null && notice.isError) {
        AlertDialog(
            onDismissRequest = vm::dismissNotice,
            title = { Text(stringResource(R.string.error_title)) },
            text = {
                SelectionContainer { Text(notice.text, Modifier.verticalScroll(rememberScrollState())) }
            },
            confirmButton = { TextButton(onClick = vm::dismissNotice) { Text(stringResource(R.string.ok)) } },
        )
    }
    ui.diagnostics?.let { DiagnosticsDialog(it, vm::dismissDiagnostics) }
    if (confirmSignOut) {
        ConfirmDialog(
            title = stringResource(R.string.sign_out),
            text = stringResource(R.string.sign_out_text),
            confirmLabel = stringResource(R.string.sign_out),
            onConfirm = {
                confirmSignOut = false
                vm.signOut()
            },
            onDismiss = { confirmSignOut = false },
        )
    }
}

@Composable
private fun LostBanner(ui: SessionUi, vm: PiNetViewModel) {
    Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(stringResource(R.string.lost_title), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.lost_text), style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = vm::reconnect, enabled = !ui.reconnecting) {
                    Text(stringResource(if (ui.reconnecting) R.string.reconnecting else R.string.reconnect))
                }
                TextButton(onClick = vm::signOut) { Text(stringResource(R.string.lost_start_over)) }
            }
        }
    }
}

/** The server at this address shows a different key than last time. Matter-of-fact: tether addresses get reused. */
@Composable
private fun HostKeyDialog(prompt: HostKeyPrompt, answer: (Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = { answer(false) },
        title = { Text(stringResource(R.string.host_key_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.host_key_text, prompt.key.host))
                Text(stringResource(R.string.host_key_before), style = MaterialTheme.typography.labelLarge)
                Text(prompt.knownFingerprint, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.host_key_now, prompt.key.type), style = MaterialTheme.typography.labelLarge)
                Text(prompt.key.fingerprint, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                Hint(stringResource(R.string.host_key_check))
            }
        },
        confirmButton = { TextButton(onClick = { answer(true) }) { Text(stringResource(R.string.host_key_accept)) } },
        dismissButton = { TextButton(onClick = { answer(false) }) { Text(stringResource(R.string.cancel)) } },
    )
}
