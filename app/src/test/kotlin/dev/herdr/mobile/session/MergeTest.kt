package dev.herdr.mobile.session

import dev.herdr.mobile.agent
import dev.herdr.mobile.facts
import dev.herdr.mobile.snapshot
import herdr.core.Connection
import herdr.core.Reach
import herdr.core.Machine as CoreMachine
import kotlin.test.Test
import kotlin.test.assertEquals

class MergeTest {
    private val alpha = Host(id = "dev@alpha.test:22", user = "dev", host = "alpha.test")
    private val beta = Host(id = "dev@beta.test:22", user = "dev", host = "beta.test")

    private val reachesBeta = listOf(
        CoreMachine("alpha", local = true, state = Reach.Connected),
        CoreMachine("beta", local = false, state = Reach.Connected),
    )

    @Test
    fun machinesBehindADroppedLinkAreDownToo() {
        val up = merge(listOf(alpha to snapshot(machines = reachesBeta)), idle = false)
        assertEquals(listOf(MachineState.Connected, MachineState.Connected), up.machines.map { it.state })

        val lost = merge(listOf(alpha to snapshot(connection = Connection.Lost, machines = reachesBeta)), idle = false)
        assertEquals(listOf(MachineState.Lost, MachineState.Lost), lost.machines.map { it.state })
        assertEquals(Connection.Lost.name, lost.connection.name)

        // One host of several down: yellow, not red.
        val partial = merge(listOf(alpha to snapshot(), beta to snapshot(connection = Connection.Lost, core = "beta")), idle = false)
        assertEquals(dev.herdr.mobile.session.Connection.Partial, partial.connection)
    }

    @Test
    fun aMachineReachedTwoWaysShowsOnceDirectly() {
        val viaAlpha = snapshot(agent("beta/t1", "working", machine = "beta"), agent("t2", "idle"), machines = reachesBeta)
        val direct = snapshot(agent("t1", "working"), core = "beta")
        val s = merge(listOf(alpha to viaAlpha, beta to direct), idle = false)

        assertEquals(listOf("alpha", "beta"), s.machines.map { it.label })
        assertEquals(listOf(alpha.id, beta.id), s.machines.map { it.host })
        // beta's agent once, by its own link; alpha's own still there.
        assertEquals(listOf("${alpha.id} t2", "${beta.id} t1"), s.terminals.map { it.address })
        assertEquals("2/2 hosts", s.host)
    }

    @Test
    fun aLostHostsAgentsAreNotListedEvenPinned() {
        val up = snapshot(agent("t1", "working"))
        val lost = snapshot(agent("t1", "blocked").copy(pinned = true), connection = Connection.Lost, core = "beta")
        val s = merge(listOf(alpha to up, beta to lost), idle = false)

        assertEquals(listOf("${alpha.id} t1", "${beta.id} t1"), s.terminals.map { it.address })
        assertEquals(listOf("${alpha.id} t1"), s.agents().map { it.address })
    }

    private fun far(name: String, id: String, state: Reach = Reach.Connected) = CoreMachine(name, local = false, state = state, id = id)
    private fun own(name: String, id: String) = CoreMachine(name, local = true, state = Reach.Connected, id = id)

    // `hc machine add tryol-server --name server`: another name for the same core.
    @Test
    fun aMachineUnderAnotherNameIsTheSameMachine() {
        val viaAlpha = snapshot(
            agent("server/t1", "working", machine = "server"), agent("t2", "idle"),
            machines = listOf(own("alpha", "a1"), far("server", "b1")), id = "a1",
        )
        val direct = snapshot(agent("t1", "working"), core = "tryol-server", machines = listOf(own("tryol-server", "b1")), id = "b1")
        val s = merge(listOf(alpha to viaAlpha, beta to direct), idle = false)
        assertEquals(listOf("alpha", "tryol-server"), s.machines.map { it.label })
        assertEquals(listOf("${alpha.id} t2", "${beta.id} t1"), s.terminals.map { it.address })
    }

    @Test
    fun anotherMachineWithTheSameNameIsNotTheSameMachine() {
        val viaAlpha = snapshot(agent("beta/t1", "working", machine = "beta"), machines = listOf(own("alpha", "a1"), far("beta", "c1")), id = "a1")
        val direct = snapshot(agent("t1", "working"), core = "beta", machines = listOf(own("beta", "b1")), id = "b1")
        val s = merge(listOf(alpha to viaAlpha, beta to direct), idle = false)
        assertEquals(listOf("${alpha.id} beta/t1", "${beta.id} t1"), s.terminals.map { it.address })
    }

