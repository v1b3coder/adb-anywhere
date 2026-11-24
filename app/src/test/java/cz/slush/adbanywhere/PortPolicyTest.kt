/*
 * PortPolicyTest - the one validation the settings UI and the setup share for the
 * port a user still chooses. The daemon's loopback port is a constant, so the
 * rules that compared two configurable ports are gone.
 */
package cz.slush.adbanywhere

import cz.slush.adbanywhere.data.Endpoint
import cz.slush.adbanywhere.data.Prefs
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PortPolicyTest {
    @Test
    fun acceptsAnOrdinaryPort() {
        assertNull(Prefs.validateVpnPort(Prefs.DEFAULT_VPN_PORT))
        assertNull(Prefs.validateVpnPort(15038))
    }

    @Test
    fun rejectsThePlainSystemAdbPort() {
        assertNotNull(Prefs.validateVpnPort(Prefs.PLAIN_ADB_PORT))
    }

    @Test
    fun rejectsTheEphemeralRange() {
        assertNotNull(Prefs.validateVpnPort(Prefs.EPHEMERAL_PORT_START))
        assertNotNull(Prefs.validateVpnPort(Prefs.EPHEMERAL_PORT_START + 1))
    }

    @Test
    fun rejectsOutOfRangePorts() {
        assertNotNull(Prefs.validateVpnPort(0))
        assertNotNull(Prefs.validateVpnPort(80))
        assertNotNull(Prefs.validateVpnPort(65536))
    }

    /**
     * The loopback port is not a setting any more, so the page cannot break it:
     * being below the ephemeral range and off 5555 is enforced by the constant.
     * The same two rules do not have to be applied to it at runtime.
     */
    @Test
    fun theDaemonsPortIsLegalByConstruction() {
        assertTrue(Endpoint.LOOPBACK_PORT < Prefs.EPHEMERAL_PORT_START)
        assertTrue(Endpoint.LOOPBACK_PORT != Prefs.PLAIN_ADB_PORT)
        assertNull(Prefs.validateVpnPort(Endpoint.LOOPBACK_PORT))
    }
}
