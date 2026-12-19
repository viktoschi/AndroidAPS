package app.aaps.pump.ypsopump.protocol.ble

import app.aaps.pump.ypsopump.protocol.YpsoAccessPassword
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoFraming
import app.aaps.pump.ypsopump.protocol.YpsoReadStatus
import app.aaps.pump.ypsopump.protocol.YpsoWriteStatus

sealed interface MessageRead {

    class Received(val message: ByteArray) : MessageRead

    data class ReadStatus(val frameNumber: Int, val status: YpsoReadStatus) : MessageRead

    /** [status] is the raw callback status, or null when no callback arrived. */
    data class UnknownOutcome(val frameNumber: Int, val status: Int?) : MessageRead

    data class BadFrames(val failure: YpsoDecoding.Failure) : MessageRead

    /** Nothing was read: the characteristic carries no framed messages. */
    data class NotFramed(val characteristic: YpsoCharacteristic) : MessageRead
}

sealed interface MessageWrite {

    /** Every frame's callback returned 0. It does not prove the command took effect. */
    data object Accepted : MessageWrite

    data class FinalFrameStatus(val status: YpsoWriteStatus) : MessageWrite

    /**
     * The pump may or may not have acted: no callback on some frame, a status before the final frame, or a
     * final-frame status that is not a [YpsoWriteStatus]. [status] is the raw status, or null when no callback arrived.
     */
    data class UnknownOutcome(val frameNumber: Int, val status: Int?) : MessageWrite

    data class Unsendable(val reason: String) : MessageWrite
}

/**
 * The extended-read characteristic is one cursor shared by every characteristic: the caller
 * must not start another read until this one returns. A message never spans two links: a change of [YpsoBleTransport.link]
 * between frames ends the read as an unknown outcome.
 */
suspend fun YpsoBleTransport.readMessage(characteristic: YpsoCharacteristic): MessageRead {
    if (!characteristic.framed) return MessageRead.NotFramed(characteristic)
    val onLink = link.value
    val frames = mutableListOf<ByteArray>()
    var total = 1
    var number = 1
    while (number <= total) {
        if (link.value != onLink) return MessageRead.UnknownOutcome(number, null)
        when (val read = read(YpsoFraming.readSource(characteristic, number))) {
            is GattRead.Value      -> frames += read.bytes
            is GattRead.Status     -> return YpsoReadStatus.of(read.code)?.let { MessageRead.ReadStatus(number, it) }
                ?: MessageRead.UnknownOutcome(number, read.code)

            GattRead.NoCallback    -> return MessageRead.UnknownOutcome(number, null)
        }
        val checked = if (number == 1) YpsoFraming.totalFrames(frames.last()) else YpsoFraming.checkFrame(frames.last(), number, total)
        total = when (checked) {
            is YpsoDecoding.Ok      -> checked.value
            is YpsoDecoding.Failure -> return MessageRead.BadFrames(checked)
        }
        number++
    }
    return when (val message = YpsoFraming.reassemble(frames)) {
        is YpsoDecoding.Ok      -> MessageRead.Received(message.value)
        is YpsoDecoding.Failure -> MessageRead.BadFrames(message)
    }
}

/**
 * Writes frame by frame and stops at the first frame without a success. It never sends a frame twice. A
 * message never spans two links: a change of [YpsoBleTransport.link] between frames ends the write as an unknown outcome.
 */
suspend fun YpsoBleTransport.writeMessage(characteristic: YpsoCharacteristic, message: ByteArray): MessageWrite {
    if (!characteristic.framed) return MessageWrite.Unsendable("$characteristic carries no framed messages")
    val frames = when (val split = YpsoFraming.split(message)) {
        is YpsoEncoding.Ok      -> split.value
        is YpsoEncoding.Refused -> return MessageWrite.Unsendable(split.reason)
    }
    val onLink = link.value
    frames.forEachIndexed { index, frame ->
        val number = index + 1
        if (link.value != onLink) return MessageWrite.UnknownOutcome(number, null)
        when (val written = write(characteristic, frame)) {
            GattWrite.Success    -> Unit
            GattWrite.NoCallback -> return MessageWrite.UnknownOutcome(number, null)
            is GattWrite.Status  -> {
                val seen = YpsoWriteStatus.of(written.code).takeIf { number == frames.size }
                return seen?.let { MessageWrite.FinalFrameStatus(it) } ?: MessageWrite.UnknownOutcome(number, written.code)
            }
        }
    }
    return MessageWrite.Accepted
}

/** The password is written raw, unframed and unencrypted. */
suspend fun YpsoBleTransport.writeAccessPassword(bluetoothAddress: String): YpsoEncoding<GattWrite> =
    when (val password = YpsoAccessPassword.forAddress(bluetoothAddress)) {
        is YpsoEncoding.Ok      -> YpsoEncoding.Ok(write(YpsoCharacteristic.ACCESS_PASSWORD, password.value))
        is YpsoEncoding.Refused -> password
    }