    @Test
    fun aMachineTwoHostsReachAndAHostAddedTwiceShowOnce() {
        val gamma = agent("gamma/t9", "working", machine = "gamma")
        val a = snapshot(gamma, machines = listOf(own("alpha", "a1"), far("gamma", "g1", Reach.Unreachable)), id = "a1")
        val b = snapshot(gamma, machines = listOf(own("beta", "b1"), far("gamma", "g1")), core = "beta", id = "b1")
        // Through whoever is connected to it.
        assertEquals(listOf("${beta.id} gamma/t9"), merge(listOf(alpha to a, beta to b), idle = false).terminals.map { it.address })

        val again = alpha.copy(id = "dev@10.0.0.2:22", host = "10.0.0.2")
        val one = snapshot(agent("t1", "working"), machines = listOf(own("alpha", "a1")), id = "a1")
        val s = merge(listOf(alpha to one, again to one), idle = false)
        assertEquals(listOf("${alpha.id} t1"), s.terminals.map { it.address })
        assertEquals(1, s.machines.size)
    }

    @Test
    fun aTeamAcrossMachinesIsOneTeam() {
        val lead = snapshot(
            agent("t1", "idle", seen = true, facts = facts("s1")), agent("t2", "idle", seen = true, facts = facts("h1", lead = "s1")),
            machines = listOf(own("alpha", "a1")), id = "a1",
        )
        // Resumed on beta: no parent there says whose it is, only its lead's conversation.
        val moved = snapshot(
            agent("t1", "working", facts = facts("h2", lead = "s1"), space = null),
            machines = listOf(own("beta", "b1")), core = "beta", id = "b1",
        )
        val s = merge(listOf(alpha to lead, beta to moved), idle = false)
        val top = "${alpha.id} t1"
        assertEquals(mapOf("${alpha.id} t2" to top, "${beta.id} t1" to top), s.team.parents)
        val node = s.team.byAddress.getValue(top)
        assertEquals(2 to 1, node.count to node.active)
        assertEquals(true, node.waiting)
        assertEquals(listOf(top), s.agents().map { it.address })

        // Beta gone: its helper stays, but what it was doing counts for nobody.
        val away = merge(listOf(alpha to lead, beta to moved.copy(connection = Connection.Lost)), idle = false)
        assertEquals(2 to 0, away.team.byAddress.getValue(top).let { it.count to it.active })
    }

    @Test
    fun aParentIsTheSameTerminalWhicheverHostNamesIt() {
        // Alpha knows beta's core as `server`; gamma's core only by its id.
        val gammaId = "0123456789abcdef0123456789abcdef"
        val a = snapshot(
            agent("t5", "working", parent = "server/t1"), agent("t6", "working", parent = "$gammaId/t3"),
            machines = listOf(own("alpha", "a1"), far("server", "b1")), id = "a1",
        )
        val b = snapshot(
            agent("t1", "idle"), agent("gamma/t3", "idle", machine = "gamma"),
            machines = listOf(own("beta", "b1"), far("gamma", gammaId)), core = "beta", id = "b1",
        )
        val s = merge(listOf(alpha to a, beta to b), idle = false)
        assertEquals(mapOf("${alpha.id} t5" to "${beta.id} t1", "${alpha.id} t6" to "${beta.id} gamma/t3"), s.team.parents)
    }

    @Test
    fun aLostHostsHelperIsNotCountedAgainThroughAnother() {
        val helper = facts("h1", lead = "s1")
        val a = snapshot(
            agent("t1", "working", facts = facts("s1")), agent("beta/t1", "working", machine = "beta", facts = helper),
            machines = listOf(own("alpha", "a1"), far("beta", "b1")), id = "a1",
        )
        val b = snapshot(agent("t1", "working", facts = helper), connection = Connection.Lost, core = "beta", machines = listOf(own("beta", "b1")), id = "b1")
        assertEquals(1, merge(listOf(alpha to a, beta to b), idle = false).team.byAddress.getValue("${alpha.id} t1").count)
    }

    // A host with hc-tui only has no layout: no spaces, nothing placed.
    @Test
    fun agentsInNoSpaceAreListed() {
        val headless = snapshot(agent("t1", "blocked", space = null), agent("t2", null, space = null))
        val s = merge(listOf(alpha to headless), idle = false)
        assertEquals(listOf(false, false), s.terminals.map { it.placed })
        assertEquals(listOf("${alpha.id} t1", "${alpha.id} t2"), s.agents().map { it.address })
        assertEquals(1, s.needYou())
        val grouped = s.agentItems(BY_SPACE, emptyMap(), emptyMap())
        assertEquals("alpha", (grouped[0] as AgentItem.Section).title)
        assertEquals(3, grouped.size)
    }

    @Test
    fun parsesWhatYouTypeToAddAHost() {
        assertEquals(Host(id = "dev@box:22", user = "dev", host = "box"), parseTarget(" dev@box "))
        assertEquals(2222, parseTarget("me@10.0.0.2:2222")?.port)
        for (bad in listOf("box", "@box", "dev@", "dev@box:port", "dev@b ox")) assertEquals(null, parseTarget(bad), bad)
    }
}
