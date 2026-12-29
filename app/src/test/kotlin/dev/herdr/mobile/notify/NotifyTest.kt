package dev.herdr.mobile.notify

import dev.herdr.mobile.agent
import dev.herdr.mobile.facts
import dev.herdr.mobile.session.Host
import dev.herdr.mobile.session.Session
import dev.herdr.mobile.session.merge
import dev.herdr.mobile.snapshot
import herdr.core.AgentAlert
import herdr.core.AgentState
import herdr.core.AskTarget
import herdr.core.Connection
import herdr.core.Machine
import herdr.core.Reach
import herdr.core.SessionSnapshot
import herdr.core.Terminal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NotifyTest {
    private val alpha = Host(id = "dev@alpha.test:22", user = "dev", host = "alpha.test")
    private val beta = Host(id = "dev@beta.test:22", user = "dev", host = "beta.test")
    private val host = alpha.id
    private val nobodyLooking: (String) -> Boolean = { false }

    private fun session(vararg terminals: Terminal) = merge(listOf(alpha to snapshot(*terminals)), idle = false)

    private fun Watch.rings(s: Session, looking: (String) -> Boolean = nobodyLooking) =
        tend(s, looking).rings.map { it.address to it.alert }

    private fun Watch.rings(s: SessionSnapshot, looking: (String) -> Boolean = nobodyLooking) =
        rings(merge(listOf(alpha to s), idle = false), looking)

    private fun asking(address: String, question: String) =
        agent(address, "blocked", facts = facts("s1", question = question)).copy(alert = AgentAlert("Ask", "Waiting for your answer", AgentAlert.Kind.Ask))

    private fun lead(status: String, seen: Boolean = false) = agent("t1", status, seen = seen, facts = facts("s1"))
    private fun helper(status: String, address: String = "t2") = agent(address, status, parent = "t1", facts = facts("h-$address", lead = "s1"))
    private fun Terminal.dialog(text: String) = copy(alert = AgentAlert("perm", text, AgentAlert.Kind.Dialog))
    private fun Terminal.failed(text: String) = copy(alert = AgentAlert("err", text, AgentAlert.Kind.Failure))

    // herdr-app's model.rs cases: the phone rings when the desktop does.
    @Test
    fun ringsAsTheDesktop() {
        assertEquals(Alert.Blocked, alertFor(AgentState.Working, AgentState.Blocked, looking = true))
        assertEquals(null, alertFor(AgentState.Blocked, AgentState.Error, looking = false))
        assertEquals(Alert.Done, alertFor(AgentState.Working, AgentState.Idle, looking = false))
        assertEquals(Alert.Done, alertFor(AgentState.Blocked, AgentState.Done, looking = false))
        assertEquals(null, alertFor(AgentState.Working, AgentState.Idle, looking = true))
        assertEquals(null, alertFor(null, AgentState.Idle, looking = false))
        assertEquals(null, alertFor(AgentState.Working, null, looking = false))
    }

    @Test
    fun whatAHostHadWhenFirstListedIsNotNews() {
        val w = Watch()
        assertEquals(emptyList(), w.rings(snapshot(agent("t1", "blocked"), agent("t2", "working"), asking("t3", "q1"))))
        // From then on, changes ring.
        assertEquals(listOf("$host t2" to Alert.Done), w.rings(snapshot(agent("t1", "blocked"), agent("t2", "idle"), asking("t3", "q1"))))
    }

    @Test
    fun aNewTerminalThatNeedsYouRings() {
        val w = Watch()
        w.rings(snapshot(agent("t1", "idle")))
        assertEquals(listOf("$host t2" to Alert.Blocked), w.rings(snapshot(agent("t1", "idle"), agent("t2", "blocked"))))
    }

    @Test
    fun anAgentInNoSpaceRingsAndShowsAsWorking() {
        // An hc-tui host has no layout: nothing on it is in a space.
        val w = Watch()
        val before = session(agent("t2", "working", space = null), agent("t3", "working"), agent("t4", "working", parent = "t3"))
        assertEquals(listOf("$host t2", "$host t3"), w.tend(before, nobodyLooking).working.map { it.address })
        val after = session(agent("t2", "blocked", space = null), agent("t3", "idle"), agent("t4", "idle", parent = "t3"))
        assertEquals(listOf("$host t2" to Alert.Blocked, "$host t3" to Alert.Done), w.rings(after))
    }

    @Test
    fun finishingWhileLookingDoesNotRing() {
        val w = Watch()
        w.rings(snapshot(agent("t1", "working")))
        assertEquals(emptyList(), w.rings(snapshot(agent("t1", "idle")), looking = { it == "$host t1" }))
    }

    @Test
    fun aReconnectRingsOnlyWhatChangedMeanwhile() {
        val w = Watch()
        val before = arrayOf(agent("t1", "blocked"), agent("t2", "working"), asking("t3", "q1"))
        w.rings(snapshot(*before))
        assertEquals(emptyList(), w.rings(snapshot(*before, connection = Connection.Lost)))
        // t1 still blocked, t3 still asking: already told. t2 finished while the link was down: news.
        assertEquals(
            listOf("$host t2" to Alert.Done),
            w.rings(snapshot(agent("t1", "blocked"), agent("t2", "idle"), asking("t3", "q1"))),
        )
    }

    @Test
    fun aQuestionRingsOnceAndIsTakenBackOnceAnswered() {
        val w = Watch()
        w.rings(session(lead("working")))
        val rung = w.tend(session(asking("t1", "q1")), nobodyLooking).rings.single()
        assertEquals(Alert.Ask, rung.alert)
        assertEquals(AskTarget("$host t1", "1", "s1", "q1"), rung.question)
        assertTrue(rung.text(null).startsWith("Waiting for your answer · "))
        assertTrue(rung.text("Ship it?").startsWith("Ship it? · "))

        // Still waiting: neither again nor taken back, even with its host away.
        val away = merge(listOf(alpha to snapshot(asking("t1", "q1"), connection = Connection.Lost)), idle = false)
        for (s in listOf(session(asking("t1", "q1")), away, session(asking("t1", "q1")))) {
            assertEquals(Tended(emptyList(), emptyList(), emptyList()), w.tend(s, nobodyLooking))
        }
        // Another question is news of its own, in the first one's place.
        val next = w.tend(session(asking("t1", "q2")), nobodyLooking)
        assertEquals(listOf("q2") to emptyList(), next.rings.map { it.question?.question } to next.settled)

        // Answered on the desktop.
        val answered = w.tend(session(lead("working")), nobodyLooking)
        assertEquals(emptyList<Ring>() to listOf(rung.uid), answered.rings to answered.settled)
        assertFalse(w.stands(next.rings.single()))
    }

    @Test
    fun aQuestionOfATerminalThatClosedIsTakenBack() {
        val w = Watch()
        w.rings(session(agent("t9", "idle"), lead("working")))
        val rung = w.tend(session(agent("t9", "idle"), asking("t1", "q1")), nobodyLooking).rings.single()
        assertEquals(listOf(rung.uid), w.tend(session(agent("t9", "idle")), nobodyLooking).settled)
    }

    @Test
    fun aHelpersDialogRingsUnderItsLeadsName() {
        val w = Watch()
        w.rings(session(lead("working"), helper("working")))
        val blocked = session(lead("working"), helper("blocked").dialog("Needs your permission"))
        val r = w.tend(blocked, nobodyLooking).rings.single()
        assertEquals(Alert.Blocked to "$host t2", r.alert to r.address)
        assertEquals("scout (under task t1)" to "Needs you: permission", r.title to r.what)
        assertEquals(emptyList(), w.rings(blocked))
        assertEquals(listOf(r.uid), w.tend(session(lead("working"), helper("working")), nobodyLooking).settled)
    }

    @Test
    fun aHelpersFinishAndFailureAreItsLeadsToHandle() {
        val w = Watch()
        w.rings(session(lead("working"), helper("working"), helper("working", "t3")))
        assertEquals(emptyList(), w.rings(session(lead("working"), helper("idle"), helper("error", "t3").failed("Rate limited"))))
        // A failed one doesn't keep its lead from finishing.
        assertEquals(listOf("$host t1" to Alert.Done), w.rings(session(lead("idle"), helper("idle"), helper("error", "t3").failed("Rate limited"))))
    }

    @Test
    fun aLeadIsDoneOnceItsWholeTeamIs() {
        val w = Watch()
        w.rings(session(lead("working"), helper("working")))
        val waiting = w.tend(session(lead("idle"), helper("working")), nobodyLooking)
        assertEquals(emptyList<Ring>() to listOf("$host t1"), waiting.rings to waiting.working.map { it.address })
        val done = w.tend(session(lead("idle"), helper("idle")), nobodyLooking).rings.single()
        assertEquals(Alert.Done to "Done", done.alert to done.what)
        // Its helper's answer wakes it up: it wasn't done after all.
        assertTrue(done.unsettled && w.stands(done))
        w.tend(session(lead("working"), helper("idle")), nobodyLooking)
        assertFalse(w.stands(done))
        // Its own last word needs no waiting.
        assertFalse(w.tend(session(lead("idle"), helper("idle")), nobodyLooking).rings.single().unsettled)
    }

    @Test
    fun aLeadSeenBeforeItsHelpersFinishedStillRings() {
        val w = Watch()
        w.rings(session(lead("working"), helper("working")))
        w.rings(session(lead("idle", seen = true), helper("working")))
        val after = session(lead("idle", seen = true), helper("idle"))
        val done = w.tend(after, nobodyLooking).rings.single()
        assertEquals(emptyList(), w.tend(after, nobodyLooking).settled)
        assertEquals(listOf(done.uid), w.tend(after) { it == "$host t1" }.settled)
    }

    @Test
    fun aHelperThatIsAwayDoesNotHoldItsLeadBack() {
        val w = Watch()
        val far = agent("beta/t1", "working", machine = "beta", facts = facts("h1", lead = "s1"))
        fun at(state: Reach, status: String) = merge(
            listOf(alpha to snapshot(lead(status), far, machines = listOf(Machine("alpha", true, Reach.Connected, id = "a1"), Machine("beta", false, state, id = "b1")), id = "a1")),
            idle = false,
        )
        w.rings(at(Reach.Connected, "working"))
        assertEquals(emptyList(), w.rings(at(Reach.Connected, "idle")))
        assertEquals(listOf("$host t1" to Alert.Done), w.rings(at(Reach.Unreachable, "idle")))
    }

    @Test
    fun aFailureSaysWhyInsteadOfDone() {
        // Back at its prompt (claude), or stopped at the error.
        for (status in listOf("idle", "error")) for (why in listOf("Quota exhausted", "Rate limited", "Authentication error")) {
            val w = Watch()
            w.rings(session(lead("working")))
            val r = w.tend(session(lead(status).failed(why)), nobodyLooking).rings.single()
            assertEquals(Alert.Failed to why, r.alert to r.what)
            assertEquals(emptyList(), w.tend(session(lead(status).failed(why)), nobodyLooking).settled)
        }
    }

    @Test
    fun aFailureToldJustAfterItStoppedCorrectsTheAlert() {
        val w = Watch()
        w.rings(session(lead("working")))
        assertEquals(listOf("$host t1" to Alert.Done), w.rings(session(lead("idle"))))
        val failed = session(lead("idle").failed("Quota exhausted"))
        val r = w.tend(failed, nobodyLooking).rings.single()
        assertEquals(Triple(Alert.Failed, "Quota exhausted", true), Triple(r.alert, r.what, r.correction))
        assertEquals(emptyList(), w.rings(failed))
    }

    @Test
    fun aLockedScreenSaysOnlyThatThereIsSomething() {
        val w = Watch()
        w.rings(session(lead("working"), agent("t5", "working")))
        val rings = w.tend(session(asking("t1", "q1"), agent("t5", "idle")), nobodyLooking).rings
        assertEquals(listOf("Agent needs you", "Agent finished"), rings.map { it.redacted })
    }

    // Two hosts reach beta's core, whatever they call it: one agent, one alert.
    @Test
    fun anAgentTwoHostsReachRingsOnce() {
        fun own(name: String, id: String) = Machine(name, local = true, state = Reach.Connected, id = id)
        fun viaAlpha(t: Terminal) = alpha to snapshot(
            agent("t7", "idle"), t.copy(address = "server/t1", machine = "server"),
            machines = listOf(own("alpha", "a1"), Machine("server", local = false, state = Reach.Connected, id = "b1")), id = "a1",
        )
        fun direct(t: Terminal, c: Connection = Connection.Connected) =
            beta to snapshot(t, machines = listOf(own("beta", "b1")), core = "beta", id = "b1", connection = c)
        fun both(t: Terminal) = merge(listOf(viaAlpha(t), direct(t)), idle = false)

        val w = Watch()
        w.rings(both(lead("working")))
        val rung = w.tend(both(asking("t1", "q1")), nobodyLooking).rings.single()
        assertEquals("${beta.id} t1", rung.address)
        // Beta's own link drops: alpha still reaches it, under another address. Not news.
        val rest = merge(listOf(viaAlpha(asking("t1", "q1")), direct(asking("t1", "q1"), Connection.Lost)), idle = false)
        assertEquals(Tended(emptyList(), emptyList(), emptyList()), w.tend(rest, nobodyLooking))
        assertEquals(emptyList(), w.rings(both(asking("t1", "q1"))))
        // Answered, as only alpha tells.
        val answered = merge(listOf(viaAlpha(lead("working")), direct(asking("t1", "q1"), Connection.Lost)), idle = false)
        assertEquals(listOf(rung.uid), w.tend(answered, nobodyLooking).settled)
    }

    @Test
    fun aPreviewIsTheLastLinesWithWordsInThem() {
        val screen = """
            ● Edit src/main.rs
            ╭──────────────────────────────╮
            │ Do you want to make this edit? │
            │ ❯ 1. Yes                      │
            │   2. No                       │
            ╰──────────────────────────────╯

        """.trimIndent()
        assertEquals("● Edit src/main.rs\nDo you want to make this edit?\n❯ 1. Yes\n2. No", previewOf(screen))
        assertEquals(null, previewOf("\n───\n  \n"))
    }

    @Test
    fun aHelperWithBackgroundTaskOrQueuedReplyHoldsItsLeadOpen() {
        val w = Watch()
        w.rings(session(lead("working"), helper("working")))

        // Helper settled, but still has a background task: lead stays working, no Done ring.
        val bgHelper = helper("idle").let { it.copy(facts = it.facts!!.copy(background = true)) }
        val duringBg = w.tend(session(lead("idle"), bgHelper), nobodyLooking)
        assertEquals(emptyList<Ring>() to listOf("$host t1"), duringBg.rings to duringBg.working.map { it.address })

        // Background ended and reply is queued in outbox: lead still stays working.
        val replyHelper = helper("idle").let { it.copy(facts = it.facts!!.copy(answer = true)) }
        val duringReply = w.tend(session(lead("idle"), replyHelper), nobodyLooking)
        assertEquals(emptyList<Ring>() to listOf("$host t1"), duringReply.rings to duringReply.working.map { it.address })

        // Reply cleared while lead remained idle: now Done fires, marked unsettled.
        val done = w.tend(session(lead("idle"), helper("idle")), nobodyLooking).rings.single()
        assertEquals(Alert.Done, done.alert)
        assertTrue(done.unsettled)
    }

    @Test
    fun aFailedHelperWithBackgroundLabelDoesNotHoldItsLeadBack() {
        val w = Watch()
        w.rings(session(lead("working"), helper("working")))
        val failedBg = helper("idle").failed("Quota exhausted").let { it.copy(facts = it.facts!!.copy(background = true)) }
        assertEquals(listOf("$host t1" to Alert.Done), w.rings(session(lead("idle"), failedBg)))
    }

    @Test
    fun aDueLeadStaysWorkingAndLateBackgroundRetractsDone() {
        val w = Watch()
        w.rings(session(lead("working")))
        val dueLead = lead("idle").let { it.copy(facts = it.facts!!.copy(turn = 2, due = 2)) }
        val duringDue = w.tend(session(dueLead), nobodyLooking)
        assertEquals(emptyList<Ring>() to listOf("$host t1"), duringDue.rings to duringDue.working.map { it.address })
        val pastDue = lead("idle").let { it.copy(facts = it.facts!!.copy(turn = 3, due = 2)) }
        val done = w.tend(session(pastDue), nobodyLooking).rings.single()
        assertEquals(Alert.Done, done.alert)
        assertTrue(w.stands(done))
        // A late background label retracts the pending Done notification.
        val lateBg = pastDue.copy(facts = pastDue.facts!!.copy(background = true))
        val retracted = w.tend(session(lateBg), nobodyLooking)
        assertEquals(listOf(done.uid), retracted.settled)
        assertFalse(w.stands(done))
    }
}
