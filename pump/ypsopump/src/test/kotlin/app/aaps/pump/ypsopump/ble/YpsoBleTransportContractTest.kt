package app.aaps.pump.ypsopump.ble

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.ble.BleTransport
import app.aaps.core.utils.extensions.connectGattCompat
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoWriteStatus
import app.aaps.pump.ypsopump.protocol.ble.GattConnect
import app.aaps.pump.ypsopump.protocol.ble.GattLink
import app.aaps.pump.ypsopump.protocol.ble.GattRead
import app.aaps.pump.ypsopump.protocol.ble.GattStep
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import app.aaps.pump.ypsopump.protocol.ble.MessageWrite
import app.aaps.pump.ypsopump.protocol.ble.NOTIFICATION_CAPACITY
import app.aaps.pump.ypsopump.protocol.ble.NotificationOverflow
import app.aaps.pump.ypsopump.protocol.ble.OPTIONAL_CHARACTERISTICS
import app.aaps.pump.ypsopump.protocol.ble.writeMessage
import app.aaps.shared.tests.ble.BleTransportContract
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * The shared contract, run with `reportsThroughListener = false`: the generic write and notification enable have no
 * single YpsoPump characteristic to act on. The typed cases below replace the five listener cases it skips:
 * link up and down, discovery, notification enable, a notification reaching its reader, a write reaching its
 * characteristic. A fake pump sits between Robolectric's GATT and the transport's callback and answers each operation
 * when, and with what status, the test says. SDK 31 runs the pre-Android-13 calls, SDK 35 the current ones.
 */
@Config(sdk = [31, 35], shadows = [RecordingShadowBluetoothGatt::class])
class YpsoBleTransportContractTest : BleTransportContract() {

    override val profile = GattProfile(
        service = UUID.fromString(YpsoCharacteristic.CONTROL_SERVICE),
        notify = uuid(YpsoCharacteristic.BOLUS_NOTIFICATION),
        write = uuid(YpsoCharacteristic.BOLUS_START_STOP)
    )
    override val advertisedName = "YpsoPump_10123456"
    override val reportsThroughListener = false
    private val logger: AAPSLogger = mock()

    override fun createTransport(context: Context, adapter: BluetoothAdapter): BleTransport = YpsoBleTransportImpl(context, logger)

    private val ypso get() = transport as YpsoBleTransportImpl

    // ---- Connecting -------------------------------------------------------------------------------

    @Test
    fun aBondedPumpConnectsAndEveryCharacteristicIsFound() = runTest {
        val pump = FakePump()
        val connect = connecting()
        pump.attach()
        assertEquals(GattLink.Connecting, ypso.link.value)

        pump.connectionChanged(BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        runCurrent()

        val ready = connect.await() as GattConnect.Ready
        assertEquals(GattLink.Ready(ready.link), ypso.link.value)
        assertTrue(transport.gatt.findCharacteristics())
    }

    @Test
    fun withoutABondNothingIsOpened() = runTest {
        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDING)

        assertEquals(GattConnect.NotBonded, ypso.connect(ADDRESS))
        assertTrue(shadowOf(device).bluetoothGatts.isEmpty())
        assertEquals(GattLink.Closed, ypso.link.value)
    }

    @Test
    fun withBluetoothOffTheConnectSaysSoAndOpensNothing() = runTest {
        shadowOf(device).setBondState(BluetoothDevice.BOND_NONE)
        shadowOf(adapter).setEnabled(false)

        assertEquals(GattConnect.BluetoothOff, ypso.connect(ADDRESS))
        assertTrue(shadowOf(device).bluetoothGatts.isEmpty())
        assertEquals(GattLink.Closed, ypso.link.value)
    }

    @Test
    fun withoutThePermissionTheConnectIsRefused() = runTest {
        shadowOf(context).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)

