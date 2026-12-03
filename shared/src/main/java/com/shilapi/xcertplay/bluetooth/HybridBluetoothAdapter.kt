package com.shilapi.xcertplay.bluetooth

import android.content.Context
import android.util.Log
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import com.shilapi.xcertplay.usbbt.UsbBtBluetoothAdapter

class HybridBluetoothAdapter(
    val hsae: HsaeBluetoothAdapter,
    val android: AndroidBluetoothAdapter,
    /** USB dongle stack; preferred for data channels when plugged in. */
    val usbDongle: UsbBtBluetoothAdapter? = null,
    /**
     * The head unit's own stack (Geely E01, via its gocsdk daemon). Preferred over everything when
     * its SPP listener is up - it is the car's own radio, always powered - and transparently absent
     * otherwise, so a head unit whose firmware fell back to stock degrades to the next stack.
     */
    val gocsdk: E01GocsdkBluetoothAdapter? = null,
) : CarPlayBluetooth {

    companion object {
        private const val TAG = "HybridBluetoothAdapter"
    }

    override fun isSupported(): Boolean =
        gocsdk?.isSupported() == true || hsae.isSupported() || android.isSupported() ||
            usbDongle?.isSupported() == true

    override fun isEnabled(): Boolean {
        if (gocsdk?.isSupported() == true) return gocsdk.isEnabled()
        if (usbDongle?.isSupported() == true) return usbDongle.isEnabled()
        if (hsae.isSupported() && hsae.isEnabled()) return true
        return android.isEnabled()
    }

    override fun enable(): Boolean {
        var ok = false
        // The car's own daemon has no switch this side owns; it answering at all is its enablement.
        if (gocsdk?.isSupported() == true) {
            ok = gocsdk.enable()
        }
        if (hsae.isSupported()) {
            ok = hsae.enable()
        }
        if (android.enable()) ok = true
        // USB dongle: enable whenever one is plugged in. Previously this only
        // ran when neither HSAE nor Android existed, so on T3 (HSAE present
        // but audio-only) the dongle was never enabled and wireless could
        // never reach it (P0-1). Plugging in a dongle is itself the opt-in.
        if (usbDongle?.isSupported() == true) {
            return usbDongle.enable()
        }
        return ok
    }

    override fun disable() {
        usbDongle?.disable()
    }

    override fun getAdapterName(): String {
        val parts = mutableListOf<String>()
        if (gocsdk?.isSupported() == true) parts.add("GOC")
        if (hsae.isSupported()) parts.add("HSAE")
        if (android.isSupported()) parts.add("Android")
        if (usbDongle?.isSupported() == true) parts.add("USB")
        return if (parts.isEmpty()) android.getAdapterName()
        else "Hybrid(${parts.joinToString("+")})"
    }

    override fun getPairedDevices(): List<CarPlayBluetoothDevice> {
        // Merge all stacks, dedupe by MAC. Previously this returned the first
        // non-empty list, so an iPhone paired on the dongle was invisible
        // when HSAE had any (audio-only) paired device (P1-1).
        val seen = HashSet<String>()
        val merged = ArrayList<CarPlayBluetoothDevice>()
        fun addAll(devices: List<CarPlayBluetoothDevice>) {
            for (device in devices) {
                val key = device.address.lowercase()
                if (seen.add(key)) merged.add(device)
            }
        }
        gocsdk?.let { runCatching { addAll(it.getPairedDevices()) } }
        if (hsae.isSupported()) runCatching { addAll(hsae.getPairedDevices()) }
        runCatching { addAll(android.getPairedDevices()) }
        usbDongle?.let { runCatching { addAll(it.getPairedDevices()) } }
        return merged
    }

    override fun getConnectedDevice(): CarPlayBluetoothDevice? {
        // The car's own stack first when it is up: it is the radio the phone pairs with for calls
        // and media both. Then the dongle - the other data-capable stack; HSAE may report a
        // connected audio-only device that cannot carry iAP2.
        gocsdk?.let { runCatching { it.getConnectedDevice() } }?.getOrNull()?.let { return it }
        usbDongle?.let { runCatching { it.getConnectedDevice() } }?.getOrNull()?.let { return it }
        android.getConnectedDevice()?.let { return it }
        if (hsae.isSupported()) {
            runCatching { hsae.getConnectedDevice() }.getOrNull()?.let { return it }
        }
        return null
    }

    override fun localAddress(context: Context): String? {
        // Whichever stack will carry the data channel owns the address the iPhone must have paired
        // with. The car's own radio first, then the dongle; falling back further would pair the
        // iPhone to a module that cannot serve iAP2.
        gocsdk?.let { runCatching { it.localAddress(context) } }?.getOrNull()
            ?.takeIf { !it.isNullOrBlank() }?.let { return it }
        usbDongle?.let { runCatching { it.localAddress(context) } }?.getOrNull()
            ?.takeIf { !it.isNullOrBlank() }?.let { return it }
        if (hsae.isSupported()) {
            val hsaeAddr = hsae.localAddress(context)
            if (!hsaeAddr.isNullOrBlank()) return hsaeAddr
        }
        android.localAddress(context)?.let { return it }
        return null
    }

    override fun openRfcommStream(deviceAddress: String, uuid: String): BlockingDuplexByteStream {
        val car = gocsdk
        if (car?.isSupported() == true && car.isEnabled()) {
            return car.openRfcommStream(deviceAddress, uuid)
        }
        val dongle = usbDongle
        if (dongle?.isSupported() == true) {
            if (!dongle.isEnabled()) throw java.io.IOException("USB Bluetooth not enabled")
            // An iAP2 advertisement and bond belong to one local adapter address.
            // Switching to GOC/HSAE cannot resume the dongle's connection.
            return dongle.openRfcommStream(deviceAddress, uuid)
        }
        var failure: Exception? = null
        if (android.isSupported() && android.isEnabled()) {
            try {
                return android.openRfcommStream(deviceAddress, uuid)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw interrupted
            } catch (error: Exception) {
                failure = error
            }
        }
        if (hsae.isSupported()) return hsae.openRfcommStream(deviceAddress, uuid)
        throw java.io.IOException("Bluetooth RFCOMM unavailable: ${failure?.message ?: "no Bluetooth stack available"}", failure)
    }
}
