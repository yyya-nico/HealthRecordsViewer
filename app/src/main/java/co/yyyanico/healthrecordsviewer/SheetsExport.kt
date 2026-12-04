package co.yyyanico.healthrecordsviewer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlin.random.Random

internal data class ExportRow(
    val date: LocalDate,
    val key: String,
    val steps: Long? = null,
    val measurement: WeightMeasurement? = null
) {
    fun cells(): List<Any> = listOf(
        date.toString(),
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

internal data class ExportTab(val id: Int, val title: String, val isGrid: Boolean = true)
internal data class ExportFile(val id: String, val title: String, val tabs: List<ExportTab>)

internal class SheetsApiException(val status: Int) : IOException()
internal class ExportTabException : IOException()

internal class SheetsExport(private val token: String) {
    suspend fun readFile(fileId: String): ExportFile = withContext(Dispatchers.IO) {
        val response = request(fileId, "?fields=properties(title),sheets(properties(sheetId,title,sheetType))")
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

    suspend fun pendingRows(fileId: String, tab: ExportTab, rows: List<ExportRow>): List<ExportRow> =
        withContext(Dispatchers.IO) {
            val state = readTab(fileId, tab.id)
            rows.filterNot { it.key in state.keys }
        }

    suspend fun validateTab(fileId: String, tab: ExportTab) {
        withContext(Dispatchers.IO) { hasExportHeader(fileId, tab.id) }
    }

    suspend fun createTab(file: ExportFile, title: String): ExportTab = withContext(Dispatchers.IO) {
        val id = Random.nextInt(1, Int.MAX_VALUE)
        val properties = JSONObject()
            .put("sheetId", id)
            .put("title", title)
            .put("gridProperties", JSONObject().put("frozenRowCount", 1))
        val requests = JSONArray()
            .put(JSONObject().put("addSheet", JSONObject().put("properties", properties)))
            .put(appendCells(id, JSONArray().put(rowData(header))))
        try {
            request(file.id, ":batchUpdate", JSONObject().put("requests", requests))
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
        // Refresh keys on each write, including retries after an uncertain response.
        appendMutex.withLock {
            val state = readTab(fileId, target.id)
            val pending = rows.filterNot { it.key in state.keys }
            if (pending.isEmpty()) return@withLock 0

            val cells = JSONArray()
            if (!state.hasHeader) cells.put(rowData(header))
            pending.forEach { cells.put(rowData(it.cells())) }
            val requests = JSONArray().put(appendCells(target.id, cells))
            request(fileId, ":batchUpdate", JSONObject().put("requests", requests))
            pending.size
        }
    }

    private fun appendCells(tabId: Int, rows: JSONArray): JSONObject =
        JSONObject().put("appendCells", JSONObject()
            .put("sheetId", tabId)
            .put("rows", rows)
            .put("fields", "userEnteredValue"))

    private fun readTab(fileId: String, tabId: Int): TabState {
        if (!hasExportHeader(fileId, tabId)) return TabState(false, emptySet())

        val ids = readValues(fileId, JSONObject().put("sheetId", tabId)
            .put("startRowIndex", 1)
            .put("startColumnIndex", header.lastIndex)
            .put("endColumnIndex", header.size))
        return TabState(true, (0 until ids.length()).mapNotNull { index ->
            ids.optJSONArray(index)?.optString(0)?.takeIf { it.isNotEmpty() }
        }.toSet())
    }

    private fun hasExportHeader(fileId: String, tabId: Int): Boolean {
        val firstRow = readValues(fileId, JSONObject().put("sheetId", tabId).put("endRowIndex", 1))
            .optJSONArray(0)
        if (firstRow == null) {
            // A blank first row can still belong to a sheet with data below it.
            if (readValues(fileId, JSONObject().put("sheetId", tabId)).length() != 0) {
                throw ExportTabException()
            }
            return false
        }
        if (header.indices.any { firstRow.optString(it) != header[it] }) throw ExportTabException()
        return true
    }

    private fun readValues(fileId: String, range: JSONObject): JSONArray {
        val response = request(fileId, "/values:batchGetByDataFilter", JSONObject()
            .put("valueRenderOption", "FORMULA")
            .put("dataFilters", JSONArray().put(JSONObject().put("gridRange", range))))
        return response.optJSONArray("valueRanges")?.optJSONObject(0)
            ?.optJSONObject("valueRange")?.optJSONArray("values") ?: JSONArray()
    }

    private fun rowData(cells: List<Any>): JSONObject {
        val values = JSONArray()
        for (cell in cells) {
            val data = JSONObject()
            if (cell != "") {
                val field = if (cell is Number) "numberValue" else "stringValue"
                data.put("userEnteredValue", JSONObject().put(field, cell))
            }
            values.put(data)
        }
        return JSONObject().put("values", values)
    }

    private fun request(fileId: String, path: String, body: JSONObject? = null): JSONObject {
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
            if (code !in 200..299) throw SheetsApiException(code)
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
        } finally {
            connection.disconnect()
        }
    }

    private data class TabState(val hasHeader: Boolean, val keys: Set<String>)

    companion object {
        const val DEFAULT_TAB = "Health Connect"
        private val header = listOf("Date", "Type", "Measured at", "Steps", "Weight (kg)", "Record key")
        private val appendMutex = Mutex()
    }
}
