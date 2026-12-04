package co.yyyanico.healthrecordsviewer

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.OffsetDateTime

class SheetsExportTest {
    @Test
    fun syncUsesLatestDateAndMeasurementTimeIndependently() {
        val today = LocalDate.parse("2026-12-05")
        val latestWeightTime = OffsetDateTime.parse("2026-12-05T01:30:00+09:00")
        val records = SheetRecords(sequenceOf(
            "steps:2026-12-03" to "",
            "weight:latest" to latestWeightTime.toString(),
            "steps:2026-12-01" to "",
            "weight:older" to "2026-12-04T23:00:00+09:00"
        ))
        val rows = exportRows(
            steps = (0L..3L).map { today.minusDays(it) to 1000L },
            weights = listOf(
                WeightMeasurement("earlier", latestWeightTime.minusMinutes(10), 68.5),
                WeightMeasurement("same-time", OffsetDateTime.parse("2026-12-04T16:30:00Z"), 68.4),
                WeightMeasurement("new", latestWeightTime.plusMinutes(10), 68.3)
            )
        )

        assertEquals(LocalDate.parse("2026-12-03"), records.latestSteps)
        assertEquals(latestWeightTime.toInstant(), records.latestWeight)
        assertEquals(
            setOf("steps:2026-12-04", "weight:new"),
            records.pendingRows(rows, today).map { it.key }.toSet()
        )
    }

    @Test
    fun firstSyncIncludesAvailableHistoryAndCanBeRetriedWithoutDuplicates() {
        val today = LocalDate.parse("2026-12-05")
        val measurement = WeightMeasurement("first", OffsetDateTime.parse("2026-12-05T03:55:00+09:00"), 68.4)
        val allRows = exportRows(listOf(today.minusDays(40) to 2000L, today to 400L), listOf(measurement))

        val pending = SheetRecords().pendingRows(allRows, today)
        assertEquals(listOf("steps:2026-10-26", "weight:first"), pending.map { it.key })

        val afterSync = SheetRecords(pending.asSequence().map {
            it.key to it.measurement?.measuredAt?.toString().orEmpty()
        })
        assertEquals(emptyList<ExportRow>(), afterSync.pendingRows(allRows, today))
    }

    @Test
    fun syncDeduplicatesByKeyWhenExistingMeasurementTimeWasEdited() {
        val today = LocalDate.parse("2026-12-05")
        val measurement = WeightMeasurement("edited", OffsetDateTime.parse("2026-12-05T09:00:00+09:00"), 68.4)
        val records = SheetRecords(sequenceOf("weight:edited" to ""))

        assertEquals(emptyList<ExportRow>(), records.pendingRows(exportRows(emptyList(), listOf(measurement)), today))
    }

    @Test
    fun exportPreservesAllMeasurementsAndUsesFourAmBoundary() {
        val day = LocalDate.parse("2026-12-01")
        val morning = WeightMeasurement("morning", OffsetDateTime.parse("2026-12-01T07:15:00+09:00"), 68.4)
        val evening = WeightMeasurement("evening", OffsetDateTime.parse("2026-12-01T22:40:00+09:00"), 69.1)
        val beforeBoundary = WeightMeasurement("late", OffsetDateTime.parse("2026-12-02T03:59:59+09:00"), 68.9)
        val afterBoundary = WeightMeasurement("next", OffsetDateTime.parse("2026-12-02T04:00:00+09:00"), 68.5)

        val rows = exportRows(
            listOf(day to 8240L),
            listOf(morning, evening, evening.copy(id = "same-time"), beforeBoundary, afterBoundary, evening)
        )

        assertEquals(
            listOf("steps:2026-12-01", "weight:morning", "weight:evening", "weight:same-time", "weight:late", "weight:next"),
            rows.map { it.key }
        )
        assertEquals(List(5) { day } + day.plusDays(1), rows.map { it.date })
        assertEquals(listOf(day, "weight", "2026-12-01T22:40:00+09:00", "", 69.1, "weight:evening"), rows[2].cells())
    }

    @Test
    fun sheetsDateSerialUsesDecember30EpochAndHasNoLeapDayIn1900() {
        assertEquals(0L, LocalDate.of(1899, 12, 30).toSheetsDateSerial())
        assertEquals(60L, LocalDate.of(1900, 2, 28).toSheetsDateSerial())
        assertEquals(61L, LocalDate.of(1900, 3, 1).toSheetsDateSerial())
    }
}
