package com.music.bitchord.playback.engine

import android.media.AudioDeviceInfo
import android.os.Build
import com.music.bitchord.playback.AudioRouting
import java.security.MessageDigest

/**
 * Raw car-detection inputs, all optional and fail-safe.
 *
 * [connectionState] is androidx.car.app.connection.CarConnection's state
 * (0 = not connected, 1 = native automotive, 2 = projected Android Auto) or
 * null when the probe could not read it. [uiModeCar] is only a weak hint: on
 * its own it never changes the device category.
 */
data class CarSignals(
    val bluetoothCar: Boolean = false,
    val connectionState: Int? = null,
    val automotive: Boolean = false,
    val uiModeCar: Boolean = false,
    val source: String = "none",
    val error: String? = null,
) {
    companion object {
        val NONE = CarSignals()
    }
}

/** Result of car category detection, including why it decided that way (for diagnostics). */
data class CarDecision(
    val category: DeviceCategory,
    val reason: String,
    /** True when only weak or missing signals were available and the old category was kept. */
    val uncertain: Boolean = false,
)

/**
 * Pure car-category detection over a base category and [CarSignals].
 *
 * Rules:
 * - Bluetooth sink with class AUDIO_VIDEO_CAR_AUDIO -> CAR_BLUETOOTH.
 * - CarConnection projected/native or an Android Automotive head unit ->
 *   CAR_PROJECTION (the API exposes no car name, so the key uses a generic id).
 * - UiModeManager car mode alone is a weak signal: keep the previous category
 *   and report [CarDecision.uncertain] so a real car can be diagnosed.
 */
object CarDetection {
    const val CONNECTION_NOT_CONNECTED = 0
    const val CONNECTION_NATIVE = 1
    const val CONNECTION_PROJECTED = 2

    fun decide(baseCategory: DeviceCategory, signals: CarSignals): CarDecision {
        if (signals.bluetoothCar && baseCategory == DeviceCategory.BLUETOOTH) {
            return CarDecision(DeviceCategory.CAR_BLUETOOTH, "bluetooth_class_car_audio")
        }
        if (signals.projectionActive()) {
            val reason = when {
                signals.connectionState == CONNECTION_PROJECTED -> "car_connection_projected"
                signals.connectionState == CONNECTION_NATIVE -> "car_connection_native"
                signals.automotive -> "automotive_head_unit"
                else -> "car_connection_connected"
            }
            return CarDecision(DeviceCategory.CAR_PROJECTION, reason)
        }
        val connectionNote = when (signals.connectionState) {
            null -> "car_connection_unavailable"
            CONNECTION_NOT_CONNECTED -> "car_connection_not_connected"
            else -> "car_connection_other_${signals.connectionState}"
        }
        if (signals.uiModeCar) {
            return CarDecision(
                category = baseCategory,
                reason = "ui_mode_car_only_weak_fallback:$connectionNote",
                uncertain = true,
            )
        }
        return CarDecision(baseCategory, "no_car_signal:$connectionNote")
    }

    private fun CarSignals.projectionActive(): Boolean =
        automotive || connectionState == CONNECTION_PROJECTED || connectionState == CONNECTION_NATIVE
}

/** Fakeable device description for the pure identity function. */
data class DeviceDescriptor(
    val category: DeviceCategory,
    val productName: String = "",
    /** Raw hardware address (for example a Bluetooth MAC). Hashed and never stored. */
    val address: String? = null,
    /** True when the Bluetooth sink reports class AUDIO_VIDEO_CAR_AUDIO. */
    val carAudio: Boolean = false,
    /** CarConnection state, or null when unknown/unavailable. */
    val connectionState: Int? = null,
    val automotive: Boolean = false,
    val uiModeCar: Boolean = false,
    /** Name of the car, only if a platform API exposes one (CarConnection does not). */
    val carName: String = "",
)

/** The stable identity exposed for the active output device. */
data class DeviceIdentity(
    val displayName: String,
    val deviceKey: String,
    val category: DeviceCategory,
)

