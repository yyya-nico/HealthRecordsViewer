package co.yyyanico.healthrecordsviewer

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import kotlin.random.Random

private val sheetsDateEpoch = LocalDate.of(1899, 12, 30).toEpochDay()

internal fun LocalDate.toSheetsDateSerial(): Long = toEpochDay() - sheetsDateEpoch

internal data class ExportRow(
    val date: LocalDate,
    val key: String,
    val steps: Long? = null,
    val measurement: WeightMeasurement? = null
) {
    fun cells(): List<Any> = listOf(
        date,
        if (measurement == null) "steps" else "weight",
        measurement?.measuredAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME).orEmpty(),
        steps ?: "",
        measurement?.kilograms ?: "",
        key
    )
}

internal fun exportRows(
    steps: List<Pair<LocalDate, Long>>,
    weights: List<WeightMeasurement>
): List<ExportRow> = (
    steps.map { (date, count) -> ExportRow(date, "steps:$date", steps = count) } +
        weights.map { ExportRow(it.recordDate, "weight:${it.id}", measurement = it) }
    ).distinctBy { it.key }.sortedBy { it.date }

internal class SheetRecords(entries: Sequence<Pair<String, String>> = emptySequence()) {
    private val keys = mutableSetOf<String>()
    val latestSteps: LocalDate?
    val latestWeight: Instant?

    init {
        var steps: LocalDate? = null
        var weight: Instant? = null
        for ((key, measuredAt) in entries) {
            keys.add(key)
            try {
                when {
                    key.startsWith("steps:") -> {
                        val date = LocalDate.parse(key.removePrefix("steps:"))
                        steps = steps?.let { maxOf(it, date) } ?: date
                    }
                    key.startsWith("weight:") -> {
                        val time = OffsetDateTime.parse(measuredAt).toInstant()
                        weight = weight?.let { maxOf(it, time) } ?: time
                    }
                }
            } catch (_: DateTimeParseException) {
                // Keep the key for deduplication even if the row's date was edited.
            }
        }
        latestSteps = steps
        latestWeight = weight
    }

    fun pendingRows(rows: List<ExportRow>, today: LocalDate): List<ExportRow> = rows.filter { row ->
        val measurement = row.measurement
        row.key !in keys && if (measurement == null) {
            row.date < today && (latestSteps == null || row.date > latestSteps)
        } else {
            latestWeight == null || measurement.measuredAt.toInstant() > latestWeight
        }
    }
}

internal data class ExportTab(val id: Int, val title: String, val isGrid: Boolean = true)
internal data class ExportFile(val id: String, val title: String, val tabs: List<ExportTab>)

internal class SheetsApiException(val status: Int) : IOException()
internal class ExportTabException : IOException()

internal class SheetsExport(private val token: String) {
    suspend fun readFile(fileId: String): ExportFile = withContext(Dispatchers.IO) {
        val response = request(
            fileId, "readFile", "?fields=properties(title),sheets(properties(sheetId,title,sheetType))"
        )
        val tabs = response.optJSONArray("sheets") ?: JSONArray()
        ExportFile(
            fileId,
            response.getJSONObject("properties").getString("title"),
            (0 until tabs.length()).map { index ->
                val tab = tabs.getJSONObject(index).getJSONObject("properties")
                ExportTab(tab.getInt("sheetId"), tab.getString("title"), tab.optString("sheetType", "GRID") == "GRID")
            }
        )
    }

    suspend fun readRecords(fileId: String, tab: ExportTab): SheetRecords =
        withContext(Dispatchers.IO) { readTab(fileId, tab.id).records }

    suspend fun validateTab(fileId: String, tab: ExportTab) {
        withContext(Dispatchers.IO) { readTab(fileId, tab.id) }
    }

