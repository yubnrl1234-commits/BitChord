package com.music.bitchord.playback.engine

import android.content.Context
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.car.app.connection.CarConnection
import androidx.lifecycle.Observer

/**
 * Reads Android Auto / Android Automotive connection and car-mode signals.
 *
 * Primary source is androidx.car.app.connection.CarConnection's LiveData. The
 * same car-connection content provider is also queried by PlaybackService as
 * a fallback when the library cannot register (missing provider, security
 * failure, older device). Every read is guarded: a failure leaves the state
 * unknown, records a short reason for diagnostics, and detection falls back
 * to the previous device category.
 *
 * UiModeManager car mode is stored as a weak hint only; see [CarDetection].
 */
class CarProjectionProbe(private val context: Context) {

    @Volatile private var liveState: Int? = null
    @Volatile private var providerState: Int? = null
    @Volatile private var source: String = "unavailable"
    @Volatile private var lastError: String? = null
    @Volatile private var started = false

    private val observer = Observer<Int> { state ->
        liveState = state
        source = "car_connection"
        lastError = null
    }

    private val liveData by lazy {
        runCatching { CarConnection(context).type }.getOrNull()
    }

    /** Starts observing CarConnection's LiveData. Call from the main thread. */
    fun start() {
        if (started) return
        started = true
        try {
            val data = liveData
            if (data == null) {
                lastError = "car_connection_unavailable"
            } else {
                data.observeForever(observer)
                source = "car_connection"
            }
        } catch (t: Throwable) {
            lastError = t.javaClass.simpleName
            source = "unavailable"
        }
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { liveData?.removeObserver(observer) }
    }

    /** Result of the provider fallback query (null when the query failed). */
    fun updateProviderState(state: Int?) {
        providerState = state
        if (liveState == null) {
            source = if (state != null) "provider_fallback" else source
        }
    }

    /** Current signals; every platform field is read inside its own guard. */
    fun signals(): CarSignals {
        val state = liveState ?: providerState
        val automotive = try {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)
        } catch (_: Throwable) {
            false
        }
        val uiModeCar = carModeActive()
        return CarSignals(
            bluetoothCar = false,
            connectionState = state,
            automotive = automotive,
            uiModeCar = uiModeCar,
            source = source,
            error = lastError,
        )
    }

    @Suppress("DEPRECATION")
    private fun carModeActive(): Boolean = try {
        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? android.app.UiModeManager
        val fromManager = uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_CAR
        val fromConfig = (context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) ==
            Configuration.UI_MODE_TYPE_CAR
        fromManager || fromConfig
    } catch (_: Throwable) {
        false
    }

    /** Short human-readable label for the raw CarConnection state. */
    fun connectionStateLabel(): String = when (liveState ?: providerState) {
        CarConnection.CONNECTION_TYPE_NOT_CONNECTED -> "not_connected"
        CarConnection.CONNECTION_TYPE_NATIVE -> "native"
        CarConnection.CONNECTION_TYPE_PROJECTION -> "projected"
        null -> "unavailable"
        else -> "unknown_state"
    }

    companion object {
        /** Raw AudioDeviceInfo type name for the diagnostics screen. */
        fun deviceTypeName(type: Int): String = when (type) {
            android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "TYPE_BUILTIN_SPEAKER"
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "TYPE_BLUETOOTH_A2DP"
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "TYPE_BLUETOOTH_SCO"
            android.media.AudioDeviceInfo.TYPE_BLE_HEADSET -> "TYPE_BLE_HEADSET"
            android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER -> "TYPE_BLE_SPEAKER"
            android.media.AudioDeviceInfo.TYPE_USB_DEVICE -> "TYPE_USB_DEVICE"
            android.media.AudioDeviceInfo.TYPE_USB_HEADSET -> "TYPE_USB_HEADSET"
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "TYPE_WIRED_HEADPHONES"
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET -> "TYPE_WIRED_HEADSET"
            android.media.AudioDeviceInfo.TYPE_HDMI -> "TYPE_HDMI"
            android.media.AudioDeviceInfo.TYPE_LINE_ANALOG -> "TYPE_LINE_ANALOG"
            android.media.AudioDeviceInfo.TYPE_AUX_LINE -> "TYPE_AUX_LINE"
            android.media.AudioDeviceInfo.TYPE_UNKNOWN -> "TYPE_UNKNOWN"
            else -> "TYPE_$type"
        }
    }
}
