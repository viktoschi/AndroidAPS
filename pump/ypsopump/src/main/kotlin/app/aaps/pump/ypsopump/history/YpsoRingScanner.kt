package app.aaps.pump.ypsopump.history

import app.aaps.pump.ypsopump.link.EncryptedRead
import app.aaps.pump.ypsopump.link.EncryptedWrite
import app.aaps.pump.ypsopump.link.YpsoLink
import app.aaps.pump.ypsopump.protocol.HistoryRing
import app.aaps.pump.ypsopump.protocol.HistoryRow
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoHistory
import app.aaps.pump.ypsopump.session.YpsoSession

/** What reading rows of one of the alarm or system history rings gave. */
sealed interface RingRead {

    /** The newest [rows] of the ring, newest first; [count] is the ring size the pump reported. */
    data class Rows(val ring: HistoryRing, val count: Int, val rows: List<HistoryRow>) : RingRead

    data object KeyRejected : RingRead

    data object NotConnected : RingRead

    data object PumpRestarted : RingRead

    data class NotRead(val reason: String) : RingRead
}

/**
 * Reads up to [maxRows] newest rows of a ring that is not the event ring, one selector write and value read at a time.
 * The selector is written before every row, so the read does not depend on whether a value read advances it.
 */
class YpsoRingScanner(private val link: YpsoLink, private val session: YpsoSession) {

    suspend fun read(ring: HistoryRing, maxRows: Int): RingRead {
        val reboot = session.rebootCounter
        val count = when (val read = readBody(ring.count)) {
            is Got.Body    -> when (val decoded = YpsoHistory.decodeCount(read.body)) {
                is YpsoDecoding.Ok      -> decoded.value.takeIf { it <= ring.size } ?: return RingRead.NotRead("${ring.name.lowercase()} count ${decoded.value}")
                is YpsoDecoding.Failure -> return RingRead.NotRead("${ring.name.lowercase()} count: ${decoded.reason}")
            }

            is Got.Failure -> return read.failure
        }
        val wanted = minOf(count, maxRows.toLong()).toInt()
        val rows = ArrayList<HistoryRow>(wanted)
        for (index in 0 until wanted) {
            val body = (ring.select(index) as? YpsoEncoding.Ok)?.value ?: return RingRead.NotRead("${ring.name.lowercase()} index $index refused")
            when (val written = link.write(ring.index, body)) {
                EncryptedWrite.Accepted     -> Unit
                EncryptedWrite.KeyRejected  -> return RingRead.KeyRejected
                EncryptedWrite.NotConnected -> return RingRead.NotConnected
                else                        -> return RingRead.NotRead("${ring.name.lowercase()} selector $index: $written")
            }
            if (session.rebootCounter != reboot) return RingRead.PumpRestarted
            when (val read = readBody(ring.value)) {
                is Got.Body    -> when (val decoded = YpsoHistory.decodeRow(read.body)) {
                    is YpsoDecoding.Ok      -> rows += decoded.value
                    is YpsoDecoding.Failure -> return RingRead.NotRead("${ring.name.lowercase()} row $index: ${decoded.reason}")
                }

                is Got.Failure -> return read.failure
            }
        }
        return RingRead.Rows(ring, count.toInt(), rows)
    }

    private suspend fun readBody(characteristic: YpsoCharacteristic): Got = when (val read = link.read(characteristic)) {
        is EncryptedRead.Body      -> Got.Body(read.body)
        EncryptedRead.KeyRejected  -> Got.Failure(RingRead.KeyRejected)
        EncryptedRead.NotConnected -> Got.Failure(RingRead.NotConnected)
        is EncryptedRead.NotRead   -> Got.Failure(if (link.isReady) RingRead.NotRead("$characteristic: ${read.reason}") else RingRead.NotConnected)
    }

    private sealed interface Got {

        class Body(val body: ByteArray) : Got

        class Failure(val failure: RingRead) : Got
    }
}
