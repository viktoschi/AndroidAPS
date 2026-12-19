package app.aaps.pump.ypsopump.bench

import java.time.LocalDateTime

interface BenchPhone {

    val androidVersion: String
    fun elapsedMillis(): Long
    fun now(): LocalDateTime
    fun bluetoothOn(): Boolean
}
