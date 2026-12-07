package com.remodex.mobile.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.remodex.mobile.R
import com.remodex.mobile.core.error.CodexServiceError
import com.remodex.mobile.core.model.JSONValue
import com.remodex.mobile.core.transport.ConnectionState
import com.remodex.mobile.data.CodexRepository
import com.remodex.mobile.ui.theme.RemodexAlertDialog
import com.remodex.mobile.ui.theme.RemodexModalBottomSheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant

internal data class AuthRefreshNotice(val id: String, val profile: String, val name: String?, val at: Instant,
    val status: String, val code: String?, val stage: String?, val http: List<String>, val credentialOutcome: String? = null) {
    val failed: Boolean get() = status == "failed" || status == "interrupted"
    companion object {
        fun decode(data: Map<String, JSONValue>): List<AuthRefreshNotice> {
            val rows = data["records"]?.arrayValue ?: error("stage=refresh_history_decode: missing records")
            require(rows.size <= 512) { "stage=refresh_history_decode: too many records" }
            return rows.map { item ->
                val row = item.objectValue ?: error("Invalid refresh record")
                fun text(key: String) = row[key]?.stringValue
                AuthRefreshNotice(requireNotNull(text("id")), requireNotNull(text("profile")), text("displayName"),
                    Instant.parse(requireNotNull(text("startedAt"))), requireNotNull(text("status")),
                    text("errorCode"), text("errorStage") ?: text("stage"), row["httpStatuses"]?.arrayValue.orEmpty().mapNotNull { it.stringValue }, text("credentialOutcome"))
            }.also { require(it.map { row -> row.id }.distinct().size == it.size) { "Duplicate refresh record ID" } }
        }
    }
}

internal fun unreadRefreshNotices(rows: List<AuthRefreshNotice>, read: Set<String>, deferred: Set<String> = emptySet()) =
    rows.filter { it.failed && it.id !in read && it.id !in deferred }

internal suspend fun readRefreshHistory(repository: CodexRepository, id: String? = null): Map<String, JSONValue> {
    val response = withTimeoutOrNull(30_000) {
        repository.sendRequest("account/profiles/refresh-history", JSONValue.Obj(
            id?.let { mapOf("operationId" to JSONValue.Str(it)) }.orEmpty()))
    } ?: throw java.util.concurrent.TimeoutException("stage=refresh_history_request: timed out after 30 seconds")
    response.error?.let { throw CodexServiceError.RpcFailure(it) }
    return response.result?.objectValue ?: error("stage=refresh_history_response: missing result")
}

@Composable
internal fun AuthRefreshHistoryEntry() {
    val repository = com.remodex.mobile.ui.LocalCodexRepository.current
    val deviceId by repository.currentTrustedMacDeviceId.collectAsStateWithLifecycle()
    key(repository, deviceId) { AuthRefreshHistoryEntryContent(repository) }
}

@Composable
private fun AuthRefreshHistoryEntryContent(repository: CodexRepository) {
    val scope = rememberCoroutineScope()
    var records by remember(repository) { mutableStateOf<List<AuthRefreshNotice>?>(null) }
    var loading by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    ListItem(headlineContent = { Text(stringResource(R.string.auth_refresh_history_title), style = MaterialTheme.typography.titleSmall) },
        supportingContent = failure?.let { text -> ({ Text(text, color = MaterialTheme.colorScheme.error) }) },
        trailingContent = { if (loading) CircularProgressIndicator(Modifier.size(20.dp)) },
        modifier = Modifier.clickable(enabled = !loading) {
            scope.launch {
                loading = true; failure = null
                try { records = AuthRefreshNotice.decode(readRefreshHistory(repository)) }
                catch (cancel: CancellationException) { throw cancel }
                catch (error: Exception) { failure = error.message; android.util.Log.e("RemodexAuthHistory", "stage=history_open", error) }
                finally { loading = false }
            }
        })
    records?.let { AuthRefreshHistorySheet(repository, it, onDismiss = { records = null }) }
}

