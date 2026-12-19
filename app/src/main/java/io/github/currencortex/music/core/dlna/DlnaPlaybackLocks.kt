package io.github.currencortex.music.core.dlna

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager

/**
 * Keeps the CPU awake and the Wi‑Fi radio out of power-save for the lifetime of a DLNA cast.
 *
 * A cast turns this phone into the media server: the renderer pulls the audio stream from the
 * phone while the app polls and controls the renderer over the LAN. Without these locks the
 * system puts Wi‑Fi to sleep as soon as the screen turns off, the renderer loses the stream and
 * stops, and the next poll decides playback was lost and recasts the song.
 *
 * [acquire] and [release] are idempotent and must be called from one thread at a time (the cast
 * controller calls them on its coroutine scope).
 */
internal class DlnaPlaybackLocks(context: Context) {
    private val appContext: Context = context.applicationContext ?: context
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var held = false

    val isHeld: Boolean get() = held

    fun acquire() {
        if (held) return
        held = true
        if (wakeLock == null) {
            wakeLock = runCatching {
                powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.getOrNull()
        }
        if (wifiLock == null) {
            wifiLock = createWifiLock()?.also { lock ->
                runCatching {
                    lock.setReferenceCounted(false)
                    lock.acquire()
                }.onFailure { wifiLock = null }
            }
        }
    }

    fun release() {
        if (!held && wakeLock == null && wifiLock == null) return
        held = false
        runCatching { wifiLock?.release() }
        wifiLock = null
        runCatching { wakeLock?.release() }
        wakeLock = null
    }

    private fun createWifiLock(): WifiManager.WifiLock? {
        val manager = wifiManager ?: return null
        // Android 10+ deprecates HIGH_PERF in favour of the low-latency full lock. It keeps Wi‑Fi on
        // even while the screen is off and asks for low latency while the screen is on.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                manager.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WIFI_LOCK_TAG)
            }.getOrNull()?.let { return it }
        }
        return runCatching {
            manager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, WIFI_LOCK_TAG)
        }.getOrNull()
    }

    private companion object {
        const val WAKE_LOCK_TAG = "CurrentMusicX:dlna-cast"
        const val WIFI_LOCK_TAG = "CurrentMusicX:dlna-cast-wifi"
    }
}