/**
 * Pure device-key derivation.
 *
 * Key = category + normalised product name + a truncated SHA-256 of the
 * address. A raw MAC address is never stored in the key or state. The hash is
 * omitted when no usable address exists (built-in speaker, wired, or Android's
 * anonymised Bluetooth address).
 *
 * Car keys follow the same rules where the device has a name:
 * - CAR_BLUETOOTH: `car_bt_<normalised name>_<address hash>`.
 * - CAR_PROJECTION: `car_projection_<normalised car name>` when an API gives
 *   one, else `car_projection_android_auto` (no address hash).
 */
object DeviceIdentityFactory {

    private const val HASH_HEX_CHARS = 6
    private const val GENERIC_PROJECTION_NAME = "android_auto"

    fun deviceKey(descriptor: DeviceDescriptor): String {
        val decision = detect(descriptor)
        return deviceKeyFor(decision.category, descriptor)
    }

    private fun deviceKeyFor(category: DeviceCategory, descriptor: DeviceDescriptor): String {
        if (category == DeviceCategory.BUILTIN_SPEAKER) return "builtin_speaker"
        if (category == DeviceCategory.CAR_PROJECTION) {
            val name = normalizeProductName(descriptor.carName).ifEmpty { GENERIC_PROJECTION_NAME }
            return "car_projection_$name"
        }
        val hash = addressHash(descriptor.address)
        if (category == DeviceCategory.WIRED) {
            return if (hash != null) "wired_headset_$hash" else "wired_headset"
        }
        val normalizedName = normalizeProductName(descriptor.productName)
            .ifEmpty { fallbackName(category) }
        val base = "${category.keyPrefix}_$normalizedName"
        return if (hash != null) "${base}_$hash" else base
    }

    fun identity(descriptor: DeviceDescriptor): DeviceIdentity {
        val decision = detect(descriptor)
        val key = deviceKeyFor(decision.category, descriptor)
        val displayName = displayNameFor(decision.category, descriptor)
        return DeviceIdentity(displayName = displayName, deviceKey = key, category = decision.category)
    }

    fun detect(descriptor: DeviceDescriptor): CarDecision = CarDetection.decide(
        descriptor.category,
        CarSignals(
            bluetoothCar = descriptor.carAudio,
            connectionState = descriptor.connectionState,
            automotive = descriptor.automotive,
            uiModeCar = descriptor.uiModeCar,
        ),
    )

    fun displayName(descriptor: DeviceDescriptor): String =
        displayNameFor(detect(descriptor).category, descriptor)

    private fun displayNameFor(category: DeviceCategory, descriptor: DeviceDescriptor): String {
        val name = descriptor.productName.trim()
        return when (category) {
            DeviceCategory.BUILTIN_SPEAKER -> "Built-in speaker"
            DeviceCategory.WIRED -> "Wired headset"
            DeviceCategory.BLUETOOTH -> name.ifEmpty { "Bluetooth device" }
            DeviceCategory.USB -> name.ifEmpty { "USB audio device" }
            DeviceCategory.OTHER -> name.ifEmpty { "Audio device" }
            DeviceCategory.CAR_BLUETOOTH -> name.ifEmpty { "Bluetooth car" }
            DeviceCategory.CAR_PROJECTION -> descriptor.carName.trim().ifEmpty { "Android Auto" }
        }
    }

    /** Lowercase, alphanumeric runs joined by single hyphens. */
    fun normalizeProductName(name: String): String {
        val input = name.trim().lowercase()
        if (input.isEmpty()) return ""
        val sb = StringBuilder(input.length)
        var pendingDash = false
        for (ch in input) {
            if (ch.isLetterOrDigit()) {
                if (pendingDash && sb.isNotEmpty()) sb.append('-')
                sb.append(ch)
                pendingDash = false
            } else {
                pendingDash = true
            }
        }
        return sb.toString()
    }

    /** First 6 hex chars of SHA-256(address), or null if there is no real address. */
    fun addressHash(address: String?): String? {
        val raw = address?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val canonical = raw.uppercase().replace(":", "").replace("-", "")
        if (canonical.length < 8 || !canonical.all { it in '0'..'9' || it in 'A'..'F' }) return null
        // Android 12+ returns this placeholder when an app lacks BLUETOOTH_CONNECT.
        if (canonical == "020000000000") return null
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
        val full = digest.joinToString("") { "%02x".format(it) }
        return full.substring(0, HASH_HEX_CHARS)
    }

