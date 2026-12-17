/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */
package io.ktor.util.date

import System.DateTimeOffset
import System.TimeSpan

public actual fun GMTDate(timestamp: Long?): GMTDate {
    val millis = timestamp ?: getTimeMillis()
    val utc = DateTimeOffset.FromUnixTimeMilliseconds(millis).UtcDateTime
    // .NET DayOfWeek: Sunday = 0; ktor WeekDay: Monday = 0.
    val dotnetDayOfWeek = System.Convert.ToInt32(utc.DayOfWeek as Any)
    return GMTDate(
        seconds = utc.Second,
        minutes = utc.Minute,
        hours = utc.Hour,
        dayOfWeek = WeekDay.from((dotnetDayOfWeek + 6) % 7),
        dayOfMonth = utc.Day,
        dayOfYear = utc.DayOfYear - 1,
        month = Month.from(utc.Month - 1),
        year = utc.Year,
        timestamp = millis,
    )
}

public actual fun GMTDate(seconds: Int, minutes: Int, hours: Int, dayOfMonth: Int, month: Month, year: Int): GMTDate {
    val offset = DateTimeOffset(year, month.ordinal + 1, dayOfMonth, hours, minutes, seconds, TimeSpan.Zero)
    return GMTDate(offset.ToUnixTimeMilliseconds())
}

public actual fun getTimeMillis(): Long = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
