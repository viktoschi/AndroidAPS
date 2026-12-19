package app.aaps.pump.ypsopump.bench

import java.io.File
import java.io.FileOutputStream

/**
 * The report on disk while the run goes: each line is appended as it happens, and [sync] forces it to storage, so a
 * killed process still leaves the lines up to its last pump change. It is never replaced or truncated.
 */
class ReportFile(private val file: File) {

    private val out = FileOutputStream(file, true)

    fun line(text: String) {
        out.write("$text\n".toByteArray())
        out.flush()
    }

    fun sync() {
        out.fd.sync()
    }

    /** Leaves the streamed file as it is and writes the rendered report beside it as `<name>-final.txt`. */
    fun finish(rendered: String): File {
        out.close()
        val final = File(file.parentFile, file.nameWithoutExtension + "-final." + file.extension)
        FileOutputStream(final).use {
            it.write("$rendered\n".toByteArray())
            it.fd.sync()
        }
        return final
    }
}