    /**
     * Adapter for a real [AudioDeviceInfo]. Product names for the built-in
     * speaker and wired outputs are the phone model, not the device, so they
     * are dropped to match [com.music.bitchord.playback.AudioRouting].
     *
     * Every platform read is guarded; a Bluetooth security failure gives a
     * name-only key instead of throwing. Car signals come from the injected
     * probe plus [AudioRouting]'s AUDIO_VIDEO_CAR_AUDIO class check.
     */
    fun fromAudioDeviceInfo(
        info: AudioDeviceInfo,
        carSignals: CarSignals = CarSignals.NONE,
    ): DeviceIdentity {
        val type = try {
            info.type
        } catch (_: Throwable) {
            AudioDeviceInfo.TYPE_UNKNOWN
        }
        val bluetoothCar = try {
            AudioRouting.isCarAudioSink(info)
        } catch (_: Throwable) {
            false
        }
        return fromFields(
            type = type,
            // productName and address can throw SecurityException on Android 12+
            // when BLUETOOTH_CONNECT is not granted. Either way the identity falls
            // back to a name-only key instead of taking the process down.
            productName = {
                try {
                    info.productName?.toString()
                } catch (_: Throwable) {
                    null
                }
            },
            address = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    try {
                        info.address
                    } catch (_: Throwable) {
                        null
                    }
                } else {
                    null
                }
            },
            carSignals = carSignals.copy(bluetoothCar = carSignals.bluetoothCar || bluetoothCar),
        )
    }

    /** Category decision for a real [AudioDeviceInfo]; every read is guarded. */
    fun detectForAudioDeviceInfo(info: AudioDeviceInfo, carSignals: CarSignals = CarSignals.NONE): CarDecision {
        val base = try {
            categoryOf(info.type)
        } catch (_: Throwable) {
            DeviceCategory.OTHER
        }
        val bluetoothCar = try {
            AudioRouting.isCarAudioSink(info)
        } catch (_: Throwable) {
            false
        }
        return CarDetection.decide(base, carSignals.copy(bluetoothCar = carSignals.bluetoothCar || bluetoothCar))
    }

    /** Field-accessor variant of [fromAudioDeviceInfo]; every read is guarded. */
    internal fun fromFields(
        type: Int,
        productName: () -> CharSequence?,
        address: () -> String?,
        carSignals: CarSignals = CarSignals.NONE,
    ): DeviceIdentity {
        val category = categoryOf(type)
        val rawName = try {
            productName()?.toString()?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        val name = when (category) {
            DeviceCategory.BUILTIN_SPEAKER, DeviceCategory.WIRED -> ""
            else -> rawName
        }
        val addr = try {
            address()
        } catch (_: Throwable) {
            null
        }
        return identity(
            DeviceDescriptor(
                category = category,
                productName = name,
                address = addr,
                carAudio = carSignals.bluetoothCar,
                connectionState = carSignals.connectionState,
                automotive = carSignals.automotive,
                uiModeCar = carSignals.uiModeCar,
            ),
        )
    }

    fun categoryOf(deviceType: Int): DeviceCategory = when (deviceType) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> DeviceCategory.BUILTIN_SPEAKER
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_BLE_BROADCAST,
        AudioDeviceInfo.TYPE_HEARING_AID,
        -> DeviceCategory.BLUETOOTH
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_ACCESSORY,
        -> DeviceCategory.USB
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_AUX_LINE,
        -> DeviceCategory.WIRED
        else -> DeviceCategory.OTHER
    }

    private fun fallbackName(category: DeviceCategory): String = when (category) {
        DeviceCategory.WIRED -> "headset"
        DeviceCategory.USB -> "dac"
        DeviceCategory.BLUETOOTH -> "device"
        DeviceCategory.CAR_BLUETOOTH -> "device"
        DeviceCategory.CAR_PROJECTION -> GENERIC_PROJECTION_NAME
        DeviceCategory.OTHER -> "device"
        DeviceCategory.BUILTIN_SPEAKER -> ""
    }
}