    suspend fun createTab(file: ExportFile, title: String): ExportTab = withContext(Dispatchers.IO) {
        val id = Random.nextInt(1, Int.MAX_VALUE)
        val properties = JSONObject()
            .put("sheetId", id)
            .put("title", title)
            .put("gridProperties", JSONObject().put("frozenRowCount", 1))
        val requests = JSONArray()
            .put(JSONObject().put("addSheet", JSONObject().put("properties", properties)))
            .put(addTable(id, tableName(readSheetMetadata(file.id))))
        try {
            request(file.id, "createTabWithTable", ":batchUpdate", JSONObject().put("requests", requests))
            ExportTab(id, title)
        } catch (e: IOException) {
            // The server may have created the tab before the response was interrupted.
            val created = try {
                readFile(file.id).tabs.firstOrNull { it.id == id && it.title == title }
            } catch (_: IOException) {
                null
            }
            created ?: throw e
        }
    }

    suspend fun append(
        fileId: String,
        target: ExportTab,
        rows: List<ExportRow>
    ): Int = withContext(Dispatchers.IO) {
        // Refresh dates and keys in case another sync wrote rows after the preview.
        appendMutex.withLock {
            val state = readTab(fileId, target.id)
            val pending = state.records.pendingRows(rows, LocalDate.now())
            if (pending.isEmpty()) return@withLock 0

            val tableId = state.table?.getString("tableId") ?: createTable(fileId, target.id, state)
            val requests = JSONArray()
            state.table?.let { upgradeDateColumn(fileId, target.id, it, requests) }
            val cells = JSONArray()
            pending.forEach { cells.put(rowData(it.cells())) }
            requests.put(JSONObject().put("appendCells", JSONObject()
                .put("sheetId", target.id)
                .put("tableId", tableId)
                .put("rows", cells)
                .put("fields", VALUE_AND_NUMBER_FORMAT)))
            request(fileId, "appendCells", ":batchUpdate", JSONObject().put("requests", requests))
            pending.size
        }
    }

    private fun upgradeDateColumn(fileId: String, tabId: Int, table: JSONObject, requests: JSONArray) {
        val dateColumn = table.objects("columnProperties").first { it.optInt("columnIndex") == 0 }
        if (dateColumn.optString("columnType") == "DATE") return

        dateColumn.put("columnType", "DATE")
        dateColumn.remove("dataValidationRule")
        requests.put(JSONObject().put("updateTable", JSONObject()
            .put("table", table)
            .put("fields", "columnProperties")))

        val range = table.getJSONObject("range")
        val firstDataRow = range.optInt("startRowIndex") + 1
        val firstColumn = range.optInt("startColumnIndex")
        val hasFooter = table.optJSONObject("rowsProperties")?.has("footerColorStyle") == true
        val endDataRow = range.getInt("endRowIndex") - if (hasFooter) 1 else 0
        if (endDataRow <= firstDataRow) return

        val values = readValues(fileId, "readPreviousDates", JSONObject()
            .put("sheetId", tabId)
            .put("startRowIndex", firstDataRow)
            .put("endRowIndex", endDataRow)
            .put("startColumnIndex", firstColumn)
            .put("endColumnIndex", firstColumn + 1))
        val dates = List(values.length()) { legacyDate(values.optJSONArray(it)?.opt(0)) }
        var index = 0
        while (index < dates.size) {
            if (dates[index] == null) {
                index++
                continue
            }
            val start = JSONObject().put("sheetId", tabId)
                .put("rowIndex", firstDataRow + index)
                .put("columnIndex", firstColumn)
            val rows = JSONArray()
            // Group consecutive legacy dates while leaving formulas and empty rows intact.
            while (index < dates.size) {
                val date = dates[index] ?: break
                rows.put(rowData(listOf(date)))
                index++
            }
            requests.put(JSONObject().put("updateCells", JSONObject()
                .put("start", start)
                .put("rows", rows)
                .put("fields", VALUE_AND_NUMBER_FORMAT)))
        }
    }

    private fun legacyDate(value: Any?): LocalDate? {
        if (value !is String || value.length != 10) return null
        return try {
            LocalDate.parse(value)
        } catch (_: DateTimeParseException) {
            null
        }
    }

