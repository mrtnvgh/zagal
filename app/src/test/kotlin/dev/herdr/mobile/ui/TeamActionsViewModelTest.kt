package dev.herdr.mobile.ui

import dev.herdr.mobile.agent
import dev.herdr.mobile.facts
import dev.herdr.mobile.session.AppEndedMain
import dev.herdr.mobile.session.Host
import dev.herdr.mobile.session.MachineKey
import dev.herdr.mobile.session.NotConnectedException
import dev.herdr.mobile.session.TeamOps
import dev.herdr.mobile.session.merge
import dev.herdr.mobile.snapshot
import herdr.core.AgentFacts
import herdr.core.AgentsApi
import herdr.core.Connection
import herdr.core.ControlJob
import herdr.core.ControlOutcome
import herdr.core.EndedMain
import herdr.core.ModelInfo
import herdr.core.PendingMessage
import herdr.core.RpcError
import herdr.core.Terminal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TeamActionsViewModelTest {
    private val alpha = Host(id = "dev@alpha.test:22", user = "dev", host = "alpha.test")
    private val address = "${alpha.id} t1"
    private val everything = AgentsApi("0.2.0", setOf("api", "question", "limits", "control", "control-start", "control-result", "stop-tree", "pending", "discard", "resume"))

    private val own = facts("s1", cwd = "/code/app").copy(harnesses = listOf("claude", "codex", "pi"), turn = 4)

    private fun main(status: String = "idle", facts: AgentFacts? = own) = agent("t1", status, facts = facts)
    private fun helper(address: String = "t2", parent: String = "t1", lead: String = "s1") = agent(address, "idle", parent = parent, facts = facts("h$address", lead = lead))

    private fun session(vararg terminals: Terminal, connection: Connection = Connection.Connected) =
        merge(listOf(alpha to snapshot(*terminals, connection = connection)), idle = false)

    private inner class Fake(vararg terminals: Terminal) : TeamOps {
        override val session = MutableStateFlow(session(*terminals))
        override val apis = MutableStateFlow<Map<MachineKey, AgentsApi?>>(mapOf((alpha.id to null) to everything))
        val calls = mutableListOf<String>()
        var failure: Exception? = null
        var gate: CompletableDeferred<Unit>? = null

        /** What each `control-result` says, in order; the last one again and again. */
        var results = listOf<() -> ControlOutcome>({ ControlOutcome(true, true, "Handed off.") })
        var polls = 0
        var messages = listOf(PendingMessage("m1", "parent (s0)", "Queued", "hi"), PendingMessage("m2", "t2 (h1)", "Uncertain (not retried)", "yo"))
        var ended = emptyList<AppEndedMain>()

        private suspend fun call(what: String): String {
            calls += what
            gate?.await()
            failure?.let { throw it }
            return "ok"
        }

        override fun resumeHosts() = apis.value.filter { it.value?.commands?.contains("resume") == true }.map { it.key.first }
        override suspend fun stopTree(address: String, pid: String, session: String) = call("stop $address $pid $session").let { "Stopped t1." }
        override suspend fun reloadSettings(address: String, pid: String, session: String, turn: Long) = call("reload $address $pid $session $turn").let { "Reloaded." }
        override suspend fun controlStart(address: String, pid: String, session: String, turn: Long, action: List<String>): ControlJob {
            call("start $address $pid $session $turn $action")
            return ControlJob("t7", "k")
        }

        override suspend fun controlResult(host: String, machine: String?, job: String, token: String): ControlOutcome {
            assertEquals(listOf(alpha.id, null, "t7", "k"), listOf(host, machine, job, token))
            gate?.await()
            return results[polls++.coerceAtMost(results.lastIndex)]()
        }

        override suspend fun moveTargets(address: String): List<String> = call("machines").let { listOf("beta", "gamma") }
        override suspend fun pendingMessages(address: String): List<PendingMessage> = call("pending").let { messages }
        override suspend fun discardMessage(address: String, id: String): String = call("discard $id").also { messages = messages.filter { it.id != id } }
        override suspend fun listEndedMains(onProblem: (String) -> Unit): List<AppEndedMain> = call("ended").let { ended }
        override suspend fun resumeMain(host: String, coreAddress: String, cwd: String): String {
            call("resume $coreAddress $cwd")
            return "$host t9"
        }
    }

    // Everything runs where it's called, and jobs are asked about without a pause.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val said = mutableListOf<String>()
    private val opened = mutableListOf<String>()
    private val made = mutableListOf<String>()
    private val pins = mutableListOf<Pair<String, Boolean>>()

    @AfterTest
    fun stop() = scope.cancel()

    private fun model(fake: Fake, jobMs: Long = 300_000, pin: suspend (String, Boolean) -> Unit = { a, on -> pins += a to on }) =
        TeamActionsViewModel(fake, pin, made::add, scope, pollMs = 0, jobMs = jobMs).also { vm ->
            scope.launch { vm.notices.collect { said += it } }
            scope.launch { vm.opened.collect { opened += it } }
        }

    private fun opened(fake: Fake, jobMs: Long = 300_000) = model(fake, jobMs).also { assertTrue(it.open(address)) }

    private val TeamActionsViewModel.now get() = assertNotNull(sheet.value)
    private val TeamActionsViewModel.controls get() = now.controls

    // ---- What there is

    @Test
    fun aPlainAgentKeepsItsMenu() {
        val fake = Fake(main(facts = null))
        assertFalse(model(fake).open(address))
        // Nor without herdr-agents on its machine, or before it answered.
        fake.session.value = session(main())
        for (apis in listOf<Map<MachineKey, AgentsApi?>>(mapOf((alpha.id to null) to null), emptyMap())) {
            fake.apis.value = apis
            assertFalse(model(fake).open(address))
        }
        assertFalse(model(fake).open("${alpha.id} t8"))
    }

    @Test
    fun anIdleMainCanDoItAll() {
        val c = opened(Fake(main())).controls
        assertTrue(listOf(c.reload, c.handoff, c.move, c.pending, c.stop).all { it.on } && c.discard)
        assertFalse(c.answer)
    }

    @Test
    fun aMachineOnlyOffersWhatItsVersionHas() {
        val fake = Fake(main())
        fake.apis.value = mapOf((alpha.id to null) to AgentsApi("0.1.0", setOf("question", "limits", "control")))
        val c = opened(fake).controls
        assertTrue(c.reload.on)
        assertFalse(c.handoff.shown || c.move.shown || c.pending.shown || c.stop.shown || c.discard)
        // Starting a job without being able to ask about it is no use.
        fake.apis.value = mapOf((alpha.id to null) to AgentsApi("0.1.1", setOf("control-start")))
        assertFalse(opened(fake).controls.handoff.shown)
    }

    @Test
    fun aHelperIsItsLeadsToControlButYoursToStop() {
        val vm = model(Fake(main(), helper()))
        assertTrue(vm.open("${alpha.id} t2"))
        val c = vm.controls
        assertFalse(c.reload.shown || c.handoff.shown || c.move.shown)
        assertTrue(c.stop.on && c.pending.on)
    }

    @Test
    fun whatItsDoingSaysWhatCanBeDone() {
        fun controls(t: Terminal, connection: Connection = Connection.Connected): TeamControls {
            val s = session(t, connection = connection)
            return controlsOf(s.terminals.single(), s.team.byAddress[address], everything)
        }
        for (busy in listOf("working", "blocked")) controls(main(busy)).let {
            assertFalse(it.reload.on || it.handoff.on || it.move.on, busy)
            assertTrue(it.stop.on, busy)
        }
        val asking = controls(main("working", own.copy(question = "q1")))
        assertTrue(asking.answer && !asking.reload.on)
        for (f in listOf(own.copy(move = "beta"), own.copy(stopped = true), own.copy(arriving = true), own.copy(pid = null), own.copy(session = null))) {
            controls(main(facts = f)).let { assertFalse(it.reload.on || it.handoff.on || it.move.on || it.stop.on, "$f") }
        }
        assertFalse(controls(main(facts = own.copy(session = null))).pending.on)
        controls(main(), Connection.Lost).let { assertFalse(it.reload.on || it.stop.on || it.pending.on) }
        for (none in listOf(emptyList(), listOf("none"), listOf("claude"))) assertFalse(controls(main(facts = own.copy(harnesses = none))).handoff.on, "$none")
    }

    @Test
    fun noHandingOffWithHelpers() {
        val fake = Fake(main(), helper())
        val vm = opened(fake)
        assertEquals("Stop or wait for helpers first", vm.controls.handoff.why)
        vm.handoff()
        assertNull(vm.now.panel)
        // They take the move along.
        assertTrue(vm.controls.move.on)
        fake.session.value = session(main())
        assertTrue(vm.controls.handoff.on)
    }

    // ---- At once

    @Test
    fun openAndPinCloseTheSheet() {
        val vm = opened(Fake(main()))
        vm.openTerminal()
        assertEquals(listOf(address), opened)
        assertNull(vm.sheet.value)
        // It was there before: only watched.
        assertEquals(emptyList(), made)
        vm.open(address)
        vm.togglePin()
        assertEquals(listOf(address to true), pins)
        assertNull(vm.sheet.value)
        val failing = model(Fake(main())) { _, _ -> error("no room") }
        failing.open(address)
        failing.togglePin()
        assertEquals(listOf("Could not pin it: no room"), said)
    }

    @Test
    fun reloadingSaysHowItWentInTheSheet() {
        val fake = Fake(main())
        val vm = opened(fake)
        vm.reload()
        assertEquals(listOf("reload $address 1 s1 4"), fake.calls)
        assertEquals(TeamWork("Reloaded.", running = false), vm.now.work)
        fake.failure = IllegalStateException("The agent changed or is no longer idle.")
        vm.reload()
        assertEquals(TeamWork("The agent changed or is no longer idle.", running = false, failed = true), vm.now.work)
        // The line dropped with it on its way: nobody knows.
        fake.failure = RpcError("machine.exec", "lost the core", "lost")
        vm.reload()
        assertTrue(vm.now.work!!.text.startsWith("Not confirmed: "))
        assertEquals(emptyList(), said)
        // Read once.
        vm.close()
        vm.open(address)
        assertNull(vm.now.work)
    }

    // ---- Jobs

    @Test
    fun handingOffTakesItsPick() {
        val fake = Fake(main())
        val vm = opened(fake)
        vm.confirmHandoff()
        assertEquals(emptyList(), fake.calls)
        vm.handoff()
        // Not to itself.
        assertEquals(TeamPanel.Handoff(listOf("codex", "pi"), "codex"), vm.now.panel)
        vm.handoffTo("claude")
        vm.handoffTo("pi")
        fake.results = listOf({ ControlOutcome(false) }, { ControlOutcome(false) }, { ControlOutcome(true, true, "Handed off to pi (t9).") })
        vm.confirmHandoff()
        assertEquals(listOf("start $address 1 s1 4 [handoff, pi]"), fake.calls)
        assertEquals(3, fake.polls)
        assertEquals(TeamWork("Handed off to pi (t9).", running = false), vm.now.work)
        assertNull(vm.now.panel)
    }

    @Test
    fun aJobOutlivesItsSheet() {
        val fake = Fake(main())
        val vm = opened(fake)
        vm.handoff()
        val gate = CompletableDeferred<Unit>().also { fake.gate = it }
        vm.confirmHandoff()
        assertEquals(TeamWork("Handing off to codex…"), vm.now.work)
        // One thing at a time.
        vm.reload()
        vm.stop()
        assertEquals(1, fake.calls.size)
        assertNull(vm.now.panel)
        vm.close()
        assertNull(vm.sheet.value)
        vm.open(address)
        assertTrue(vm.now.busy)
        vm.close()
        gate.complete(Unit)
        assertEquals(listOf("task t1: Handed off."), said)
        vm.open(address)
        assertNull(vm.now.work)
    }

    @Test
    fun itsLastWordShowsThoughTheAgentIsGone() {
        val fake = Fake(main())
        val vm = opened(fake)
        vm.handoff()
        val gate = CompletableDeferred<Unit>().also { fake.gate = it }
        vm.confirmHandoff()
        fake.session.value = session(agent("t9", "idle"))
        assertTrue(vm.now.gone && vm.now.busy)
        gate.complete(Unit)
        assertEquals("Handed off.", vm.now.work?.text)
    }

    @Test
    fun aFailedJobSaysWhy() {
        val fake = Fake(main()).apply { results = listOf { ControlOutcome(true, false, "No machine beta.") } }
        val vm = opened(fake)
        vm.handoff()
        vm.confirmHandoff()
        assertEquals(TeamWork("No machine beta.", running = false, failed = true), vm.now.work)
    }

    @Test
    fun herdrAgentsOwnErrorEndsTheWait() {
        val fake = Fake(main()).apply { results = listOf({ ControlOutcome(false) }, { error("Control stopped without a result.") }) }
        val vm = opened(fake)
        vm.handoff()
        vm.confirmHandoff()
        assertEquals(2, fake.polls)
        assertEquals(TeamWork("Control stopped without a result.", running = false, failed = true), vm.now.work)
    }

    @Test
    fun aFewLostCallsAreNoAnswer() {
        val lost = { throw RpcError("machine.exec", "lost the core", "lost") }
        val fake = Fake(main())
        // Two, an answer, two more, and it's done.
        fake.results = listOf(lost, lost, { ControlOutcome(false) }, lost, lost, { ControlOutcome(true, true, "Done.") })
        val vm = opened(fake)
        vm.handoff()
        vm.confirmHandoff()
        assertEquals(TeamWork("Done.", running = false), vm.now.work)

        fake.polls = 0
        fake.results = listOf(lost)
        vm.handoff()
        vm.confirmHandoff()
        assertEquals(3, fake.polls)
        assertTrue(vm.now.work!!.failed)
        assertTrue(vm.now.work!!.text.startsWith("Lost sight of it: "))
    }

    @Test
    fun aHostThatsAwayIsWaitedFor() {
        val away = { throw NotConnectedException(alpha.id) }
        val fake = Fake(main()).apply { results = List(6) { away } + { ControlOutcome(true, true, "Done.") } }
        val vm = opened(fake)
        vm.handoff()
        vm.confirmHandoff()
        assertEquals("Done.", vm.now.work?.text)
    }

    @Test
    fun aJobIsntWaitedForForever() {
        val fake = Fake(main()).apply { results = listOf { ControlOutcome(false) } }
        val vm = opened(fake, jobMs = 0)
        vm.handoff()
        vm.confirmHandoff()
        assertTrue(vm.now.work!!.failed)
        assertTrue(vm.now.work!!.text.startsWith("No answer after"))
    }

    @Test
    fun movingTakesAMachineAndAFolder() {
        val fake = Fake(main())
        val vm = opened(fake)
        vm.move()
        assertEquals(TeamPanel.Move(listOf("beta", "gamma"), "", "/code/app"), vm.now.panel)
        vm.confirmMove()
        vm.moveTo("beta")
        vm.moveFolder(" ")
        vm.confirmMove()
        assertEquals(listOf("machines"), fake.calls)
        // One the list doesn't have is fine too.
        vm.moveTo(" delta ")
        vm.moveFolder("/code/a b")
        vm.confirmMove()
        assertEquals("start $address 1 s1 4 [move-to-machine, delta, /code/a b]", fake.calls.last())
    }

    @Test
    fun withoutAListYouTypeTheMachine() {
        val fake = Fake(main()).apply { failure = IllegalStateException("no hc") }
        val vm = opened(fake)
        vm.move()
        assertEquals(emptyList(), assertIs<TeamPanel.Move>(vm.now.panel).targets)
        assertNull(vm.now.work)
    }

    // ---- Stop

    @Test
    fun stoppingAsksWithHowManyGoAlong() {
        val fake = Fake(main())
        val vm = opened(fake)
        vm.stop()
        assertEquals(TeamPanel.Stop("Stop task t1?"), vm.now.panel)
        fake.session.value = session(main(), helper())
        assertEquals(TeamPanel.Stop("Stop task t1 and 1 helper below it?"), vm.now.panel)
        fake.session.value = session(main(), helper(), helper("t3", parent = "t2", lead = "ht2"))
        assertEquals(TeamPanel.Stop("Stop task t1 and 2 helpers below it?"), vm.now.panel)
        assertEquals(emptyList(), fake.calls)
        vm.confirmStop()
        assertEquals(listOf("stop $address 1 s1"), fake.calls)
        assertNull(vm.sheet.value)
        assertEquals(listOf("task t1: Stopped t1."), said)
    }

    @Test
    fun aFailedStopKeepsTheSheet() {
        val fake = Fake(main("working")).apply { failure = IllegalStateException("t2 didn't stop.") }
        val vm = opened(fake)
        vm.confirmStop()
        assertEquals(emptyList(), fake.calls)
        vm.stop()
        vm.confirmStop()
        assertEquals(TeamWork("t2 didn't stop.", running = false, failed = true), vm.now.work)
    }

    @Test
    fun whatYouConfirmIsForTheAgentYouSaw() {
        val fake = Fake(main())
        val vm = opened(fake)
        vm.stop()
        // Another conversation in the same terminal.
        fake.session.value = session(main(facts = own.copy(session = "s9")))
        assertNull(vm.now.panel)
        assertTrue(vm.now.work!!.failed)
        vm.confirmStop()
        // It took a turn: not what you were handing off.
        vm.handoff()
        assertNull(vm.now.work)
        fake.session.value = session(main(facts = own.copy(session = "s9", turn = 5)))
        assertNull(vm.now.panel)
        vm.confirmHandoff()
        assertEquals(emptyList(), fake.calls)
        // A stop doesn't mind its turns.
        vm.stop()
        fake.session.value = session(main("working", own.copy(session = "s9", turn = 6)))
        assertIs<TeamPanel.Stop>(vm.now.panel)
    }

    @Test
    fun awayItKeepsWhatYouFilledInButCantBeConfirmed() {
        val fake = Fake(main())
        val vm = opened(fake)
        vm.move()
        vm.moveTo("beta")
        fake.apis.value = emptyMap()
        fake.session.value = session(main(), connection = Connection.Lost)
        assertEquals("beta", assertIs<TeamPanel.Move>(vm.now.panel).machine)
        vm.confirmMove()
        assertEquals(listOf("machines"), fake.calls)
        fake.session.value = session(main())
        vm.confirmMove()
        assertEquals(2, fake.calls.size)
    }

    // ---- Pending messages

    @Test
    fun discardingAsksThenLooksAgain() {
        val fake = Fake(main())
        val vm = opened(fake)
        val panel = { assertIs<TeamPanel.Pending>(vm.now.panel) }
        vm.pending()
        assertEquals(listOf("m1", "m2"), panel().messages?.map { it.id })
        vm.confirmDiscard()
        vm.askDiscard("m1")
        vm.askDiscard(null)
        vm.confirmDiscard()
        assertEquals(listOf("pending"), fake.calls)
        vm.askDiscard("m2")
        assertEquals("m2", panel().asking)
        vm.confirmDiscard()
        assertEquals(listOf("pending", "discard m2", "pending"), fake.calls)
        assertEquals(listOf("m1"), panel().messages?.map { it.id })
        assertFalse(panel().loading || panel().discarding != null || panel().asking != null)
        // Refused: why, and the list as it was.
        fake.failure = IllegalStateException("No such pending message.")
        vm.askDiscard("m1")
        vm.confirmDiscard()
        assertEquals("No such pending message.", panel().error)
        assertEquals(1, panel().messages?.size)
        vm.pending()
        assertNull(vm.now.panel)
    }

    // ---- Mains that ended

    private fun ended(name: String = "", cwd: String = "/code/app", harness: String = "codex") =
        AppEndedMain("${alpha.id} t5", alpha.id, "alpha", EndedMain("t5", "s5", harness, name, cwd, ModelInfo("gpt", "high"), 10, 1))

    @Test
    fun anEndedMainsNameElseItsFolderElseItsCli() {
        assertEquals(listOf("fix it", "app", "codex"), listOf(ended("fix it"), ended(), ended(cwd = "")).map { it.title })
    }

    @Test
    fun resumeIsOnlyThereWhereAMachineCan() {
        val fake = Fake(main())
        val vm = model(fake)
        assertTrue(vm.canResume.value)
        fake.apis.value = mapOf((alpha.id to null) to AgentsApi("0.1.0", setOf("question")))
        assertFalse(vm.canResume.value)
    }

    @Test
    fun aResumedMainOpensOnceItsListedFittedToThisPhone() {
        val fake = Fake(main()).apply { ended = listOf(ended()) }
        val vm = model(fake)
        val gate = CompletableDeferred<Unit>().also { fake.gate = it }
        vm.openResume()
        assertTrue(vm.resume.value!!.loading)
        gate.complete(Unit)
        assertEquals(fake.ended, vm.resume.value?.mains)
        assertFalse(vm.resume.value!!.loading)
        vm.resume(fake.ended[0])
        // Twice would bring it back twice.
        vm.resume(fake.ended[0])
        assertEquals(listOf("ended", "resume t5 /code/app"), fake.calls)
        assertEquals("s5", vm.resume.value?.resuming)
        assertEquals(listOf("${alpha.id} t9"), made)
        assertEquals(emptyList(), opened)
        fake.session.value = session(main(), agent("t9", null))
        assertEquals(listOf("${alpha.id} t9"), opened)
        assertNull(vm.resume.value)
    }

    @Test
    fun resumesFailuresShowInItsSheet() {
        val fake = Fake(main()).apply { failure = IllegalStateException("lost") }
        val vm = model(fake)
        vm.openResume()
        assertEquals("lost" to false, vm.resume.value?.let { it.error to it.loading })
        fake.failure = null
        fake.ended = listOf(ended())
        vm.loadEnded()
        assertNull(vm.resume.value?.error)
        fake.failure = IllegalStateException("this core can't terminal.run")
        vm.resume(fake.ended[0])
        assertEquals("this core can't terminal.run" to null, vm.resume.value?.let { it.error to it.resuming })
        assertEquals(emptyList(), made + opened)
    }

    @Test
    fun aDueMainWaitsUntilIdleAndSheetCarriesTeamNode() {
        val due = main("idle", facts = own.copy(turn = 4, due = 4))
        val vm = opened(Fake(due))
        assertEquals("Wait until it's idle", vm.controls.reload.why)
        assertEquals("Wait until it's idle", vm.controls.move.why)

        val waitingVm = opened(Fake(main("idle"), helper().copy(facts = facts("ht2", lead = "s1").copy(background = true))))
        assertTrue(waitingVm.now.node?.waiting == true)
    }
}
