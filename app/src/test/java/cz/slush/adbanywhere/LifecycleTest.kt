/*
 * LifecycleTest - D22: the persisted lifecycle intent has three states and only
 * an explicit user action moves between them.
 */
package cz.slush.adbanywhere

import cz.slush.adbanywhere.data.Lifecycle
import org.junit.Assert.assertEquals
import org.junit.Test

class LifecycleTest {
    /**
     * A Start or Restart is not a Resume: the user's own pause survives it, because
     * reopening the VPN listener would undo the security choice that pause records.
     * A pause the idle timer made is different (D24): the user asked for the port
     * back, so the retry clears it.
     */
    @Test
    fun requestRunKeepsTheUsersPauseAndClearsTheTimers() {
        assertEquals(Lifecycle.Running, Lifecycle.Stopped.afterRequestRun(pausedByTimer = false))
        assertEquals(Lifecycle.Paused, Lifecycle.Paused.afterRequestRun(pausedByTimer = false))
        assertEquals(Lifecycle.Running, Lifecycle.Paused.afterRequestRun(pausedByTimer = true))
        assertEquals(Lifecycle.Running, Lifecycle.Running.afterRequestRun(pausedByTimer = false))
    }

    /** Only a running daemon can be paused; a stopped app has no relay to close. */
    @Test
    fun pauseNeedsARunningDaemon() {
        assertEquals(Lifecycle.Stopped, Lifecycle.Stopped.afterPause)
        assertEquals(Lifecycle.Paused, Lifecycle.Paused.afterPause)
        assertEquals(Lifecycle.Paused, Lifecycle.Running.afterPause)
    }

    /** Resume reopens the firewall; it must never start a stopped app by itself. */
    @Test
    fun resumeNeverStartsAStoppedApp() {
        assertEquals(Lifecycle.Stopped, Lifecycle.Stopped.afterResume)
        assertEquals(Lifecycle.Running, Lifecycle.Paused.afterResume)
        assertEquals(Lifecycle.Running, Lifecycle.Running.afterResume)
    }

    /** Stop is the full teardown: it clears a pause instead of remembering it. */
    @Test
    fun stopClearsEveryState() {
        assertEquals(Lifecycle.Stopped, Lifecycle.Stopped.afterStop)
        assertEquals(Lifecycle.Stopped, Lifecycle.Paused.afterStop)
        assertEquals(Lifecycle.Stopped, Lifecycle.Running.afterStop)
    }
}
