package dev.herdr.mobile.session

import dev.herdr.mobile.agent
import dev.herdr.mobile.facts
import dev.herdr.mobile.snapshot
import herdr.core.AgentsApi
import herdr.core.Client
import herdr.core.FakeCore
import herdr.core.Machine as CoreMachine
import herdr.core.Reach
import herdr.core.connect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.encoding.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentOpsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val host = Host(id = "dev@alpha.test:22", user = "dev", host = "alpha.test")

    /** What ran: the machine, then herdr-agents' arguments. */
    private val ran = CopyOnWriteArrayList<List<String?>>()

    @AfterTest
    fun stop() = scope.cancel()

    /** alpha has no herdr-agents; beta, reached through it, does. */
    private suspend fun client(): Client = connect(
        FakeCore(scope, mutableMapOf("machine.exec" to { p ->
            val on = p["on"]?.jsonPrimitive?.contentOrNull
            val args = (p["argv"] as JsonArray).map { it.jsonPrimitive.content }.let { it.drop(it.indexOf("herdr-agents") + 1) }
            ran += listOf(on) + args
            val out = when (args[0]) {
                "api" -> """{"version":"0.1.0","commands":["question"]}"""
                "question" -> """{"id":"q1","questions":[{"question":"Ship it?","options":[{"label":"Yes"},{"label":"No"}]}]}"""
                else -> "[]"
            }
            buildJsonObject {
                put("code", if (on == null) 127 else 0)
                put("stdout", Base64.encode(out.encodeToByteArray()))
                put("stderr", "")
            }
        })).duplex,
    )

    private val session = MutableStateFlow(
        merge(
            listOf(host to snapshot(
                agent("t1", "working"), agent("beta/t1", "blocked", machine = "beta", facts = facts("s1", question = "q1")),
                machines = listOf(CoreMachine("alpha", local = true, state = Reach.Connected), CoreMachine("beta", local = false, state = Reach.Connected)),
            )),
            idle = false,
        ),
    )

    private fun test(block: suspend () -> Unit) = runBlocking { withTimeout(20_000) { block() } }

    @Test
    fun eachMachineIsAskedOnceAConnection() = test {
        val clients = MutableStateFlow(mapOf<String, Client?>(host.id to client()))
        val ops = AgentOps(session, clients, { clients.value[it] }, scope)
        val both = setOf(host.id to null, host.id to "beta")
        ops.apis.first { it.keys == both }
        assertNull(ops.apiFor(host.id, null))
        assertEquals(AgentsApi("0.1.0", setOf("question")), ops.apiFor(host.id, "beta"))
        assertTrue(ops.hasAnyAgentsApi())
        assertEquals(2, ran.size)

        // Gone, it's unknown; back, it's asked again.
        clients.value = mapOf(host.id to null)
        ops.apis.first { it.isEmpty() }
        assertFalse(ops.hasAnyAgentsApi())
        clients.value = mapOf(host.id to client())
        ops.apis.first { it.keys == both }
        assertEquals(4, ran.size)
    }

    @Test
    fun aQuestionIsAskedForOnItsOwnMachineByItsOwnAddress() = test {
        val c = client()
        val ops = AgentOps(session, MutableStateFlow(emptyMap()), { c.takeIf { _ -> it == host.id } }, scope)
        val target = askTargetOf(session.value.terminals.single { it.facts != null })!!
        assertEquals("${host.id} beta/t1", target.address)
        assertEquals(c to "beta/t1", ops.resolve(target.address))
        assertEquals("Ship it?", ops.questionPreview(target))
        // Its words don't change: once is enough.
        assertEquals("Ship it?", ops.questionPreview(target))
        assertEquals(listOf(listOf("beta", "question", "t1", "1", "s1", "q1", "get")), ran.toList())
        assertEquals("Not connected to gone.test", assertFailsWith<IllegalStateException> { ops.resolve("dev@gone.test:22 t1") }.message)
        assertNull(ops.questionPreview(target.copy(address = "dev@gone.test:22 t1")))
    }
}
