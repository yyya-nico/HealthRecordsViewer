package co.yyyanico.healthrecordsviewer

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.Period
import java.time.ZoneId
import java.time.ZoneOffset

internal data class WeightMeasurement(
    val id: String,
    val measuredAt: OffsetDateTime,
    val kilograms: Double
) {
    val recordDate: LocalDate get() = currentRecordDate(measuredAt.toLocalDateTime())
}

internal class HealthRecordReader(
    private val client: HealthConnectClient,
    private val zone: ZoneId = ZoneId.systemDefault()
) {
    suspend fun readWeights(start: LocalDate, end: LocalDate): List<WeightMeasurement> =
        readWeights(
            TimeRangeFilter.between(
                start.atTime(WEIGHT_DAY_START, 0).atZone(zone).toInstant(),
                end.plusDays(1).atTime(WEIGHT_DAY_START, 0).atZone(zone).toInstant()
            )
        )

    suspend fun readSyncRows(records: SheetRecords, now: Instant): List<ExportRow> {
        val today = now.atZone(zone).toLocalDate()
        val yesterday = today.minusDays(1)
        val latestSteps = records.latestSteps
        val stepsStart = when {
            latestSteps == null -> firstStepsDay(today)
            latestSteps < yesterday -> latestSteps.plusDays(1)
            else -> null
        }
        val steps = if (stepsStart == null) emptyList() else readDailySteps(stepsStart, yesterday)

        val latestWeight = records.latestWeight
        val weights = when {
            latestWeight == null -> readWeights(TimeRangeFilter.before(now))
            latestWeight < now -> readWeights(TimeRangeFilter.between(latestWeight, now))
            else -> emptyList()
        }
        return records.pendingRows(exportRows(steps, weights), today)
    }

    private suspend fun readWeights(range: TimeRangeFilter): List<WeightMeasurement> {
        val measurements = mutableListOf<WeightMeasurement>()
        var pageToken: String? = null
        do {
            val page = client.readRecords(
                ReadRecordsRequest(WeightRecord::class, range, pageToken = pageToken)
            )
            measurements += page.records.map { record ->
                WeightMeasurement(
                    record.metadata.id,
                    record.time.atZone(zone).toOffsetDateTime(),
                    record.weight.inKilograms
                )
            }
            pageToken = page.pageToken
        } while (!pageToken.isNullOrEmpty())
        return measurements.sortedBy { it.measuredAt.toInstant() }
    }

    suspend fun readSteps(date: LocalDate): Long? = client.aggregate(
        AggregateRequest(
            metrics = setOf(StepsRecord.COUNT_TOTAL),
            timeRangeFilter = TimeRangeFilter.between(date.atStartOfDay(), date.plusDays(1).atStartOfDay())
        )
    )[StepsRecord.COUNT_TOTAL]

    private suspend fun firstStepsDay(today: LocalDate): LocalDate? {
        // Find a lower bound for the grouped query. Use the earliest possible local
        // date because later records can have different zone offsets.
        val first = client.readRecords(ReadRecordsRequest(
            StepsRecord::class,
            TimeRangeFilter.before(today.atStartOfDay().toInstant(ZoneOffset.MIN)),
            pageSize = 1
        )).records.firstOrNull()
        return first?.startTime?.atOffset(ZoneOffset.MIN)?.toLocalDate()
    }

    private suspend fun readDailySteps(start: LocalDate, end: LocalDate): List<Pair<LocalDate, Long>> {
        if (end.isBefore(start)) return emptyList()
        if (start == end) return listOfNotNull(readSteps(start)?.let { start to it })
        return client.aggregateGroupByPeriod(
            AggregateGroupByPeriodRequest(
                metrics = setOf(StepsRecord.COUNT_TOTAL),
                timeRangeFilter = TimeRangeFilter.between(start.atStartOfDay(), end.plusDays(1).atStartOfDay()),
                timeRangeSlicer = Period.ofDays(1)
            )
        ).mapNotNull { bucket ->
            bucket.result[StepsRecord.COUNT_TOTAL]?.let { bucket.startTime.toLocalDate() to it }
        }
    }
}

private const val WEIGHT_DAY_START = 4

internal fun currentRecordDate(now: LocalDateTime = LocalDateTime.now()): LocalDate =
    if (now.hour < WEIGHT_DAY_START) now.toLocalDate().minusDays(1) else now.toLocalDate()
