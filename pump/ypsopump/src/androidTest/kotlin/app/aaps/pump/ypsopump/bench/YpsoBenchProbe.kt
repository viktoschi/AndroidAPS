package app.aaps.pump.ypsopump.bench

import android.app.Instrumentation
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.pump.ypsopump.ble.YpsoBleTransportImpl
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * The bench probe's entry point on a phone, run with `am instrument` against a bench pump connected to no one.
 * It passes the probe only the arguments the probe knows and writes the report to logcat, live to the instrumentation
 * output (frame lines omitted) and, line by line as the run goes, to a file in this test package's external files directory.
 */
@RunWith(AndroidJUnit4::class)
class YpsoBenchProbe {

    @Test
    fun run() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val given = InstrumentationRegistry.getArguments()
        val names = setOf(BenchArgumentNames.STEP, BenchArgumentNames.KEY, BenchArgumentNames.ADDRESS, BenchArgumentNames.BENCH, BenchArgumentNames.START_COUNTER) +
            BenchSteps.all.flatMap { step -> step.arguments.map { it.name } }
        val arguments = names.mapNotNull { name -> given.getString(name)?.let { name to it } }.toMap()
        val redaction = Redaction(listOfNotNull(arguments[BenchArgumentNames.KEY], arguments[BenchArgumentNames.ADDRESS]))
        val transport = YpsoBleTransportImpl(context, TransportLog(redaction))
        val step = BenchSteps.all.firstOrNull { it.name == arguments[BenchArgumentNames.STEP] }?.name ?: "list"
        val file = File(context.getExternalFilesDir(null), "ypso-bench-$step-${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}.txt")
        val onDisk = ReportFile(file)
        Log.i(TAG, "report file: ${file.absolutePath}")
        val live: (String) -> Unit = { line ->
            if (!line.startsWith("    ")) instrumentation.sendStatus(LIVE, Bundle().apply { putString(Instrumentation.REPORT_KEY_STREAMRESULT, "$line\n") })
        }
        val probe = BenchProbe(transport, AndroidPhone(context), { Log.i(TAG, it); onDisk.line(it); live(it) }, onDisk::sync)
        val report = runBlocking { probe.run(arguments) }.render()
        val final = onDisk.finish(report)
        val alerts = report.lines().takeWhile { !it.startsWith(BenchProbe.HEADER) }.joinToString("") { "$it\n" }
        instrumentation.sendStatus(LIVE, Bundle().apply { putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\n${alerts}report as it happened: ${file.absolutePath}\nreport with failures first: ${final.absolutePath}\n") })
    }

    private class AndroidPhone(private val context: Context) : BenchPhone {

        override val androidVersion: String = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        override fun elapsedMillis(): Long = SystemClock.elapsedRealtime()
        override fun now(): LocalDateTime = LocalDateTime.now()
        override fun bluetoothOn(): Boolean = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager?)?.adapter?.isEnabled == true
    }

    /** The transport never logs the key or the address; this removes them anyway, should an Android message carry one. */
    private class TransportLog(private val redaction: Redaction) : AAPSLogger {

        private fun log(priority: Int, tag: LTag?, message: String, throwable: Throwable? = null) {
            val line = redaction.clean("${tag?.name ?: ""} $message${throwable?.let { " ${it::class.java.simpleName}: ${it.message}" } ?: ""}")
            Log.println(priority, TAG, line)
        }

        override fun debug(message: String) = log(Log.DEBUG, null, message)
        override fun debug(enable: Boolean, tag: LTag, message: String) = if (enable) log(Log.DEBUG, tag, message) else Unit
        override fun debug(tag: LTag, message: String) = log(Log.DEBUG, tag, message)
        override fun debug(tag: LTag, accessor: () -> String) = log(Log.DEBUG, tag, accessor())
        override fun debug(tag: LTag, format: String, vararg arguments: Any?) = log(Log.DEBUG, tag, String.format(format, *arguments))
        override fun warn(tag: LTag, message: String) = log(Log.WARN, tag, message)
        override fun warn(tag: LTag, format: String, vararg arguments: Any?) = log(Log.WARN, tag, String.format(format, *arguments))
        override fun info(tag: LTag, message: String) = log(Log.INFO, tag, message)
        override fun info(tag: LTag, format: String, vararg arguments: Any?) = log(Log.INFO, tag, String.format(format, *arguments))
        override fun error(tag: LTag, message: String) = log(Log.ERROR, tag, message)
        override fun error(tag: LTag, message: String, throwable: Throwable) = log(Log.ERROR, tag, message, throwable)
        override fun error(tag: LTag, format: String, vararg arguments: Any?) = log(Log.ERROR, tag, String.format(format, *arguments))
        override fun error(message: String) = log(Log.ERROR, null, message)
        override fun error(message: String, throwable: Throwable) = log(Log.ERROR, null, message, throwable)
        override fun error(format: String, vararg arguments: Any?) = log(Log.ERROR, null, String.format(format, *arguments))
        override fun debug(className: String, methodName: String, lineNumber: Int, tag: LTag, message: String) = log(Log.DEBUG, tag, message)
        override fun info(className: String, methodName: String, lineNumber: Int, tag: LTag, message: String) = log(Log.INFO, tag, message)
        override fun warn(className: String, methodName: String, lineNumber: Int, tag: LTag, message: String) = log(Log.WARN, tag, message)
        override fun error(className: String, methodName: String, lineNumber: Int, tag: LTag, message: String) = log(Log.ERROR, tag, message)
    }

    private companion object {

        const val TAG = "YpsoBench"

        /** Any code the test runner does not use for its own results; each line reaches `am instrument -w` as it happens. */
        const val LIVE = 2
    }
}
