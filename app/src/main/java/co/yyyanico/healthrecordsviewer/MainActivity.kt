package co.yyyanico.healthrecordsviewer

//import android.content.ContentValues.TAG
import android.content.Context
import android.content.Intent
import android.os.Bundle
//import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.core.net.toUri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
//import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
//import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
//import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Button
//import androidx.compose.material3.ExtendedFloatingActionButton
//import androidx.compose.material3.FabPosition
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.permission.HealthPermission.Companion.PERMISSION_READ_HEALTH_DATA_HISTORY
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import co.yyyanico.healthrecordsviewer.ui.theme.HealthRecordsViewerTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.LocalDateTime
import java.time.LocalDate
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    private lateinit var requestPermissions: ActivityResultLauncher<Set<String>>
    private val offerHistoryAccess = mutableStateOf(false)
    private val requestHistoryAccess = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        if (PERMISSION_READ_HEALTH_DATA_HISTORY in granted) {
            offerHistoryAccess.value = false
        }
    }
    private val permissions =
        setOf(
            HealthPermission.getReadPermission(StepsRecord::class),
            HealthPermission.getReadPermission(WeightRecord::class)
        )
    private var healthConnectClient: HealthConnectClient? = null
    private val weights = mutableMapOf<String, Double>()
    private var steps = -1L
    private var selectedDate = currentRecordDate()
    private var permissionRequestAttempted = false
    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        permissionRequestAttempted = savedInstanceState?.getBoolean(PERMISSION_REQUEST_ATTEMPTED) ?: false
        enableEdgeToEdge()
        setContent {
            HealthRecordsViewerTheme {
                Scaffold(
                    topBar = {
                        TopAppBar(title = {
                            Text(getString(R.string.app_name))
                        })
                    },
                    content = { innerPadding ->
                        Box(
                            modifier = Modifier
                                .padding(innerPadding)
                                .fillMaxSize()
                                .padding(horizontal = 16.dp, vertical = 72.dp)
                        ) {
                            Text(
                                text = getString(R.string.please_wait),
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                    }
                )
            }
        }
        // Create the permissions launcher
        val requestPermissionActivityContract = PermissionController.createRequestPermissionResultContract()

        requestPermissions = registerForActivityResult(requestPermissionActivityContract) { granted ->
            permissionRequestAttempted = true
            if (granted.containsAll(permissions)) {
                // Permissions successfully granted
                CoroutineScope(Dispatchers.Main).launch {
                    healthConnectClient?.let { loadDate(it, selectedDate) }
                }
            } else {
                showPermissionRequired()
            }
        }

        healthConnectWrapper()
    }

    override fun onResume() {
        super.onResume()

        CoroutineScope(Dispatchers.Main).launch {
            healthConnectClient?.let { checkPermissionsAndRun(it) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(PERMISSION_REQUEST_ATTEMPTED, permissionRequestAttempted)
        super.onSaveInstanceState(outState)
    }

    private fun healthConnectWrapper() {
        val context = applicationContext
        val providerPackageName = "com.google.android.apps.healthdata"
        val availabilityStatus = HealthConnectClient.getSdkStatus(context, providerPackageName)
        if (availabilityStatus == HealthConnectClient.SDK_UNAVAILABLE) {
            return // early return as there is no viable integration
        }
        if (availabilityStatus == HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED) {
            // Optionally redirect to package installer to find a provider, for example:
            val uriString = "market://details?id=$providerPackageName&url=healthconnect%3A%2F%2Fonboarding"
            context.startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setPackage("com.android.vending")
                    data = uriString.toUri()
                    putExtra("overlay", true)
                    putExtra("callerId", context.packageName)
                }
            )
            return
        }

        healthConnectClient = HealthConnectClient.getOrCreate(context)
    }

    private fun startHealthConnectApp() {
        val intent = Intent().apply {
            action = "androidx.health.ACTION_HEALTH_CONNECT_SETTINGS"
        }
        startActivity(intent)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    private fun showPermissionRequired() {
        setContent {
            HealthRecordsViewerTheme {
                Scaffold(
                    topBar = {
                        TopAppBar(title = { Text(getString(R.string.app_name)) })
                    }
                ) { innerPadding ->
                    Column(
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .padding(innerPadding)
                            .fillMaxSize()
                            .padding(horizontal = 32.dp, vertical = 64.dp)
                    ) {
                        Text(
                            text = getString(R.string.permission_required_title),
                            style = MaterialTheme.typography.headlineSmall,
                            textAlign = TextAlign.Center
                        )
                        Text(
                            text = getString(R.string.permission_required_message),
                            style = MaterialTheme.typography.bodyLarge,
                            textAlign = TextAlign.Center
                        )
                        Button(onClick = ::startHealthConnectApp) {
                            Text(getString(R.string.check_health_connect_settings))
                        }
                    }
                }
            }
        }
    }

    private suspend fun loadDate(healthConnectClient: HealthConnectClient, date: LocalDate) {
        selectedDate = date
        weights.clear()
        steps = -1L
        getData(healthConnectClient, date)
        showRecords()
    }

    @OptIn(ExperimentalMaterial3Api::class)
    private fun showRecords() {
        setContent {
            HealthRecordsViewerTheme {
                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = { Text(getString(R.string.app_name)) },
                            actions = {
                                IconButton(
                                    onClick = { changeDate(currentRecordDate()) },
                                    enabled = selectedDate != currentRecordDate()
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.outline_today_24),
                                        contentDescription = getString(R.string.today)
                                    )
                                }
                                IconButton(onClick = ::startHealthConnectApp) {
                                    Icon(Icons.Outlined.Settings, getString(R.string.open_health_connect))
                                }
                            }
                        )
                    },
                    content = { innerPadding ->
                        HealthRecordsViewer(
                            weights = weights,
                            steps = steps,
                            selectedDate = selectedDate,
                            context = applicationContext,
                            onPreviousDay = { changeDateBy(-1) },
                            onNextDay = { changeDateBy(1) },
                            onRequestHistoryAccess = if (offerHistoryAccess.value) {
                                { requestHistoryAccess.launch(setOf(PERMISSION_READ_HEALTH_DATA_HISTORY)) }
                            } else {
                                null
                            },
                            onExport = {
                                startActivity(Intent(this, SheetsExportActivity::class.java).apply {
                                    putExtra(SheetsExportActivity.RECORD_DATE, selectedDate.toString())
                                })
                            },
                            modifier = Modifier.padding(innerPadding)
                        )
                    }
                )
            }
        }
    }

    private fun changeDateBy(days: Long) = changeDate(selectedDate.plusDays(days))

    private fun changeDate(date: LocalDate) {
        if (date.isAfter(currentRecordDate())) return
        CoroutineScope(Dispatchers.Main).launch {
            healthConnectClient?.let { loadDate(it, date) }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    private suspend fun checkPermissionsAndRun(healthConnectClient: HealthConnectClient) {
        val granted = healthConnectClient.permissionController.getGrantedPermissions()
        if (granted.containsAll(permissions)) {
            offerHistoryAccess.value = PERMISSION_READ_HEALTH_DATA_HISTORY !in granted &&
                healthConnectClient.features.getFeatureStatus(
                    HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY
                ) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
            // Permissions already granted; proceed with inserting or reading data
            loadDate(healthConnectClient, selectedDate)
        } else {
            if (permissionRequestAttempted) {
                showPermissionRequired()
            } else {
                permissionRequestAttempted = true
                requestPermissions.launch(permissions)
            }
        }
    }

    private suspend fun getData(healthConnectClient: HealthConnectClient, date: LocalDate) {
        val reader = HealthRecordReader(healthConnectClient)
        val formatter = DateTimeFormatter.ofPattern(getString(R.string.datetime_pattern))
        try {
            for (record in reader.readWeights(date, date)) {
                weights[record.measuredAt.format(formatter)] = record.kilograms
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Toast.makeText(this, R.string.cannot_get_info, Toast.LENGTH_LONG).show()
        }

        try {
            steps = reader.readSteps(date) ?: -1L
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Toast.makeText(this, R.string.cannot_get_info, Toast.LENGTH_LONG).show()
        }
    }

}

@Composable
fun HealthRecordsViewer(
    weights: Map<String, Number>,
    steps: Long,
    selectedDate: LocalDate,
    context: Context?,
    onPreviousDay: () -> Unit,
    onNextDay: () -> Unit,
    modifier: Modifier,
    onExport: (() -> Unit)? = null,
    onRequestHistoryAccess: (() -> Unit)? = null
) {
    val isToday = selectedDate == currentRecordDate()
    val datePattern = context?.getString(R.string.date_pattern) ?: "MMM d, yyyy"
    val formattedDate = selectedDate.format(DateTimeFormatter.ofPattern(datePattern))

    LazyColumn(
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 32.dp),
        modifier = modifier
    ) {
        item {
            Text(
                text = if (isToday) {
                    context?.getString(R.string.todays_records) ?: "Today's records"
                } else {
                    context?.getString(R.string.records_for_date, formattedDate) ?: formattedDate
                },
                style = MaterialTheme.typography.displaySmall
            )
            Text(
                text = formattedDate,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(top = 8.dp)
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 24.dp)
            ) {
                Button(
                    onClick = onPreviousDay,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(context?.getString(R.string.previous_day) ?: "Previous")
                }
                Button(
                    onClick = onNextDay,
                    enabled = !isToday,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(context?.getString(R.string.next_day) ?: "Next")
                }
            }
            if (onRequestHistoryAccess != null) {
                TextButton(onClick = onRequestHistoryAccess) {
                    Text(stringResource(R.string.allow_health_history))
                }
            }
            if (onExport != null) {
                Button(onClick = onExport, modifier = Modifier.padding(top = 8.dp)) {
                    Text(stringResource(R.string.export_title))
                }
            }
            Column(
                modifier = Modifier
                    .padding(start = 20.dp, top = 40.dp, end = 20.dp)
                    .fillMaxWidth()
            )
            {
                Text(
                    text = context?.getString(R.string.weights) ?: "weights",
                    style = MaterialTheme.typography.headlineLarge
                )
                if (weights.isEmpty()) {
                    DescriptionItem(
                        key = context?.getString(R.string.weights) ?: "weights",
                        value = context?.getString(R.string.no_records) ?: "no records"
                    )
                } else {
                    weights.forEach {
                        with(it) {
                            DescriptionItem(
                                key = key,
                                value = "${"%.1f".format(value)} ${context?.getString(R.string.weights_num) ?: "weights num"}")
                        }
                    }
                }
                Text(
                    text = context?.getString(R.string.steps) ?: "steps",
                    style = MaterialTheme.typography.headlineLarge,
                    textAlign = TextAlign.Center
                )
                if (steps == -1L) {
                    DescriptionItem(
                        key = context?.getString(R.string.steps) ?: "steps",
                        value = context?.getString(R.string.no_records) ?: "no records"
                    )
                } else {
                    DescriptionItem(
                        key = context?.getString(R.string.steps) ?: "steps",
                        value = "$steps ${context?.getString(R.string.steps_num) ?: "steps num"}")
                }
            }
        }
    }
}

