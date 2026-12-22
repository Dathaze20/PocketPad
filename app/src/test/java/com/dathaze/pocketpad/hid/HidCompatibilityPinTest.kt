package com.dathaze.pocketpad.hid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * Pins the two things a paired host remembers about PocketPad.
 *
 * A Bluetooth host caches a HID device's capabilities when it pairs. Change the report
 * descriptor or the advertised SDP subclass and every device that already works — the
 * Samsung TV above all — has to be un-paired and paired again before it behaves. That is a
 * cost no refactor should be able to impose by accident, so both are nailed down here.
 *
 * **If one of these tests fails, that is the question being asked, not a broken test:** is
 * the change worth making every existing user re-pair? If yes, update the pin in the same
 * commit and say so in the release notes. If you did not mean to change it, you have just
 * been told that you did.
 */
class HidCompatibilityPinTest {

    @Test
    fun theReportDescriptorIsUnchanged() {
        val descriptor = HidConstants.REPORT_DESCRIPTOR
        assertEquals("descriptor length changed", 137, descriptor.size)
        assertEquals(
            "The HID report descriptor changed. Every paired host cached the old one and " +
                "will need re-pairing — see this test's class comment.",
            "dbf3d39b9ffb775cf32833baa4d402e286c1d9be84fd62f16b192f7efbbaccfe",
            sha256(descriptor)
        )
    }

    /**
     * The **default** SDP subclass is still COMBO.
     *
     * `SUBCLASS1_COMBO` is not cosmetic: a bare gamepad subclass was what kept the Samsung TV
     * from listing PocketPad at all before v1.5. Hosts filter their "input device" menus on
     * this byte.
     *
     * It stopped being the *only* value when [HostType] was added, so that someone whose Fire
     * TV refuses the combo subclass can opt into the gamepad one. What must not drift is which
     * of them a user gets without asking: anything but COMBO by default takes the Samsung TV
     * back out of its own input-device list.
     */
    @Test
    fun theDefaultSdpSubclassIsStillCombo() {
        // Asserted as the raw byte rather than via BluetoothHidDevice, which cannot be loaded
        // in a JVM test. 0xC0 is SUBCLASS1_COMBO; the value is fixed by the Bluetooth HID
        // profile, so pinning the number is as durable as pinning the name.
        assertEquals(
            "The default SDP subclass is no longer SUBCLASS1_COMBO (0xC0). A bare gamepad " +
                "subclass is what hid PocketPad from the Samsung TV's list before v1.5.",
            0xC0.toByte(),
            HostType.DEFAULT.subclass,
        )
        assertEquals(HostType.TV_PC, HostType.DEFAULT)
    }

    /** The opt-in mode is the gamepad subclass (SUBCLASS2_GAMEPAD, 0x02), and nothing else. */
    @Test
    fun theFireTvModeIsTheGamepadSubclass() {
        assertEquals(0x02.toByte(), HostType.FIRE_TV.subclass)
    }

    /** Only the subclass differs between modes — the SDP record is otherwise identical. */
    @Test
    fun theHostTypeChangesOnlyTheSubclassByte() {
        val source = readSource("hid/HidGamepadManager.kt")
        val sdp = source.substringAfter("BluetoothHidDeviceAppSdpSettings(")
            .substringBefore(")")
        assertTrue("the SDP name strings must not vary by host type",
            sdp.contains("\"PocketPad Controller\""))
        assertTrue(sdp.contains("\"Wireless Controller\""))
        assertTrue(sdp.contains("\"PocketPad\""))
        assertTrue("the descriptor must not vary by host type",
            sdp.contains("HidConstants.REPORT_DESCRIPTOR"))
        assertTrue("only the subclass comes from the host type",
            sdp.contains("hostType.subclass"))
    }

    /**
     * The custom L2CAP flow spec is off. It is the only non-default thing PocketPad asks of
     * the Bluetooth stack, and asking for it is what a stricter host can refuse the channel
     * over, so turning it back on should be a deliberate, visible decision.
     */
    @Test
    fun theCustomQosRequestIsOffByDefault() {
        val source = readSource("hid/HidGamepadManager.kt")
        assertTrue(
            "REQUEST_CUSTOM_QOS is enabled again — this asks the host for a non-default " +
                "L2CAP flow spec, which a strict host may refuse outright.",
            Regex("""REQUEST_CUSTOM_QOS\s*=\s*false""").containsMatchIn(source)
        )
    }

    /** Both input reports must still be the sizes the pinned descriptor declares. */
    @Test
    fun theReportSizesMatchThePinnedDescriptor() {
        assertEquals(9, HidConstants.GAMEPAD_REPORT_SIZE)
        assertEquals(8, HidConstants.KEYBOARD_REPORT_SIZE)
        assertEquals(HidConstants.GAMEPAD_REPORT_SIZE, HidConstants.neutralGamepadReport().size)
        assertEquals(HidConstants.KEYBOARD_REPORT_SIZE, HidConstants.neutralKeyboardReport().size)
    }

    // ----------------------------------------------------------------- helpers

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun readSource(relative: String): String {
        val candidates = listOf(
            "src/main/java/com/dathaze/pocketpad/$relative",
            "app/src/main/java/com/dathaze/pocketpad/$relative",
            "../app/src/main/java/com/dathaze/pocketpad/$relative"
        )
        val found = candidates.map(::File).firstOrNull { it.isFile }
        requireNotNull(found) {
            "$relative not found from ${File(".").absolutePath}; tried $candidates"
        }
        return found.readText()
    }
}
