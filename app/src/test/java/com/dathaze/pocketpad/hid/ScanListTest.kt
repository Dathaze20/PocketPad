package com.dathaze.pocketpad.hid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The scan list: how sightings are merged, and the order devices are offered in.
 *
 * All of this exists because a Bluetooth inquiry is not a tidy stream of complete records. The
 * same device is reported repeatedly, often nameless the first time and named later, and the
 * user is hunting for one particular TV by name in among a street's worth of earbuds.
 */
class ScanListTest {

    private val tv = ScannedDevice("AA:BB:CC:DD:EE:FF", "Ms.redworld's 2nd TV")
    private val buds = ScannedDevice("11:22:33:44:55:66", "Earbuds")

    // ------------------------------------------------------------- merging

    @Test
    fun aNewAddressIsAppended() {
        val list = ScanList.merge(listOf(tv), buds)
        assertEquals(listOf(tv, buds), list)
    }

    @Test
    fun theSameAddressIsNotListedTwice() {
        val list = ScanList.merge(listOf(tv), tv)
        assertEquals(1, list.size)
    }

    @Test
    fun aLaterSightingSuppliesAMissingName() {
        // The common case: the first inquiry response carries an address and nothing else.
        val nameless = ScannedDevice("AA:BB:CC:DD:EE:FF", null)
        val list = ScanList.merge(listOf(nameless), tv)
        assertEquals("Ms.redworld's 2nd TV", list.single().name)
    }

    @Test
    fun aNamelessSightingNeverErasesAKnownName() {
        // Otherwise a device the user is reaching for turns back into a bare MAC address
        // under their finger, which is both baffling and unpickable.
        val nameless = ScannedDevice("AA:BB:CC:DD:EE:FF", null)
        val list = ScanList.merge(listOf(tv), nameless)
        assertEquals("Ms.redworld's 2nd TV", list.single().name)
    }

    @Test
    fun aBlankNameIsTreatedAsNoNameWhenOrdering() {
        val blank = ScannedDevice("99:99:99:99:99:99", "")
        val ordered = ScanList.ordered(listOf(blank, tv))
        assertEquals(tv, ordered.first())
    }

    @Test
    fun bondedStateIsStickyOnceSeen() {
        val bonded = ScannedDevice("AA:BB:CC:DD:EE:FF", null, bonded = true)
        val list = ScanList.merge(listOf(tv), bonded)
        assertTrue(list.single().bonded)
        assertEquals("Ms.redworld's 2nd TV", list.single().name)
    }

    @Test
    fun anUnchangedSightingReturnsTheSameListInstance() {
        // The dialog redraws on every change, so an identical repeat must not look like one.
        val existing = listOf(tv)
        assertSame(existing, ScanList.merge(existing, tv))
    }

    // ------------------------------------------------------------ ordering

    @Test
    fun namedDevicesComeFirst() {
        val nameless = ScannedDevice("00:00:00:00:00:01", null)
        val ordered = ScanList.ordered(listOf(nameless, tv))
        assertEquals(listOf(tv, nameless), ordered)
    }

    @Test
    fun namedDevicesAreAlphabeticalIgnoringCase() {
        val apple = ScannedDevice("00:00:00:00:00:02", "apple TV")
        val zebra = ScannedDevice("00:00:00:00:00:03", "Zebra Box")
        val ordered = ScanList.ordered(listOf(zebra, apple))
        assertEquals(listOf(apple, zebra), ordered)
    }

    @Test
    fun namelessDevicesKeepTheirDiscoveryOrder() {
        val first = ScannedDevice("00:00:00:00:00:01", null)
        val second = ScannedDevice("00:00:00:00:00:02", null)
        assertEquals(listOf(first, second), ScanList.ordered(listOf(first, second)))
    }

    @Test
    fun aNamelessDeviceIsStillOfferedRatherThanHidden() {
        // Some devices never resolve a name. Hiding them would strand the user with no way to
        // reach a device that is plainly there.
        val nameless = ScannedDevice("00:00:00:00:00:01", null)
        assertTrue(ScanList.ordered(listOf(nameless)).contains(nameless))
    }

    @Test
    fun theListIsCapped() {
        val many = (1..ScanList.MAX + 15).map {
            ScannedDevice(String.format("00:00:00:00:00:%02X", it), "Device $it")
        }
        assertEquals(ScanList.MAX, ScanList.ordered(many).size)
    }

    @Test
    fun theCapKeepsNamedDevicesOverNamelessOnes() {
        val named = (1..ScanList.MAX).map {
            ScannedDevice(String.format("00:00:00:00:01:%02X", it), "Device $it")
        }
        val nameless = (1..10).map { ScannedDevice(String.format("00:00:00:00:02:%02X", it)) }
        val ordered = ScanList.ordered(nameless + named)
        assertTrue("nameless noise must not crowd out named devices",
            ordered.all { !it.name.isNullOrBlank() })
    }

    // -------------------------------------------------------------- labels

    @Test
    fun aNamedDeviceIsShownByName() {
        assertEquals("Ms.redworld's 2nd TV", ScanList.label(tv, "(paired)"))
    }

    @Test
    fun aNamelessDeviceFallsBackToItsAddress() {
        val nameless = ScannedDevice("AA:BB:CC:DD:EE:FF", null)
        assertEquals("AA:BB:CC:DD:EE:FF", ScanList.label(nameless, "(paired)"))
    }

    @Test
    fun anAlreadyPairedDeviceSaysSo() {
        assertEquals(
            "Earbuds (paired)",
            ScanList.label(buds.copy(bonded = true), "(paired)"),
        )
    }
}
