package com.remodex.mobile.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.remodex.mobile.R
import com.remodex.mobile.services.FileTransferFailure
import com.remodex.mobile.ui.theme.RemodexAlertDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

internal data class AuthEditorTarget(val id: String, val revision: String, val name: String?, val original: AuthProfile? = null)

@Composable
internal fun AuthCredentialEditor(target: AuthEditorTarget, state: AuthProfilesState, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val host = remember { state.authEditorHost }
    // Credentials stay in volatile state only, never SavedState, preferences or logs.
    var text by remember { mutableStateOf("") }
    var name by remember { mutableStateOf(target.name.orEmpty()) }
    var fileMode by remember { mutableStateOf(target.original == null) }
    var loaded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<Exception?>(null) }
    var details by remember { mutableStateOf(false) }
    fun sameHost() { check(host == state.authEditorHost) { "Paired host changed; reopen the authorization editor" } }
    fun load() {
        val original = target.original ?: return
        scope.launch {
            busy = true; failure = null
            try {
                sameHost()
                var received: String? = null
                state.exportFile(original) { transfer, info, cwd ->
                    val output = object : ByteArrayOutputStream() {
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            if (count + len > 65536) throw FileTransferFailure("auth_editor_read", "invalid_size", "Authorization exceeds 64 KiB")
                            super.write(b, off, len)
                        }
                        override fun close() { buf.fill(0); reset() }
                    }
                    try {
                        transfer.copyTo(info, cwd, output) {}
                        val bytes = output.toByteArray()
                        try { received = validateAuthEditorBytes(bytes) } finally { bytes.fill(0) }
                    } finally { output.close() }
                }
                sameHost()
                text = received ?: throw (state.failure ?: IllegalStateException("Authorization was not loaded"))
                loaded = true
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { failure = error }
            finally { busy = false }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            busy = true; failure = null
            try {
                sameHost()
                val content = withContext(Dispatchers.IO) {
                    val bytes = context.contentResolver.openInputStream(uri)?.use(::readAuthImport)
                        ?: throw FileTransferFailure("auth_import_open", "open_failed", "Cannot open authorization file")
                    try { validateAuthEditorBytes(bytes) } finally { bytes.fill(0) }
                }
                sameHost(); text = content; loaded = true
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { failure = error }
            finally { busy = false }
        }
    }
    LaunchedEffect(target) { if (target.original != null) load() }
    val available = state.supportsValidatedImport && !state.switching && host == state.authEditorHost
    RemodexAlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, dismissOnBackPress = !busy, dismissOnClickOutside = !busy),
        title = { Text(stringResource(if (target.revision == "missing") R.string.auth_library_add else R.string.auth_editor_title)) },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                target.original?.let { original ->
                    Text(profileTitle(original), style = MaterialTheme.typography.titleSmall)
                    ProfileAccountLine(original)
                }
                if (target.revision == "missing") OutlinedTextField(name, { if (it.length <= 80) name = it },
                    enabled = !busy, singleLine = true, label = { Text(stringResource(R.string.auth_library_name)) })
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = fileMode, onClick = { fileMode = true }, enabled = !busy,
                        label = { Text(stringResource(R.string.auth_editor_file)) })
                    FilterChip(selected = !fileMode, onClick = { fileMode = false }, enabled = !busy,
                        label = { Text(stringResource(R.string.auth_editor_text)) })
                }
                if (fileMode) {
                    OutlinedButton(onClick = {
                        try { sameHost(); picker.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (error: Exception) { failure = error }
                    }, enabled = !busy && available) { Text(stringResource(R.string.auth_manage_choose_file)) }
                    if (loaded) Text(stringResource(R.string.auth_editor_loaded), style = MaterialTheme.typography.bodySmall)
                } else OutlinedTextField(text, { text = it; loaded = true; failure = null }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp, max = 260.dp),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(autoCorrectEnabled = false),
                    label = { Text("auth.json") }, placeholder = { Text(stringResource(R.string.auth_editor_paste)) })
                Text(stringResource(R.string.auth_editor_validation_note), style = MaterialTheme.typography.bodySmall)
                if (!available) Text(stringResource(R.string.auth_editor_bridge_required), color = MaterialTheme.colorScheme.error)
                if (busy) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text(stringResource(R.string.auth_editor_working)) }
                failure?.let {
                    Text(stringResource(R.string.auth_editor_failed), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    Text(it.message.orEmpty(), style = MaterialTheme.typography.bodySmall, maxLines = 3,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    Row {
                        TextButton(onClick = { details = true }) { Text(stringResource(R.string.questions_error_details)) }
                        if (target.original != null && !loaded) TextButton(onClick = ::load, enabled = !busy) { Text(stringResource(R.string.attachment_retry_upload)) }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = available && !busy && text.isNotBlank(), onClick = {
            scope.launch {
                busy = true; failure = null
                val bytes = text.toByteArray(Charsets.UTF_8)
                try {
                    sameHost(); validateAuthEditorBytes(bytes)
                    val saved = state.importFile(target.id, target.revision, if (target.revision == "missing") name.trim() else null) {
                        sameHost(); bytes.inputStream()
                    }
                    sameHost()
                    if (saved) { text = ""; dismiss() }
                    else failure = state.failure ?: IllegalStateException("Authorization import was not confirmed")
                } catch (cancel: CancellationException) { throw cancel }
                catch (error: Exception) { failure = error }
                finally { bytes.fill(0); busy = false }
            }
        }) { Text(stringResource(R.string.auth_editor_save)) } },
        dismissButton = { TextButton(enabled = !busy, onClick = dismiss) { Text(stringResource(R.string.auth_profiles_cancel)) } },
    )
    if (details) AuthDiagnosticSheet(stringResource(R.string.questions_error_details), failure?.let(::authProfileDiagnostic).orEmpty()) { details = false }
}
