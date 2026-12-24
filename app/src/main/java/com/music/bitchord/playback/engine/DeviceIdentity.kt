package com.music.bitchord.playback.engine

import android.media.AudioDeviceInfo
import android.os.Build
import java.security.MessageDigest

/** Fakeable device description for the pure identity function. */
data class DeviceDescriptor(
    val category: DeviceCategory,
    val productName: String = "",
    /** Raw hardware address (for example a Bluetooth MAC). Hashed and never stored. */
    val address: String? = null,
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
 */
object DeviceIdentityFactory {

    private const val HASH_HEX_CHARS = 6

    fun deviceKey(descriptor: DeviceDescriptor): String {
        val category = descriptor.category
        if (category == DeviceCategory.BUILTIN_SPEAKER) return "builtin_speaker"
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
        val key = deviceKey(descriptor)
        val displayName = displayName(descriptor)
        return DeviceIdentity(displayName = displayName, deviceKey = key, category = descriptor.category)
    }

    fun displayName(descriptor: DeviceDescriptor): String {
        val name = descriptor.productName.trim()
        if (name.isNotEmpty() && descriptor.category != DeviceCategory.BUILTIN_SPEAKER &&
            descriptor.category != DeviceCategory.WIRED
        ) {
            return name
        }
        return when (descriptor.category) {
            DeviceCategory.BUILTIN_SPEAKER -> "Built-in speaker"
            DeviceCategory.WIRED -> "Wired headset"
            DeviceCategory.BLUETOOTH -> "Bluetooth device"
            DeviceCategory.USB -> "USB audio device"
            DeviceCategory.OTHER -> name.ifEmpty { "Audio device" }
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
     */
    fun fromAudioDeviceInfo(info: AudioDeviceInfo): DeviceIdentity {
        val type = try {
            info.type
        } catch (_: Throwable) {
            AudioDeviceInfo.TYPE_UNKNOWN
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
        )
    }

    /** Field-accessor variant of [fromAudioDeviceInfo]; every read is guarded. */
    internal fun fromFields(
        type: Int,
        productName: () -> CharSequence?,
        address: () -> String?,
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
        return identity(DeviceDescriptor(category, name, addr))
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
        DeviceCategory.OTHER -> "device"
        DeviceCategory.BUILTIN_SPEAKER -> ""
    }
}
