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
import kotlinx.serialization.json.Json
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

    /** A core whose machines' herdr-agents say what `said` does (null: there's none), with these terminals. */
    private suspend fun client(terminals: String = "[]", said: (on: String?, args: List<String>) -> String?): Client = connect(
        FakeCore(scope, mutableMapOf(
            "machine.exec" to { p ->
                val on = p["on"]?.jsonPrimitive?.contentOrNull
                val argv = (p["argv"] as JsonArray).map { it.jsonPrimitive.content }
                val args = if ("herdr-agents" in argv) argv.drop(argv.indexOf("herdr-agents") + 1) else argv
                if (args[0] != "api") ran += listOf(on) + args
                val out = said(on, args)
                buildJsonObject {
                    put("code", if (out == null) 127 else 0)
                    put("stdout", Base64.encode(out.orEmpty().encodeToByteArray()))
                    put("stderr", "")
                }
            },
            "terminal.list" to { _ -> Json.parseToJsonElement("""{"terminals":$terminals}""") },
            "terminal.run" to { p ->
                ran += listOf(p["on"]?.jsonPrimitive?.contentOrNull) + (p["argv"] as JsonArray).map { it.jsonPrimitive.content }
                buildJsonObject { put("address", (p["on"]?.jsonPrimitive?.contentOrNull?.let { "$it/" } ?: "") + "t9") }
            },
            "machine.list" to { _ ->
                Json.parseToJsonElement(
                    """{"machines":[{"name":"beta","state":"connected"},{"name":"gone","state":"unreachable"},{"name":"box","state":"connected","temporary":true}]}""",
                )
            },
        )).duplex,
    )

    private val full = """{"version":"0.2.0","commands":["limits","control","control-start","control-result","stop-tree","pending","discard","resume"]}"""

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

    @Test
    fun onlyMachinesWithTheCommandAreAsked() = test {
        val clients = mapOf<String, Client?>(host.id to client { on, _ -> full.takeIf { on == "beta" } })
        val ops = AgentOps(session, MutableStateFlow(clients), clients::get, scope)
        assertEquals(emptyList(), ops.limitsTargets.first())
        ops.apis.first { it.size == 2 }
        assertEquals(listOf(MachineTarget(host.id, "beta", "beta")), ops.limitsMachines())
        assertEquals(ops.limitsMachines(), ops.limitsTargets.first())
        assertEquals(listOf(host.id), ops.resumeHosts())
        assertTrue(ops.supports(host.id, "beta", "stop-tree"))
        assertFalse(ops.supports(host.id, "beta", "question"))
        // A plain herdr-core.
        assertFalse(ops.supports(host.id, null, "limits"))
        // Its machine away, there's nobody to ask.
        session.value = session.value.copy(machines = session.value.machines.map { if (it.name == "beta") it.copy(state = MachineState.Lost) else it })
        assertEquals(emptyList(), ops.limitsMachines())
        assertEquals(emptyList(), ops.resumeHosts())
    }

    @Test
    fun controlsRunOnTheAgentsOwnMachine() = test {
        val c = client { on, args ->
            when (args[0]) {
                "control-start" -> """{"job":"t7","token":"k"}"""
                "control-result" -> """{"done":true,"ok":true,"message":"Moved."}"""
                "pending" -> """[{"id":"m1","to":"parent (s0)","state":"Queued","text":"hi"}]"""
                "hc" -> """{"machines":[{"name":"$on-peer","state":"connected"}]}"""
                else -> "ok"
            }
        }
        val ops = AgentOps(session, MutableStateFlow(emptyMap()), { c.takeIf { _ -> it == host.id } }, scope)
        val there = "${host.id} beta/t1"
        val job = ops.controlStart(there, "1", "s1", 4, listOf("move-to-machine", "gamma", "/code/a b"))
        assertEquals("Moved.", ops.controlResult(host.id, "beta", job.job, job.token).message)
        assertEquals("ok", ops.reloadSettings(there, "1", "s1", 4))
        assertEquals("ok", ops.stopTree("${host.id} t1", "2", "s2"))
        assertEquals("hi", ops.pendingMessages(there).single().text)
        ops.discardMessage(there, "m1")
        // By the names the agent's own machine has for the others.
        assertEquals(listOf("beta-peer"), ops.moveTargets(there))
        assertEquals(listOf("beta"), ops.moveTargets("${host.id} t1"))
        assertEquals(
            listOf(
                listOf("beta", "control-start", "t1", "1", "s1", "4", "move-to-machine", "gamma", "/code/a b"),
                listOf("beta", "control-result", "t7", "k"),
                listOf("beta", "control", "t1", "1", "s1", "4", "reload-settings"),
                listOf(null, "stop-tree", "t1", "2", "s2"),
                listOf("beta", "pending", "t1", "--json"),
                listOf("beta", "discard", "t1", "m1"),
                listOf("beta", "hc", "machine", "ls", "--json"),
            ),
            ran.toList(),
        )
        assertFailsWith<NotConnectedException> { ops.controlResult("dev@gone.test:22", null, "t7", "k") }
    }

    private fun id(n: Int) = "00000000-0000-0000-0000-00000000000$n"

    private fun ended(address: String, session: Int, at: Long) =
        """{"address":"$address","state":"exited","name":"n$session","cwd":"/code","finished_ms":$at,"labels":{"agents.harness":"codex","agents.session":"${id(session)}"}}"""

    @Test
    fun endedMainsOfEveryHostButNotWhatRunsSomewhere() = test {
        val other = Host(id = "dev@gamma.test:22", user = "dev", host = "gamma.test")
        val down = Host(id = "dev@delta.test:22", user = "dev", host = "delta.test")
        session.value = merge(
            listOf(
                host to snapshot(
                    machines = listOf(CoreMachine("alpha", local = true, state = Reach.Connected), CoreMachine("beta", local = false, state = Reach.Connected, id = "beta-id")),
                ),
                // 2 was moved here.
                other to snapshot(agent("t1", "idle", facts = facts(id(2))), core = "gamma"),
                down to snapshot(core = "delta"),
            ),
            idle = false,
        )
        val clients = mapOf<String, Client?>(
            // alpha itself has no herdr-agents: what ended there can't be resumed.
            host.id to client("[${ended("beta/t1", 1, 10)},${ended("beta/t2", 2, 90)},${ended("t3", 3, 80)}]") { on, _ -> full.takeIf { on == "beta" } },
            other.id to client("[${ended("t4", 4, 30)},${ended("t5", 1, 20)}]") { _, _ -> full },
            down.id to client("nonsense") { _, _ -> full },
        )
        val ops = AgentOps(session, MutableStateFlow(clients), clients::get, scope)
        ops.apis.first { it.size == 4 }
        val problems = mutableListOf<String>()
        val mains = ops.listEndedMains { problems += it }
        // The last to end first; 1 ended twice.
        assertEquals(listOf("${other.id} t4" to "gamma", "${other.id} t5" to "gamma"), mains.map { it.address to it.machine })
        assertEquals(listOf(id(4), id(1)), mains.map { it.main.session })
        assertTrue(problems.single().startsWith("delta: "), "$problems")

        assertEquals("${host.id} beta/t9", ops.resumeMain(host.id, "beta/t1", "/code"))
        assertEquals(listOf("beta", "env", "-u", "HERDR_AGENTS_ACTIVE", "herdr-agents", "resume", "t1"), ran.last())
    }
}
