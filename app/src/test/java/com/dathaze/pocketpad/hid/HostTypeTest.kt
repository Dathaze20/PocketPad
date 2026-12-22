package com.dathaze.pocketpad.hid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * What PocketPad advertises itself as, and the rule that nobody gets the experimental answer
 * without asking for it.
 *
 * The subclass byte decides whether a host lists PocketPad at all, and the two known hosts
 * want opposite values. Everything here is about making sure the default never drifts: a
 * Samsung TV stops showing PocketPad entirely under the gamepad subclass, and that failure is
 * invisible from the phone's side — it just never appears on the TV.
 */
class HostTypeTest {

    @Test
    fun theDefaultIsTheCombinationSubclass() {
        // 0xC0 is SUBCLASS1_COMBO. Checked as a raw byte because android.bluetooth cannot be
        // loaded in a JVM test; the value is fixed by the Bluetooth HID profile.
        assertEquals(0xC0.toByte(), HostType.DEFAULT.subclass)
        assertEquals(HostType.TV_PC, HostType.DEFAULT)
    }

    @Test
    fun fireTvModeIsTheGamepadSubclass() {
        assertEquals(0x02.toByte(), HostType.FIRE_TV.subclass)
    }

    @Test
    fun theTwoModesDifferOrTheSettingIsPointless() {
        assertNotEquals(HostType.TV_PC.subclass, HostType.FIRE_TV.subclass)
    }

    @Test
    fun afreshInstallGetsTheDefault() {
        assertEquals(HostType.DEFAULT, HostType.fromPrefs(null))
    }

    @Test
    fun anUpgradeFromABuildWithoutThisSettingGetsTheDefault() {
        // Everything shipped before this existed advertised COMBO, so an absent preference has
        // to keep meaning exactly that. Anything else silently changes what existing users
        // broadcast, and their TV stops listing them.
        assertEquals(HostType.TV_PC, HostType.fromPrefs(null))
    }

    @Test
    fun anUnknownStoredValueFallsBackToTheDefault() {
        assertEquals(HostType.DEFAULT, HostType.fromPrefs("SOMETHING_ELSE"))
        assertEquals(HostType.DEFAULT, HostType.fromPrefs(""))
    }

    @Test
    fun everyModeSurvivesARoundTrip() {
        HostType.entries.forEach { mode ->
            assertEquals(mode, HostType.fromPrefs(mode.storedValue))
        }
    }

    @Test
    fun theStoredNamesAreStable() {
        // Renaming one silently resets that user to the default on next launch.
        assertEquals("TV_PC", HostType.TV_PC.storedValue)
        assertEquals("FIRE_TV", HostType.FIRE_TV.storedValue)
        assertEquals("host_type", HostType.PREF)
    }

    @Test
    fun onlyAnExplicitChoiceSelectsFireTv() {
        // No absent, empty or unrecognised preference may ever produce the experimental mode.
        listOf(null, "", "TV_PC", "nonsense", "fire_tv").forEach { stored ->
            assertNotEquals(
                "stored=$stored must not select Fire TV mode",
                HostType.FIRE_TV,
                HostType.fromPrefs(stored),
            )
        }
        assertEquals(HostType.FIRE_TV, HostType.fromPrefs("FIRE_TV"))
    }
}
