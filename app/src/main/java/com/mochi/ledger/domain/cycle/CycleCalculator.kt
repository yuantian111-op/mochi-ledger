package com.mochi.ledger.domain.cycle

import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class CycleWindow(
    val cycleKey: String,
    val startMs: Long,
    val endMsExclusive: Long
) {
    fun contains(t: Long): Boolean = t >= startMs && t < endMsExclusive

    /** 发薪日模式标签：MM/dd – MM/dd */
    fun paydayRangeLabel(zone: ZoneId = CycleCalculator.ZONE_SHANGHAI): String {
        val fmt = DateTimeFormatter.ofPattern("MM/dd")
        val s = Instant.ofEpochMilli(startMs).atZone(zone).toLocalDate().format(fmt)
        val e = Instant.ofEpochMilli(endMsExclusive - 1L).atZone(zone).toLocalDate().format(fmt)
        return "$s – $e"
    }

    /** 自然月标签：yyyy年M月 */
    fun naturalMonthLabel(zone: ZoneId = CycleCalculator.ZONE_SHANGHAI): String {
        val ld = Instant.ofEpochMilli(startMs).atZone(zone).toLocalDate()
        return "${ld.year}年${ld.monthValue}月"
    }

    /** 非自然月模式下的通用展示标签 */
    fun displayLabel(paydayEnabled: Boolean, zone: ZoneId = CycleCalculator.ZONE_SHANGHAI): String {
        return if (paydayEnabled) paydayRangeLabel(zone) else naturalMonthLabel(zone)
    }
}

object CycleCalculator {
    val ZONE_SHANGHAI: ZoneId = ZoneId.of("Asia/Shanghai")

    fun effectivePayday(year: Int, month: Int, d: Int): Int {
        val safeD = d.coerceIn(1, 31)
        return minOf(safeD, YearMonth.of(year, month).lengthOfMonth())
    }

    fun windowFor(paydayEnabled: Boolean, d: Int, refMs: Long, zone: ZoneId = ZONE_SHANGHAI): CycleWindow {
        return if (!paydayEnabled) {
            val ym = YearMonth.from(Instant.ofEpochMilli(refMs).atZone(zone))
            val start = ym.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val end = ym.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
            CycleWindow("%04d-%02d".format(ym.year, ym.monthValue), start, end)
        } else {
            cycleContaining(refMs, d, zone)
        }
    }

    fun cycleContaining(instantMs: Long, d: Int, zone: ZoneId = ZONE_SHANGHAI): CycleWindow {
        val safeD = d.coerceIn(1, 31)
        val date = Instant.ofEpochMilli(instantMs).atZone(zone).toLocalDate()
        var ym = YearMonth.from(date)
        var startDay = effectivePayday(ym.year, ym.monthValue, safeD)
        if (date.dayOfMonth < startDay) {
            ym = ym.minusMonths(1)
            startDay = effectivePayday(ym.year, ym.monthValue, safeD)
        }
        val nextYm = ym.plusMonths(1)
        val nextStartDay = effectivePayday(nextYm.year, nextYm.monthValue, safeD)
        val startMs = ym.atDay(startDay).atStartOfDay(zone).toInstant().toEpochMilli()
        val endMs = nextYm.atDay(nextStartDay).atStartOfDay(zone).toInstant().toEpochMilli()
        val key = "%04d-%02d-%02d".format(ym.year, ym.monthValue, startDay)
        return CycleWindow(key, startMs, endMs)
    }

    fun shiftWindow(w: CycleWindow, offset: Int, paydayEnabled: Boolean, d: Int, zone: ZoneId = ZONE_SHANGHAI): CycleWindow {
        if (offset == 0) return w
        var cur = w
        if (offset < 0) {
            var k = 0
            while (k > offset) {
                cur = windowFor(paydayEnabled, d, cur.startMs - 1L, zone)
                k--
            }
        } else {
            var k = 0
            while (k < offset) {
                cur = windowFor(paydayEnabled, d, cur.endMsExclusive, zone)
                k++
            }
        }
        return cur
    }

    fun last6Windows(current: CycleWindow, paydayEnabled: Boolean, d: Int, zone: ZoneId = ZONE_SHANGHAI): List<CycleWindow> {
        return (-5..0).map { shiftWindow(current, it, paydayEnabled, d, zone) }
    }
}
