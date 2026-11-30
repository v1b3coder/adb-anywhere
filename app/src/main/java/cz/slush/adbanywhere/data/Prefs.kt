/*
 * Prefs - device-protected storage for the control plane. The service can run
 * before the user unlocks the phone, so everything it needs lives here.
 */
package cz.slush.adbanywhere.data

import android.content.Context
import android.content.SharedPreferences

/**
 * The persisted lifecycle intent. It is the user's last explicit choice, not the
 * observed state: `Running` and `Paused` both keep the daemon up, `Paused` also
 * keeps the relay closed. Only an explicit start, restart, pairing, pause,
 * resume or stop changes it (D22).
 */
enum class Lifecycle {
    Stopped,
    Paused,
    Running,
    ;

    /**
     * An explicit Start, Restart or re-check. A pause the idle timer made is cleared:
     * the user asked for the port back. The user's own Pause survives, so a retry
     * cannot undo a decision that was deliberate (D22, D24).
     */
    fun afterRequestRun(pausedByTimer: Boolean): Lifecycle =
        if (this == Paused && !pausedByTimer) Paused else Running

    /** An explicit Pause. Only a running daemon can be paused. */
    val afterPause: Lifecycle get() = if (this == Running) Paused else this

    /** An explicit Resume, or a firewall mode change; a stop is not revived. */
    val afterResume: Lifecycle get() = if (this == Stopped) Stopped else Running

    /** An explicit Stop wins over everything and clears the pause. */
    val afterStop: Lifecycle get() = Stopped
}

class Prefs(context: Context) {
    private val prefs: SharedPreferences =
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences("adb-anywhere", Context.MODE_PRIVATE)

    init {
        seedAutoPauseDefault()
    }

    var vpnPort: Int
        get() = prefs.getInt("vpn_port", DEFAULT_VPN_PORT)
        set(value) = prefs.edit().putInt("vpn_port", value).apply()

    var setupComplete: Boolean
        get() = prefs.getBoolean("setup_complete", false)
        set(value) = prefs.edit().putBoolean("setup_complete", value).apply()

    /**
     * The last explicit lifecycle choice: started, paused or stopped. A fresh
     * install waits for Start; an install that already completed setup keeps its
     * choice across an update, so a deploy does not leave an unsupervised daemon
     * behind. Nothing else changes it: not opening the app, not a reboot, not a
     * settings change and not a sticky restart. The write is synchronous: a stop
     * that is followed by a hard process kill must not be lost in an apply().
     *
     * `user_wants_running` is the pre-pause key; it is read, never written again.
     */
    var lifecycle: Lifecycle
        get() {
            val stored = prefs.getString(LIFECYCLE, null)
                ?.let { name -> Lifecycle.entries.firstOrNull { it.name == name } }
            if (stored != null) return stored
            return if (prefs.getBoolean(USER_WANTS_RUNNING, setupComplete)) {
                Lifecycle.Running
            } else {
                Lifecycle.Stopped
            }
        }
        set(value) = writeLifecycle(value)

    /** The daemon is this process's responsibility: started or paused. */
    val userWantsRunning: Boolean get() = lifecycle != Lifecycle.Stopped

    /** The relay must stay closed; only the daemon's loopback channel is up. */
    val firewallPaused: Boolean get() = lifecycle == Lifecycle.Paused

    /**
     * True when the idle timer closed the relay, not the user's own Pause (D24).
     * Only that pause is cleared by a re-check: the user's deliberate one is not.
     */
    val pausedByTimer: Boolean
        get() = lifecycle == Lifecycle.Paused && prefs.getBoolean(PAUSED_BY_TIMER, false)

    /** An explicit Start, Restart or re-check (D22, D24). */
    fun requestRun() {
        val next = lifecycle.afterRequestRun(pausedByTimer)
        writeLifecycle(next, byTimer = next == Lifecycle.Paused && pausedByTimer)
    }

    /** An explicit Pause of a daemon that runs; a stop is not a pause. */
    fun pauseLifecycle(byTimer: Boolean = false) {
        // A repeated pause keeps the reason the current pause already has: the pause
        // itself did not change, so neither did who asked for it.
        val reason = if (lifecycle == Lifecycle.Paused) pausedByTimer else byTimer
        writeLifecycle(lifecycle.afterPause, byTimer = reason)
    }

    /** An explicit Resume, or a firewall mode change: clears the pause. */
    fun resumeLifecycle() = writeLifecycle(lifecycle.afterResume)

    /** An explicit Stop wins over everything and clears the pause. */
    fun stopLifecycle() = writeLifecycle(lifecycle.afterStop)

    /**
     * The one writer of the lifecycle intent and of who paused it. The reason only
     * exists while the state is [Lifecycle.Paused], so no stale reason can outlive
     * the pause it described, and a resume, a stop or a start clears it (D22, D24).
     */
    private fun writeLifecycle(value: Lifecycle, byTimer: Boolean = false) {
        prefs.edit()
            .putString(LIFECYCLE, value.name)
            .putBoolean(PAUSED_BY_TIMER, value == Lifecycle.Paused && byTimer)
            .commit()
    }

