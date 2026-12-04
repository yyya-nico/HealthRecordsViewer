package co.yyyanico.healthrecordsviewer

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.Period
import java.time.ZoneId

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
    suspend fun readWeights(start: LocalDate, end: LocalDate): List<WeightMeasurement> {
        val range = TimeRangeFilter.between(
            start.atTime(WEIGHT_DAY_START, 0).atZone(zone).toInstant(),
            end.plusDays(1).atTime(WEIGHT_DAY_START, 0).atZone(zone).toInstant()
        )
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

    suspend fun readDailySteps(start: LocalDate, end: LocalDate): List<Pair<LocalDate, Long>> {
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
