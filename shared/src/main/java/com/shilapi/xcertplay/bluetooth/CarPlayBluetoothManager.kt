package com.shilapi.xcertplay.bluetooth

import android.content.Context
import com.shilapi.xcertplay.usbbt.UsbBtBluetoothAdapter

object CarPlayBluetoothManager {
    @Volatile
    private var instance: HybridBluetoothAdapter? = null

    fun get(context: Context): HybridBluetoothAdapter {
        return instance ?: synchronized(this) {
            instance ?: HybridBluetoothAdapter(
                HsaeBluetoothAdapter(context.applicationContext),
                AndroidBluetoothAdapter(context.applicationContext),
                // USB dongle stack: constructed lazily; enable() is opt-in and
                // only auto-runs when no other stack exists (see Hybrid).
                UsbBtBluetoothAdapter(context.applicationContext),
                // The Geely E01's own stack through its gocsdk daemon; claims support
                // only on that head unit and only while its SPP listener is up.
                E01GocsdkBluetoothAdapter(context.applicationContext),
            ).also { instance = it }
        }
    }
}
