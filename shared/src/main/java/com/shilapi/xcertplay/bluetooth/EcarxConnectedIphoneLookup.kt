package com.shilapi.xcertplay.bluetooth

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import com.shilapi.xcertplay.usbbt.UsbBtLog
import java.io.Closeable
import java.lang.reflect.Array
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The phones the head unit's own Bluetooth stack reports as connected, on the Geely E01.
 *
 * The stack belongs to ecarx.bluetooth.service, so its profile services are asked through a package-
 * context classloader instead of any public API. HFP and A2DP each answer with their connected devices;
 * a phone counts only when both profiles carry it at once - one profile alone says nothing about what an
 * iAP2 session needs - and its name comes from HFP first, then A2DP, then the adapter's own remote-name lookup.
 *
 * Diagnostics go through [UsbBtLog], so they land in `bluetooth-diagnostic.log` and travel with the
 * exported report - the same channel the USB dongle stack uses.
 */
internal class EcarxConnectedIphoneLookup(
    context: Context,
    private val onDiagnostic: ((String) -> Unit)? = null,
) : Closeable {

    private val appContext: Context = context.applicationContext

    /** Loads the vendor services' own stub classes; null when the package is not on this head unit. */
    private val loader: ClassLoader? = try {
        appContext.createPackageContext(PACKAGE, CONTEXT_FLAGS).classLoader
    } catch (_: Throwable) {
        null
    }

    private val hfp = ProfileConnection("hfp")
    private val a2dp = ProfileConnection("a2dp")
    private val adapter = ProfileConnection("adapter")
    private var bound = false

    /** One line of evidence: file log first (it travels with the report), then any live listener. */
    private fun diagnostic(message: String) {
        UsbBtLog.log(appContext, TAG, message)
        onDiagnostic?.invoke(message)
    }

    /** One vendor service binding; [binder] is the stub the descriptor names, once it answers. */
    private inner class ProfileConnection(private val label: String) : ServiceConnection {
        @Volatile
        var binder: Any? = null
            private set

        private val latch = CountDownLatch(1)

        /** The stub, waiting up to [millis] for the connection callback. */
        fun await(millis: Long): Any? {
            if (millis > 0) latch.await(millis, TimeUnit.MILLISECONDS)
            return binder
        }

        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null) {
                diagnostic("ecarx $label connected with no binder")
                latch.countDown()
                return
            }
            try {
                val descriptor = try {
                    binder.interfaceDescriptor
                } catch (_: Throwable) {
                    null
                }
                if (descriptor == null || loader == null) {
                    diagnostic("ecarx $label: descriptor=${descriptor ?: "none"} loader=${loader != null}")
                } else {
                    this.binder = loader.loadClass(descriptor + "\$Stub")
                        .getMethod("asInterface", IBinder::class.java)
                        .invoke(null, binder)
                }
            } catch (t: Throwable) {
                diagnostic("ecarx $label stub could not be resolved: ${t.javaClass.simpleName}")
                this.binder = null
            } finally {
                latch.countDown()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            latch.countDown()
        }
    }

    /**
     * Binds the three services once, waits out a shared three-second budget across them, and answers
     * with the phones both profiles report - empty when either profile service did not answer at all.
     */
    fun connectedPhones(): List<CarPlayBluetoothDevice> {
        if (!bound) {
            bind("ecarx.bluetooth.service.hfp.HeadsetService", hfp)
            bind("ecarx.bluetooth.service.a2dp.A2dpService", a2dp)
            bind("ecarx.bluetooth.service.btservice.AdapterService", adapter)
            bound = true
        }
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(BIND_BUDGET_MILLIS)

        fun remainingMillis(): Long = (deadlineNanos - System.nanoTime()) / 1_000_000

        val hfpBinder = hfp.await(remainingMillis())
        if (hfpBinder == null) {
            diagnostic("ecarx hfp did not answer; no connected phone is known")
            return emptyList()
        }
        val a2dpBinder = a2dp.await(remainingMillis())
        if (a2dpBinder == null) {
            diagnostic("ecarx a2dp did not answer; no connected phone is known")
            return emptyList()
        }
        val adapterBinder = adapter.await(remainingMillis())
        if (adapterBinder == null) {
            diagnostic("ecarx adapter did not answer; names come from the profiles alone")
        }

        val hfpPhones = connectedDevices(hfpBinder, "hfp", ::diagnostic)
        val a2dpPhones = connectedDevices(a2dpBinder, "a2dp", ::diagnostic)
        val hfpByAddress = hfpPhones.associateBy { it.address }
        val a2dpByAddress = a2dpPhones.associateBy { it.address }
        // Insertion order kept from HFP; only addresses both profiles carry survive.
        val bothAddresses = LinkedHashSet(hfpByAddress.keys).apply { retainAll(a2dpByAddress.keys) }
        if (bothAddresses.isEmpty()) {
            diagnostic(
                "ecarx no phone on both profiles: hfp=[" +
                    (if (hfpByAddress.isEmpty()) "none" else hfpPhones.joinToString { "${it.address}(${it.name})" }) +
                    "] a2dp=[" +
                    (if (a2dpByAddress.isEmpty()) "none" else a2dpPhones.joinToString { "${it.address}(${it.name})" }) +
                    "]",
            )
        }
        return bothAddresses.map { address ->
            var name = hfpByAddress.getValue(address).name
            if (name.isBlank()) name = a2dpByAddress.getValue(address).name
            if (name.isBlank()) {
                name = adapterBinder?.let { remoteDeviceName(it, address) }?.trim() ?: ""
            }
            CarPlayBluetoothDevice(
                name = name.ifBlank { "iPhone" },
                address = address,
                isConnected = true,
            )
        }.sortedWith(compareBy({ it.name.lowercase(Locale.US) }, { it.address }))
    }

    private fun bind(componentClass: String, connection: ServiceConnection) {
        try {
            appContext.bindService(
                Intent().setComponent(ComponentName(PACKAGE, componentClass)),
                connection,
                Context.BIND_AUTO_CREATE,
            )
        } catch (_: Throwable) {
        }
    }

    override fun close() {
        if (bound) {
            bound = false
            for (connection in listOf(hfp, a2dp, adapter)) {
                try {
                    appContext.unbindService(connection)
                } catch (_: Throwable) {
                }
            }
        }
    }

    companion object {
        private const val TAG = "EcarxBt"
        private const val PACKAGE = "ecarx.bluetooth.service"
        private const val CONTEXT_FLAGS =
            Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY
        private const val BIND_BUDGET_MILLIS = 3000L

        private val ADDRESS_PATTERN = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")

        /** The adapter's own name for one address, through getBtRemoteDeviceName(String). */
        private fun remoteDeviceName(adapterBinder: Any, address: String): String? {
            val method = adapterBinder.javaClass.methods.firstOrNull {
                it.name == "getBtRemoteDeviceName" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == String::class.java
            } ?: return null
            val answer = try {
                method.invoke(adapterBinder, address)
            } catch (_: Throwable) {
                null
            } ?: return null
            return answer.toString().takeUnless { it.isBlank() }
        }

        /** First zero-argument method [methodName], invoked; null when absent, throwing or blank. */
        private fun reflectedString(target: Any, methodName: String): String? {
            val method = target.javaClass.methods.firstOrNull {
                it.name == methodName && it.parameterTypes.isEmpty()
            } ?: return null
            val answer = try {
                method.invoke(target)
            } catch (_: Throwable) {
                null
            } ?: return null
            return answer.toString().takeUnless { it.isBlank() }
        }

        /** The devices one profile service reports, addresses upper-cased and validated. */
        private fun connectedDevices(
            binder: Any,
            label: String,
            onDiagnostic: (String) -> Unit,
        ): List<CarPlayBluetoothDevice> {
            val method = binder.javaClass.methods.firstOrNull {
                it.name == "getConnectedDevices" && it.parameterTypes.isEmpty()
            }
            if (method == null) {
                onDiagnostic("ecarx $label exposes no getConnectedDevices")
                return emptyList()
            }
            val answer = try {
                method.invoke(binder)
            } catch (_: Throwable) {
                null
            }
            if (answer == null) {
                onDiagnostic("ecarx $label: getConnectedDevices threw or answered nothing")
                return emptyList()
            }
            val listed: List<Any?> = when {
                answer is Collection<*> -> answer.toList()
                answer.javaClass.isArray -> List(Array.getLength(answer)) { Array.get(answer, it) }
                else -> listOf(answer)
            }
            var unreadable = 0
            var allZeros = 0
            val phones = ArrayList<CarPlayBluetoothDevice>()
            for (device in listed) {
                if (device == null) continue
                val address = reflectedString(device, "getAddress")?.trim()?.uppercase(Locale.US)
                if (address != null && ADDRESS_PATTERN.matches(address)) {
                    if (address == "00:00:00:00:00:00") {
                        allZeros++
                    } else {
                        val name = reflectedString(device, "getName")?.trim() ?: ""
                        phones.add(CarPlayBluetoothDevice(name = name, address = address, isConnected = true))
                    }
                } else {
                    unreadable++
                }
            }
            if (unreadable > 0) {
                onDiagnostic(
                    "ecarx $label answered ${listed.size} device(s); " +
                        "$unreadable had no address this side can read",
                )
            }
            if (allZeros > 0) {
                onDiagnostic("ecarx $label reported an all-zero address as connected; it is not a device")
            }
            return phones
        }
    }
}
