/*
 * The idle timeout is a duration the user stores, so its formatting and range are
 * part of the settings contract. D24 also fixes its default: a fresh install
 * closes the VPN port after an hour of quiet, an install that already completed
 * setup keeps what it ran with.
 */
package cz.slush.adbanywhere

import cz.slush.adbanywhere.data.AutoPause
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoPauseTest {
    @Test
    fun labelsMinutesAndHours() {
        assertEquals("1 min", AutoPause.label(1))
        assertEquals("10 min", AutoPause.label(10))
        assertEquals("59 min", AutoPause.label(59))
        assertEquals("1 h", AutoPause.label(60))
        assertEquals("1 h 30 min", AutoPause.label(90))
        assertEquals("12 h", AutoPause.label(AutoPause.MAX_MINUTES))
    }

    @Test
    fun clampsToTheSupportedRange() {
        assertEquals(AutoPause.MIN_MS, AutoPause.clamp(0))
        assertEquals(AutoPause.MIN_MS, AutoPause.clamp(-5_000))
        assertEquals(AutoPause.MAX_MS, AutoPause.clamp(Long.MAX_VALUE))
        assertEquals(AutoPause.DEFAULT_MS, AutoPause.clamp(AutoPause.DEFAULT_MS))
    }

    /** Every preset is a valid value and round-trips through the minutes it stores. */
    @Test
    fun presetsRoundTripThroughMinutes() {
        for (minutes in AutoPause.PRESETS_MINUTES) {
            val ms = AutoPause.millisOf(minutes)
            assertTrue("preset $minutes is a whole number of minutes", ms % 60_000L == 0L)
            assertEquals(minutes, AutoPause.minutesOf(ms))
            assertEquals(AutoPause.label(minutes), AutoPause.label(ms))
        }
    }

    @Test
    fun theIdleTimeoutDefaultsToOneHour() {
        assertEquals(60, AutoPause.DEFAULT_MINUTES)
        assertEquals(60 * 60_000L, AutoPause.DEFAULT_MS)
        assertEquals("1 h", AutoPause.label(AutoPause.DEFAULT_MS))
        // The one-tap choices already contain the default.
        assertTrue(AutoPause.DEFAULT_MINUTES in AutoPause.PRESETS_MINUTES)
    }

    /**
     * The pref is absent until the first toggle, so the default comes from
     * `setupComplete`: a fresh install pauses itself, and a phone that completed
     * setup before this default existed keeps the off value it ran with.
     */
    @Test
    fun theDefaultFollowsAFreshInstall() {
        assertTrue(AutoPause.defaultEnabled(setupComplete = false))
        assertFalse(AutoPause.defaultEnabled(setupComplete = true))
    }
}
