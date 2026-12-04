package co.yyyanico.healthrecordsviewer

import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

class SheetsExportActivity : ComponentActivity() {
    private val preferences by lazy { getSharedPreferences("sheets_export", MODE_PRIVATE) }
    private val authorization by lazy { Identity.getAuthorizationClient(this) }
    private var selectFile = false
    private var awaitingAuthorization = false
    private var busy by mutableStateOf(false)
    private var showSettings by mutableStateOf(false)
    private var savedDestination by mutableStateOf<SavedDestination?>(null)
    private var settingsFile by mutableStateOf<ExportFile?>(null)
    private var settingsTab by mutableStateOf<ExportTab?>(null)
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
        awaitingAuthorization = false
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
        awaitingAuthorization = savedInstanceState?.getBoolean("awaiting_authorization") ?: false
        busy = awaitingAuthorization
        showSettings = savedInstanceState?.getBoolean("show_settings") ?: false
        val fileId = preferences.getString("file_id", null)
        val tabId = preferences.getInt("tab_id", -1)
        if (!fileId.isNullOrBlank() && tabId >= 0) {
            savedDestination = SavedDestination(
                fileId, tabId,
                preferences.getString("file_title", null),
                preferences.getString("tab_title", null)
            )
        }
        useRange = savedInstanceState?.getBoolean("use_range") ?: false
        start = savedInstanceState?.getString("start")?.let(LocalDate::parse) ?: selectedDate
        end = savedInstanceState?.getString("end")?.let(LocalDate::parse) ?: selectedDate
        setContent {
            HealthRecordsViewerTheme {
                BackHandler(enabled = showSettings) { if (!busy) closeSettings() }
                if (showSettings) DestinationSettingsScreen() else ExportScreen()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("select_file", selectFile)
        outState.putBoolean("awaiting_authorization", awaitingAuthorization)
        outState.putBoolean("show_settings", showSettings)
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
                        awaitingAuthorization = true
                        authorizationLauncher.launch(IntentSenderRequest.Builder(pending.intentSender).build())
                    } catch (_: Exception) {
                        awaitingAuthorization = false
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
        val saved = savedDestination
        val id = if (selectFile) {
            result.tokenResponseParams?.getString("picked_file_ids")?.split(',')?.singleOrNull()
        } else {
            saved?.fileId
        }
        val token = result.accessToken
        if (id.isNullOrBlank() || token.isNullOrBlank()) {
            message = getString(R.string.export_auth_failed)
            return
        }
        val sheets = SheetsExport(token)
        val destination = sheets.readFile(id)
        val target = if (saved != null && id == saved.fileId) {
            destination.tabs.firstOrNull { it.isGrid && it.id == saved.tabId }
        } else null
        api = sheets
        if (showSettings) {
            settingsFile = destination
            settingsTab = target
        } else if (target == null) {
            message = getString(R.string.export_destination_changed)
        } else {
            prepare(sheets, destination, target)
        }
    }

    private fun createTab(destination: ExportFile, title: String) {
        val sheets = api ?: return
        runExportTask {
            val created = try {
                sheets.createTab(destination, title)
            } catch (e: SheetsApiException) {
                if (e.status != 400) throw e
                val refreshed = sheets.readFile(destination.id)
                settingsFile = refreshed
                settingsTab = refreshed.tabs.firstOrNull { it.isGrid && it.id == settingsTab?.id }
                message = getString(R.string.export_create_tab_failed)
                return@runExportTask
            }
            settingsFile = destination.copy(tabs = destination.tabs + created)
            settingsTab = created
            message = getString(R.string.export_tab_created, created.title)
        }
    }

    private fun saveDestination(file: ExportFile, tab: ExportTab) {
        preferences.edit {
            putString("file_id", file.id)
            putInt("tab_id", tab.id)
            putString("file_title", file.title)
            putString("tab_title", tab.title)
        }
        savedDestination = SavedDestination(file.id, tab.id, file.title, tab.title)
    }

    private fun confirmDestination() {
        val destination = settingsFile ?: return
        val target = settingsTab ?: return
        val sheets = api ?: return
        runExportTask {
            sheets.validateTab(destination.id, target)
            saveDestination(destination, target)
            closeSettings()
        }
    }

    private fun closeSettings() {
        settingsFile = null
        settingsTab = null
        api = null
        message = null
        showSettings = false
    }

    private suspend fun prepare(sheets: SheetsExport, destination: ExportFile, target: ExportTab) {
        val first = if (useRange) start else selectedDate
        val last = if (useRange) end else selectedDate
        val now = LocalDateTime.now()
        if (first.isAfter(last) || last.isAfter(currentRecordDate(now))) {
            message = getString(R.string.export_invalid_dates)
            return
        }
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
            return
        }
        val pending = sheets.pendingRows(destination.id, target, rows)
        if (savedDestination?.let { it.fileTitle != destination.title || it.tabTitle != target.title } == true) {
            saveDestination(destination, target)
        }
        preview = ExportPreview(destination, target, first, last, pending, rows.size - pending.size)
    }

