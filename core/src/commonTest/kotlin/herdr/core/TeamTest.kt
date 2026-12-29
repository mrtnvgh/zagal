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
        move: String? = null,
        arriving: Boolean = false,
        parked: Boolean = false,
        question: String? = null,
        turn: Long = 0,
        due: Long? = null,
        background: Boolean = false,
        answer: Boolean = false,
        held: Boolean = false,
    ) = AgentFacts(
        harness = "claude", role = role, session = session, lead = lead, pid = null, startedMs = null, turn = turn,
        model = ModelInfo("", null), context = null, cost = null, task = null, cwd = null, harnesses = emptyList(),
        move = move, arriving = arriving, stopped = false, parked = parked, question = question,
        due = due, background = background, answer = answer, held = held,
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
        failed: Boolean = false,
    ) = TeamMember(address, parent, facts, state, attention, agent, placed = true, offline = offline, pinned = false, since = null, failed = failed)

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

    @Test
    fun backgroundTasksAndQueuedRepliesKeepHelpersAndLeadsWorking() {
        // Background helper spins with bg badge; lead waits.
        val bg = teamOf(listOf(
            member("t1", Attention.Done, facts = facts("s1")),
            member("t2", Attention.Done, parent = "t1", facts = facts("h1", lead = "s1", role = "general", background = true)),
        ))
        assertTrue(bg.at("t2").background)
        assertFalse(bg.at("t2").reporting)
        assertEquals(Attention.Working, bg.at("t2").own)
        assertEquals(AgentAlert("bg", "Waiting on background task", AgentAlert.Kind.Background), alertFor(null, bg.at("t2")))
        assertEquals(Attention.Working, bg.at("t1").state)
        assertTrue(bg.at("t1").waiting)
        assertEquals(1, bg.at("t1").active)

        // Actively working helper does not show a bg badge.
        val busyBg = teamOf(listOf(
            member("t2", Attention.Working, facts = facts("h1", role = "general", background = true)),
        )).at("t2")
        assertFalse(busyBg.background)
        assertNull(alertFor(null, busyBg))

        // Queued answer or held reply spins with reply badge; lead waits.
        for (f in listOf(
            facts("h1", lead = "s1", role = "general", answer = true),
            facts("h1", lead = "s1", role = "general", held = true),
        )) {
            val rep = teamOf(listOf(
                member("t1", Attention.Idle, facts = facts("s1")),
                member("t2", Attention.Done, parent = "t1", facts = f),
            ))
            assertTrue(rep.at("t2").reporting)
            assertEquals(Attention.Working, rep.at("t2").own)
            assertEquals(AgentAlert("reply", "Final reply queued for its parent", AgentAlert.Kind.Reply), alertFor(null, rep.at("t2")))
            assertTrue(rep.at("t1").waiting)
            assertEquals(1, rep.at("t1").active)
        }

        // Background takes priority over held reply.
        val both = teamOf(listOf(
            member("t2", Attention.Idle, facts = facts("h1", role = "general", background = true, held = true)),
        )).at("t2")
        assertTrue(both.background && !both.reporting)
        assertEquals(AgentAlert.Kind.Background, alertFor(null, both)?.kind)

        // Helper lead with working grandchild waits (peon) instead of reporting.
        val nested = teamOf(listOf(
            member("t1", Attention.Idle, facts = facts("s1")),
            member("t2", Attention.Idle, parent = "t1", facts = facts("h1", lead = "s1", role = "general", held = true)),
            member("t3", Attention.Working, parent = "t2", facts = facts("h2", lead = "h1", role = "general")),
        ))
        assertFalse(nested.at("t2").reporting)
        assertTrue(nested.at("t2").waiting)
        assertTrue(nested.at("t1").waiting)

        // Failure, dialog, parked, or main suppress bg/reply.
        val failedBg = teamOf(listOf(
            member("t1", Attention.Idle, facts = facts("s1")),
            member("t2", Attention.Done, parent = "t1", facts = facts("h1", lead = "s1", role = "general", background = true), failed = true),
        ))
        assertFalse(failedBg.at("t2").background)
        assertEquals(Attention.Done, failedBg.at("t2").own)
        assertFalse(failedBg.at("t1").waiting)
        val failAlert = AgentAlert("quota", "Quota exhausted", AgentAlert.Kind.Failure)
        assertEquals(failAlert, alertFor(failAlert, failedBg.at("t2")))

        val parked = teamOf(listOf(
            member("t1", Attention.Idle, facts = facts("s1")),
            member("t2", Attention.Idle, parent = "t1", facts = facts("h1", lead = "s1", role = "general", parked = true, answer = true)),
        ))
        assertFalse(parked.at("t2").reporting)
        assertFalse(parked.at("t1").waiting)

        val mainAnswer = teamOf(listOf(
            member("t1", Attention.Idle, facts = facts("s1", answer = true)),
        )).at("t1")
        assertFalse(mainAnswer.reporting)

        // Due and moving keep a settled agent working.
        val due = teamOf(listOf(member("t1", Attention.Idle, facts = facts("s1", turn = 2, due = 2)))).at("t1")
        assertEquals(Attention.Working, due.own)
        val pastDue = teamOf(listOf(member("t1", Attention.Idle, facts = facts("s1", turn = 3, due = 2)))).at("t1")
        assertEquals(Attention.Idle, pastDue.own)
        val moving = teamOf(listOf(member("t1", Attention.Idle, facts = facts("s1", move = "beta")))).at("t1")
        assertEquals(Attention.Working, moving.own)
        val moveAlert = AgentAlert("→ beta", "Moving to @beta…", AgentAlert.Kind.Moving)
        assertEquals(moveAlert, alertFor(moveAlert, moving))

        // Moving outranks a plain Error status, but not a dialog or pending question.
        val movingError = teamOf(listOf(
            member("t1", Attention.Blocked, state = AgentState.Error, facts = facts("s1", move = "beta")),
        )).at("t1")
        assertEquals(Attention.Working, movingError.own)
        val movingDialog = teamOf(listOf(
            member("t1", Attention.Blocked, state = AgentState.Blocked, facts = facts("s1", move = "beta")),
        )).at("t1")
        assertEquals(Attention.Blocked, movingDialog.own)
        val movingAsk = teamOf(listOf(
            member("t1", Attention.Idle, state = AgentState.Idle, facts = facts("s1", move = "beta", question = "q1")),
        )).at("t1")
        assertEquals(Attention.Blocked, movingAsk.own)
    }
}
