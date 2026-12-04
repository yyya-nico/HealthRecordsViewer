package co.yyyanico.healthrecordsviewer

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.OffsetDateTime

class SheetsExportTest {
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
