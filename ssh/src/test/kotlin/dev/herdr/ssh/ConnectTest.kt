package dev.herdr.ssh

import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [Ssh.CONNECT] run by a real shell, what its end is reported as, and logins to a real sshd. */
@RunWith(RobolectricTestRunner::class)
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

    // ---- An imported key, against a real sshd

    /** Runs [block] with an sshd of our own on localhost, which lets the keys in [authorized] in. */
    private fun sshd(authorized: File, block: suspend (Target, String) -> Unit) {
        // Not on every PATH, and it only starts by its full path.
        val dirs = checkNotNull(System.getenv("PATH")).split(':') + listOf("/usr/sbin", "/usr/local/sbin")
        val sshd = dirs.map { File(it, "sshd") }.firstOrNull { it.canExecute() }
        assumeTrue("no sshd here", sshd != null)
        val (hostPrivate, hostPublic) = Ssh.generateKey("host")
        val hostKey = folder.newFile("host_key").apply { writeBytes(hostPrivate) }
        Files.setPosixFilePermissions(hostKey.toPath(), PosixFilePermissions.fromString("rw-------"))
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val config = folder.newFile("sshd_config").apply {
            writeText(
                """
                ListenAddress 127.0.0.1:$port
                HostKey $hostKey
                AuthorizedKeysFile $authorized
                PidFile none
                StrictModes no
                PasswordAuthentication no
                KbdInteractiveAuthentication no
                """.trimIndent() + "\n",
            )
        }
        val log = folder.newFile("sshd.log")
        val process = ProcessBuilder(sshd!!.absolutePath, "-D", "-e", "-f", config.path).redirectErrorStream(true).redirectOutput(log).start()
        try {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) } }.isFailure) {
                check(process.isAlive && System.nanoTime() < until) { "sshd didn't start: ${log.readText()}" }
                Thread.sleep(50)
            }
            runBlocking { block(Target("127.0.0.1", port, System.getProperty("user.name")!!), hostPublic.split(' ')[1]) }
        } catch (e: Throwable) {
            throw AssertionError("${e.message}\nsshd said:\n${log.readText()}", e)
        } finally {
            process.destroy()
            process.waitFor(10, TimeUnit.SECONDS)
        }
    }

    /** What `command` prints over a login with [key]. */
    private suspend fun said(target: Target, key: PhoneKey, hostKey: String, command: String): String = withTimeout(20_000) {
        val out = ByteArrayOutputStream()
        val closed = CompletableDeferred<String?>()
        val duplex = Ssh.open(target, key, hostKey, command)
        duplex.onClose { closed.complete(it) }
        duplex.onData { out.write(it) }
        closed.await()
        duplex.close()
        out.toString("UTF-8")
    }

    @Test
    fun anImportedKeyLogsIn() {
        val authorized = folder.newFile("authorized_keys")
        Ssh.generateKey("sets JSch up")
        val files = mapOf(
            "ed25519" to KeyPair.genKeyPair(JSch(), KeyPair.ED25519),
            "rsa" to KeyPair.genKeyPair(JSch(), KeyPair.RSA, 2048),
            "ecdsa" to KeyPair.genKeyPair(JSch(), KeyPair.ECDSA, 256),
        )
        sshd(authorized) { target, hostKey ->
            val key = PhoneKey(File(folder.root, "ssh-key"), FakeVault()) { Ssh.generateKey("made here") }
            // The phone's own isn't installed there.
            assertFailsWith<Refused.Key> { said(target, key, hostKey, "echo in") }
            for ((name, pair) in files) for (passphrase in listOf(null, "correct horse")) {
                val file = ByteArrayOutputStream().also { pair.writeOpenSSHv1PrivateKey(it, passphrase?.toByteArray()) }.toString("UTF-8")
                // The host only has the public half the key came with.
                authorized.writeText(ByteArrayOutputStream().also { pair.writePublicKey(it, name) }.toString("UTF-8"))
                key.importKey(file, passphrase)
                assertEquals("in with $name\n", said(target, key, hostKey, "echo in with $name"))
            }
        }
    }
}
