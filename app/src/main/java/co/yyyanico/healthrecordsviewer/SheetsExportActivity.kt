package co.yyyanico.healthrecordsviewer

import android.app.DatePickerDialog
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.health.connect.client.HealthConnectClient
import androidx.lifecycle.lifecycleScope
import co.yyyanico.healthrecordsviewer.ui.theme.HealthRecordsViewerTheme
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class SheetsExportActivity : ComponentActivity() {
    private val preferences by lazy { getSharedPreferences("sheets_export", MODE_PRIVATE) }
    private val authorization by lazy { Identity.getAuthorizationClient(this) }
    private var selectFile = false
    private var busy by mutableStateOf(false)
    private var file by mutableStateOf<ExportFile?>(null)
    private var tab by mutableStateOf<ExportTab?>(null)
    private var api: SheetsExport? = null
    private var preview by mutableStateOf<ExportPreview?>(null)
    private var message by mutableStateOf<String?>(null)

    private val selectedDate by lazy {
        intent.getStringExtra(RECORD_DATE)?.let(LocalDate::parse) ?: currentRecordDate()
    }
    private var useRange by mutableStateOf(false)
    private var start by mutableStateOf(LocalDate.now())
    private var end by mutableStateOf(LocalDate.now())

    private val authorizationLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode != RESULT_OK) {
            busy = false
            message = getString(R.string.export_auth_cancelled)
        } else {
            runExportTask {
                acceptAuthorization(authorization.getAuthorizationResultFromIntent(result.data))
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        selectFile = savedInstanceState?.getBoolean("select_file") ?: false
        useRange = savedInstanceState?.getBoolean("use_range") ?: false
        start = savedInstanceState?.getString("start")?.let(LocalDate::parse) ?: selectedDate
        end = savedInstanceState?.getString("end")?.let(LocalDate::parse) ?: selectedDate
        setContent { HealthRecordsViewerTheme { ExportScreen() } }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("select_file", selectFile)
        outState.putBoolean("use_range", useRange)
        outState.putString("start", start.toString())
        outState.putString("end", end.toString())
        super.onSaveInstanceState(outState)
    }

    private fun connect(pickFile: Boolean) {
        if (busy) return
        busy = true
        selectFile = pickFile
        message = null
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope("https://www.googleapis.com/auth/drive.file")))
            .setOptOutIncludingGrantedScopes(true)
        if (pickFile) {
            request.setPrompt(AuthorizationRequest.Prompt.CONSENT or AuthorizationRequest.Prompt.SELECT_ACCOUNT)
                .addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_OAUTH_TRIGGER, "true")
                .addResourceParameter(
                    AuthorizationRequest.ResourceParameter.PICKER_MIMETYPES,
                    "application/vnd.google-apps.spreadsheet"
                )
        }
        authorization.authorize(request.build())
            .addOnSuccessListener { result ->
                if (isFinishing || isDestroyed) return@addOnSuccessListener
                val pending = result.pendingIntent
                if (pending == null) {
                    runExportTask { acceptAuthorization(result) }
                } else {
                    try {
                        authorizationLauncher.launch(IntentSenderRequest.Builder(pending.intentSender).build())
                    } catch (_: Exception) {
                        busy = false
                        message = getString(R.string.export_auth_failed)
                    }
                }
            }
            .addOnFailureListener {
                if (isFinishing || isDestroyed) return@addOnFailureListener
                busy = false
                message = getString(R.string.export_auth_failed)
            }
    }

    private suspend fun acceptAuthorization(result: AuthorizationResult) {
        val id = if (selectFile) {
            result.tokenResponseParams?.getString("picked_file_ids")?.split(',')?.singleOrNull()
        } else {
            preferences.getString("file_id", null)
        }
        val token = result.accessToken
        if (id.isNullOrBlank() || token.isNullOrBlank()) {
            message = getString(R.string.export_auth_failed)
            return
        }
        val sheets = SheetsExport(token)
        selectDestination(sheets.readFile(id))
        api = sheets
    }

    private fun selectDestination(destination: ExportFile) {
        val savedTab = if (destination.id == preferences.getString("file_id", null)) {
            preferences.getInt("tab_id", -1)
        } else {
            -1
        }
        file = destination
        tab = destination.tabs.firstOrNull { it.isGrid && it.id == savedTab }
    }

    private fun createTab(destination: ExportFile, title: String) {
        val sheets = api ?: return
        runExportTask {
            val created = try {
                sheets.createTab(destination, title)
            } catch (e: SheetsApiException) {
                if (e.status != 400) throw e
                file = sheets.readFile(destination.id)
                message = getString(R.string.export_create_tab_failed)
                return@runExportTask
            }
            file = destination.copy(tabs = destination.tabs + created)
            tab = created
            saveDestination(destination.id, created.id)
            message = getString(R.string.export_tab_created, created.title)
        }
    }

    private fun saveDestination(fileId: String, tabId: Int) {
        preferences.edit {
            putString("file_id", fileId)
            putInt("tab_id", tabId)
        }
    }

    private fun prepare() {
        val destination = file ?: return
        val sheets = api ?: return
        val target = tab ?: return
        val first = if (useRange) start else selectedDate
        val last = if (useRange) end else selectedDate
        val now = LocalDateTime.now()
        if (first.isAfter(last) || last.isAfter(currentRecordDate(now))) {
            message = getString(R.string.export_invalid_dates)
            return
        }
        runExportTask {
            val lastCompleteStepsDay = now.toLocalDate().minusDays(1)
            val rows = try {
                val reader = HealthRecordReader(HealthConnectClient.getOrCreate(this))
                val steps = reader.readDailySteps(first, minOf(last, lastCompleteStepsDay))
                val weights = reader.readWeights(first, last)
                exportRows(steps, weights)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message = getString(R.string.export_health_read_failed)
                return@runExportTask
            }
            val pending = sheets.pendingRows(destination.id, target, rows)
            preview = ExportPreview(destination, target, first, last, pending, rows.size - pending.size)
        }
    }

    private fun send(export: ExportPreview) {
        val sheets = api ?: return
        preview = null
        runExportTask {
            val added = sheets.append(export.file.id, export.tab, export.rows)
            saveDestination(export.file.id, export.tab.id)
            message = resources.getQuantityString(R.plurals.export_success, added, added)
        }
    }

    private fun runExportTask(block: suspend () -> Unit) {
        busy = true
        message = null
        lifecycleScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: ExportTabException) {
                message = getString(R.string.export_incompatible_tab)
            } catch (e: SheetsApiException) {
                val error = when (e.status) {
                    401 -> {
                        file = null
                        api = null
                        R.string.export_auth_failed
                    }
                    403 -> R.string.export_access_denied
                    400, 404 -> R.string.export_destination_changed
                    else -> R.string.export_request_failed
                }
                message = getString(error)
            } catch (_: Exception) {
                message = getString(R.string.export_request_failed)
            } finally {
                busy = false
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun ExportScreen() {
        Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.export_title)) }) }) { padding ->
            Column(
                Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(!useRange, { useRange = false }, { Text(stringResource(R.string.export_selected_day)) },
                        enabled = !busy)
                    FilterChip(useRange, { useRange = true }, { Text(stringResource(R.string.export_date_range)) },
                        enabled = !busy)
                }
                if (useRange) {
                    DateButton(R.string.export_start_date, start) {
                        start = it
                        end = maxOf(start, end)
                    }
                    DateButton(R.string.export_end_date, end) {
                        end = it
                        start = minOf(start, end)
                    }
                } else {
                    Text(selectedDate.toString())
                }
                Text(stringResource(R.string.export_steps_note))

                val destination = file
                if (destination == null && preferences.contains("file_id")) {
                    OutlinedButton(onClick = { connect(false) }, enabled = !busy) {
                        Text(stringResource(R.string.export_saved_destination))
                    }
                }
                OutlinedButton(onClick = { connect(true) }, enabled = !busy) {
                    Text(stringResource(R.string.export_pick_file))
                }
                if (destination != null) {
                    Text(destination.title, style = MaterialTheme.typography.titleMedium)
                    TabOptions(destination)
                }
                Button(onClick = ::prepare, enabled = !busy && destination != null && tab != null) {
                    Text(stringResource(if (busy) R.string.please_wait else R.string.export_review))
                }
                message?.let { Text(it) }
            }
        }
        preview?.let { ReviewDialog(it) }
    }

    @Composable
    private fun DateButton(@StringRes label: Int, date: LocalDate, onSelect: (LocalDate) -> Unit) {
        OutlinedButton(enabled = !busy, onClick = {
            val picker = DatePickerDialog(this, { _, year, month, day ->
                onSelect(LocalDate.of(year, month + 1, day))
            }, date.year, date.monthValue - 1, date.dayOfMonth)
            picker.datePicker.maxDate = currentRecordDate().atStartOfDay(ZoneId.systemDefault())
                .toInstant().toEpochMilli()
            picker.show()
        }) { Text(stringResource(label, date.toString())) }
    }

    @Composable
    private fun TabOptions(destination: ExportFile) {
        var expanded by remember(destination.id) { mutableStateOf(false) }
        var createDialog by remember(destination.id) { mutableStateOf(false) }
        val existingTabs = destination.tabs.filter { it.isGrid }
        tab?.let { Text(stringResource(R.string.export_selected_tab, it.title)) }
        Column {
            OutlinedButton(
                onClick = { expanded = true },
                enabled = !busy && existingTabs.isNotEmpty()
            ) {
                Text(stringResource(R.string.export_pick_tab))
            }
            DropdownMenu(expanded, { expanded = false }) {
                existingTabs.forEach { candidate ->
                    DropdownMenuItem(text = { Text(candidate.title) }, onClick = {
                        tab = candidate
                        expanded = false
                        message = null
                    })
                }
            }
        }
        OutlinedButton(onClick = { createDialog = true }, enabled = !busy) {
            Text(stringResource(R.string.export_create_tab))
        }
        if (createDialog) {
            CreateTabDialog(destination, onDismiss = { createDialog = false }, onCreate = { title ->
                createDialog = false
                createTab(destination, title)
            })
        }
    }

    @Composable
    private fun CreateTabDialog(destination: ExportFile, onDismiss: () -> Unit, onCreate: (String) -> Unit) {
        val usedNames = destination.tabs.map { it.title.lowercase() }.toSet()
        var name by remember {
            val default = SheetsExport.DEFAULT_TAB
            val names = sequenceOf(default) + generateSequence(2) { it + 1 }.map { "$default $it" }
            mutableStateOf(names.first { it.lowercase() !in usedNames })
        }
        val title = name.trim()
        val duplicate = title.lowercase() in usedNames
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.export_create_tab)) },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.export_tab_name)) },
                    singleLine = true,
                    isError = duplicate,
                    supportingText = if (duplicate) {
                        { Text(stringResource(R.string.export_duplicate_tab)) }
                    } else null
                )
            },
            confirmButton = {
                Button(onClick = { onCreate(title) }, enabled = title.isNotEmpty() && !duplicate) {
                    Text(stringResource(R.string.export_create_tab_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
            }
        )
    }

    @Composable
    private fun ReviewDialog(export: ExportPreview) {
        val steps = export.rows.count { it.steps != null }
        val weights = export.rows.size - steps
        AlertDialog(
            onDismissRequest = { preview = null },
            title = { Text(stringResource(R.string.export_review)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(export.file.title)
                    Text(stringResource(R.string.export_selected_tab, export.tab.title))
                    Text(if (export.start == export.end) export.start.toString() else "${export.start} – ${export.end}")
                    Text(stringResource(R.string.export_review_counts, steps, weights, export.skipped))
                    if (export.rows.isEmpty()) {
                        Text(stringResource(R.string.export_nothing_to_add))
                    } else {
                        Text(stringResource(R.string.export_consent))
                    }
                }
            },
            confirmButton = {
                if (export.rows.isNotEmpty()) {
                    Button(onClick = { send(export) }) { Text(stringResource(R.string.export_send)) }
                }
            },
            dismissButton = {
                TextButton(onClick = { preview = null }) { Text(stringResource(R.string.close)) }
            }
        )
    }

    private data class ExportPreview(
        val file: ExportFile,
        val tab: ExportTab,
        val start: LocalDate,
        val end: LocalDate,
        val rows: List<ExportRow>,
        val skipped: Int
    )

    companion object {
        const val RECORD_DATE = "record_date"
    }
}
