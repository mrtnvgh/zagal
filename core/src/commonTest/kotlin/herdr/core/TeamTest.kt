package herdr.core

import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TeamTest {
    private fun facts(
        session: String? = null,
        lead: String? = null,
        role: String? = null,
        arriving: Boolean = false,
        question: String? = null,
    ) = AgentFacts(
        harness = "claude", role = role, session = session, lead = lead, pid = null, startedMs = null, turn = 0,
        model = ModelInfo("", null), context = null, cost = null, task = null, cwd = null, harnesses = emptyList(),
        move = null, arriving = arriving, stopped = false, parked = false, question = question,
    )

    private fun member(
        address: String,
        attention: Attention? = Attention.Idle,
        parent: String? = null,
        facts: AgentFacts? = null,
        state: AgentState? = when (attention) {
            Attention.Blocked -> AgentState.Blocked
            Attention.Working -> AgentState.Working
            null -> null
            else -> AgentState.Idle
        },
        agent: Boolean = state != null,
        offline: Boolean = false,
    ) = TeamMember(address, parent, facts, state, attention, agent, placed = true, offline = offline, pinned = false, since = null)

    private fun Team.at(address: String) = byAddress.getValue(address)

    @Test
    fun helpersGoUnderTheConversationTheyWorkFor() {
        val t = teamOf(listOf(
            member("beta/t1", facts = facts("h2", lead = "s1", role = "scout")),
            member("t1", facts = facts("s1")),
            member("t2", parent = "t1", facts = facts("h1", lead = "s1", role = "general")),
            member("t3", parent = "t2"),
            member("t4"),
            member("t5", parent = "gone"),
            member("t6", facts = facts("h3", lead = "nobody", role = "general")),
        ))
        assertEquals(listOf("t1", "t4", "t5", "t6"), t.roots.map { it.address })
        assertEquals(mapOf("beta/t1" to "t1", "t2" to "t1", "t3" to "t2"), t.parents)
        assertEquals(listOf("beta/t1", "t2"), t.at("t1").children.map { it.address })
        assertEquals(3, t.at("t1").count)
        assertEquals(listOf(false, true, true, false), listOf("t1", "t2", "t3", "t4").map { t.at(it).nested })
        assertEquals(7, t.byAddress.size)
    }

    @Test
    fun aHelperOfAPlainShellIsNotNested() {
        val t = teamOf(listOf(member("t1", null), member("t2", parent = "t1")))
        assertEquals("t1", t.parents["t2"])
        assertFalse(t.at("t2").nested)
    }

    @Test
    fun aLeadIsAConversationNotTheShellItLeft() {
        val helper = member("t2", parent = "t1", facts = facts("h", lead = "s1", role = "general"))
        // It moved: its old shell still has the label, and is the native parent.
        val shell = member("t1", null, facts = facts("s1"))
        assertEquals(mapOf("t2" to "beta/t9"), teamOf(listOf(shell, helper, member("beta/t9", facts = facts("s1")))).parents)
        assertEquals(emptyMap(), teamOf(listOf(shell, helper)).parents, "nobody rather than the shell")
        // The shell runs another conversation now.
        assertEquals(emptyMap(), teamOf(listOf(member("t1", facts = facts("s2")), helper)).parents)
        // A copy still arriving isn't it yet.
        assertEquals(emptyMap(), teamOf(listOf(member("beta/t9", facts = facts("s1", arriving = true)), helper)).parents)
        // Several copies: the native parent; else one that's there.
        val copy = member("t0", facts = facts("s1"))
        assertEquals("t1", teamOf(listOf(copy, member("t1", facts = facts("s1")), helper)).parents["t2"])
        assertEquals("t0", teamOf(listOf(member("t8", facts = facts("s1"), offline = true), copy, helper)).parents["t2"])
        // A helper without a status is still one: its role says so.
        val quiet = member("t5", null, facts = facts("s5", role = "general"))
        assertEquals("t5", teamOf(listOf(quiet, member("t6", facts = facts("h6", lead = "s5", role = "general")))).parents["t6"])
    }

    @Test
    fun cyclesAreCut() {
        val t = teamOf(listOf(member("t1", parent = "t3"), member("t2", parent = "t1"), member("t3", parent = "t2"), member("t4", parent = "t4")))
        assertEquals(mapOf("t1" to "t3", "t2" to "t1"), t.parents)
        assertEquals(listOf("t3", "t4"), t.roots.map { it.address })
        assertEquals(4, t.byAddress.size)
        val self = teamOf(listOf(member("t1", facts = facts("s1", lead = "s1"))))
        assertEquals(emptyMap(), self.parents)
    }

    @Test
    fun aLeadShowsWhatItsTeamNeeds() {
        fun lead(own: Attention, vararg helpers: Attention) = teamOf(
            listOf(member("t0", own)) + helpers.mapIndexed { i, a -> member("t${i + 1}", a, parent = "t0") },
        ).at("t0")
        lead(Attention.Done, Attention.Working, Attention.Idle).let {
            assertEquals(Attention.Working, it.state)
            assertEquals(Attention.Done, it.own)
            assertTrue(it.waiting)
            assertFalse(it.forced)
            assertEquals(2 to 1, it.count to it.active)
        }
        lead(Attention.Working, Attention.Blocked).let {
            assertEquals(Attention.Blocked, it.state)
            assertTrue(it.forced)
            assertFalse(it.waiting)
        }
        lead(Attention.Blocked, Attention.Working).let {
            assertEquals(Attention.Blocked, it.state)
            assertFalse(it.forced)
        }
        assertEquals(Attention.Done, lead(Attention.Done, Attention.Idle).state)
        assertEquals(Attention.Idle, lead(Attention.Idle, Attention.Done).state, "a helper's finish is its lead's to see")
        assertFalse(lead(Attention.Working, Attention.Working).waiting)
    }

    @Test
    fun needsAndWorkComeUpFromAnyDepth() {
        val chain = listOf(member("t1"), member("t2", parent = "t1"), member("t3", Attention.Working, parent = "t2"), member("t4", Attention.Blocked, parent = "t3"))
        teamOf(chain).at("t1").let {
            assertEquals(Attention.Blocked, it.state)
            assertTrue(it.forced)
            assertEquals(3 to 1, it.count to it.active)
        }
        teamOf(chain.dropLast(1)).at("t1").let {
            assertEquals(Attention.Working, it.state)
            assertTrue(it.waiting)
        }
    }

    @Test
    fun anOfflineHelperStaysButCountsForNothing() {
        for (a in listOf(Attention.Working, Attention.Blocked)) {
            val t = teamOf(listOf(member("t1", Attention.Done), member("beta/t2", a, parent = "t1", offline = true)))
            val lead = t.at("t1")
            assertEquals(listOf("beta/t2"), lead.children.map { it.address })
            assertEquals(a, lead.children[0].own, "what we last heard")
            assertEquals(Attention.Done, lead.state)
            assertFalse(lead.forced || lead.waiting)
            assertEquals(1 to 0, lead.count to lead.active)
        }
    }

    @Test
    fun aQuestionDialogOrErrorBlocksItself() {
        fun own(m: TeamMember) = teamOf(listOf(m)).at("t1").own
        assertEquals(Attention.Blocked, own(member("t1", Attention.Idle, facts = facts("s", question = "q"))))
        assertEquals(Attention.Blocked, own(member("t1", null, state = AgentState.Blocked)))
        assertEquals(Attention.Blocked, own(member("t1", null, state = AgentState.Error)))
        assertEquals(Attention.Idle, own(member("t1", null, state = AgentState.Done)))
        assertNull(own(member("t1", null)))
    }

    @Test
    fun aTerminalJoinsAsWhatItIsNow() {
        fun terminal(json: String) = compact.parseToJsonElement(json).jsonObject.let(::TerminalRecord).let { r ->
            Terminal(
                address = r.address, machine = null, name = null, agent = null, program = "", shown = programOf(null, listOf("fish")),
                title = "", detail = null, cwd = "", status = r.status?.state?.let(AgentState::of), attention = null, statusMs = 5,
                space = null, tab = null, where = null, parent = "t0", pinned = true, record = r, placed = false, facts = factsOf(r), isAgent = true,
            )
        }
        val left = memberOf(terminal("""{"address":"t1","state":"live","labels":{"agents.session":"s"}}"""))
        assertFalse(left.agent, "only labels left on a shell")
        assertEquals(listOf<Any?>("t1", "t0", null, false, true, 5L), listOf(left.address, left.parent, left.state, left.placed, left.pinned, left.since))
        val far = memberOf(
            terminal("""{"address":"t1","state":"live","records":{"x":{"state":"blocked"}},"status":{"state":"working"}}"""),
            address = "h1:t1", parent = "h1:t0", offline = true,
        )
        assertEquals(listOf<Any?>("h1:t1", "h1:t0", AgentState.Blocked, true, true), listOf(far.address, far.parent, far.state, far.agent, far.offline))
    }

    @Test
    fun aHelpersFolderShowsOnlyOutsideItsLeadsRepo() {
        val lead = listOf("/home/dev/src/zagal", "/home/dev/src/zagal/core")
        fun other(cwd: String?, leads: List<String?> = lead, space: String? = "zagal") = otherFolder(cwd, leads, space)
        assertNull(other(null))
        assertNull(other(""))
        assertNull(other("/"))
        assertNull(other("/home/dev/src/zagal/app"))
        assertNull(other("/Users/me/zagal"), "the same repo elsewhere")
        assertNull(other("/home/dev/.herdr/worktrees/zagal/feat-x"))
        assertNull(other("/srv/core"), "a name on the lead's path")
        assertEquals("dotfiles", other("/home/dev/src/dotfiles"))
        assertEquals("dotfiles", other("/home/dev/src/dotfiles/nix/hosts"), "the repo, not the folder in it")
        assertEquals("dotfiles", other("/home/dev/.herdr/worktrees/dotfiles/feat-x"))
        assertEquals("site", other("C:\\work\\site"))
        assertEquals("x", other("/tmp/x", listOf(null), null))
        // Home is nobody's repo.
        assertEquals("~", other("/home/dev"))
        assertEquals("~", other("/root/"))
        assertNull(other("/Users/me", listOf("/home/dev", null)))
        assertEquals("b", other("/home/dev/a/b", listOf("/home/dev/zagal"), null), "home holds everything: only the last name")
        assertNull(other("/x/api/y", listOf("/home/dev"), "api"), "the space's name")
    }
}