    var paired: Boolean
        get() = prefs.getBoolean("paired", false)
        set(value) = prefs.edit().putBoolean("paired", value).apply()

    var lastVpnIp: String
        get() = prefs.getString("last_vpn_ip", "") ?: ""
        set(value) = prefs.edit().putString("last_vpn_ip", value).apply()

    var lastTlsPort: Int
        get() = prefs.getInt("last_tls_port", 0)
        set(value) = prefs.edit().putInt("last_tls_port", value).apply()

    var developerKeysJson: String
        get() = prefs.getString("developer_keys", "[]") ?: "[]"
        set(value) = prefs.edit().putString("developer_keys", value).apply()

    var lastError: String
        get() = prefs.getString("last_error", "") ?: ""
        set(value) = prefs.edit().putString("last_error", value).apply()

    /** Records the app's own event log. Off by default. */
    var diagnosticLog: Boolean
        get() = prefs.getBoolean("diagnostic_log", false)
        set(value) = prefs.edit().putBoolean("diagnostic_log", value).apply()

    /**
     * D25: hold the display awake while the app is on screen. Off by default; it
     * only sets a window flag, so it ends when the window is no longer visible and
     * it never overrides a manual lock.
     */
    var keepScreenOn: Boolean
        get() = prefs.getBoolean("keep_screen_on", false)
        set(value) = prefs.edit().putBoolean("keep_screen_on", value).apply()

    /**
     * True once this build deployed the TLS daemon. A plain-ADB listener on the
     * loopback port is then never treated as a pre-TLS daemon to migrate.
     */
    var tlsDaemonDeployed: Boolean
        get() = prefs.getBoolean("tls_daemon_deployed", false)
        set(value) {
            prefs.edit().putBoolean("tls_daemon_deployed", value).commit()
        }

    /**
     * When the app last posted the pairing notification, or 0. Its reply action
     * is a mutable PendingIntent (RemoteInput needs one), so any app with
     * notification access can fire it; a reply is accepted only while a
     * notification the app posted is current (D9).
     */
    var pairingArmedAt: Long
        get() = prefs.getLong("pairing_armed_at", 0L)
        set(value) {
            prefs.edit().putLong("pairing_armed_at", value).commit()
        }

    /** D6: the last failure needs the user; a process restart does not retry it. */
    var failureNeedsUser: Boolean
        get() = prefs.getBoolean("failure_needs_user", false)
        set(value) = prefs.edit().putBoolean("failure_needs_user", value).apply()

    var remoteDir: String
        get() = prefs.getString("remote_dir", "/data/local/tmp/adb-anywhere") ?: "/data/local/tmp/adb-anywhere"
        set(value) = prefs.edit().putString("remote_dir", value.trim()).apply()

    /**
     * D5: the opt-in Start/Stop ownership of the system adbd. Off is the default:
     * the app never writes ADB_ENABLED, so Android keeps the paired key and the
     * USB recovery path. On turns ADB off on Stop and back on on Start.
     */
    var turnSystemAdbOffOnStop: Boolean
        get() = prefs.getBoolean("turn_system_adb_off_on_stop", false)
        set(value) = prefs.edit().putBoolean("turn_system_adb_off_on_stop", value).apply()

    /** Debug-only VPN address override for the emulator e2e. */
    var debugVpnIp: String
        get() = prefs.getString("debug_vpn_ip", "") ?: ""
        set(value) = prefs.edit().putString("debug_vpn_ip", value).apply()

    var firewallIpAllowlistEnabled: Boolean
        get() = prefs.getBoolean("firewall_ip_allowlist_enabled", false)
        set(value) = prefs.edit().putBoolean("firewall_ip_allowlist_enabled", value).apply()

    var firewallIpAllowlistJson: String
        get() = prefs.getString("firewall_ip_allowlist", "[]") ?: "[]"
        set(value) = prefs.edit().putString("firewall_ip_allowlist", value).apply()

    var firewallIpLastUsedJson: String
        get() = prefs.getString("firewall_ip_last_used", "{}") ?: "{}"
        set(value) = prefs.edit().putString("firewall_ip_last_used", value).apply()

    var firewallAppAllowlistEnabled: Boolean
        get() = prefs.getBoolean("firewall_app_allowlist_enabled", false)
        set(value) = prefs.edit().putBoolean("firewall_app_allowlist_enabled", value).apply()

    var firewallAppAllowlistJson: String
        get() = prefs.getString("firewall_app_allowlist", "[]") ?: "[]"
        set(value) = prefs.edit().putString("firewall_app_allowlist", value).apply()

    var firewallAppLastUsedJson: String
        get() = prefs.getString("firewall_app_last_used", "{}") ?: "{}"
        set(value) = prefs.edit().putString("firewall_app_last_used", value).apply()

    var firewallAppGraceMs: Long
        get() = prefs.getLong("firewall_app_grace_ms", 15_000L)
        set(value) = prefs.edit().putLong("firewall_app_grace_ms", value).apply()

