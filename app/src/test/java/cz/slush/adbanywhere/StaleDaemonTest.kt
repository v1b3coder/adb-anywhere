package cz.slush.adbanywhere

import cz.slush.adbanywhere.adb.StaleDaemon
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StaleDaemonTest {
    @Test
    fun killScriptFindsOursWithoutMatchingItself() {
        val script = StaleDaemon.killFunction()
        assertTrue(script.contains("/proc/[0-9]*"))
        assertTrue(script.contains("kill -9"))
        // "-listen" matches both --listen and --tls-listen; the literal is split
        // so the shell that runs the scan never matches itself.
        assertTrue(script.contains("l=-lis"))
        assertTrue(script.contains("t=ten"))
        assertFalse(script.contains("-listen"))
    }

    @Test
    fun restartStartsOnlyAfterTheKillSucceeds() {
        val script = StaleDaemon.restartScript("setsid '/data/local/tmp/adb-anywhere/adbd' --listen 'tcp:127.0.0.1:15037' &")
        assertTrue(script.contains("kill_stale_adbd || exit 1"))
        assertTrue(script.indexOf("kill_stale_adbd || exit 1") < script.indexOf("setsid"))
    }

    @Test
    fun restartScriptWritesAndRemovesItsMarker() {
        val script = StaleDaemon.restartScript("setsid '/data/local/tmp/adb-anywhere/adbd' --listen 'tcp:127.0.0.1:15037' &")
        assertTrue(script.contains("echo ${'$'}m > \"${'$'}{0%.sh}.pid\""))
        assertTrue(script.contains("rm -f \"${'$'}0\" \"${'$'}{0%.sh}.pid\""))
    }

    @Test
    fun bothListenerSpellingsIdentifyOurDaemon() {
        assertTrue(StaleDaemon.isOurs("--tls-listen tcp:127.0.0.1:15037 --keys k"))
        assertTrue(StaleDaemon.isOurs("--listen tcp:100.64.0.1:15038"))
        assertFalse(StaleDaemon.isOurs("--root_seclabel=u:r:su:s0"))
    }

    @Test
    fun stopScriptDoesNotContainTheStartCommand() {
        assertFalse(StaleDaemon.stopScript().contains("--listen"))
    }

    /**
     * D15: the fork no longer accepts `--listen`, so a live process that still has it
     * was started by the direct-mode build. The binary on disk can already be this
     * build's (a deploy that wrote it and then failed before the kill), which is why
     * the process arguments, not the file hash, decide the migration.
     */
    @Test
    fun aDaemonStartedWithAPlainListenerIsAMigration() {
        val oldDaemon = " 1234 adbd adbd --tls-listen tcp:127.0.0.1:15037 " +
            "--listen tcp:100.64.0.1:5556 --keys /data/local/tmp/adb-anywhere/adb_keys"
        assertTrue(StaleDaemon.runsPlainListener(oldDaemon))
        assertTrue(
            StaleDaemon.runsPlainListener(
                " 1234 adbd adbd --tls-listen tcp:127.0.0.1:15037 --listen=tcp:100.64.0.1:5556",
            ),
        )
    }

    @Test
    fun aCurrentDaemonAndOtherProcessesAreNotAMigration() {
        // The listener this build passes: TLS only.
        assertFalse(
            StaleDaemon.runsPlainListener(
                " 1234 adbd adbd --tls-listen tcp:127.0.0.1:15037 --tls-key k --keys k",
            ),
        )
        // The system adbd, the restart script's own shell, and an unrelated process
        // that merely mentions the argument in a line all have another name or no
        // daemon arguments.
        assertFalse(StaleDaemon.runsPlainListener(" 10816 adbd adbd --root_seclabel=u:r:su:s0"))
        assertFalse(
            StaleDaemon.runsPlainListener(
                " 11934 sh sh -c cd /data/local/tmp/adb-anywhere && setsid ./adbd --listen tcp:127.0.0.1:5556",
            ),
        )
        assertFalse(StaleDaemon.runsPlainListener(""))
        assertFalse(StaleDaemon.runsPlainListener("PID NAME ARGS"))
    }
}