        assertEquals(GattConnect.Refused, ypso.connect(ADDRESS))
        assertEquals(GattConnect.Refused, ypso.connect("not an address"))
        assertTrue(shadowOf(device).bluetoothGatts.isEmpty())
    }

    @Test
    fun aFailedConnectionTellsItsStatus() = runTest {
        val pump = FakePump()
        val connect = connecting()
        pump.attach()

        pump.connectionChanged(133, BluetoothProfile.STATE_DISCONNECTED)
        runCurrent()

        assertEquals(GattConnect.Status(GattStep.CONNECTION, 133), connect.await())
        assertTrue(shadowOf(pump.gatt).isClosed)
        assertEquals(GattLink.Closed, ypso.link.value)
    }

    @Test
    fun aNonZeroStatusWithAConnectedStateIsAFailure() = runTest {
        val pump = FakePump()
        val connect = connecting()
        pump.attach()

        pump.connectionChanged(133, BluetoothProfile.STATE_CONNECTED)
        runCurrent()

        assertEquals(GattConnect.Status(GattStep.CONNECTION, 133), connect.await())
        assertTrue(shadowOf(pump.gatt).isClosed)
    }

    @Test
    fun aFailedDiscoveryTellsItsStatus() = runTest {
        val pump = FakePump(answersDiscovery = false)
        val connect = connecting()
        pump.attach()
        pump.connectionChanged(BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        runCurrent()

        pump.real.onServicesDiscovered(pump.gatt, 129)
        runCurrent()

        assertEquals(GattConnect.Status(GattStep.SERVICE_DISCOVERY, 129), connect.await())
        assertTrue(shadowOf(pump.gatt).isClosed)
    }

    @Test
    fun aDropDuringDiscoveryTellsItsStatusAndStep() = runTest {
        val pump = FakePump(answersDiscovery = false)
        val connect = connecting()
        pump.attach()
        pump.connectionChanged(BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        runCurrent()

        pump.connectionChanged(19, BluetoothProfile.STATE_DISCONNECTED)
        runCurrent()

        assertEquals(GattConnect.Status(GattStep.SERVICE_DISCOVERY, 19), connect.await())
    }

    @Test
    fun aDropRightAfterDiscoveryIsNotReportedReady() = runTest {
        val pump = FakePump(answersDiscovery = false)
        val connect = connecting()
        pump.attach()
        pump.connectionChanged(BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        runCurrent()

        pump.real.onServicesDiscovered(pump.gatt, BluetoothGatt.GATT_SUCCESS)
        pump.connectionChanged(8, BluetoothProfile.STATE_DISCONNECTED)
        runCurrent()

        assertEquals(GattConnect.Status(GattStep.SERVICE_DISCOVERY, 8), connect.await())
        assertEquals(GattLink.Closed, ypso.link.value)
    }

    @Test
    fun aPumpWithoutARequiredCharacteristicIsIncomplete() = runTest {
        val pump = FakePump(absent = setOf(YpsoCharacteristic.EXTENDED_READ, YpsoCharacteristic.ALARM_COUNT))
        val connect = connecting()
        pump.attach()

        pump.connectionChanged(BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        runCurrent()

        assertEquals(GattConnect.Incomplete(setOf(YpsoCharacteristic.EXTENDED_READ)), connect.await())
        assertTrue(shadowOf(pump.gatt).isClosed)
        assertEquals(GattLink.Closed, ypso.link.value)
    }

    @Test
    fun aPumpWithoutTheOptionalHistoriesIsReadyAndTheirOperationsSendNothing() = runTest {
        val pump = ready(FakePump(absent = OPTIONAL_CHARACTERISTICS))

        assertEquals(GattRead.NoCallback, ypso.read(YpsoCharacteristic.ALARM_COUNT))
        assertEquals(GattRead.NoCallback, ypso.read(YpsoCharacteristic.ALARM_VALUE))
        assertEquals(GattWrite.NoCallback, ypso.write(YpsoCharacteristic.SYSTEM_HISTORY_INDEX, byteArrayOf(1)))
        assertEquals(GattRead.NoCallback, ypso.read(YpsoCharacteristic.SYSTEM_HISTORY_VALUE))
        assertTrue(pump.requests.isEmpty())
        assertTrue(ypso.link.value is GattLink.Ready)
    }

    @Test
    fun aRefusedDiscoveryIsRefused() = runTest {
        val connect = connecting()
        val gatt = shadowOf(device).bluetoothGatts.single()

        shadowOf(gatt).gattCallback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        runCurrent()

        assertEquals(GattConnect.Refused, connect.await())
        assertTrue(shadowOf(gatt).isClosed)
    }

    @Test
    fun aConnectionWithoutAnswerEndsAndALateAnswerIsIgnored() = runTest {
        val pump = FakePump()
        val connect = connecting()
        pump.attach()

        advanceTimeBy(YpsoBleTransportImpl.CALLBACK_TIMEOUT_MILLIS + 1)

        assertEquals(GattConnect.NoCallback(GattStep.CONNECTION), connect.await())
        assertTrue(shadowOf(pump.gatt).isClosed)
        pump.connectionChanged(BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        runCurrent()
        assertEquals(GattLink.Closed, ypso.link.value)
    }

    @Test
    fun aDiscoveryWithoutAnswerEnds() = runTest {
        val pump = FakePump(answersDiscovery = false)
        val connect = connecting()
        pump.attach()
        pump.connectionChanged(BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        runCurrent()

        advanceTimeBy(YpsoBleTransportImpl.CALLBACK_TIMEOUT_MILLIS + 1)

        assertEquals(GattConnect.NoCallback(GattStep.SERVICE_DISCOVERY), connect.await())
        assertTrue(shadowOf(pump.gatt).isClosed)
    }

    @Test
    fun aCancelledConnectClosesItsClient() = runTest {
        val pump = FakePump()
        val connect = connecting()
        pump.attach()

        connect.cancel()
        runCurrent()

        assertTrue(shadowOf(pump.gatt).isClosed)
        assertEquals(GattLink.Closed, ypso.link.value)
        pump.connectionChanged(BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        assertEquals(GattLink.Closed, ypso.link.value)
    }

    @Test
    fun aCloseDuringTheConnectIsReportedAsSuch() = runTest {
        val pump = FakePump()
        val connect = connecting()
        pump.attach()

        transport.gatt.close()
        runCurrent()

        assertEquals(GattConnect.ClosedByCaller, connect.await())
        assertEquals(GattLink.Closed, ypso.link.value)
    }

    @Test
    fun aConnectionCallbackArrivingBeforeConnectGattReturnsIsNotLost() = runTest {
        val pump = FakePump()
        val early = CopyOnWriteArrayList<Thread>()
        RecordingShadowBluetoothGatt.onCallbackSet = {
            RecordingShadowBluetoothGatt.onCallbackSet = null
            pump.attach()
            early += thread { pump.connectionChanged(BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED) }
            Thread.sleep(EARLY_CALLBACK_HEAD_START_MILLIS)
        }
        try {
            val connect = connecting()
            early.single().join()
            runCurrent()

            assertTrue(connect.await() is GattConnect.Ready)
            assertFalse(shadowOf(pump.gatt).isClosed)
        } finally {
            RecordingShadowBluetoothGatt.onCallbackSet = null
        }
    }

    @Test
    fun aConnectWhileALinkIsOpenLeavesItAlone() = runTest {
        val connecting = connecting()
        assertEquals(GattConnect.AlreadyOpen, ypso.connect(ADDRESS))
        assertEquals(1, shadowOf(device).bluetoothGatts.size)
        connecting.cancel()
        runCurrent()

        val pump = ready()
        val link = ypso.link.value

        assertEquals(GattConnect.AlreadyOpen, ypso.connect(ADDRESS))
        assertFalse(transport.gatt.connect(ADDRESS))
        assertFalse(shadowOf(pump.gatt).isClosed)
        assertEquals(link, ypso.link.value)
        assertEquals(2, shadowOf(device).bluetoothGatts.size)
    }

    @Test
    fun eachLinkHasItsOwnNumber() = runTest {
        val first = ready()
        val firstLink = ypso.link.value
        first.connectionChanged(8, BluetoothProfile.STATE_DISCONNECTED)

        ready()

        assertNotEquals(firstLink, ypso.link.value)
    }

    @Test
    fun aClientTheTransportDoesNotHoldIsClosedWhenItCallsBack() = runTest {
        val pump = ready()
        val foreign = device.connectGattCompat(context, false, pump.real, BluetoothDevice.TRANSPORT_LE)!!

        pump.real.onConnectionStateChange(foreign, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)

        assertTrue(shadowOf(foreign).isClosed)
        assertFalse(shadowOf(pump.gatt).isClosed)
        assertTrue(ypso.link.value is GattLink.Ready)
    }

    @Test
    fun theGenericConnectGoesThroughTheTypedPath() {
        val pump = FakePump()
        assertTrue(transport.gatt.connect(ADDRESS))
        pump.attach()
        assertEquals(GattLink.Connecting, ypso.link.value)

        pump.connectionChanged(BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)

        await("the generic connect ready") { ypso.link.value is GattLink.Ready }
        assertTrue(transport.gatt.findCharacteristics())
    }

    @Test
    fun theGenericConnectOfAPumpThatNeverAnswersEndsClosed() {
        val pump = FakePump()
        assertTrue(transport.gatt.connect(ADDRESS))
        pump.attach()

        pump.connectionChanged(133, BluetoothProfile.STATE_DISCONNECTED)

        await("the generic connect closed") { ypso.link.value == GattLink.Closed }
        assertTrue(shadowOf(pump.gatt).isClosed)
    }

    @Test
    fun closeEndsAReadyLink() = runTest {
        val pump = ready()

        transport.gatt.close()

        assertEquals(GattLink.Closed, ypso.link.value)
        assertTrue(shadowOf(pump.gatt).isClosed)
    }

    // ---- The link while nothing is in flight -------------------------------------------------------

    @Test
    fun aDropWithNoOperationInFlightIsObservedWithItsStatus() = runTest {
        val pump = ready()

        pump.connectionChanged(8, BluetoothProfile.STATE_DISCONNECTED)

        assertEquals(GattLink.Dropped(8), ypso.link.value)
        assertTrue(shadowOf(pump.gatt).isClosed)
        assertTrue(pump.requests.isEmpty())
    }

    // ---- Reads ------------------------------------------------------------------------------------

    @Test
    fun aReadOfANamedCharacteristicReturnsItsBytes() = runTest {
        val pump = ready()
        val read = async { ypso.read(YpsoCharacteristic.SETTING_VALUE) }
        runCurrent()

        assertEquals(listOf(Request(Op.READ, YpsoCharacteristic.SETTING_VALUE)), pump.requests.map { it.request })
        pump.answerRead(YpsoCharacteristic.SETTING_VALUE, byteArrayOf(1, 2, 3), BluetoothGatt.GATT_SUCCESS)
        runCurrent()

        assertArrayEquals(byteArrayOf(1, 2, 3), (read.await() as GattRead.Value).bytes)
    }

    @Test
    fun aReadStatusIsReturned() = runTest {
        val pump = ready()
        val read = async { ypso.read(YpsoCharacteristic.SETTING_VALUE) }
        runCurrent()

        pump.answerRead(YpsoCharacteristic.SETTING_VALUE, ByteArray(0), 131)
        runCurrent()

        assertEquals(GattRead.Status(131), read.await())
    }

    @Test
    fun aDisconnectWhileAReadIsPendingIsNoCallback() = runTest {
        val pump = ready()
        val read = async { ypso.read(YpsoCharacteristic.SYSTEM_STATUS) }
        runCurrent()

        pump.connectionChanged(8, BluetoothProfile.STATE_DISCONNECTED)
        runCurrent()

        assertEquals(GattRead.NoCallback, read.await())
        assertEquals(GattLink.Dropped(8), ypso.link.value)
    }

    @Test
    fun aReadWithoutAnswerIsNoCallback() = runTest {
        ready()
        val read = async { ypso.read(YpsoCharacteristic.SYSTEM_STATUS) }

        advanceTimeBy(YpsoBleTransportImpl.CALLBACK_TIMEOUT_MILLIS + 1)

        assertEquals(GattRead.NoCallback, read.await())
        assertEquals(GattLink.Abandoned, ypso.link.value)
    }

    // ---- Writes -----------------------------------------------------------------------------------

    @Test
    fun aWriteGoesToItsCharacteristicWithResponseAndReportsItsCallback() = runTest {
        val pump = ready()
        val write = async { ypso.write(YpsoCharacteristic.BOLUS_START_STOP, byteArrayOf(5, 6, 7)) }
        runCurrent()

        val sent = pump.requests.single()
        assertEquals(Request(Op.WRITE, YpsoCharacteristic.BOLUS_START_STOP), sent.request)
        assertArrayEquals(byteArrayOf(5, 6, 7), sent.value)
        assertEquals(listOf(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT), Shadow.extract<RecordingShadowBluetoothGatt>(pump.gatt).writeTypes)
        pump.answerWrite(YpsoCharacteristic.BOLUS_START_STOP, BluetoothGatt.GATT_SUCCESS)
        runCurrent()

        assertEquals(GattWrite.Success, write.await())
    }

    @Test
    fun aMultiFrameWriteReportsTheFinalFramesStatus() = runTest {
        val pump = ready()
        val message = ByteArray(45) { it.toByte() }
        val write = async { ypso.writeMessage(YpsoCharacteristic.SETTING_ID, message) }
        runCurrent()

        listOf(BluetoothGatt.GATT_SUCCESS, BluetoothGatt.GATT_SUCCESS, 139).forEach { status ->
            pump.answerWrite(YpsoCharacteristic.SETTING_ID, status)
            runCurrent()
        }

        assertEquals(MessageWrite.FinalFrameStatus(YpsoWriteStatus.COUNTER_BELOW_FLOOR), write.await())
        assertEquals(3, pump.requests.size)
        assertTrue(pump.requests.all { it.request == Request(Op.WRITE, YpsoCharacteristic.SETTING_ID) })
        assertArrayEquals(message, pump.requests.flatMap { it.value.drop(1) }.toByteArray())
    }

    @Test
    fun aDisconnectWhileAWriteCallbackIsPendingIsNoCallback() = runTest {
        val pump = ready()
        val write = async { ypso.write(YpsoCharacteristic.BOLUS_START_STOP, byteArrayOf(1)) }
        runCurrent()

        pump.connectionChanged(8, BluetoothProfile.STATE_DISCONNECTED)
        runCurrent()

        assertEquals(GattWrite.NoCallback, write.await())
        assertEquals(GattLink.Dropped(8), ypso.link.value)
        assertEquals(1, pump.requests.size)
    }

    @Test
    fun aWriteWithoutAnswerIsNoCallbackAndClosesTheLink() = runTest {
        val pump = ready()
        val write = async { ypso.write(YpsoCharacteristic.BOLUS_START_STOP, byteArrayOf(1)) }

        advanceTimeBy(YpsoBleTransportImpl.CALLBACK_TIMEOUT_MILLIS + 1)

        assertEquals(GattWrite.NoCallback, write.await())
        assertEquals(GattLink.Abandoned, ypso.link.value)
        assertTrue(shadowOf(pump.gatt).isClosed)
        assertEquals(1, pump.requests.size)
    }

    @Test
    fun aLateCallbackAfterTheTimeoutAnswersNothing() = runTest {
        val old = ready()
        val timedOut = async { ypso.write(YpsoCharacteristic.BOLUS_START_STOP, byteArrayOf(1)) }
        advanceTimeBy(YpsoBleTransportImpl.CALLBACK_TIMEOUT_MILLIS + 1)
        assertEquals(GattWrite.NoCallback, timedOut.await())

        val pump = ready()
        val next = async { ypso.write(YpsoCharacteristic.BOLUS_START_STOP, byteArrayOf(2)) }
        runCurrent()
        old.answerWrite(YpsoCharacteristic.BOLUS_START_STOP, BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertFalse("answered by the late callback", next.isCompleted)

        pump.answerWrite(YpsoCharacteristic.BOLUS_START_STOP, 130)
        runCurrent()

        assertEquals(GattWrite.Status(130), next.await())
        assertTrue(ypso.link.value is GattLink.Ready)
    }

    @Test
    fun aCallbackForADifferentCharacteristicAnswersNothing() = runTest {
        val pump = ready()
        val write = async { ypso.write(YpsoCharacteristic.BOLUS_START_STOP, byteArrayOf(1)) }
        runCurrent()

        pump.answerWrite(YpsoCharacteristic.SETTING_ID, BluetoothGatt.GATT_SUCCESS)
        pump.answerRead(YpsoCharacteristic.BOLUS_START_STOP, byteArrayOf(0), BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertFalse("answered by another callback", write.isCompleted)

        pump.answerWrite(YpsoCharacteristic.BOLUS_START_STOP, 135)
        runCurrent()

        assertEquals(GattWrite.Status(135), write.await())
    }

    @Test
    fun anOperationWhileDisconnectedIsNoCallbackAndSendsNothing() = runTest {
        assertEquals(GattWrite.NoCallback, ypso.write(YpsoCharacteristic.BOLUS_START_STOP, byteArrayOf(1)))
        assertEquals(GattRead.NoCallback, ypso.read(YpsoCharacteristic.SYSTEM_STATUS))
        assertEquals(GattWrite.NoCallback, ypso.enableNotifications(YpsoCharacteristic.BOLUS_NOTIFICATION))

        val pump = ready()
        pump.connectionChanged(8, BluetoothProfile.STATE_DISCONNECTED)

        assertEquals(GattWrite.NoCallback, ypso.write(YpsoCharacteristic.BOLUS_START_STOP, byteArrayOf(1)))
        assertTrue(pump.requests.isEmpty())
        assertNull(shadowOf(pump.gatt).latestWrittenBytes)
    }

    @Test
    fun anOperationBeforeTheConnectEndsIsNotSent() = runTest {
        val pump = FakePump(answersDiscovery = false)
        val connect = connecting()
        pump.attach()
        pump.connectionChanged(BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        runCurrent()
        pump.real.onServicesDiscovered(pump.gatt, BluetoothGatt.GATT_SUCCESS)

        assertEquals(GattWrite.NoCallback, ypso.write(YpsoCharacteristic.BOLUS_START_STOP, byteArrayOf(1)))

        assertTrue(pump.requests.isEmpty())
        runCurrent()
        assertTrue(connect.await() is GattConnect.Ready)
    }

    @Test
    fun twoOperationsRequestedAtOnceGoOutOneAfterTheOther() = runTest {
        val pump = ready()
        val first = async { ypso.write(YpsoCharacteristic.BOLUS_START_STOP, byteArrayOf(1)) }
        val second = async { ypso.write(YpsoCharacteristic.SETTING_ID, byteArrayOf(2)) }
        val third = async { ypso.read(YpsoCharacteristic.SYSTEM_STATUS) }
        runCurrent()

        assertEquals(listOf(Request(Op.WRITE, YpsoCharacteristic.BOLUS_START_STOP)), pump.requests.map { it.request })
        pump.answerWrite(YpsoCharacteristic.BOLUS_START_STOP, BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertEquals(GattWrite.Success, first.await())
        assertEquals(Request(Op.WRITE, YpsoCharacteristic.SETTING_ID), pump.requests.last().request)
        assertEquals(2, pump.requests.size)
        pump.answerWrite(YpsoCharacteristic.SETTING_ID, 139)
        runCurrent()
        assertEquals(GattWrite.Status(139), second.await())
        assertEquals(Request(Op.READ, YpsoCharacteristic.SYSTEM_STATUS), pump.requests.last().request)
        pump.answerRead(YpsoCharacteristic.SYSTEM_STATUS, byteArrayOf(9), BluetoothGatt.GATT_SUCCESS)
        runCurrent()

        assertArrayEquals(byteArrayOf(9), (third.await() as GattRead.Value).bytes)
        assertEquals(3, pump.requests.size)
    }

    @Test
    fun aWriteAndroidRefusesToStartIsNoCallbackAndNotRepeated() = runTest {
        val pump = ready(FakePump(unwritable = setOf(YpsoCharacteristic.BOLUS_START_STOP)))

        assertEquals(GattWrite.NoCallback, ypso.write(YpsoCharacteristic.BOLUS_START_STOP, byteArrayOf(1)))

        assertTrue(pump.requests.isEmpty())
        assertEquals(1, Shadow.extract<RecordingShadowBluetoothGatt>(pump.gatt).writeTypes.size)
        assertTrue(ypso.link.value is GattLink.Ready)
    }

    @Test
    fun anExceptionFromAndroidIsNoCallbackAndLeavesTheLinkReady() = runTest {
        val pump = ready()
        val link = ypso.link.value

        pump.throwOnRequests()
        assertEquals(GattWrite.NoCallback, ypso.write(YpsoCharacteristic.BOLUS_START_STOP, byteArrayOf(1)))
        assertEquals(link, ypso.link.value)

        pump.answerRequests()
        val write = async { ypso.write(YpsoCharacteristic.BOLUS_START_STOP, byteArrayOf(2)) }
        runCurrent()
        pump.answerWrite(YpsoCharacteristic.BOLUS_START_STOP, BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertEquals(GattWrite.Success, write.await())
    }

    // ---- A cancelled caller -----------------------------------------------------------------------

    @Test
    fun aCancelledCallerLeavesTheLinkReadyAndTheNextOperationWaitsForTheAnswer() = runTest {
        val pump = ready()
        val link = ypso.link.value
        val cancelled = async { ypso.write(YpsoCharacteristic.BOLUS_START_STOP, byteArrayOf(1)) }
        runCurrent()
        val next = async { ypso.write(YpsoCharacteristic.SETTING_ID, byteArrayOf(2)) }
        runCurrent()

        cancelled.cancel()
        runCurrent()
        assertEquals(link, ypso.link.value)
        assertEquals("the next operation started before the answer", 1, pump.requests.size)

        pump.answerWrite(YpsoCharacteristic.BOLUS_START_STOP, BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertTrue(cancelled.isCancelled)
        assertEquals(2, pump.requests.size)
        pump.answerWrite(YpsoCharacteristic.SETTING_ID, BluetoothGatt.GATT_SUCCESS)
        runCurrent()

        assertEquals(GattWrite.Success, next.await())
        assertEquals(link, ypso.link.value)
        assertFalse(shadowOf(pump.gatt).isClosed)
    }

    @Test
    fun aCancelledCallerWithoutAnswerEndsAtTheTimeout() = runTest {
        val pump = ready()
        val link = ypso.link.value
        val cancelled = async { ypso.write(YpsoCharacteristic.BOLUS_START_STOP, byteArrayOf(1)) }
        runCurrent()

        cancelled.cancel()
        advanceTimeBy(YpsoBleTransportImpl.CALLBACK_TIMEOUT_MILLIS - 1)
        assertEquals(link, ypso.link.value)

        advanceTimeBy(2)
        assertEquals(GattLink.Abandoned, ypso.link.value)
        assertTrue(shadowOf(pump.gatt).isClosed)
    }

    @Test
    fun aCancelAfterTheAnswerArrivedKeepsTheLink() = runTest {
        val pump = ready()
        val link = ypso.link.value
        val cancelled = async { ypso.write(YpsoCharacteristic.BOLUS_START_STOP, byteArrayOf(1)) }
        runCurrent()

        pump.answerWrite(YpsoCharacteristic.BOLUS_START_STOP, BluetoothGatt.GATT_SUCCESS)
        cancelled.cancel()
        runCurrent()

        assertTrue(cancelled.isCancelled)
        assertEquals(link, ypso.link.value)
        val next = async { ypso.read(YpsoCharacteristic.SYSTEM_STATUS) }
        runCurrent()
        pump.answerRead(YpsoCharacteristic.SYSTEM_STATUS, byteArrayOf(4), BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertArrayEquals(byteArrayOf(4), (next.await() as GattRead.Value).bytes)
    }

    // ---- Notifications ----------------------------------------------------------------------------

    @Test
    fun enablingNotificationsWritesTheDescriptorAndReportsItsCallback() = runTest {
        val pump = ready()
        val enable = async { ypso.enableNotifications(YpsoCharacteristic.BOLUS_NOTIFICATION) }
        runCurrent()

        val sent = pump.requests.single()
        assertEquals(Request(Op.DESCRIPTOR, YpsoCharacteristic.BOLUS_NOTIFICATION), sent.request)
        assertArrayEquals(byteArrayOf(1, 0), sent.value)
        pump.answerDescriptor(YpsoCharacteristic.BOLUS_NOTIFICATION, 5)
        runCurrent()

        assertEquals(GattWrite.Status(5), enable.await())
    }

    @Test
    fun eachNotificationReachesOnlyItsCharacteristicsReaders() = runTest {
        val pump = ready()
        val bolus = CopyOnWriteArrayList<ByteArray>()
        val status = CopyOnWriteArrayList<ByteArray>()
        val readers = listOf(
            launch { ypso.notifications(YpsoCharacteristic.BOLUS_NOTIFICATION).collect { bolus += it } },
            launch { ypso.notifications(YpsoCharacteristic.SYSTEM_STATUS).collect { status += it } }
        )
        runCurrent()

        pump.notify(YpsoCharacteristic.BOLUS_NOTIFICATION, byteArrayOf(1, 2))
        pump.notify(YpsoCharacteristic.SYSTEM_STATUS, byteArrayOf(3))
        pump.notify(YpsoCharacteristic.BOLUS_NOTIFICATION, byteArrayOf(4))
        runCurrent()

        assertEquals(listOf(listOf<Byte>(1, 2), listOf<Byte>(4)), bolus.map { it.toList() })
        assertEquals(listOf(listOf<Byte>(3)), status.map { it.toList() })
        readers.forEach { it.cancel() }
    }

    @Test
    fun notificationsBeforeAnyCollectorAreKept() = runTest {
        val pump = ready()
        val enable = async { ypso.enableNotifications(YpsoCharacteristic.BOLUS_NOTIFICATION) }
        runCurrent()
        pump.answerDescriptor(YpsoCharacteristic.BOLUS_NOTIFICATION, BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertEquals(GattWrite.Success, enable.await())

        pump.notify(YpsoCharacteristic.BOLUS_NOTIFICATION, byteArrayOf(1))
        pump.notify(YpsoCharacteristic.BOLUS_NOTIFICATION, byteArrayOf(2))
        val received = async { ypso.notifications(YpsoCharacteristic.BOLUS_NOTIFICATION).toList() }
        runCurrent()
        pump.connectionChanged(8, BluetoothProfile.STATE_DISCONNECTED)
        runCurrent()

        assertEquals(listOf(listOf<Byte>(1), listOf<Byte>(2)), received.await().map { it.toList() })
    }

    @Test
    fun theNotificationFlowEndsWithItsLink() = runTest {
        val first = ready()
        val received = CopyOnWriteArrayList<ByteArray>()
        val reader = launch { ypso.notifications(YpsoCharacteristic.BOLUS_NOTIFICATION).collect { received += it } }
        runCurrent()

        first.connectionChanged(8, BluetoothProfile.STATE_DISCONNECTED)
        runCurrent()
        assertTrue("the flow of the dropped link ended", reader.isCompleted)

        val second = ready()
        second.notify(YpsoCharacteristic.BOLUS_NOTIFICATION, byteArrayOf(7))
        runCurrent()
        assertTrue(received.isEmpty())
    }

    @Test
    fun aNotificationFromAClientThatIsNotTheLinkIsNotDelivered() = runTest {
        val first = ready()
        first.connectionChanged(8, BluetoothProfile.STATE_DISCONNECTED)
        val second = ready()
        val received = CopyOnWriteArrayList<ByteArray>()
        val reader = launch { ypso.notifications(YpsoCharacteristic.BOLUS_NOTIFICATION).collect { received += it } }
        runCurrent()

        first.notify(YpsoCharacteristic.BOLUS_NOTIFICATION, byteArrayOf(1))
        second.notify(YpsoCharacteristic.BOLUS_NOTIFICATION, byteArrayOf(2))
        runCurrent()

        assertEquals(listOf(listOf<Byte>(2)), received.map { it.toList() })
        reader.cancel()
    }

    @Test
    fun anOverflowOfWaitingNotificationsIsVisible() = runTest {
        val pump = ready()
        repeat(NOTIFICATION_CAPACITY + 1) { pump.notify(YpsoCharacteristic.BOLUS_NOTIFICATION, byteArrayOf(it.toByte())) }

        var failure: Throwable? = null
        val received = ypso.notifications(YpsoCharacteristic.BOLUS_NOTIFICATION).catch { failure = it }.toList()

        assertEquals(NOTIFICATION_CAPACITY, received.size)
        assertTrue("failure was $failure", failure is NotificationOverflow)
    }

    // ---- The generic BleGatt calls ----------------------------------------------------------------

    @Test
    fun theGenericWriteAndNotificationEnableSendNothingAndWarn() = runTest {
        val pump = ready()

        transport.gatt.writeCharacteristic(byteArrayOf(1))
        transport.gatt.enableNotifications()

        assertTrue(pump.requests.isEmpty())
        verify(logger, atLeastOnce()).warn(eq(LTag.PUMPBTCOMM), any())
    }

    // ---- Callbacks from another thread racing the timeout -----------------------------------------

    // The race is in settle and the timeout, which no SDK level changes; each level's write call has its own tests.
    @Test
    @Config(sdk = [35])
    fun callbacksRacingTheTimeoutFromAnotherThreadGiveOneTrueResultEach() = runBlocking {
        transport.gatt.close()
        val racer = YpsoBleTransportImpl(context, logger, callbackTimeoutMillis = RACE_TIMEOUT_MILLIS)
        val results = mutableListOf<GattWrite>()
        repeat(RACE_ITERATIONS) { iteration ->
            val connect = async(Dispatchers.Default) { racer.connect(ADDRESS) }
            // Robolectric lists a new GATT before it sets its callback; the link turns Connecting only after both.
            spinUntil { racer.link.value == GattLink.Connecting }
            val pump = FakePump().also { it.attach() }
            pump.connectionChanged(BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            val link = when (val connected = connect.await()) {
                is GattConnect.Ready -> connected.link
                else                 -> fail("iteration $iteration: connect ended $connected").let { 0 }
            }

            val write = async(Dispatchers.Default) { racer.write(YpsoCharacteristic.BOLUS_START_STOP, byteArrayOf(iteration.toByte())) }
            spinUntil { pump.requests.isNotEmpty() }
            val answerer = thread {
                val delayMicros = Random.nextLong(RACE_TIMEOUT_MILLIS * 500, RACE_TIMEOUT_MILLIS * 1500)
                Thread.sleep(delayMicros / 1000, (delayMicros % 1000).toInt() * 1000)
                pump.answerWrite(YpsoCharacteristic.BOLUS_START_STOP, BluetoothGatt.GATT_SUCCESS)
            }
            val result = write.await()
            answerer.join()
            results += result
            when (result) {
                GattWrite.Success    -> assertEquals(GattLink.Ready(link), racer.link.value)
                GattWrite.NoCallback -> assertEquals(GattLink.Abandoned, racer.link.value)
                else                 -> fail("iteration $iteration: $result")
            }
            assertEquals(1, pump.requests.size)
            racer.gatt.close()
        }
        println("race: ${results.count { it == GattWrite.Success }} answered, ${results.count { it == GattWrite.NoCallback }} timed out of $RACE_ITERATIONS")
        assertEquals(RACE_ITERATIONS, results.size)
        assertTrue("the answer never won", results.contains(GattWrite.Success))
        assertTrue("the timeout never won", results.contains(GattWrite.NoCallback))
    }

    private fun spinUntil(condition: () -> Boolean) {
        val end = System.currentTimeMillis() + AWAIT_MS
        while (!condition()) {
            if (System.currentTimeMillis() > end) fail("timed out")
            Thread.yield()
        }
    }

    // ---- The fake pump ----------------------------------------------------------------------------

    private enum class Op { READ, WRITE, DESCRIPTOR }

    private data class Request(val op: Op, val characteristic: YpsoCharacteristic)

    private class Sent(val request: Request, val value: ByteArray)

    private fun TestScope.connecting(): Deferred<GattConnect> = async { ypso.connect(ADDRESS) }.also { runCurrent() }

    private suspend fun TestScope.ready(pump: FakePump = FakePump()): FakePump {
        val connect = connecting()
        pump.attach()
        pump.connectionChanged(BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        runCurrent()
        val ready = connect.await() as GattConnect.Ready
        assertEquals(GattLink.Ready(ready.link), ypso.link.value)
        return pump
    }

    /** Stands between Robolectric's GATT and the transport's callback; answers only when the test says. */
    private inner class FakePump(
        private val answersDiscovery: Boolean = true,
        private val absent: Set<YpsoCharacteristic> = emptySet(),
        private val unwritable: Set<YpsoCharacteristic> = emptySet()
    ) {

        lateinit var gatt: BluetoothGatt
        lateinit var real: BluetoothGattCallback
        val requests = CopyOnWriteArrayList<Sent>()
        private val characteristics = mutableMapOf<YpsoCharacteristic, BluetoothGattCharacteristic>()

        fun attach() {
            gatt = shadowOf(device).bluetoothGatts.last()
            real = shadowOf(gatt).gattCallback
            answerRequests()
            services().forEach { shadowOf(gatt).addDiscoverableService(it) }
        }

        /** Robolectric throws on any request while the GATT has no callback. */
        fun throwOnRequests() = shadowOf(gatt).setGattCallback(null)

        fun answerRequests() = shadowOf(gatt).setGattCallback(interceptor)

        fun connectionChanged(status: Int, state: Int) = real.onConnectionStateChange(gatt, status, state)

        fun answerWrite(characteristic: YpsoCharacteristic, status: Int) = real.onCharacteristicWrite(gatt, characteristics.getValue(characteristic), status)

        @Suppress("DEPRECATION")
        fun answerRead(characteristic: YpsoCharacteristic, value: ByteArray, status: Int) {
            val target = characteristics.getValue(characteristic)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) real.onCharacteristicRead(gatt, target, value, status)
            else {
                target.value = value
                real.onCharacteristicRead(gatt, target, status)
            }
        }

        fun answerDescriptor(characteristic: YpsoCharacteristic, status: Int) =
            real.onDescriptorWrite(gatt, characteristics.getValue(characteristic).getDescriptor(CCCD), status)

        @Suppress("DEPRECATION")
        fun notify(characteristic: YpsoCharacteristic, value: ByteArray) {
            val target = characteristics.getValue(characteristic)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) real.onCharacteristicChanged(gatt, target, value)
            else {
                target.value = value
                real.onCharacteristicChanged(gatt, target)
            }
        }

        private fun record(op: Op, uuid: UUID, value: ByteArray?) {
            requests += Sent(Request(op, YpsoCharacteristic.entries.single { uuid(it) == uuid }), value ?: ByteArray(0))
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        private val interceptor = object : BluetoothGattCallback() {

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (answersDiscovery) real.onServicesDiscovered(gatt, status)
            }

            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
                record(Op.WRITE, characteristic.uuid, shadowOf(gatt).latestWrittenBytes)

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
                record(Op.DESCRIPTOR, descriptor.characteristic.uuid, descriptor.value)

            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) =
                record(Op.READ, characteristic.uuid, null)

            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
                record(Op.READ, characteristic.uuid, null)
        }

        @Suppress("DEPRECATION")
        private fun services(): List<BluetoothGattService> {
            val control = BluetoothGattService(UUID.fromString(YpsoCharacteristic.CONTROL_SERVICE), BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val extended = BluetoothGattService(UUID.fromString(YpsoCharacteristic.EXTENDED_READ_SERVICE), BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val other = BluetoothGattService(UUID.fromString(OTHER_SERVICE), BluetoothGattService.SERVICE_TYPE_PRIMARY)
            (YpsoCharacteristic.entries - absent).forEach { wanted ->
                val properties = if (wanted in unwritable) READ_AND_NOTIFY else READ_AND_NOTIFY or BluetoothGattCharacteristic.PROPERTY_WRITE
                val characteristic = BluetoothGattCharacteristic(uuid(wanted), properties, PERMISSIONS)
                characteristic.addDescriptor(BluetoothGattDescriptor(CCCD, PERMISSIONS))
                // Robolectric hands a read to the callback only when the characteristic holds a value.
                characteristic.value = ByteArray(0)
                characteristics[wanted] = characteristic
                when (wanted) {
                    YpsoCharacteristic.SYSTEM_STATUS, YpsoCharacteristic.BOLUS_STATUS, YpsoCharacteristic.CONTROL_SERVICE_VERSION -> control
                    YpsoCharacteristic.EXTENDED_READ                                                                       -> extended
                    else                                                                                                    -> other
                }.addCharacteristic(characteristic)
                shadowOf(gatt).allowCharacteristicNotification(characteristic)
            }
            return listOf(control, extended, other)
        }
    }

    private companion object {

        const val OTHER_SERVICE = "0000feda-0000-1000-8000-00805f9b34fb"
        const val READ_AND_NOTIFY = BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY
        const val PERMISSIONS = BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE
        const val RACE_TIMEOUT_MILLIS = 20L
        const val RACE_ITERATIONS = 200
        const val EARLY_CALLBACK_HEAD_START_MILLIS = 50L

        fun uuid(characteristic: YpsoCharacteristic): UUID = UUID.fromString(characteristic.uuid)
    }
}
