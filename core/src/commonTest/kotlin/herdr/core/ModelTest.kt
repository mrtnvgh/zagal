package herdr.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ModelTest {
    private fun json(name: String) = compact.parseToJsonElement(fixture(name).decodeToString()).jsonObject

    @Test
    fun attentionFollowsHerdr() {
        assertEquals(Attention.Blocked, attentionOf(AgentState.Error, true))
        assertEquals(Attention.Blocked, attentionOf(AgentState.Blocked, true))
        assertEquals(Attention.Working, attentionOf(AgentState.Working, false))
        assertEquals(Attention.Done, attentionOf(AgentState.Idle, false))
        assertEquals(Attention.Idle, attentionOf(AgentState.Done, true))
        assertNull(attentionOf(null, false))
        assertEquals(Attention.Done, rollup(listOf(Attention.Idle, Attention.Working, null, Attention.Done)))
        assertNull(rollup(listOf(null)))
    }

    // agents mod `label`: a named tab, else a title that tells something.
    @Test
    fun rowsSayWhatTheDesktopSays() {
        val claude = programNamed("claude-code")!!
        assertEquals("review", detailOf("✳ Fix the parser", "review", claude))
        assertEquals("Fix the parser", detailOf("✳ Fix the parser", "2", claude))
        assertEquals("Fix the parser", detailOf("Fix the parser", claude.name, claude))
        assertNull(detailOf("~/P/app", null, claude))
        assertNull(detailOf("dev@alpha: ~", null, claude))
        assertNull(detailOf("Claude Code", null, claude))
        assertNull(detailOf("", "1", claude))
    }

    @Test
    fun machinesSayWhyTheyAreDown() {
        assertNull(Machine("beta", false, Reach.Connected).reason)
        assertEquals("beta needs login; run hc machine login beta", Machine("beta", false, Reach.NeedsLogin).reason)
        assertEquals("no route to host", Machine("beta", false, Reach.Unreachable, why = "no route to host").reason)
    }

    @Test
    fun wordsANewerCoreUsesAreKeptAsOther() {
        assertEquals(AgentState.Blocked, AgentState.of("blocked"))
        assertEquals(AgentState.Other, AgentState.of("compacting"))
        assertEquals(AgentState.Other, AgentState.of(""))
        assertEquals(Attention.Done, attentionOf(AgentState.Other, false))
        assertEquals(Reach.NeedsLogin, Reach.of("needs_login"))
        assertEquals(Reach.Other, Reach.of("asleep"))
    }

    // model.rs: finishes_you_did_not_watch_are_done_until_seen
    @Test
    fun aFinishYouDidNotWatchIsDoneUntilSeen() {
        var a = nextAgent(null, AgentState.Idle, false, 1)
        assertEquals(Attention.Idle, attentionOf(a.state, a.seen), "idle when first met")
        a = nextAgent(a, AgentState.Working, false, 2)
        a = nextAgent(a, AgentState.Idle, false, 3)
        assertEquals(Attention.Done, attentionOf(a.state, a.seen))
        assertSame(a, nextAgent(a, AgentState.Idle, false, 4), "same word: no change")
        a = nextAgent(nextAgent(a, AgentState.Working, true, 5), AgentState.Done, true, 6)
        assertEquals(Attention.Idle, attentionOf(a.state, a.seen), "watched while it finished")
    }

    @Test
    fun foldersNameLikeTheDesktop() {
        assertEquals("herdr-app", folderName("/home/dev/Projects/herdr-app/"))
        assertEquals("~", folderName(""))
        assertEquals("/", folderName("/"))
    }

    @Test
    fun theSessionPlacesTerminalsInSpacesAndTabsFromTheLayoutDocuments() = runTest {
        val snapshot = json("snapshot.json")
        val docs = json("docs.json")
        val core = FakeCore(this, mutableMapOf(
            "events.subscribe" to { _ -> JsonObject(snapshot + ("channel" to JsonPrimitive(1))) },
            "machine.list" to { _ -> docs["machines"]!! },
            "doc.get" to { p -> if (p.string("on") == "beta") docs["beta"]!! else docs["local"]!! },
        ))
        // Not backgroundScope: advanceUntilIdle() doesn't wait for its work.
        val session = Session(CoroutineScope(StandardTestDispatcher(testScheduler)))
        session.use(connect(core.duplex, dispatcher = StandardTestDispatcher(testScheduler)))
        advanceUntilIdle()
        var s = session.snapshot.value
        assertEquals(Connection.Connected, s.connection)
        assertEquals(
            listOf(Triple("fake", true, Reach.Connected), Triple("beta", false, Reach.Connected)),
            s.machines.map { Triple(it.name, it.local, it.state) },
        )
        assertEquals(
            listOf(
                Triple("dotfiles", null, listOf("1" to listOf("t2"), "2" to listOf("t15"))),
                Triple("webapp", null, listOf("1" to listOf("t9"), "2" to listOf("t13"), "3" to listOf("t18"))),
                // t4 is in the newer layout but not in this snapshot: not shown.
                Triple("renderer", "beta", listOf("1" to listOf("beta/t1"), "2" to emptyList())),
            ),
            s.spaces.map { sp -> Triple(sp.name, sp.machine, sp.tabs.map { it.name to it.terminals }) },
        )
        val t9 = s.terminals.find { it.address == "t9" }
        assertEquals("claude-code", t9?.agent)
        assertEquals(Attention.Working, t9?.attention)
        assertEquals("sp28196228eedbe2dc329f454b7dce0ef7", t9?.space)
        assertEquals(
            "beta/spcae1915e68e0da788a1f79297633b3c1",
            s.terminals.find { it.address == "beta/t1" }?.space,
        )
        assertEquals(Attention.Working, s.spaces[1].attention)

        fun send(seq: Long, type: String, terminal: String, data: JsonElement) = core.send(
            1,
            Frame.DATA,
            buildJsonObject {
                put("method", "event")
                putJsonObject("params") {
                    put("seq", seq)
                    put("type", type)
                    put("terminal", terminal)
                    put("data", data)
                }
            }.toString() + "\n",
        )
        val base = snapshot.long("seq")!!
        // It stops while nobody looks: done, and the tab and space say so.
        send(base + 1, "status", "t9", compact.parseToJsonElement(
            """{"status":{"state":"idle","app":"claude-code"},"records":{},"reported":true}""",
        ))
        // A sub-agent lives with its parent; a labeled terminal in its tab.
        val first = snapshot.objects("terminals")[0]
        val child = JsonObject(first + mapOf(
            "address" to JsonPrimitive("t40"),
            "state" to JsonPrimitive("live"),
            "parent" to JsonPrimitive("t9"),
            "labels" to JsonObject(emptyMap()),
        ))
        send(base + 2, "created", "t40", child)
        val labeled = JsonObject(child + mapOf(
            "address" to JsonPrimitive("t41"),
            "parent" to JsonNull,
            "labels" to buildJsonObject {
                put("herdr.space", "sp28196228eedbe2dc329f454b7dce0ef7")
                put("herdr.tab", "tb78bf4af480b18fb5941930a2fc314dc7")
            },
        ))
        send(base + 3, "created", "t41", labeled)
        advanceUntilIdle()
        s = session.snapshot.value
        fun get(a: String) = session.snapshot.value.terminals.find { it.address == a }
        assertEquals(Attention.Done, get("t9")?.attention)
        assertEquals(Attention.Done, s.spaces[1].tabs[0].attention)
        assertEquals("tb7661ff13518383114ef8f0277e86ea04", get("t40")?.tab)
        assertEquals("tb78bf4af480b18fb5941930a2fc314dc7", get("t41")?.tab)

        val before = s
        session.setVisible(listOf("t9"))
        advanceUntilIdle()
        s = session.snapshot.value
        assertEquals(Attention.Idle, get("t9")?.attention)
        assertNotEquals(before, s, "a new snapshot")
        advanceUntilIdle()
        assertSame(s, session.snapshot.value, "stable while nothing changes")

        // Blocked needs the person even while looking; error counts as blocked.
        send(base + 4, "status", "t9", compact.parseToJsonElement(
            """{"status":{"state":"error"},"records":{},"reported":true}""",
        ))
        advanceUntilIdle()
        s = session.snapshot.value
        assertEquals(Attention.Blocked, get("t9")?.attention)
        assertEquals(Attention.Blocked, s.spaces[1].attention)

        core.drop()
        advanceUntilIdle()
        s = session.snapshot.value
        assertEquals(Connection.Lost, s.connection)
        assertTrue(s.terminals.isNotEmpty(), "what we knew stays on screen")
        session.dispose()
        advanceUntilIdle()
    }

    private val own = "27fefd05d1205886a8cedc87e4d640c5"
    private val betaId = "89fd402c405927399b6d7af2a1cd42b6"

    @Test
    fun parentsAreAddressedAsTheirOwnRecordsAre() {
        val names = mapOf(betaId to "beta")
        fun at(raw: String, on: String?) = resolveAddress(raw, on, own, names)
        assertEquals("t3", at("t3", null))
        assertEquals("beta/t3", at("t3", "beta"))
        assertEquals("beta/t3", at("beta/t3", "beta"), "never beta/beta/t3")
        assertEquals("beta/t3", at("beta/t3", "gamma"))
        assertEquals("t3", at("$own/t3", "beta"), "ours, from afar")
        assertEquals("beta/t3", at("$betaId/t3", null))
        assertEquals("beta/t3", at("$betaId/t3", "gamma"))
        val unknown = "${"a".repeat(32)}/t3"
        assertEquals(unknown, at(unknown, "beta"))
        assertEquals("t3", resolveAddress("t3", null, "", emptyMap()))
    }

    // labels.md: Showing an agent.
    @Test
    fun aSharedSeenTurnDecidesOverThisPhone() {
        assertEquals(Attention.Blocked, attentionOf(AgentState.Error, 3, 3, true))
        assertEquals(Attention.Working, attentionOf(AgentState.Working, 3, 1, true))
        assertEquals(Attention.Done, attentionOf(AgentState.Idle, 3, 2, true))
        assertEquals(Attention.Idle, attentionOf(AgentState.Done, 3, 3, false))
        assertEquals(Attention.Idle, attentionOf(AgentState.Idle, 3, null, true), "no label: this phone's own")
        assertEquals(Attention.Done, attentionOf(AgentState.Idle, 3, null, false))
        assertNull(attentionOf(null, 3, 0, false), "a shell says nothing")
    }

    /** A core with these terminals, the session on it, and what it labels. */
    private inner class Rig(scope: TestScope, terminals: List<String>, label: Handler? = null, docs: JsonObject? = null) {
        val labeled = mutableListOf<Pair<String, String?>>()
        private var seq = 0L
        val core: FakeCore = FakeCore(scope, mutableMapOf(
            "events.subscribe" to { _ ->
                compact.parseToJsonElement("""{"channel":1,"seq":0,"terminals":[${terminals.joinToString()}]}""")
            },
            "machine.list" to { _ ->
                compact.parseToJsonElement("""{"machines":[{"name":"beta","id":"$betaId","state":"connected"}]}""")
            },
            "doc.get" to { p ->
                buildJsonObject {
                    put("version", 1)
                    put("value", docs?.takeIf { p.string("on") == null } ?: JsonNull)
                }
            },
            "terminal.label" to (label ?: { p ->
                val address = p.string("terminal")!!
                val labels = p["labels"]!!.jsonObject
                labeled += address to labels.string("herdr.seen")
                event("labels", address, """{"labels":$labels}""")
                JsonObject(emptyMap())
            }),
        ), FAKE_HELLO.copy(core = CoreId(own, "alpha")))
        val session = Session(CoroutineScope(StandardTestDispatcher(scope.testScheduler)))

        fun event(type: String, terminal: String, data: String) = core.send(
            1,
            Frame.DATA,
            """{"method":"event","params":{"seq":${++seq},"type":"$type","terminal":"$terminal","data":$data}}""" + "\n",
        )

        operator fun get(address: String) = session.snapshot.value.terminals.first { it.address == address }
    }

    private suspend fun TestScope.rig(vararg terminals: String, label: Handler? = null, docs: JsonObject? = null): Rig {
        val rig = Rig(this, terminals.toList(), label, docs)
        rig.session.use(connect(rig.core.duplex, dispatcher = StandardTestDispatcher(testScheduler)))
        advanceUntilIdle()
        return rig
    }

    private fun terminal(address: String, rest: String = "") =
        """{"address":"$address","state":"live"${if (rest.isEmpty()) "" else ",$rest"}}"""

    private val idle = """"status":{"state":"idle","app":"claude-code"}"""

    @Test
    fun lookingRaisesTheSharedSeenTurnOnceATurn() = runTest {
        val rig = rig(
            terminal("t1", """$idle,"turn":3,"labels":{"herdr.seen":"2"}"""),
            terminal("t2", """$idle,"turn":3"""),
            terminal("t3", """"turn":0"""),
        )
        assertEquals(Attention.Done, rig["t1"].attention)
        assertEquals(listOf(3L, 2L), listOf(rig["t1"].turn, rig["t1"].seenTurn))
        assertEquals(emptyList(), rig.labeled, "nobody looked")

        rig.session.setVisible(listOf("t1", "t3"))
        runCurrent()
        assertEquals(Attention.Idle, rig["t1"].attention, "seen at once")
        advanceUntilIdle()
        assertEquals(listOf<Pair<String, String?>>("t1" to "3"), rig.labeled, "a shell has nothing to see")
        rig.session.setVisible(listOf("t1", "t3"))
        rig.event("title", "t1", """{"title":"x"}""")
        advanceUntilIdle()
        assertEquals(1, rig.labeled.size, "once")

        // Marked unread elsewhere while on screen here: it stays so.
        rig.event("labels", "t1", """{"labels":{"herdr.seen":"2"}}""")
        advanceUntilIdle()
        assertEquals(1, rig.labeled.size)
        assertEquals(Attention.Done, rig["t1"].attention)

        // The next turn ends in front of you.
        rig.event("status", "t1", """{"status":{"state":"working"},"records":{},"reported":true}""")
        rig.event("status", "t1", """{"status":{"state":"idle"},"records":{},"reported":true}""")
        rig.event("turn", "t1", """{"turn":4}""")
        advanceUntilIdle()
        assertEquals("t1" to "4", rig.labeled.last())
        assertEquals(2, rig.labeled.size)
        assertEquals(Attention.Idle, rig["t1"].attention)

        // Marked unread, then opened again: read.
        rig.event("labels", "t1", """{"labels":{"herdr.seen":"3"}}""")
        advanceUntilIdle()
        rig.session.setVisible(emptyList())
        advanceUntilIdle()
        assertEquals(Attention.Done, rig["t1"].attention)
        rig.session.setVisible(listOf("t1"))
        advanceUntilIdle()
        assertEquals(3, rig.labeled.size)
        assertEquals(Attention.Idle, rig["t1"].attention)

        // Without a label it joins; it was seen, so nothing changes on screen.
        rig.session.markSeen(listOf("t2"))
        advanceUntilIdle()
        assertEquals("t2" to "3", rig.labeled.last())
        assertEquals(Attention.Idle, rig["t2"].attention)
    }

    @Test
    fun aTurnSeenElsewhereThenMarkedUnreadIsNotRaisedByAScreenAlreadyOnIt() = runTest {
        val rig = rig(terminal("t1", """$idle,"turn":3,"labels":{"herdr.seen":"3"}"""))
        rig.session.setVisible(listOf("t1"))
        advanceUntilIdle()
        rig.event("labels", "t1", """{"labels":{"herdr.seen":"2"}}""")
        advanceUntilIdle()
        assertEquals(emptyList(), rig.labeled)
        assertEquals(Attention.Done, rig["t1"].attention)
    }

    @Test
    fun aCoreThatRefusesTheLabelIsNotAskedAgainThisTurn() = runTest {
        var asked = 0
        val rig = rig(
            terminal("t1", """$idle,"turn":3,"labels":{"herdr.seen":"1"}"""),
            label = { _ -> asked++; throw fault("unavailable") },
        )
        rig.session.setVisible(listOf("t1"))
        advanceUntilIdle()
        rig.event("title", "t1", """{"title":"x"}""")
        advanceUntilIdle()
        assertEquals(1, asked)
        assertEquals(Attention.Done, rig["t1"].attention, "as the other screens show it")
    }

    @Test
    fun terminalsOutsideTheDesktopsLayoutAreAllThere() = runTest {
        val layout = compact.parseToJsonElement(
            """{"spaces":[{"id":"sp1","name":"app","tabs":[{"id":"tb1","root":{"content":{"terminal":"t1"}}}]}]}""",
        ).jsonObject
        val rig = rig(
            terminal("t1", idle),
            // hc-tui's own space, which the desktop's layout doesn't have.
            terminal("t2", """$idle,"labels":{"herdr.space":"work","herdr.tab":"tab1","agents.harness":"claude"}"""),
            // Never in any space.
            terminal("t3", """"status":{"state":"working"},"labels":{"agents.role":"scout","agents.lead":"s"}"""),
            // Work for them, on another machine.
            terminal("beta/t4", """"parent":"$own/t1""""),
            terminal("beta/t5", """"parent":"$own/t2""""),
            terminal("beta/t6", """"parent":"beta/t5""""),
            terminal("t7", """"parent":"$betaId/t6""""),
            terminal("t8", """"argv":["fish"]"""),
            docs = layout,
        )
        fun where(a: String) = rig[a].let { listOf(it.space, it.tab, it.placed) }
        assertEquals(listOf<Any?>("sp1", "tb1", true), where("t1"))
        assertEquals(listOf<Any?>("work", "tab1", false), where("t2"))
        assertEquals(listOf<Any?>(null, null, false), where("t3"))
        assertEquals(listOf<Any?>("sp1", "tb1", true), where("beta/t4"))
        assertEquals(listOf<Any?>("work", "tab1", false), where("t7"), "all the way up")
        assertEquals(listOf("t1", "t2", "beta/t5", "beta/t6"), listOf("beta/t4", "beta/t5", "beta/t6", "t7").map { rig[it].parent })
        assertEquals("claude", rig["t2"].facts?.harness)
        assertEquals(Attention.Idle, rig["t2"].attention)
        assertEquals(Attention.Working, rig["t3"].attention)
        assertEquals("scout", rig["t3"].facts?.role)
        assertEquals(listOf(true, true, true, false), listOf("t1", "t2", "t3", "t8").map { rig[it].isAgent })
        assertEquals(listOf("app"), rig.session.snapshot.value.spaces.map { it.name })
        assertEquals(listOf(own, betaId), rig.session.snapshot.value.machines.map { it.id })
    }

    @Test
    fun aQuestionOrADialogOfItsOwnBlocks() = runTest {
        val asks = """"labels":{"agents.question":"q1","agents.pid":"9","agents.session":"s","herdr.seen":"0"}"""
        val rig = rig(
            terminal("t1", """$idle,$asks"""),
            terminal("t2", """"records":{"startup/trust":{"state":"blocked","kind":"permission"}}"""),
        )
        assertEquals(listOf(Attention.Blocked, Attention.Blocked), listOf(rig["t1"].attention, rig["t2"].attention))
        assertEquals(listOf("Ask", "trust"), listOf(rig["t1"].alert?.label, rig["t2"].alert?.label))
        assertEquals(AgentState.Idle, rig["t1"].status, "still the program's own word")
        assertEquals("q1", rig["t1"].facts?.question)
        rig.event("labels", "t1", """{"labels":{"agents.question":"q1","agents.answered":"q1","agents.pid":"9","agents.session":"s"}}""")
        advanceUntilIdle()
        assertEquals(Attention.Idle, rig["t1"].attention)
        assertNull(rig["t1"].alert)
    }
}
