package app.aaps.pump.ypsopump.di

import app.aaps.pump.ypsopump.YpsoPumpPlugin
import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo

/**
 * What an instrumented test needs from the YpsoPump driver, read from the app's own graph. Declared here and not in
 * `:app`, so that removing `:pump:ypsopump` from `settings.gradle` takes the accessors with it.
 */
@ContributesTo(AppScope::class)
interface YpsoAccessors {

    /** The phone's Bluetooth, or the emulator when the `emulate_ypsopump` option is on. */
    @YpsoBle val ypsoBleTransport: YpsoBleTransport

    val ypsoPumpPlugin: YpsoPumpPlugin
}
