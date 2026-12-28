package dev.herdr.mobile.session

import herdr.core.FakeCore
import herdr.core.Repo
import herdr.core.connect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals

class ActionsTest {
    /** What removing `top` did, in order; `dirty`: it has changes, `refuses`: git won't remove it. */
    private fun remove(top: String, dirty: Boolean = false, refuses: Boolean = false, force: Boolean = false): List<String> = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default.limitedParallelism(1))
        val did = mutableListOf<String>()
        val core = FakeCore(scope, mutableMapOf("machine.exec" to { p ->
            val argv = (p["argv"] as JsonArray).map { it.jsonPrimitive.content }
            val removes = "worktree" in argv && "remove" in argv
            if (removes) did += if ("--force" in argv) "git --force" else "git"
            val out = if ("status" in argv && dirty) " M file" else ""
            buildJsonObject {
                put("code", if (removes && refuses) 128 else 0)
                put("stdout", Base64.encode(out.encodeToByteArray()))
                put("stderr", Base64.encode((if (removes && refuses) "fatal: it is locked" else "").encodeToByteArray()))
            }
        }))
        val client = connect(core.duplex)
        try {
            removeWorktree(client, null, Repo(top, "/home/dev/repo", "repo", linked = true), force) { did += "close" }
        } catch (e: IllegalStateException) {
            did += "failed"
        } finally {
            client.close()
            scope.cancel()
        }
        did
    }

    @Test
    fun theSpaceClosesOnlyOnceGitRemovedTheCheckout() {
        val top = "/home/dev/.herdr/worktrees/repo/x"
        assertEquals(listOf("git", "close"), remove(top))
        assertEquals(listOf("git", "failed"), remove(top, refuses = true))
        // Changes since you were asked: git isn't even tried.
        assertEquals(listOf("failed"), remove(top, dirty = true))
        assertEquals(listOf("git --force", "close"), remove(top, dirty = true, force = true))
    }

    @Test
    fun onWindowsItClosesFirstOnceItCanBeRemoved() {
        val top = "C:/Users/dev/.herdr/worktrees/repo/x"
        assertEquals(listOf("close", "git"), remove(top))
        assertEquals(listOf("failed"), remove(top, dirty = true))
    }
}
