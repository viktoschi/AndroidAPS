package app.aaps.pump.ypsopump.di

import android.content.Context
import app.aaps.core.interfaces.configuration.Config
import app.aaps.core.interfaces.configuration.ExternalOptions
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.emulator.PumpEmulators
import app.aaps.pump.ypsopump.ble.YpsoBleTransportImpl
import app.aaps.pump.ypsopump.emulator.YpsoEmulatorBleTransport
import app.aaps.pump.ypsopump.emulator.YpsoPumpEmulator
import app.aaps.pump.ypsopump.history.YpsoHistoryDatabase
import app.aaps.pump.ypsopump.history.YpsoHistoryLedger
import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport
import app.aaps.pump.ypsopump.session.AndroidKeyVault
import app.aaps.pump.ypsopump.session.FileSessionStore
import app.aaps.pump.ypsopump.session.KeyVault
import app.aaps.pump.ypsopump.session.SessionStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.BindingContainer
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.Qualifier
import dev.zacsweers.metro.SingleIn
import java.io.File

@Qualifier
annotation class YpsoBle

/**
 * The YpsoPump link: the in-tree emulator when the `emulate_ypsopump` option is on, otherwise the phone's Bluetooth.
 * The choice is read once, when the graph is built.
 */
@ContributesTo(AppScope::class)
@BindingContainer
object YpsoBindings {

    @Provides
    @SingleIn(AppScope::class)
    @YpsoBle
    fun provideBleTransport(context: Context, config: Config, aapsLogger: AAPSLogger, pumpEmulators: PumpEmulators): YpsoBleTransport =
        if (config.isEnabled(ExternalOptions.EMULATE_YPSOPUMP)) {
            aapsLogger.debug(LTag.PUMPEMULATOR, "YpsoPump emulator active")
            YpsoEmulatorBleTransport(
                pump = pumpEmulators.getOrCreate(YpsoPumpEmulator.KEY) { YpsoPumpEmulator(aapsLogger = aapsLogger) },
                aapsLogger = aapsLogger
            )
        } else {
            YpsoBleTransportImpl(context, aapsLogger)
        }

    @Provides
    @SingleIn(AppScope::class)
    fun provideSessionStore(context: Context): SessionStore = FileSessionStore({ File(context.noBackupFilesDir, "ypsopump_session") })

    @Provides
    @SingleIn(AppScope::class)
    fun provideKeyVault(): KeyVault = AndroidKeyVault()

    @Provides
    @SingleIn(AppScope::class)
    fun provideHistoryDatabase(context: Context): YpsoHistoryDatabase = YpsoHistoryDatabase.build(context)

    @Provides
    @SingleIn(AppScope::class)
    fun provideHistoryLedger(database: YpsoHistoryDatabase): YpsoHistoryLedger = YpsoHistoryLedger(database)
}
