package dev.herdr.mobile.session

import dev.herdr.ssh.Ssh
import java.nio.file.Files
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class StoreTest {
    private val key = "ssh-ed25519 AAAAC3Nza zagal@phone"

    /** What sshd reads from `command="…"` (auth-options.c `opt_dequote`): `\"` is a quote, all else is as it is. */
    private fun commandOf(line: String): Pair<String, String> {
        val start = line.indexOf("command=\"") + 9
        val command = StringBuilder()
        var i = start
        while (line[i] != '"') {
            if (line[i] == '\\' && line[i + 1] == '"') i++
            command.append(line[i++])
        }
        return command.toString() to line.substring(i + 1)
    }

    @Test
    fun sshdRunsWhatALoginAsksFor() {
        val (command, rest) = commandOf(authorizedLine(key))
        assertEquals(Ssh.CONNECT, command)
        assertEquals(" $key", rest)
        assertFalse('\n' in authorizedLine(key))
    }

    @Test
    fun theInstallCommandWritesThatLine() {
        val home = Files.createTempDirectory("zagal")
        try {
            val run = ProcessBuilder("sh", "-c", installCommand(key)).apply { environment()["HOME"] = "$home" }.inheritIO().start()
            assertEquals(0, run.waitFor())
            assertEquals(authorizedLine(key) + "\n", home.resolve(".ssh/authorized_keys").readText())
        } finally {
            home.toFile().deleteRecursively()
        }
    }

    @Test
    fun whatALeakCouldUseIsOptIn() {
        val p = Prefs()
        assertFalse(p.clipboardWrite)
        assertFalse(p.alertPreviewOnLockScreen)
        assertEquals(BY_PRIORITY, p.agentSort)
    }
}
