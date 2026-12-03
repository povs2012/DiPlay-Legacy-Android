package com.shilapi.xcertplay.bluetooth

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import com.shilapi.xcertplay.transport.GocSppPresence
import com.shilapi.xcertplay.transport.GocSppTransport
import com.shilapi.xcertplay.usbbt.UsbBtLog
import java.io.IOException

/**
 * The Geely E01 head unit's own Bluetooth stack, reached through its gocsdk daemon.
 *
 * The radio belongs to ecarx's vendor services, so nothing in `BluetoothAdapter` reaches it. What
 * makes this adapter different from [HsaeBluetoothAdapter] is that there is nothing to bind or switch
 * on: the patched gocsdk runs as the system's own daemon, and its readiness is one file scan -
 * whether something holds the reserved `goc_spp` socket open. When it is not listening (an OTA put
 * the original firmware back, say) this adapter answers false everywhere and the hybrid falls
 * through to the next stack, exactly as if no car Bluetooth existed.
 *
 * The RFCOMM leg is a LocalSocket, not an RFCOMM channel: gocsdk's patched build listens on the
 * reserved-namespace socket and expects the twelve address characters of the chosen iPhone as the
 * first bytes, which is what [GocSppTransport.connect] sends. The [uuid] argument is therefore
 * unused - there is exactly one socket and it serves SPP alone.
 *
 * Diagnostics go through [UsbBtLog], so connection evidence lands in `bluetooth-diagnostic.log`
 * and travels with the exported report, alongside the USB dongle stack's entries.
 */
class E01GocsdkBluetoothAdapter(
    private val context: Context,
) : CarPlayBluetooth {

    companion object {
        private const val TAG = "E01Gocsdk"
        private const val ECARX_PACKAGE = "ecarx.bluetooth.service"
        private const val MODEL_E01 = "E01"
        private const val DEVICE_FS11GQJ = "FS11GQJ"
    }

    override fun isSupported(): Boolean =
        runCatching {
            (Build.MODEL ?: "").equals(MODEL_E01, ignoreCase = true) &&
                (Build.DEVICE ?: "").equals(DEVICE_FS11GQJ, ignoreCase = true) &&
                context.packageManager.getPackageInfo(ECARX_PACKAGE, 0) != null
        }.getOrDefault(false)

    override fun isEnabled(): Boolean = GocSppPresence.isListening()

    /**
     * Nothing here owns a switch: the daemon belongs to the head unit. Healthy firmware shows up as
     * listening; an OTA that restored the original shows up as not listening rather than as a
     * failure here.
     */
    override fun enable(): Boolean = isEnabled()

    override fun getAdapterName(): String = "GOC(E01)"

    override fun getPairedDevices(): List<CarPlayBluetoothDevice> {
        // The vendor stack exposes no pairing list this side can read; who is connected now is the
        // part a session needs, so that is what this answers.
        return EcarxConnectedIphoneLookup(context).use { it.connectedPhones() }
    }

    override fun getConnectedDevice(): CarPlayBluetoothDevice? {
        val device = EcarxConnectedIphoneLookup(context).use { it.connectedPhones() }.firstOrNull()
        UsbBtLog.log(context, TAG, "connected device: ${device?.let { "${it.name} ${it.address}" } ?: "none"}")
        return device
    }

    override fun localAddress(context: Context): String? {
        // The vendor stack publishes its adapter address as a system setting; read it from both
        // tables and validate the shape so a placeholder cannot masquerade as a BD_ADDR.
        for (table in listOf(Settings.Secure.NAME, Settings.Global.NAME)) {
            val value = runCatching {
                if (table == Settings.Secure.NAME) {
                    Settings.Secure.getString(context.contentResolver, "bluetooth_address")
                } else {
                    Settings.Global.getString(context.contentResolver, "bluetooth_address")
                }
            }.getOrNull()
            if (isValidMac(value)) return value
        }
        UsbBtLog.log(context, TAG, "no readable adapter address in settings; hybrid falls through")
        return null
    }

    override fun openRfcommStream(deviceAddress: String, uuid: String): BlockingDuplexByteStream {
        if (!isEnabled()) {
            UsbBtLog.warn(context, TAG, "open refused: goc_spp not listening")
            throw IOException("GOC SPP not listening - the head unit's gocsdk has no candidate firmware running")
        }
        UsbBtLog.log(context, TAG, "opening GOC SPP stream to $deviceAddress")
        return try {
            GocSppTransport.connect(deviceAddress)
        } catch (e: IOException) {
            UsbBtLog.warn(context, TAG, "GOC SPP connect failed for $deviceAddress", e)
            throw e
        } catch (e: IllegalArgumentException) {
            UsbBtLog.warn(context, TAG, "GOC SPP connect rejected $deviceAddress", e)
            throw e
        }
    }

    private fun isValidMac(mac: String?): Boolean {
        if (mac == null) return false
        return Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}").matches(mac) &&
            !mac.startsWith("02:00:00:00:00:", ignoreCase = false) &&
            mac != "00:00:00:00:00:00"
    }
}
