package app.aaps.pump.ypsopump.protocol.ble

import app.aaps.core.interfaces.pump.ble.BleTransport
import app.aaps.core.interfaces.pump.ble.ScannedDevice
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

sealed interface GattRead {

    class Value(val bytes: ByteArray) : GattRead

    data class Status(val code: Int) : GattRead {

        init {
            require(code != 0) { "a read status of 0 is a value" }
        }
    }

    /** No callback arrived: a timeout or a lost link. */
    data object NoCallback : GattRead
}

sealed interface GattWrite {

    data object Success : GattWrite

    data class Status(val code: Int) : GattWrite {

        init {
            require(code != 0) { "a write status of 0 is a success" }
        }
    }

    /** No callback arrived: a timeout or a lost link. Whether the pump received the value is unknown. */
    data object NoCallback : GattWrite
}

/**
 * The YpsoPump additions to [BleTransport]. Implemented by the Android transport, the only code that touches
 * `BluetoothGatt`, and by the emulator.
 *
 * Read, write and notification enable run one at a time. Once an operation has been handed to Android it runs to its
 * callback or its timeout even if its caller is cancelled, and the next operation waits for it. A caller cancelled
 * meanwhile gets the cancellation, not the outcome, which stays unknown to it; a caller that needs the outcome runs the
 * call where it cannot be cancelled, as in `withContext(NonCancellable)`.
 */
interface YpsoBleTransport : BleTransport {

    /**
     * Connects and discovers services, requiring an existing bond. It does nothing to a link that is connecting or
     * ready. It never retries and never reconnects later.
     */
    suspend fun connect(address: String): GattConnect

    /** Lets a caller that waits for a notification learn of a drop without starting an operation. */
    val link: StateFlow<GattLink>

    suspend fun read(characteristic: YpsoCharacteristic): GattRead

    /** The pump reports a command's result as the status of the final frame's write callback. */
    suspend fun write(characteristic: YpsoCharacteristic, value: ByteArray): GattWrite

    /** Writes the descriptor that enables notifications. */
    suspend fun enableNotifications(characteristic: YpsoCharacteristic): GattWrite

    /**
     * The notifications of [characteristic] on the link that is connecting or ready when this is called; an empty flow
     * when there is none. The flow completes when that link ends, so it never carries a value of another link.
     * Notifications that arrive while nobody collects are kept for the next collector, up to [NOTIFICATION_CAPACITY];
     * one more makes the flow fail with [NotificationOverflow] once the kept ones are taken. One collector at a time:
     * concurrent collectors would split the notifications between them.
     */
    fun notifications(characteristic: YpsoCharacteristic): Flow<ByteArray>

    /** The devices this phone is bonded to, by name and address; empty when Android does not say. */
    fun bondedDevices(): List<ScannedDevice>
}
