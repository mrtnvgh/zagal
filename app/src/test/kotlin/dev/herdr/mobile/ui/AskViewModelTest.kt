package dev.herdr.mobile.ui

import dev.herdr.mobile.agent
import dev.herdr.mobile.facts
import dev.herdr.mobile.session.Host
import dev.herdr.mobile.session.Session
import dev.herdr.mobile.session.Surveys
import dev.herdr.mobile.session.merge
import dev.herdr.mobile.snapshot
import herdr.core.AskTarget
import herdr.core.Connection
import herdr.core.Machine
import herdr.core.Reach
import herdr.core.RpcError
import herdr.core.Survey
import herdr.core.SurveyAnswer
import herdr.core.SurveyOption
import herdr.core.SurveyQuestion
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AskViewModelTest {
    private val alpha = Host(id = "dev@alpha.test:22", user = "dev", host = "alpha.test")
    private val beta = Host(id = "dev@beta.test:22", user = "dev", host = "beta.test")
    private val address = "${alpha.id} t1"

    private val options = listOf(SurveyOption("Yes"), SurveyOption("No"), SurveyOption("Later"))
    private val single = SurveyQuestion("Ship it?", "Ship", options = options)
    private val multi = SurveyQuestion("Which ones?", multiSelect = true, options = options)

    private fun asking(question: String?, connection: Connection = Connection.Connected) = merge(
        listOf(alpha to snapshot(agent("t0", "idle"), agent("t1", if (question == null) "working" else "blocked", facts = facts("s1", question = question)), connection = connection)),
        idle = false,
    )

    private inner class Fake(var questions: List<SurveyQuestion>) : Surveys {
        override val session = MutableStateFlow(asking("q1"))
        val calls = mutableListOf<String>()
        var answers: List<SurveyAnswer>? = null
        var failure: Exception? = null
        var gate: CompletableDeferred<Unit>? = null

        private suspend fun call(what: String, address: String, target: AskTarget) {
            assertEquals(address, target.address)
            calls += what
            gate?.await()
            failure?.let { throw it }
        }

        override suspend fun loadSurvey(address: String, target: AskTarget): Survey {
            call("get", address, target)
            return Survey(target.question, questions)
        }

        override suspend fun answerSurvey(address: String, target: AskTarget, answers: List<SurveyAnswer>) {
            call("answer", address, target)
            this.answers = answers
        }

        override suspend fun cancelSurvey(address: String, target: AskTarget) = call("cancel", address, target)
    }

    // Everything runs where it's called: what a tap does is there when it returns.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val said = mutableListOf<String>()

    @AfterTest
    fun stop() = scope.cancel()

    private fun model(fake: Fake) = AskViewModel(fake, scope).also { vm -> scope.launch { vm.notices.collect { said += it } } }
    private fun opened(fake: Fake) = model(fake).also { it.open(address) }

    private val AskViewModel.form get() = assertNotNull(sheet.value).form
    private val AskViewModel.step get() = assertNotNull(form.step)

    @Test
    fun oneChoiceOrYourOwnWordsNotBoth() {
        val vm = opened(Fake(listOf(single)))
        assertEquals("Claude Code · t1 · @alpha", vm.form.title)
        assertFalse(vm.form.canSubmit)
        vm.choose(0)
        vm.choose(2)
        assertEquals(listOf(2) to "", vm.step.selected to vm.step.text)
        // Blank isn't an answer: the choice stays.
        vm.type("  ")
        assertEquals(listOf(2), vm.step.selected)
        vm.type("Friday")
        assertEquals(emptyList<Int>() to "Friday", vm.step.selected to vm.step.text)
        vm.choose(1)
        assertEquals(listOf(1) to "", vm.step.selected to vm.step.text)
        vm.choose(7)
        assertEquals(listOf(1), vm.step.selected)
    }

    @Test
    fun severalChoicesAndYourOwnWordsTogether() {
        val fake = Fake(listOf(multi))
        val vm = opened(fake)
        vm.choose(2)
        vm.choose(0)
        vm.choose(1)
        vm.choose(1)
        vm.type("and docs")
        assertEquals(listOf(0, 2) to "and docs", vm.step.selected to vm.step.text)
        vm.advance()
        assertEquals(listOf(SurveyAnswer(listOf(0, 2), "and docs")), fake.answers)
        assertNull(vm.sheet.value)
        assertEquals(emptyList(), said)
    }

    @Test
    fun yourOwnWordsAreMeasuredInUtf8Bytes() {
        val vm = opened(Fake(listOf(multi)))
        vm.choose(0)
        for ((fits, over) in listOf(
            "a".repeat(8192) to "a".repeat(8193),
            "é".repeat(4096) to "é".repeat(4096) + "a",
            // Four bytes each, two chars.
            "🐎".repeat(2048) to "🐎".repeat(2048) + "a",
            "€".repeat(2730) + "ab" to "€".repeat(2731),
        )) {
            vm.type(fits)
            assertFalse(vm.step.tooLong)
            assertTrue(vm.form.canSubmit)
            vm.type(over)
            assertTrue(vm.step.tooLong)
            // Not even with a choice made.
            assertFalse(vm.step.filled || vm.form.canSubmit || vm.form.canAdvance)
        }
    }

    @Test
    fun stepsGoForthAndBackAndSubmitOnceAllAreAnswered() {
        val fake = Fake(listOf(single, multi))
        val vm = opened(fake)
        vm.advance()
        assertEquals(0, vm.form.tab)
        vm.select(1)
        vm.choose(0)
        // The first one isn't answered.
        assertFalse(vm.form.canAdvance)
        vm.back()
        vm.type("Friday")
        vm.advance()
        assertTrue(vm.form.last && vm.form.canSubmit)
        vm.advance()
        assertEquals(listOf(SurveyAnswer(emptyList(), "Friday"), SurveyAnswer(listOf(0), "")), fake.answers)
    }

    @Test
    fun closingKeepsWhatYouFilledIn() {
        val fake = Fake(listOf(single, multi))
        val vm = opened(fake)
        vm.type("Friday")
        vm.advance()
        vm.choose(1)
        vm.close()
        assertNull(vm.sheet.value)
        vm.open(address)
        assertEquals(1, vm.form.tab)
        assertEquals(listOf("Friday", ""), vm.form.steps.map { it.text })
        assertEquals(listOf(1), vm.step.selected)
        assertEquals(listOf("get"), fake.calls)

        // It belongs to that question: the next one starts empty.
        vm.close()
        fake.session.value = asking("q2")
        vm.open(address)
        assertFalse(vm.form.steps.any { it.filled })
        assertEquals(emptyList(), said)
    }

    @Test
    fun answeredElsewhereItClosesAndSaysSo() {
        for (now in listOf(asking(null), asking("q2"), merge(listOf(alpha to snapshot(agent("t0", "idle"))), idle = false))) {
            said.clear()
            val fake = Fake(listOf(single))
            val vm = opened(fake)
            vm.choose(0)
            fake.session.value = now
            assertNull(vm.sheet.value)
            assertEquals(listOf(STALE_QUESTION), said)
        }
    }

    @Test
    fun aStaleReplyClosesAnyOtherIsShownAndNeverTriedAgain() {
        val fake = Fake(listOf(single))
        val vm = opened(fake)
        vm.choose(0)
        fake.failure = IllegalStateException("Delivery uncertain. Check the terminal, then cancel to dismiss.")
        vm.submit()
        assertEquals("Delivery uncertain. Check the terminal, then cancel to dismiss.", vm.form.error)
        assertTrue(vm.form.canCancel)
        fake.session.value = asking("q1", Connection.Lost)
        fake.session.value = asking("q1")
        assertEquals(listOf("get", "answer"), fake.calls)

        fake.failure = RpcError("machine.exec", "lost the core", "lost")
        vm.submit()
        assertTrue(vm.form.error!!.startsWith("Delivery uncertain"))

        fake.failure = IllegalStateException("The question changed or was answered elsewhere.")
        vm.submit()
        assertNull(vm.sheet.value)
        assertEquals(listOf(STALE_QUESTION), said)
    }

    @Test
    fun itsOwnAnswerIsNotSomeoneElses() {
        val fake = Fake(listOf(single))
        val vm = opened(fake)
        vm.choose(0)
        fake.gate = CompletableDeferred()
        vm.submit()
        assertEquals(AskWork.Sending, vm.form.work)
        // The label says it's answered before the reply does.
        fake.session.value = asking(null)
        assertNotNull(vm.sheet.value)
        fake.gate!!.complete(Unit)
        assertNull(vm.sheet.value)
        assertEquals(emptyList(), said)
    }

    @Test
    fun aHostThatDropsKeepsTheDraftButTakesNoAnswer() {
        val fake = Fake(listOf(single))
        val vm = opened(fake)
        vm.type("Friday")
        fake.session.value = asking("q1", Connection.Lost)
        assertFalse(vm.form.online || vm.form.canSubmit)
        vm.submit()
        assertEquals("Friday", vm.step.text)
        fake.session.value = asking("q1")
        assertTrue(vm.form.canSubmit)
        assertEquals(listOf("get"), fake.calls)
    }

    @Test
    fun cancellingAsksOnceMore() {
        val fake = Fake(listOf(single))
        val vm = opened(fake)
        vm.confirmCancel()
        vm.cancel()
        assertTrue(vm.form.confirm)
        vm.keepAnswering()
        assertFalse(vm.form.confirm)
        vm.confirmCancel()
        assertEquals(listOf("get"), fake.calls)
        // Going on with it is a no too.
        vm.cancel()
        vm.choose(0)
        assertFalse(vm.form.confirm)
        vm.cancel()
        vm.confirmCancel()
        assertEquals(listOf("get", "cancel"), fake.calls)
        assertNull(vm.sheet.value)
    }

    @Test
    fun aLinkWaitsForItsHost() {
        val fake = Fake(listOf(single))
        fake.session.value = Session()
        val vm = model(fake)
        vm.open(address, "q1")
        assertNull(assertNotNull(vm.sheet.value).target)
        fake.session.value = asking("q1")
        assertEquals("Ship it?", vm.step.question.question)
        vm.close()
        vm.open(address, "q0")
        assertNull(vm.sheet.value)
        assertEquals(listOf(STALE_QUESTION), said)
    }

    @Test
    fun aQuestionReachedAnotherWayIsTheSameQuestion() {
        val fake = Fake(listOf(single))
        val viaBeta = beta to snapshot(
            agent("alpha/t1", "blocked", machine = "alpha", facts = facts("s1", question = "q1")),
            machines = listOf(Machine("beta", local = true, state = Reach.Connected), Machine("alpha", local = false, state = Reach.Connected)), core = "beta",
        )
        fake.session.value = merge(listOf(viaBeta), idle = false)
        val vm = model(fake)
        vm.open("${beta.id} alpha/t1")
        vm.type("Friday")
        fake.session.value = asking("q1")
        assertEquals(address to "Friday", vm.sheet.value?.target?.address to vm.step.text)
        assertEquals(emptyList(), said)
    }

    @Test
    fun aSurveyThatMakesNoSenseIsAnErrorToTryAgain() {
        val fake = Fake(emptyList())
        val vm = opened(fake)
        assertEquals("Invalid questionnaire.", vm.form.error)
        fake.questions = listOf(single)
        vm.load()
        assertEquals(1, vm.form.steps.size)
        assertNull(vm.form.error)
    }
}