    private fun createTable(fileId: String, tabId: Int, state: TabState): String {
        val requests = JSONArray()
        for ((dimension, size, required) in listOf(
            Triple("ROWS", state.grid.getInt("rowCount"), INITIAL_TABLE_ROWS),
            Triple("COLUMNS", state.grid.getInt("columnCount"), header.size)
        )) {
            if (size < required) {
                requests.put(JSONObject().put("appendDimension", JSONObject()
                    .put("sheetId", tabId)
                    .put("dimension", dimension)
                    .put("length", required - size)))
            }
        }
        requests.put(addTable(tabId, tableName(state.metadata)))
        val reply = request(fileId, "createTable", ":batchUpdate", JSONObject().put("requests", requests))
        return reply.getJSONArray("replies").getJSONObject(requests.length() - 1)
            .getJSONObject("addTable").getJSONObject("table").getString("tableId")
    }

    private fun addTable(tabId: Int, name: String): JSONObject {
        val columns = JSONArray()
        header.forEachIndexed { index, heading ->
            val type = when (index) {
                0 -> "DATE"
                3, 4 -> "DOUBLE"
                else -> "TEXT"
            }
            columns.put(JSONObject()
                .put("columnIndex", index)
                .put("columnName", heading)
                .put("columnType", type))
        }
        val range = JSONObject()
            .put("sheetId", tabId)
            .put("startRowIndex", 0)
            .put("endRowIndex", INITIAL_TABLE_ROWS)
            .put("startColumnIndex", 0)
            .put("endColumnIndex", header.size)
        return JSONObject().put("addTable", JSONObject().put("table", JSONObject()
            .put("name", name)
            .put("range", range)
            .put("columnProperties", columns)))
    }

    private fun readSheetMetadata(fileId: String): JSONObject = request(
        fileId,
        "readTableMetadata",
        "?fields=namedRanges(name),sheets(properties(sheetId,gridProperties(rowCount,columnCount))," +
            "tables(tableId,name,range,columnProperties,rowsProperties(footerColorStyle)))"
    )

    private fun tableName(metadata: JSONObject): String {
        val names = metadata.objects("sheets").flatMap { it.objects("tables") } +
            metadata.objects("namedRanges")
        val used = names.map { it.getString("name").uppercase() }.toSet()
        return generateSequence(1) { it + 1 }.map { suffix ->
            if (suffix == 1) "Health_Records" else "Health_Records_$suffix"
        }.first { it.uppercase() !in used }
    }

    private fun readTab(fileId: String, tabId: Int): TabState {
        val metadata = readSheetMetadata(fileId)
        val sheet = metadata.objects("sheets").firstOrNull {
            it.getJSONObject("properties").getInt("sheetId") == tabId
        } ?: run {
            Log.w(LOG_TAG, "findDestinationTab: tab missing from spreadsheet metadata")
            throw SheetsApiException(404)
        }
        val grid = sheet.getJSONObject("properties").optJSONObject("gridProperties")
            ?: throw ExportTabException()
        val tables = sheet.objects("tables")
        if (tables.isEmpty()) {
            if (readValues(fileId, "checkBlankTab", JSONObject().put("sheetId", tabId)).length() != 0) {
                throw ExportTabException()
            }
            return TabState(null, SheetRecords(), grid, metadata)
        }

        val table = tables.singleOrNull { candidate ->
            val columns = candidate.objects("columnProperties").associate {
                it.optInt("columnIndex") to it.getString("columnName")
            }
            columns.size == header.size && header.indices.all { columns[it] == header[it] }
        } ?: throw ExportTabException()
        val range = table.getJSONObject("range")
        val firstDataRow = range.optInt("startRowIndex") + 1
        val hasFooter = table.optJSONObject("rowsProperties")?.has("footerColorStyle") == true
        val endRow = range.getInt("endRowIndex") - if (hasFooter) 1 else 0
        val measuredAtColumn = range.optInt("startColumnIndex") + 2
        val keyColumn = range.optInt("startColumnIndex") + header.lastIndex
        val values = if (endRow > firstDataRow) {
            val dataRange = JSONObject()
                .put("sheetId", tabId)
                .put("startRowIndex", firstDataRow)
                .put("endRowIndex", endRow)
                .put("startColumnIndex", measuredAtColumn)
                .put("endColumnIndex", keyColumn + 1)
            readValues(fileId, "readSyncedRecords", dataRange, renderOption = "UNFORMATTED_VALUE")
        } else {
            JSONArray()
        }
        val entries = (0 until values.length()).asSequence().mapNotNull { index ->
            val row = values.getJSONArray(index)
            val key = row.optString(keyColumn - measuredAtColumn)
            if (key.isEmpty()) null else key to row.optString(0)
        }
        return TabState(table, SheetRecords(entries), grid, metadata)
    }