/** Lives outside all navigation destinations. Reads history only; never rotates credentials. */
@Composable
internal fun GlobalAuthRefreshAlerts(repository: CodexRepository) {
    val deviceId by repository.currentTrustedMacDeviceId.collectAsStateWithLifecycle()
    val connection by repository.connectionState.collectAsStateWithLifecycle()
    val ready by repository.isSessionReady.collectAsStateWithLifecycle()
    val id = deviceId ?: return
    key(repository, id) {
        val context = LocalContext.current
        val prefs = remember { context.getSharedPreferences("auth-refresh-alerts", android.content.Context.MODE_PRIVATE) }
        var read by remember { mutableStateOf(prefs.getStringSet(id, emptySet()).orEmpty().toSet()) }
        var deferred by remember { mutableStateOf(emptySet<String>()) }
        var rows by remember { mutableStateOf(emptyList<AuthRefreshNotice>()) }
        var opened by remember { mutableStateOf<List<AuthRefreshNotice>?>(null) }
        var readError by remember { mutableStateOf<String?>(null) }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        var foreground by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
        val scope = rememberCoroutineScope()
        DisposableEffect(lifecycle) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) { deferred = emptySet(); foreground = true }
                if (event == Lifecycle.Event.ON_PAUSE) foreground = false
            }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer) }
        }
        val connected = connection is ConnectionState.Connected && ready
        LaunchedEffect(repository, connected, foreground) {
            if (!connected || !foreground) return@LaunchedEffect
            while (true) {
                try { rows = AuthRefreshNotice.decode(readRefreshHistory(repository)) }
                catch (cancel: CancellationException) { throw cancel }
                catch (error: Exception) {
                    // An old bridge has no history endpoint. Keep compatibility until its next connection.
                    val rpc = (error as? CodexServiceError.RpcFailure)?.rpcError
                    if (rpc?.code == -32601 || rpc?.data?.objectValue?.get("errorCode")?.stringValue == "AUTH_PROFILES_UNAVAILABLE") return@LaunchedEffect
                    android.util.Log.e("RemodexAuthHistory", "stage=history_poll", error)
                }
                delay(60_000)
            }
        }
        val unread = unreadRefreshNotices(rows, read, deferred)
        if (foreground && connected && unread.isNotEmpty() && opened == null) {
            RemodexAlertDialog(
                onDismissRequest = { deferred = deferred + unread.map { it.id } },
                title = { Text(stringResource(R.string.auth_refresh_alert_title)) },
                text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.auth_refresh_alert_body, unread.size))
                    unread.take(3).forEach { row -> Text(refreshNoticeName(row)) }
                } },
                confirmButton = { TextButton(onClick = { opened = unread }) { Text(stringResource(R.string.questions_error_details)) } },
                dismissButton = { TextButton(onClick = { deferred = deferred + unread.map { it.id } }) { Text(stringResource(R.string.auth_refresh_later)) } },
            )
        }
        if (foreground && connected) opened?.let { notices ->
            AuthRefreshHistorySheet(repository, notices, readError, onDismiss = {
                deferred = deferred + notices.map { it.id }; opened = null
            }, onRead = {
                scope.launch {
                    try {
                        val retained = rows.mapTo(mutableSetOf()) { it.id }
                        val updated = (read + notices.map { it.id }).intersect(retained)
                        withContext(Dispatchers.IO) { check(prefs.edit().putStringSet(id, updated).commit()) { "Could not save read status" } }
                        read = updated; opened = null; readError = null
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (error: Exception) { readError = error.message; android.util.Log.e("RemodexAuthHistory", "stage=acknowledge", error) }
                }
            })
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AuthRefreshHistorySheet(repository: CodexRepository, records: List<AuthRefreshNotice>, error: String? = null,
    onDismiss: () -> Unit, onRead: (() -> Unit)? = null) {
    val scope = rememberCoroutineScope()
    var detail by remember { mutableStateOf<Pair<String, String>?>(null) }
    var loading by remember { mutableStateOf<String?>(null) }
    RemodexModalBottomSheet(onDismissRequest = onDismiss, sheetGesturesEnabled = true) {
        Column(Modifier.fillMaxWidth().heightIn(max = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp * 0.85f).padding(horizontal = 20.dp)) {
            Text(stringResource(R.string.auth_refresh_history_title), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.auth_refresh_history_note), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 12.dp))
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                if (records.isEmpty()) item { Text(stringResource(R.string.auth_refresh_empty), modifier = Modifier.padding(vertical = 16.dp)) }
                items(records, key = { it.id }) { row ->
                    val name = refreshNoticeName(row)
                    ListItem(headlineContent = { Text(name) }, supportingContent = {
                        Column {
                            Text(stringResource(if (row.failed && row.credentialOutcome == "verified_and_saved") R.string.auth_refresh_saved_with_error else when (row.status) {
                                "refreshed" -> R.string.auth_refresh_saved
                                "running" -> R.string.auth_refresh_running
                                "interrupted" -> R.string.auth_refresh_interrupted
                                else -> R.string.auth_refresh_failed
                            }), color = if (row.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(java.time.ZoneId.systemDefault()).format(row.at))
                            Text(listOfNotNull(row.code, row.stage, row.http.takeIf { it.isNotEmpty() }?.joinToString(prefix = "HTTP ")).joinToString(" · "))
                        }
                    }, modifier = Modifier.clickable(enabled = loading == null) {
                        scope.launch {
                            loading = row.id
                            try { detail = row.id to JSONValue.toJsonElement(JSONValue.Obj(readRefreshHistory(repository, row.id))).toString() }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (failure: Exception) { detail = row.id to authProfileDiagnostic(failure) }
                            finally { loading = null }
                        }
                    })
                    if (loading == row.id) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (detail?.first == row.id) SelectionContainer {
                        Text(detail!!.second, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(12.dp))
                    }
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (onRead != null) TextButton(onClick = onRead, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.auth_refresh_mark_read))
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun refreshNoticeName(row: AuthRefreshNotice): String = row.name ?: if (row.profile == "current")
    stringResource(R.string.auth_manage_current_file) else stringResource(R.string.auth_refresh_profile, row.profile)
