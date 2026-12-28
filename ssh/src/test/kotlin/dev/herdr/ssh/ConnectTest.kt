package dev.herdr.ssh

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [Ssh.CONNECT] run by a real shell, and what its end is reported as. */
class ConnectTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class Ran(val status: Int, val out: ByteArray, val err: String)

    private val bin by lazy { folder.newFolder("bin") }
    private val home by lazy { folder.newFolder("home") }

    /** A stand-in that says who it is, then echoes its input as it came. */
    private fun install(file: File) {
        file.parentFile!!.mkdirs()
        file.writeText("#!/bin/sh\nprintf '%s %s\\n' ${file.name} \"\$*\"\nexec $cat\n")
        file.setExecutable(true)
    }

    // By their paths: the PATH under test has neither.
    private val sh = which("sh")
    private val cat = which("cat")

    private fun which(name: String) = checkNotNull(System.getenv("PATH")).split(':').map { File(it, name) }.first { it.canExecute() }.path

    private fun connect(input: ByteArray = ByteArray(0)): Ran {
        File(bin, "sh").let { if (!it.exists()) it.writeText("#!$sh\nexec $sh \"\$@\"\n") ; it.setExecutable(true) }
        val process = ProcessBuilder(sh, "-c", Ssh.CONNECT)
            .apply { environment().clear(); environment()["PATH"] = bin.path; environment()["HOME"] = home.path }
            .start()
        runCatching { process.outputStream.use { it.write(input) } }
        val out = process.inputStream.readBytes()
        val err = process.errorStream.readBytes().decodeToString()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        return Ran(process.exitValue(), out, err)
    }

    @Test
    fun hcFirstThenHerdrCoreThenLocalBin() {
        install(File(home, ".local/bin/herdr-core"))
        assertEquals("herdr-core connect\n", connect().out.decodeToString())
        install(File(bin, "herdr-core"))
        assertEquals("herdr-core connect\n", connect().out.decodeToString())
        install(File(bin, "hc"))
        assertEquals("hc connect\n", connect().out.decodeToString())
    }

    @Test
    fun everyByteGoesThrough() {
        install(File(bin, "hc"))
        val bytes = ByteArray(256) { it.toByte() }
        assertContentEquals("hc connect\n".toByteArray() + bytes, connect(bytes).out)
    }

    @Test
    fun aHostWithoutItSaysSo() {
        val ran = connect()
        assertEquals(127, ran.status)
        assertEquals(0, ran.out.size)
        assertEquals("herdr-core is not installed here\n", ran.err)
        assertEquals(
            "herdr-core is not installed on this host, or not on the PATH its SSH logins get",
            exitReason(ran.status, ran.err.trim()),
        )
    }

    @Test
    fun endsReadAsWhatHappened() {
        assertNull(exitReason(0, "a warning"))
        assertNull(exitReason(-1, ""))
        assertEquals("exited 3", exitReason(3, ""))
        assertEquals("exited 1: no core running", exitReason(1, "starting\nno core running"))
        // A forced command="hc connect", from the account's own shell.
        assertEquals(
            "herdr-core is not installed on this host, or not on the PATH its SSH logins get (sh: 1: hc: not found)",
            exitReason(127, "sh: 1: hc: not found"),
        )
    }

    @Test
    fun stderrIsKeptUpToALimit() {
        val errors = Errors(limit = 8)
        errors.write("12345".toByteArray())
        errors.write("67890".toByteArray())
        errors.write('x'.code)
        assertEquals("12345678", errors.text())
    }
}
