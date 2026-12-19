package app.aaps.pump.ypsopump.keys

import app.aaps.core.keys.interfaces.StringNonPreferenceKey

/** The paired pump. Not exported: its key and bond stay on this phone, so another phone could not use it. */
enum class YpsoStringNonKey(
    override val key: String,
    override val defaultValue: String,
    override val exportable: Boolean = false
) : StringNonPreferenceKey {

    Address("ypsopump_address", ""),
    Name("ypsopump_name", ""),
}
