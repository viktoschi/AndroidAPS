package app.aaps.pump.ypsopump.link

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.pump.ypsopump.protocol.FirmwareVersion
import app.aaps.pump.ypsopump.protocol.ServiceVersion
import app.aaps.pump.ypsopump.protocol.SystemStatus
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoEnvelope
import app.aaps.pump.ypsopump.protocol.YpsoReadStatus
import app.aaps.pump.ypsopump.protocol.YpsoStatus
import app.aaps.pump.ypsopump.protocol.YpsoVersions
import app.aaps.pump.ypsopump.protocol.YpsoWriteStatus
import app.aaps.pump.ypsopump.protocol.ble.GattConnect
import app.aaps.pump.ypsopump.protocol.ble.GattLink
import app.aaps.pump.ypsopump.protocol.ble.GattRead
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import app.aaps.pump.ypsopump.protocol.ble.MessageRead
import app.aaps.pump.ypsopump.protocol.ble.MessageWrite
import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport
import app.aaps.pump.ypsopump.protocol.ble.readMessage
import app.aaps.pump.ypsopump.protocol.ble.writeAccessPassword
import app.aaps.pump.ypsopump.protocol.ble.writeMessage
import app.aaps.pump.ypsopump.session.Opened
import app.aaps.pump.ypsopump.session.Sealed
import app.aaps.pump.ypsopump.session.YpsoSession
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

sealed interface LinkOpen {

    data class Ready(val firmware: FirmwareVersion) : LinkOpen

    /** The phone holds no bond with the pump: Android lost it, or it was never made. */
    data object NotBonded : LinkOpen

    data object KeyRejected : LinkOpen

    /** A pump whose messages this driver was not written for. */
    data class Unsupported(val reason: String) : LinkOpen

    data class Failed(val reason: String) : LinkOpen
}

sealed interface EncryptedRead {

    class Body(val body: ByteArray, val rebooted: Boolean) : EncryptedRead

    /** Code 140, or a response that does not authenticate under the key. */
    data object KeyRejected : EncryptedRead

    data object NotConnected : EncryptedRead

    data class NotRead(val reason: String) : EncryptedRead
}

sealed interface EncryptedWrite {

    /** Every frame got 0, which does not prove the command took effect. */
    data object Accepted : EncryptedWrite

    /** The pump refused the write with a listed code other than 139: nothing happened. */
    data class Refused(val status: YpsoWriteStatus) : EncryptedWrite

    data object KeyRejected : EncryptedWrite

    data object NotConnected : EncryptedWrite

    /** Nothing went out, or only sends of a selector write that the pump refused with 139. */
    data class NotSent(val reason: String) : EncryptedWrite

    /** The command write was not sent: the selector write that verifies the pump's floor ended with [gate]. */
    data class GateNotPassed(val gate: EncryptedWrite) : EncryptedWrite

    /** The command write was not sent: the session holds a pump restart that has not been acknowledged. */
    data object PumpRestarted : EncryptedWrite

    /** A selector write was refused with 139 at every counter of its search; the link is closed. */
    data object FloorNotFound : EncryptedWrite

    /** It may have gone out and may have taken effect. */
    data class Unknown(val reason: String) : EncryptedWrite
}

sealed interface StatusRead {

    data class Read(val status: SystemStatus, val rebooted: Boolean) : StatusRead

    data object KeyRejected : StatusRead

    data object NotConnected : StatusRead

    data class NotRead(val reason: String) : StatusRead
}

sealed interface KeyCheck {

    data class Verified(val status: SystemStatus) : KeyCheck

    /** The pump answered, and not under this key. */
    data object NotAccepted : KeyCheck

    data class NotChecked(val reason: String) : KeyCheck
}

/**
 * One authenticated link to the pump: connect, access password, version gate, then encrypted reads and writes one
 * at a time. Every call ends within its timeout. An operation runs only on the link this object opened; a link that
 * someone else replaced it with carries no password and is not used.
 */
