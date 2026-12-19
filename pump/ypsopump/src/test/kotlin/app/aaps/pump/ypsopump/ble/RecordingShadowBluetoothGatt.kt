package app.aaps.pump.ypsopump.ble

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.os.Build
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothGatt
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Robolectric's GATT, recording the write type of every characteristic write, which the stock shadow drops, and
 * letting a test act while `connectGatt` registers its callback, before it returns.
 */
@Implements(BluetoothGatt::class)
class RecordingShadowBluetoothGatt : ShadowBluetoothGatt() {

    val writeTypes = CopyOnWriteArrayList<Int>()

    override fun setGattCallback(callback: BluetoothGattCallback?) {
        super.setGattCallback(callback)
        if (callback != null) onCallbackSet?.invoke(callback)
    }

    @Implementation(minSdk = Build.VERSION_CODES.TIRAMISU)
    override fun writeCharacteristic(characteristic: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Int {
        writeTypes += writeType
        return super.writeCharacteristic(characteristic, value, writeType)
    }

    @Suppress("DEPRECATION")
    @Implementation
    override fun writeCharacteristic(characteristic: BluetoothGattCharacteristic): Boolean {
        writeTypes += characteristic.writeType
        return super.writeCharacteristic(characteristic)
    }

    companion object {

        @Volatile var onCallbackSet: ((BluetoothGattCallback) -> Unit)? = null
    }
}
