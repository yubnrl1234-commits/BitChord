package com.music.bitchord.playback.engine

/** Output-device categories used for the stable per-device key and engine state. */
enum class DeviceCategory(val keyPrefix: String, val label: String) {
    BLUETOOTH("bt", "bluetooth"),
    USB("usb", "usb"),
    WIRED("wired", "wired"),
    BUILTIN_SPEAKER("builtin_speaker", "builtin_speaker"),
    OTHER("other", "other"),

    /** A Bluetooth sink whose class of device says car audio (AUDIO_VIDEO_CAR_AUDIO). */
    CAR_BLUETOOTH("car_bt", "car_bluetooth"),

    /**
     * Android Auto projection or an Android Automotive head unit. These have no
     * measured AutoEQ profile; the category shares the per-device Auto-EQ flow.
     */
    CAR_PROJECTION("car_projection", "car_projection");

    /** True for both car categories: no AutoEQ lookup, car target curve, car defaults. */
    val isCar: Boolean get() = this == CAR_BLUETOOTH || this == CAR_PROJECTION
}
