package app.aaps.pump.ypsopump.protocol

/** Only characteristics seen in use on a pump. [framed]: carries encrypted framed messages. */
enum class YpsoCharacteristic(val uuid: String, val framed: Boolean = true) {

    ACCESS_PASSWORD(pump("fcbeb2147bc5"), framed = false),
    MASTER_SOFTWARE_VERSION(pump("fcbeb0147bc5"), framed = false),
    SUPERVISOR_SOFTWARE_VERSION(pump("fcbeb1147bc5"), framed = false),
    CONTROL_SERVICE_VERSION(pump("fcbee08b7bc5"), framed = false),
    BASE_SERVICE_VERSION(pump("fcbee23b7bc5"), framed = false),
    SETTINGS_SERVICE_VERSION(pump("fcbee33b7bc5"), framed = false),
    HISTORY_SERVICE_VERSION(pump("fcbee43b7bc5"), framed = false),
    SYSTEM_STATUS(pump("fcbee48b7bc5")),
    BOLUS_STATUS(pump("fcbee28b7bc5")),
    BOLUS_START_STOP(pump("fcbee18b7bc5")),
    TEMP_BASAL_START_STOP(pump("fcbee38b7bc5")),
    BOLUS_NOTIFICATION(pump("fcbee58b7bc5"), framed = false),
    SETTING_ID(pump("fcbeb3147bc5")),
    SETTING_VALUE(pump("fcbeb4147bc5")),
    SYSTEM_DATE(pump("fcbedc3b7bc5")),
    SYSTEM_TIME(pump("fcbedd3b7bc5")),
    EVENT_COUNT(pump("fcbecb3b7bc5")),
    EVENT_INDEX(pump("fcbecc3b7bc5")),
    EVENT_VALUE(pump("fcbecd3b7bc5")),
    ALARM_COUNT(pump("fcbec83b7bc5")),
    ALARM_INDEX(pump("fcbec93b7bc5")),
    ALARM_VALUE(pump("fcbeca3b7bc5")),
    SYSTEM_HISTORY_COUNT("86a5a431-d442-2c8d-304b-19ee355571fc"),
    SYSTEM_HISTORY_INDEX("381ddce9-e934-b4ae-e345-eb87283db426"),
    SYSTEM_HISTORY_VALUE("ae3022af-2ec8-bf88-e64c-da68c9a3891a"),
    EXTENDED_READ(pump("fcff000000ff"), framed = false);

    companion object {

        const val CONTROL_SERVICE = "fb349b5f-8000-0080-0010-0000feda0000"
        const val EXTENDED_READ_SERVICE = "fb349b5f-8000-0080-0010-0000feda0002"
        const val CLIENT_CHARACTERISTIC_CONFIG = "00002902-0000-1000-8000-00805f9b34fb"
        val ENABLE_NOTIFICATION: ByteArray get() = byteArrayOf(0x01, 0x00)
    }
}

private fun pump(suffix: String) = "669a0c20-0008-969e-e211-$suffix"