    private fun send(export: ExportPreview) {
        val sheets = api ?: return
        preview = null
        runExportTask {
            val added = sheets.append(export.file.id, export.tab, export.rows)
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
                        settingsFile = null
                        settingsTab = null
                        api = null
                        R.string.export_auth_failed
                    }
                    403 -> R.string.export_access_denied
                    400 -> R.string.export_invalid_request
                    404 -> R.string.export_destination_changed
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
        var showRangePicker by rememberSaveable { mutableStateOf(false) }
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
                    OutlinedButton(onClick = { showRangePicker = true }, enabled = !busy) {
                        Text(stringResource(R.string.export_pick_range))
                    }
                    Text("$start – $end")
                } else {
                    Text(selectedDate.toString())
                }
                Text(stringResource(R.string.export_steps_note))

                val saved = savedDestination
                if (saved == null) {
                    Text(stringResource(R.string.export_destination_unset))
                    Button(onClick = ::openSettings, enabled = !busy) {
                        Text(stringResource(R.string.export_set_destination))
                    }
                } else {
                    Text(saved.fileTitle ?: stringResource(R.string.export_saved_destination),
                        style = MaterialTheme.typography.titleMedium)
                    saved.tabTitle?.let { Text(stringResource(R.string.export_selected_tab, it)) }
                    Button(onClick = { connect(false) }, enabled = !busy) {
                        Text(stringResource(if (busy) R.string.please_wait else R.string.export_review))
                    }
                    TextButton(onClick = ::openSettings, enabled = !busy) {
                        Text(stringResource(R.string.export_change_destination))
                    }
                }
                message?.let { Text(it) }
            }
        }
        if (showRangePicker) {
            ExportDateRangePicker(onDismiss = { showRangePicker = false })
        }
        preview?.let { ReviewDialog(it) }
    }

    private fun openSettings() {
        message = null
        api = null
        showSettings = true
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun DestinationSettingsScreen() {
        Scaffold(topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.export_destination_settings)) },
                navigationIcon = {
                    TextButton(onClick = ::closeSettings, enabled = !busy) {
                        Text(stringResource(R.string.close))
                    }
                }
            )
        }) { padding ->
            Column(
                Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val destination = settingsFile
                if (destination == null && savedDestination != null) {
                    OutlinedButton(onClick = { connect(false) }, enabled = !busy) {
                        Text(stringResource(R.string.export_open_saved_file))
                    }
                }
                OutlinedButton(onClick = { connect(true) }, enabled = !busy) {
                    Text(stringResource(R.string.export_pick_file))
                }
                if (destination != null) {
                    Text(destination.title, style = MaterialTheme.typography.titleMedium)
                    TabOptions(destination)
                    Button(onClick = ::confirmDestination, enabled = !busy && settingsTab != null) {
                        Text(stringResource(R.string.export_save_destination))
                    }
                }
                if (busy) Text(stringResource(R.string.please_wait))
                message?.let { Text(it) }
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun ExportDateRangePicker(onDismiss: () -> Unit) {
        // Material 3 uses UTC midnight to represent a calendar date.
        val latestDate = currentRecordDate()
        val latestMillis = latestDate.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
        val selectableDates = remember(latestMillis) {
            object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long): Boolean = utcTimeMillis <= latestMillis
                override fun isSelectableYear(year: Int): Boolean = year <= latestDate.year
            }
        }
        val state = rememberDateRangePickerState(
            initialSelectedStartDateMillis = start.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli(),
            initialSelectedEndDateMillis = end.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli(),
            selectableDates = selectableDates
        )
        val first = state.selectedStartDateMillis
        val last = state.selectedEndDateMillis
        Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Scaffold(
                modifier = Modifier.fillMaxSize(),
                topBar = {
                    TopAppBar(
                        title = { Text(stringResource(R.string.export_date_range)) },
                        navigationIcon = {
                            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
                        },
                        actions = {
                            TextButton(
                                enabled = first != null && last != null && last <= latestMillis,
                                onClick = {
                                    if (first == null || last == null) return@TextButton
                                    start = Instant.ofEpochMilli(first).atOffset(ZoneOffset.UTC).toLocalDate()
                                    end = Instant.ofEpochMilli(last).atOffset(ZoneOffset.UTC).toLocalDate()
                                    onDismiss()
                                }
                            ) { Text(stringResource(R.string.export_apply_range)) }
                        }
                    )
                }
            ) { padding ->
                DateRangePicker(state = state, modifier = Modifier.fillMaxSize().padding(padding), title = null)
            }
        }
    }

    @Composable
    private fun TabOptions(destination: ExportFile) {
        var expanded by remember(destination.id) { mutableStateOf(false) }
        var createDialog by remember(destination.id) { mutableStateOf(false) }
        val existingTabs = destination.tabs.filter { it.isGrid }
        settingsTab?.let { Text(stringResource(R.string.export_selected_tab, it.title)) }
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
                        settingsTab = candidate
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

    private data class SavedDestination(
        val fileId: String,
        val tabId: Int,
        val fileTitle: String?,
        val tabTitle: String?
    )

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
