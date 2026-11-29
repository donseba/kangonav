package com.donseba.kangonav

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import java.io.FileInputStream

/**
 * The tunnel behind [NetBlock]: a VPN that only the blocked apps are routed into, and that drops
 * everything they send (DNS included), so they get no internet at all. Started by the launcher at
 * start-up and when the list changes; Android shows a key in the status bar while it runs.
 */
class NetBlockService : VpnService() {
    private var drainer: Drainer? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val apps = NetBlock.blocked(this)
        if (intent?.action == NetBlock.ACTION_STOP || apps.isEmpty()) {
            close()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!establish(apps)) stopSelf()
        return START_STICKY
    }

    private fun establish(apps: Set<String>): Boolean {
        val builder = Builder()
            .setSession(getString(R.string.netblock_session))
            .setBlocking(true)
            .addAddress("10.215.173.1", 32)
            .addRoute("0.0.0.0", 0)
        runCatching { builder.addAddress("fd66:6b6c:6e63::1", 128).addRoute("::", 0) }
        var added = 0
        for (pkg in apps) {
            val uid = runCatching { packageManager.getApplicationInfo(pkg, 0).uid }.getOrNull() ?: continue
            // Never the system identity: that is Android itself and this launcher.
            if (uid < Process.FIRST_APPLICATION_UID) continue
            if (runCatching { builder.addAllowedApplication(pkg) }.isSuccess) added++
        }
        // With nobody on the list Android would route every app into the tunnel: then no tunnel.
        if (added == 0) {
            close()
            return false
        }
        val fresh = runCatching { builder.establish() }.onFailure { Log.w(TAG, "No tunnel", it) }.getOrNull() ?: return false
        close()
        drainer = Drainer(fresh).apply { start() }
        Log.i(TAG, "Blocking the network for $apps")
        return true
    }

    /**
     * Reads and drops what the blocked apps send, so none of it reaches the network. It owns the
     * tunnel and closes it itself: a read blocked on the tunnel would keep it (and the VPN) alive
     * after a close from outside, so it waits at most a second at a time and then looks whether to stop.
     */
    private class Drainer(private val tunnel: ParcelFileDescriptor) : Thread("netblock") {
        @Volatile var running = true

        init {
            isDaemon = true
        }

        override fun run() {
            val input = FileInputStream(tunnel.fileDescriptor)
            val buffer = ByteArray(32 * 1024)
            val poll = arrayOf(StructPollfd().apply {
                fd = tunnel.fileDescriptor
                events = OsConstants.POLLIN.toShort()
            })
            try {
                while (running) {
                    if (Os.poll(poll, POLL_MS) <= 0) continue
                    val events = poll[0].revents.toInt()
                    if (events and OsConstants.POLLIN == 0 || input.read(buffer) < 0) break
                }
            } catch (e: Exception) {
                // The tunnel went away (replaced, or the VPN was revoked).
            } finally {
                runCatching { tunnel.close() }
            }
        }
    }

    /** Ends the tunnel: its thread closes it within [POLL_MS]. */
    private fun close() {
        drainer?.running = false
        drainer = null
    }

    /** The driver turned the VPN off in Android's settings, or another VPN took over. */
    override fun onRevoke() {
        close()
        stopSelf()
    }

    override fun onDestroy() {
        close()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "NetBlock"
        const val POLL_MS = 1000
    }
}