    var firewallCallPolicyEnabled: Boolean
        get() = prefs.getBoolean("firewall_call_policy_enabled", false)
        set(value) = prefs.edit().putBoolean("firewall_call_policy_enabled", value).apply()

    var firewallCallRulesJson: String
        get() = prefs.getString("firewall_call_rules", "[]") ?: "[]"
        set(value) = prefs.edit().putString("firewall_call_rules", value).apply()

    var firewallPromptTimeoutMs: Long
        get() = prefs.getLong("firewall_prompt_timeout_ms", 30_000L)
        set(value) = prefs.edit().putLong("firewall_prompt_timeout_ms", value).apply()

    var firewallRedactAudit: Boolean
        get() = prefs.getBoolean("firewall_redact_audit", false)
        set(value) = prefs.edit().putBoolean("firewall_redact_audit", value).apply()

    /**
     * D24: close the relay after this long without an adb command. A fresh install
     * starts with the timer on at [AutoPause.DEFAULT_MINUTES], because a phone that
     * nobody is using should not keep the VPN port open; an install that completed
     * setup before this default existed keeps the old default, off. The seed below
     * is one-shot: `setupComplete` at first read is what tells the two apart.
     */
    var autoPauseEnabled: Boolean
        get() = prefs.getBoolean("auto_pause_enabled", true)
        set(value) = prefs.edit().putBoolean("auto_pause_enabled", value).apply()

    var autoPauseTimeoutMs: Long
        get() = prefs.getLong("auto_pause_timeout_ms", AutoPause.DEFAULT_MS)
        set(value) = prefs.edit().putLong("auto_pause_timeout_ms", AutoPause.clamp(value)).apply()

    /**
     * The loopback port an install chose before it became a constant, or 0. It is
     * read only as a probe address: the daemon still listening there is the one
     * shell that can replace it with the fixed-port build, and it is cleared once
     * the daemon runs on [Endpoint.LOOPBACK_PORT]. Nothing writes a non-zero value.
     */
    var legacyLoopbackPort: Int
        get() = prefs.getInt(LEGACY_LOOPBACK_PORT, 0)
        set(value) {
            prefs.edit().apply {
                if (value == 0) remove(LEGACY_LOOPBACK_PORT) else putInt(LEGACY_LOOPBACK_PORT, value)
            }.apply()
        }

    /**
     * Writes the idle-pause default once, for the install that has never chosen.
     * The pref is absent only until the first toggle or this seed, so an install
     * that completed setup before the default changed keeps the timer off, and a
     * later opt-out is never overwritten. Idempotent: safe to call on every start.
     */
    fun seedAutoPauseDefault() {
        if (prefs.contains(AUTO_PAUSE_ENABLED)) return
        prefs.edit().putBoolean(AUTO_PAUSE_ENABLED, AutoPause.defaultEnabled(setupComplete)).apply()
    }

    companion object {
        private const val LIFECYCLE = "lifecycle"
        private const val PAUSED_BY_TIMER = "paused_by_timer"
        private const val USER_WANTS_RUNNING = "user_wants_running"
        private const val AUTO_PAUSE_ENABLED = "auto_pause_enabled"
        private const val LEGACY_LOOPBACK_PORT = "loopback_port"

        /**
         * The VPN listener's default: one above the standard adb port, so it is
         * as easy to remember as 5555 and still never the system adbd's own.
         */
        const val DEFAULT_VPN_PORT = 5556

        /** The legacy plain `adb tcpip` listener that the system adbd binds. */
        const val PLAIN_ADB_PORT = 5555

        /**
         * Android's wireless-debugging TLS server binds port 0, so the kernel
         * picks from the ephemeral range.  A custom loopback or VPN port at or
         * above this value can collide with it; the defaults and the UI keep both
         * below it.
         */
        const val EPHEMERAL_PORT_START = 32768

        /**
         * The one policy for the only port a user still chooses. The daemon's port is
         * [Endpoint.LOOPBACK_PORT], outside the ephemeral range and off 5555 by
         * construction, so there is nothing to validate there. The plain 5555 is
         * refused for the VPN port for the same reason: the system adbd can hold it,
         * so the relay would fail to bind while the 5555 probe reported the system
         * listener as ours.
         */
        fun validateVpnPort(vpn: Int): String? {
            if (vpn !in 1024..65535) return "The VPN port must be between 1024 and 65535."
            if (vpn == PLAIN_ADB_PORT) {
                return "Port $PLAIN_ADB_PORT belongs to the system adb's plain listener. " +
                    "Use another port so the app can never reach the system adb by mistake."
            }
            if (vpn >= EPHEMERAL_PORT_START) {
                return "Use a port below $EPHEMERAL_PORT_START (for example " +
                    "${Endpoint.LOOPBACK_PORT}/$DEFAULT_VPN_PORT): Android's wireless " +
                    "debugging picks its port from the ephemeral range, so a higher port " +
                    "can collide with it."
            }
            return null
        }
    }
}