    private fun JSONObject.objects(field: String): List<JSONObject> {
        val entries = optJSONArray(field) ?: return emptyList()
        return List(entries.length()) { entries.getJSONObject(it) }
    }

    private fun readValues(
        fileId: String, operation: String, range: JSONObject, renderOption: String = "FORMULA"
    ): JSONArray {
        val response = request(fileId, operation, "/values:batchGetByDataFilter", JSONObject()
            .put("valueRenderOption", renderOption)
            .put("dataFilters", JSONArray().put(JSONObject().put("gridRange", range))))
        return response.optJSONArray("valueRanges")?.optJSONObject(0)
            ?.optJSONObject("valueRange")?.optJSONArray("values") ?: JSONArray()
    }

    private fun rowData(cells: List<Any>): JSONObject {
        val values = JSONArray()
        for (cell in cells) {
            val data = JSONObject()
            when {
                cell is LocalDate -> {
                    data.put("userEnteredValue", JSONObject().put("numberValue", cell.toSheetsDateSerial()))
                    data.put("userEnteredFormat", JSONObject().put("numberFormat", JSONObject()
                        .put("type", "DATE").put("pattern", "yyyy-mm-dd")))
                }
                cell is Number -> data.put("userEnteredValue", JSONObject().put("numberValue", cell))
                cell != "" -> data.put("userEnteredValue", JSONObject().put("stringValue", cell))
            }
            values.put(data)
        }
        return JSONObject().put("values", values)
    }

    private fun request(fileId: String, operation: String, path: String, body: JSONObject? = null): JSONObject {
        require(fileId.matches(Regex("[a-zA-Z0-9_-]+")))
        val connection = URL("https://sheets.googleapis.com/v4/spreadsheets/$fileId$path")
            .openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                val apiError = runCatching {
                    connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use {
                        JSONObject(it.readText()).optJSONObject("error")
                    }
                }.getOrNull()
                val status = apiError?.optString("status")?.takeIf { API_STATUS.matches(it) }
                val reason = apiError?.optJSONArray("errors")?.optJSONObject(0)
                    ?.optString("reason")?.takeIf { API_REASON.matches(it) }
                // The server's free-form message can contain request values. Inspect it in the debugger.
                Log.w(LOG_TAG, "$operation failed: HTTP $code, status=$status, reason=$reason")
                throw SheetsApiException(code)
            }
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
        } finally {
            connection.disconnect()
        }
    }

    private data class TabState(
        val table: JSONObject?,
        val records: SheetRecords,
        val grid: JSONObject,
        val metadata: JSONObject
    )

    companion object {
        const val DEFAULT_TAB = "Health Connect"
        private const val LOG_TAG = "SheetsExport"
        private const val INITIAL_TABLE_ROWS = 2
        private const val VALUE_AND_NUMBER_FORMAT = "userEnteredValue,userEnteredFormat.numberFormat"
        private val API_STATUS = Regex("[A-Z_]{1,40}")
        private val API_REASON = Regex("[A-Za-z_]{1,40}")
        private val header = listOf("Date", "Type", "Measured at", "Steps", "Weight (kg)", "Record key")
        private val appendMutex = Mutex()
    }
}
