package com.dathaze.pocketpad.hid

import android.bluetooth.BluetoothHidDevice

/**
 * What kind of input device PocketPad tells a host it is, in the SDP record it registers.
 *
 * ### Why this is a choice and not a constant
 *
 * The subclass byte is the coarsest description a Bluetooth HID device gives of itself, and
 * hosts filter their pairing lists by it. Two hosts want opposite answers:
 *
 *  - A **Samsung TV** lists PocketPad only as [TV_PC]. A bare gamepad subclass was tried once
 *    and the TV stopped showing it at all, which is why `SUBCLASS1_COMBO` has been pinned ever
 *    since — it is what off-the-shelf controllers and TV remotes report.
 *  - A **Fire TV** never lists it at all. Its controller search ignores anything that does not
 *    look like a peripheral, and nothing tried so far has made it appear.
 *
 * So the byte stays [TV_PC] by default — every host known to work keeps working untouched —
 * and [FIRE_TV] exists to be opted into by someone a Fire TV is refusing.
 *
 * ### What is actually being changed, and what is not
 *
 * Only this byte. The HID report descriptor, the report IDs and the SDP name strings are
 * identical in both modes, so a host that pairs sees exactly the same controller either way.
 *
 * ### This is a hypothesis, not a fix
 *
 * It is unproven. A host decides what to list from the inquiry response, which carries the
 * Class of Device rather than the SDP record — and an app cannot set Class of Device directly.
 * What makes this worth trying anyway is that the Bluetooth stack derives what it advertises
 * partly from what a registered HID application says it is, so this byte can influence what a
 * scanning host sees. Whether a Fire TV is swayed by it is exactly the open question, and only
 * trying it on the hardware answers it.
 */
enum class HostType(val subclass: Byte) {

    /**
     * Keyboard-and-pointer combo. The default, and what every host confirmed working uses:
     * Samsung Tizen TVs, Windows 10, Android.
     */
    TV_PC(BluetoothHidDevice.SUBCLASS1_COMBO),

    /**
     * A plain gamepad, for hosts that only accept something that calls itself a game
     * controller. **Changing this requires un-pairing and pairing again** — a host records what
     * a device said it was the first time, and will not look twice.
     */
    FIRE_TV(BluetoothHidDevice.SUBCLASS2_GAMEPAD);

    /** The value stored in preferences. Stable — do not rename. */
    val storedValue: String get() = name

    companion object {
        /** Preference key holding [storedValue]. */
        const val PREF = "host_type"

        /** The mode everything shipped before this setting existed used. */
        val DEFAULT = TV_PC

        /**
         * Resolve from preferences, falling back to [DEFAULT].
         *
         * An unknown value falls back the same way a missing one does, so a downgrade that
         * wrote something newer cannot leave the app advertising nothing sensible.
         */
        fun fromPrefs(stored: String?): HostType =
            entries.firstOrNull { it.storedValue == stored } ?: DEFAULT
    }
}
