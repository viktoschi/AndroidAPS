package app.aaps.pump.ypsopump.tempbasal

import androidx.room.Room
import app.aaps.pump.ypsopump.history.YpsoHistoryDatabase
import app.aaps.pump.ypsopump.history.YpsoHistoryLedger
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** What the driver keeps of the temporary basals it sent until their rows come: bounded per pump, and gone with the pump. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TempBasalAttemptsTest {

    private val database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), YpsoHistoryDatabase::class.java).allowMainThreadQueries().build()
    private val ledger = YpsoHistoryLedger(database)
    private val attempts = ledger.tempBasalAttempts

    @After
    fun tearDown() = database.close()

    private fun send(serial: String, at: Long) = attempts.sending(serial, at, 150, 30, at)

    @Test
    fun `a pump keeps its newest attempts up to the bound, and another pump's are left alone`() {
        send(OTHER, START)
        repeat(TempBasalAttempts.KEEP + 10) { send(SERIAL, START + it * MINUTE) }

        assertThat(attempts.count(SERIAL)).isEqualTo(TempBasalAttempts.KEEP)
        assertThat(attempts.at(SERIAL, START + 9 * MINUTE)).isNull()
        assertThat(attempts.at(SERIAL, START + 10 * MINUTE)).isNotNull()
        assertThat(attempts.count(OTHER)).isEqualTo(1)
    }

    @Test
    fun `an attempt older than the age bound goes with the next one sent`() {
        send(SERIAL, START)
        send(SERIAL, START + TempBasalAttempts.KEEP_MILLIS)
        assertThat(attempts.count(SERIAL)).isEqualTo(2)

        send(SERIAL, START + TempBasalAttempts.KEEP_MILLIS + 1)

        assertThat(attempts.at(SERIAL, START)).isNull()
        assertThat(attempts.count(SERIAL)).isEqualTo(2)
    }

    @Test
    fun `forgetting a pump forgets its attempts and leaves another pump's`() {
        send(SERIAL, START)
        send(OTHER, START)

        ledger.forget(SERIAL)

        assertThat(attempts.count(SERIAL)).isEqualTo(0)
        assertThat(attempts.unsettled(SERIAL)).isEmpty()
        assertThat(attempts.count(OTHER)).isEqualTo(1)
    }

    private companion object {

        const val SERIAL = "10000001"
        const val OTHER = "10000002"
        const val START = 1_800_000_000_000L
        const val MINUTE = 60_000L
    }
}
