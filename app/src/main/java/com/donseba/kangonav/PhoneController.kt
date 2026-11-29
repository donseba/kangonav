package com.donseba.kangonav

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.hcn.bluetooth.service.IBluetoothHfpclientService

/**
 * Call control for the Bellen screen. On the head unit it binds the firmware's Bluetooth hands-free
 * service ([IBluetoothHfpclientService], hosted by com.hcn.bluetoothservice) and drives the paired
 * phone through it. Anywhere that service is missing — the emulator, or a unit with different
 * firmware — [available] stays false and [dial] falls back to the platform's own call intent, so
 * the screen never crashes; it just can't place a hands-free call.
 *
 * Every binder call is guarded: a wrong method order in the reverse-engineered AIDL degrades to a
 * no-op rather than taking the app down. See the .aidl for the caveat.
 */
class PhoneController(context: Context) {
    private val app = context.applicationContext
    private var service: IBluetoothHfpclientService? = null
    private var bound = false

    /** Whether the unit's HFP service is bound (a phone can be driven hands-free). */
    val available: Boolean get() = service != null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = runCatching { IBluetoothHfpclientService.Stub.asInterface(binder) }.getOrNull()
            Log.i(TAG, "HFP service connected: $name")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    /** Tries the likely ways to reach the firmware service; silently stays unavailable on failure. */
    fun bind() {
        if (bound) return
        val candidates = listOf(
            Intent(HFP_ACTION).setPackage(HOST_PACKAGE),
            Intent().setClassName(HOST_PACKAGE, "$HOST_PACKAGE.BluetoothHfpclientService"),
            Intent().setClassName(HOST_PACKAGE, "com.hcn.bluetooth.service.BluetoothHfpclientService"),
        )
        for (intent in candidates) {
            val ok = runCatching { app.bindService(intent, connection, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
            if (ok) { bound = true; return }
            runCatching { app.unbindService(connection) } // bindService can half-bind on failure
        }
        Log.i(TAG, "No HFP service on this unit; using the platform call intent as fallback")
    }

    fun unbind() {
        if (!bound) return
        runCatching { app.unbindService(connection) }
        bound = false
        service = null
    }

    /** Places a call. Returns true when it was handed off (to the HFP service or the platform). */
    fun dial(number: String): Boolean {
        val clean = number.trim()
        if (clean.isEmpty()) return false
        service?.let { svc ->
            return runCatching { svc.dial(clean); true }.getOrDefault(false)
        }
        // No HFP service: ask the platform to place / show the call.
        if (startCall(Intent.ACTION_CALL, clean)) return true
        return startCall(Intent.ACTION_DIAL, clean)
    }

    private fun startCall(action: String, number: String): Boolean = runCatching {
        app.startActivity(
            Intent(action, Uri.fromParts("tel", number, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    }.getOrDefault(false)

    fun accept() {
        service?.let { runCatching { it.acceptCall(0) }; return }
        // No HFP service: answer through the platform telecom (needs ANSWER_PHONE_CALLS).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { telecom()?.acceptRingingCall() }
        }
    }

    fun hangup() {
        service?.let { runCatching { it.hangup() }; return }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            runCatching { telecom()?.endCall() }
        }
    }

    private fun telecom(): android.telecom.TelecomManager? =
        app.getSystemService(Context.TELECOM_SERVICE) as? android.telecom.TelecomManager

    fun sendDtmf(key: Char) { runCatching { service?.sendDTMF(key.code.toByte()) } }

    fun switchAudio() { runCatching { service?.switchAudio() } }

    fun audioOnUnit(): Boolean = runCatching { service?.isAudioConnected() ?: false }.getOrDefault(false)

    fun lastCall(): String? = runCatching { service?.lastCall }.getOrNull()?.takeIf { it.isNotBlank() }

    private companion object {
        const val TAG = "PhoneController"
        const val HOST_PACKAGE = "com.hcn.bluetoothservice"
        const val HFP_ACTION = "com.hcn.bluetooth.service.IBluetoothHfpclientService"
    }
}
