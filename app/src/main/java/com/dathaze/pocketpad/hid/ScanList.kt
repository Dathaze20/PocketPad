package com.dathaze.pocketpad.hid

/**
 * One device seen during a Bluetooth scan.
 *
 * [name] is null until the radio has read it, which can happen one or more inquiry responses
 * after the address first appears — so a device can turn up nameless and acquire a name a
 * second later. [ScanList.merge] exists because of that.
 */
data class ScannedDevice(
    val address: String,
    val name: String? = null,
    val bonded: Boolean = false,
)

/**
 * The list of devices a scan has turned up: how entries are merged as they arrive, and the
 * order they are shown in.
 *
 * Kept apart from the Android scanning machinery so it can be tested. The rules look small but
 * each one is there for a reason, and getting any of them wrong means the device the user is
 * looking for is missing from the list or silently replaced by a worse copy of itself.
 */
object ScanList {

    /**
     * How many devices to keep.
     *
     * A scan in a populated area turns up a lot of noise — every pair of earbuds and every
     * neighbour's TV. The cap stops the dialog from becoming unusable; devices are dropped from
     * the end, which the ordering makes the least interesting ones.
     */
    const val MAX = 40

    /**
     * Fold [found] into [existing].
     *
     * Matching is by address, which is the only stable identity a scan gives. Two rules matter:
     *
     *  - **A name is never lost.** A later sighting with no name must not blank out a name that
     *    an earlier one supplied, or a device the user was about to tap turns back into a bare
     *    MAC address under their finger.
     *  - **A name can be gained or corrected.** The first sighting is frequently nameless, so a
     *    later one that does carry a name has to win.
     */
    fun merge(existing: List<ScannedDevice>, found: ScannedDevice): List<ScannedDevice> {
        val at = existing.indexOfFirst { it.address == found.address }
        if (at < 0) return existing + found
        val old = existing[at]
        val merged = old.copy(
            name = found.name ?: old.name,
            bonded = found.bonded || old.bonded,
        )
        if (merged == old) return existing
        return existing.toMutableList().also { it[at] = merged }
    }

    /**
     * Devices in the order they should be offered.
     *
     * Named devices first, alphabetically and ignoring case, because the user is looking for
     * their TV by its name. Nameless ones keep their discovery order at the end: they are
     * rarely what anyone wants, but hiding them outright would strand a device whose name never
     * resolves, which does happen.
     */
    fun ordered(devices: List<ScannedDevice>): List<ScannedDevice> {
        val named = devices.filter { !it.name.isNullOrBlank() }
            .sortedBy { it.name!!.lowercase() }
        val nameless = devices.filter { it.name.isNullOrBlank() }
        return (named + nameless).take(MAX)
    }

    /**
     * What to show for [device].
     *
     * A nameless device is shown by address rather than being hidden or labelled "Unknown" —
     * an address is at least something the user can match against their TV's Bluetooth screen.
     */
    fun label(device: ScannedDevice, pairedSuffix: String): String {
        val base = device.name?.takeIf { it.isNotBlank() } ?: device.address
        return if (device.bonded) "$base $pairedSuffix" else base
    }
}
