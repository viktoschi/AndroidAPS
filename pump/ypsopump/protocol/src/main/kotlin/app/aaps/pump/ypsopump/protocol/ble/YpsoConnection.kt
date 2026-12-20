package app.aaps.pump.ypsopump.protocol.ble

import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic

/** How [YpsoBleTransport.connect] ended. Every case but [Ready] and [AlreadyOpen] leaves no link open. */
sealed interface GattConnect {

    /** Connected, services discovered and every characteristic not in [OPTIONAL_CHARACTERISTICS] found. */
    data class Ready(val link: Int) : GattConnect

    /** A link was already connecting or ready; it was left untouched. */
    data object AlreadyOpen : GattConnect

    /** Bluetooth is off. Checked before the bond, because Android reports no bond while Bluetooth is off. */
    data object BluetoothOff : GattConnect

    /** The phone holds no completed Bluetooth bond with the pump; nothing was sent. */
    data object NotBonded : GattConnect

    /** Android refused or failed to start a step: no permission, no adapter, an invalid address, an exception. */
    data object Refused : GattConnect

    /** A callback of [step] carried [code], or the link dropped during [step] with [code] as its status (0 included). */
    data class Status(val step: GattStep, val code: Int) : GattConnect

    /** Discovery succeeded but these required characteristics are absent. */
    data class Incomplete(val missing: Set<YpsoCharacteristic>) : GattConnect

    /** No callback came for [step] in time. */
    data class NoCallback(val step: GattStep) : GattConnect

    /** The caller closed the link before it became ready. */
    data object ClosedByCaller : GattConnect
}

enum class GattStep { CONNECTION, SERVICE_DISCOVERY }

/** The state of the link, observable while no operation is in flight. */
sealed interface GattLink {

    /** No link: never opened, closed by the caller, or a connect that did not end [GattConnect.Ready]. */
    data object Closed : GattLink

    data object Connecting : GattLink

    /** [number] differs for every link the transport opens, so a caller can tell a new link from the one it used. */
    data class Ready(val number: Int) : GattLink

    /** A ready link dropped; [status] is the GATT status of the disconnect. */
    data class Dropped(val status: Int) : GattLink

    /** The transport closed a ready link because an operation got no callback, so a late one cannot answer another. */
    data object Abandoned : GattLink
}

/** Alarm and system history: the driver does not read them yet (the protocol module can), so a pump without them can still connect. */
val OPTIONAL_CHARACTERISTICS: Set<YpsoCharacteristic> = setOf(
    YpsoCharacteristic.ALARM_COUNT,
    YpsoCharacteristic.ALARM_INDEX,
    YpsoCharacteristic.ALARM_VALUE,
    YpsoCharacteristic.SYSTEM_HISTORY_COUNT,
    YpsoCharacteristic.SYSTEM_HISTORY_INDEX,
    YpsoCharacteristic.SYSTEM_HISTORY_VALUE
)

/** Notifications kept per characteristic and link while no collector takes them. */
const val NOTIFICATION_CAPACITY = 64

/** More than [NOTIFICATION_CAPACITY] notifications of [characteristic] were waiting; later ones of that link are lost. */
class NotificationOverflow(val characteristic: YpsoCharacteristic) :
    IllegalStateException("more than $NOTIFICATION_CAPACITY notifications of $characteristic were waiting")