class YpsoLink(
    private val transport: YpsoBleTransport,
    private val session: YpsoSession,
    private val aapsLogger: AAPSLogger,
    private val now: () -> Long
) {

    private val operations = Mutex()

    @Volatile private var opened: Int? = null
    private var decryptedOnLink = false
    private var verifiedUnder: Long? = null
    private val floorVerified: Boolean get() = verifiedUnder == session.keyGeneration
    private var pacedUntil = 0L

    val isReady: Boolean get() = opened?.let { transport.link.value == GattLink.Ready(it) } == true

    suspend fun open(address: String): LinkOpen = exclusive {
        val wait = pacedUntil - now()
        if (wait > 0) delay(wait)
        val started = now()
        val result = connect(address)
        if (result !is LinkOpen.Ready) {
            val elapsed = now() - started
            aapsLogger.warn(LTag.PUMPBTCOMM, "YpsoPump connect failed after $elapsed ms: $result")
            closeLocked()
            if (elapsed < FAST_FAILURE_MILLIS) pacedUntil = now() + PACING_MILLIS
        }
        result
    }

    private suspend fun connect(address: String): LinkOpen {
        closeLocked()
        val connected = withTimeoutOrNull(CONNECT_TIMEOUT_MILLIS) { transport.connect(address) }
        val number = when (connected) {
            is GattConnect.Ready        -> connected.link
            GattConnect.NotBonded       -> return LinkOpen.NotBonded
            null                        -> return LinkOpen.Failed("connect timed out")
            else                        -> return LinkOpen.Failed(connected.toString())
        }
        val password = when (val written = withTimeoutOrNull(OPERATION_TIMEOUT_MILLIS) { transport.writeAccessPassword(address) }) {
            null                    -> return LinkOpen.Failed("password write timed out")
            is YpsoEncoding.Refused -> return LinkOpen.Failed(written.reason)
            is YpsoEncoding.Ok      -> written.value
        }
        when (password) {
            GattWrite.Success                                         -> Unit
            GattWrite.Status(YpsoReadStatus.KEY_NOT_ACCEPTED.code) -> {
                rejectStoredKey()
                return LinkOpen.KeyRejected
            }
            else                                                      -> return LinkOpen.Failed("password write: $password")
        }
        val master = readVersion(YpsoCharacteristic.MASTER_SOFTWARE_VERSION, YpsoVersions::decodeFirmware) ?: return LinkOpen.Failed("no master version")
        val supervisor = readVersion(YpsoCharacteristic.SUPERVISOR_SOFTWARE_VERSION, YpsoVersions::decodeFirmware) ?: return LinkOpen.Failed("no supervisor version")
        val control = readVersion(YpsoCharacteristic.CONTROL_SERVICE_VERSION, YpsoVersions::decodeServiceVersion) ?: return LinkOpen.Failed("no control version")
        if (master != SUPPORTED_FIRMWARE || supervisor != SUPPORTED_FIRMWARE || control != SUPPORTED_CONTROL_SERVICE)
            return LinkOpen.Unsupported("firmware $master and $supervisor, control service $control")
        if (transport.link.value != GattLink.Ready(number)) return LinkOpen.Failed("link dropped while opening")
        opened = number
        decryptedOnLink = false
        verifiedUnder = null
        return LinkOpen.Ready(master)
    }

    private suspend fun <T> readVersion(characteristic: YpsoCharacteristic, decode: (ByteArray) -> YpsoDecoding<T>): T? {
        val read = withTimeoutOrNull(OPERATION_TIMEOUT_MILLIS) { transport.read(characteristic) } as? GattRead.Value ?: return null
        return (decode(read.bytes) as? YpsoDecoding.Ok)?.value
    }

    fun close() {
        opened = null
        closeLocked()
    }

    private fun closeLocked() {
        opened = null
        if (transport.link.value is GattLink.Ready || transport.link.value == GattLink.Connecting) transport.gatt.close()
    }

    /** An operation that ends by an exception, cancellation included, may leave a GATT step running: the link closes. */
    private suspend inline fun <T> exclusive(crossinline block: suspend () -> T): T = operations.withLock {
        try {
            block()
        } catch (e: Throwable) {
            closeLocked()
            throw e
        }
    }

    suspend fun read(characteristic: YpsoCharacteristic): EncryptedRead = exclusive { readLocked(characteristic) }

    private suspend fun readLocked(characteristic: YpsoCharacteristic): EncryptedRead {
        if (!isReady) return EncryptedRead.NotConnected
        val message = when (val read = message(characteristic)) {
            is Raw.Message     -> read.bytes
            Raw.KeyNotAccepted -> return keyRejected()
            is Raw.Failed      -> return read.failure
        }
        return when (val opened = session.open(message)) {
            is Opened.Body        -> {
                decryptedOnLink = true
                if (opened.rebooted) aapsLogger.info(LTag.PUMPCOMM, "YpsoPump rebooted: reboot counter ${opened.tail.reboot}")
                EncryptedRead.Body(opened.body, opened.rebooted)
            }

            Opened.NotAuthentic   -> keyRejected()
            Opened.NoKey          -> EncryptedRead.NotRead("no key")
            is Opened.Stale       -> EncryptedRead.NotRead("stale response ${opened.tail}")
            is Opened.Malformed   -> EncryptedRead.NotRead(opened.reason)
            Opened.NotStored      -> EncryptedRead.NotRead("read floor not stored")
        }
    }

    private sealed interface Raw {
        class Message(val bytes: ByteArray) : Raw
        data object KeyNotAccepted : Raw
        class Failed(val failure: EncryptedRead) : Raw
    }

    private suspend fun message(characteristic: YpsoCharacteristic): Raw {
        val read = withTimeoutOrNull(OPERATION_TIMEOUT_MILLIS) { transport.readMessage(characteristic) }
        return when (read) {
            is MessageRead.Received       -> Raw.Message(read.message)
            is MessageRead.ReadStatus     -> when {
                read.status == YpsoReadStatus.KEY_NOT_ACCEPTED -> Raw.KeyNotAccepted
                read.frameNumber > 1                           -> Raw.Failed(lost("read of $characteristic: frame ${read.frameNumber} status ${read.status}"))
                else                                           -> Raw.Failed(EncryptedRead.NotRead("read status ${read.status}"))
            }

            is MessageRead.UnknownOutcome -> Raw.Failed(lost("read of $characteristic: frame ${read.frameNumber} status ${read.status}"))
            is MessageRead.BadFrames      -> Raw.Failed(lost("read of $characteristic: ${read.failure.reason}"))
            is MessageRead.NotFramed      -> Raw.Failed(EncryptedRead.NotRead("$characteristic is not framed"))
            null                          -> {
                close()
                Raw.Failed(EncryptedRead.NotRead("read of $characteristic timed out"))
            }
        }
    }

    private fun lost(reason: String): EncryptedRead {
        close()
        return EncryptedRead.NotRead(reason)
    }

    private fun keyRejected(): EncryptedRead.KeyRejected {
        rejectStoredKey()
        close()
        return EncryptedRead.KeyRejected
    }

    private fun rejectStoredKey() {
        if (!session.rejectKey() && session.address != null) aapsLogger.error(LTag.PUMP, "YpsoPump key rejected, and the rejection was not stored")
    }

    suspend fun readStatus(): StatusRead = exclusive { readStatusLocked() }

    private suspend fun readStatusLocked(): StatusRead = when (val read = readLocked(YpsoCharacteristic.SYSTEM_STATUS)) {
        is EncryptedRead.Body        -> when (val decoded = YpsoStatus.decodeSystemStatus(read.body)) {
            is YpsoDecoding.Ok      -> StatusRead.Read(decoded.value, read.rebooted)
            is YpsoDecoding.Failure -> StatusRead.NotRead(decoded.reason)
        }

        EncryptedRead.KeyRejected    -> StatusRead.KeyRejected
        EncryptedRead.NotConnected   -> StatusRead.NotConnected
        is EncryptedRead.NotRead     -> StatusRead.NotRead(read.reason)
    }

    /**
     * Reads the system status under [candidate] and installs it for [address] when the pump answered authentically
     * with a status that decodes. The installed key is not used and not changed; a 140 closes the link and leaves it to
     * meet its own 140 when it is next used.
     */
    suspend fun checkKey(address: String, candidate: ByteArray): KeyCheck = exclusive {
        if (!isReady) return@exclusive KeyCheck.NotChecked("not connected")
        val message = when (val read = message(YpsoCharacteristic.SYSTEM_STATUS)) {
            is Raw.Message     -> read.bytes
            Raw.KeyNotAccepted -> {
                close()
                return@exclusive KeyCheck.NotAccepted
            }
            is Raw.Failed      -> return@exclusive KeyCheck.NotChecked(read.failure.toString())
        }
        val opened = when (val open = YpsoEnvelope.open(candidate, message)) {
            is YpsoDecoding.Ok        -> open.value
            YpsoDecoding.NotAuthentic -> return@exclusive KeyCheck.NotAccepted
            is YpsoDecoding.Failure   -> return@exclusive KeyCheck.NotChecked(open.reason)
        }
        val status = when (val decoded = YpsoStatus.decodeSystemStatus(opened.body)) {
            is YpsoDecoding.Ok      -> decoded.value
            is YpsoDecoding.Failure -> return@exclusive KeyCheck.NotChecked(decoded.reason)
        }
        verifiedUnder = null
        if (!session.install(address, candidate, opened.tail)) return@exclusive KeyCheck.NotChecked("key not stored")
        decryptedOnLink = true
        KeyCheck.Verified(status)
    }

    /** See [YpsoSession.acknowledgeRestart]. */
    suspend fun acknowledgeRestart(rebootCounter: Long): Boolean = exclusive { session.acknowledgeRestart(rebootCounter) }

    /**
     * Writes [body] to [characteristic], each send under a counter committed before it. A selector write refused with
     * 139 searches for the pump's floor. A command write goes out once, and only on a link where the pump has accepted a
     * write, and not while the session holds a restart nobody has acknowledged; before it the link verifies the floor
     * with a selector write of its own.
     */
    suspend fun write(characteristic: YpsoCharacteristic, body: ByteArray): EncryptedWrite = exclusive {
        if (!isReady) return@exclusive EncryptedWrite.NotConnected
        val selector = characteristic in SELECTORS
        if (!decryptedOnLink) when (val status = readStatusLocked()) {
            is StatusRead.Read       -> Unit
            StatusRead.KeyRejected   -> return@exclusive EncryptedWrite.KeyRejected
            StatusRead.NotConnected  -> return@exclusive EncryptedWrite.NotConnected
            is StatusRead.NotRead    -> if (selector || !session.restartSeen) return@exclusive EncryptedWrite.NotSent("no reboot counter: ${status.reason}")
        }
        if (!selector && session.restartSeen) return@exclusive EncryptedWrite.PumpRestarted
        if (selector) return@exclusive selectorWrite(characteristic, body)
        if (!floorVerified) {
            val gate = selectorWrite(YpsoCharacteristic.EVENT_INDEX, GATE_BODY)
            if (gate != EncryptedWrite.Accepted) return@exclusive EncryptedWrite.GateNotPassed(gate)
        }
        when (val sent = send(characteristic, body, 1L)) {
            REFUSED_BELOW_FLOOR -> {
                verifiedUnder = null
                close()
                EncryptedWrite.Unknown("write to $characteristic refused with 139 on a verified floor")
            }

            else                -> sent
        }
    }

    private suspend fun selectorWrite(characteristic: YpsoCharacteristic, body: ByteArray): EncryptedWrite {
        var sent = send(characteristic, body, 1L)
        var probes = 0
        while (sent == REFUSED_BELOW_FLOOR) {
            verifiedUnder = null
            if (probes == MAX_PROBES) {
                close()
                return EncryptedWrite.FloorNotFound
            }
            sent = send(characteristic, body, 1L shl probes)
            probes++
        }
        return sent
    }

    private suspend fun send(characteristic: YpsoCharacteristic, body: ByteArray, step: Long): EncryptedWrite {
        val generation = session.keyGeneration
        val envelope = when (val sealed = session.seal(body, step)) {
            is Sealed.Message   -> sealed.envelope
            Sealed.NoKey        -> return EncryptedWrite.NotSent("no key")
            Sealed.NotStored    -> return EncryptedWrite.NotSent("write counter not stored")
            is Sealed.Refused   -> return EncryptedWrite.NotSent(sealed.reason)
        }
        return when (val written = withTimeoutOrNull(OPERATION_TIMEOUT_MILLIS) { transport.writeMessage(characteristic, envelope) }) {
            MessageWrite.Accepted            -> {
                verifiedUnder = generation
                EncryptedWrite.Accepted
            }

            is MessageWrite.FinalFrameStatus -> EncryptedWrite.Refused(written.status)

            is MessageWrite.UnknownOutcome   ->
                if (written.status == YpsoReadStatus.KEY_NOT_ACCEPTED.code) {
                    rejectStoredKey()
                    close()
                    EncryptedWrite.KeyRejected
                } else {
                    close()
                    EncryptedWrite.Unknown("write to $characteristic: frame ${written.frameNumber} status ${written.status}")
                }

            is MessageWrite.Unsendable       -> EncryptedWrite.NotSent(written.reason)
            null                             -> {
                close()
                EncryptedWrite.Unknown("write to $characteristic timed out")
            }
        }
    }

    companion object {

        val SUPPORTED_FIRMWARE = FirmwareVersion(5, 0, 52)
        val SUPPORTED_CONTROL_SERVICE = ServiceVersion(1, 3)

        // Above the transport's 8 s callback timeout per step, so the transport ends an operation first.
        const val CONNECT_TIMEOUT_MILLIS = 30_000L
        const val OPERATION_TIMEOUT_MILLIS = 20_000L

        // Failed connection attempts were seen to end within 1 to 4 s.
        const val FAST_FAILURE_MILLIS = 4_000L
        const val PACING_MILLIS = 3_000L

        private val SELECTORS = setOf(
            YpsoCharacteristic.EVENT_INDEX,
            YpsoCharacteristic.ALARM_INDEX,
            YpsoCharacteristic.SYSTEM_HISTORY_INDEX,
            YpsoCharacteristic.SETTING_ID
        )

        // Doubling lands at most about twice the gap above the floor, so two holders taking turns stay close; 32 probes
        // bound what a pump that refuses everything costs to 2^32 of counter.
        const val MAX_PROBES = 32

        private val REFUSED_BELOW_FLOOR = EncryptedWrite.Refused(YpsoWriteStatus.COUNTER_BELOW_FLOOR)
        private val GATE_BODY: ByteArray = (YpsoCommands.selectEvent(0) as YpsoEncoding.Ok).value
    }
}