@Composable
fun DescriptionItem(key: String, value: String) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .padding(vertical = 12.dp)
            .fillMaxWidth()
    ) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center
        )
        Text(
            text = key,
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Preview(showBackground = true)
@Composable
fun HealthRecordsViewerPreview() {
    val formatter = DateTimeFormatter.ofPattern("LLL d 'at' h:mm a")
    val formattedDateTime = LocalDateTime.now().format(formatter)
    HealthRecordsViewerTheme {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Text("app name")
                    },
                    actions = {
                        IconButton(onClick = {}) {
                            Icon(Icons.Outlined.Settings, "open health connect")
                        }
                    }
                )
            },
            content = { innerPadding ->
                HealthRecordsViewer(
                    weights = mapOf("9:00" to 61.0, formattedDateTime to 60.0),
                    steps = 8000L,
                    selectedDate = currentRecordDate().minusDays(1),
                    context = null,
                    onPreviousDay = {},
                    onNextDay = {},
                    modifier = Modifier.padding(innerPadding)
                )
            },
//            floatingActionButton = {
//                ExtendedFloatingActionButton(
//                    onClick = {}
//                ) {
//                    Icon(Icons.Filled.Settings, getString(R.string.open_health_connect))
//                    Spacer(modifier = Modifier.width(8.dp))
//                    Text(getString(R.string.open_health_connect))
//                }
//            },
//            floatingActionButtonPosition = FabPosition.Center
        )
    }
}

private const val PERMISSION_REQUEST_ATTEMPTED = "permission_request_attempted"
