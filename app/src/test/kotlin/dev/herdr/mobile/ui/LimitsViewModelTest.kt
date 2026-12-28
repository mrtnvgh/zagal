package dev.herdr.mobile.ui

import dev.herdr.mobile.session.LimitsSource
import dev.herdr.mobile.session.MachineTarget
import herdr.core.LimitProvider
import herdr.core.LimitWindow
import herdr.core.programNamed
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LimitsViewModelTest {
    private val alpha = MachineTarget("a", null, "alpha")
    private val beta = MachineTarget("a", "beta", "beta")

    private fun provider(id: String, vararg windows: LimitWindow, status: String = "ok") =
        LimitProvider(id, id, status = status, windows = windows.toList())

    private inner class Fake(vararg machines: MachineTarget) : LimitsSource {
        override val limitsTargets = MutableStateFlow(machines.toList())
        val calls = mutableListOf<String>()
        var answer = listOf(provider("claude", LimitWindow("5h", 10.0)))
        var failure: Exception? = null
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun fetchLimits(host: String, fresh: Boolean, machine: String?): List<LimitProvider> {
            calls += (machine ?: host) + if (fresh) " fresh" else ""
            gate?.await()
            failure?.let { throw it }
            return answer
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private var now = 1_000_000L

    @AfterTest
    fun stop() = scope.cancel()

    // A clock that never ticks by itself, unless told to.
    private fun model(fake: Fake, tickMs: Long = 3_600_000) = LimitsViewModel(fake, scope, tickMs) { now }

    // ---- The desktop's rules

    @Test
    fun plansWarnAtSixtyAndEightyFive() {
        assertEquals(
            listOf(Heat.Normal, Heat.Normal, Heat.Warm, Heat.Warm, Heat.Hot, Heat.Hot),
            listOf(0.0, 59.9, 60.0, 84.9, 85.0, 120.0).map(Heat::of),
        )
    }

    @Test
    fun antigravitysThirdPartyWindowsAreHidden() {
        val windows = arrayOf(LimitWindow("Gemini 7d", 5.0), LimitWindow("3p", 99.0), LimitWindow("3P 5h", 98.0), LimitWindow("third-party 7d", 97.0), LimitWindow("Gemini 5h", 40.0), LimitWindow("3pm", 1.0))
        for (id in listOf("agy", "antigravity")) {
            val p = provider(id, *windows)
            assertEquals(listOf("Gemini 7d", "Gemini 5h", "3pm"), p.shownWindows.map { it.tag })
            assertEquals(40.0, p.peak)
            assertEquals(listOf("Gemini 5h", "Gemini 7d"), p.mainWindows.map { it.tag })
        }
        // Only its own.
        assertEquals(99.0, provider("claude", *windows).peak)
        assertNull(provider("agy", LimitWindow("3p", 9.0)).peak)
    }

    @Test
    fun thePlansNameWithoutItsBrand() {
        fun plan(s: String?) = LimitProvider(plan = s).shortPlan
        assertEquals("Ultra", plan("Google AI Ultra"))
        assertEquals("Max 20x", plan("Claude Max 20x"))
        assertEquals("Pro", plan("Pro"))
        assertNull(plan(" "))
        assertNull(plan(null))
    }

    @Test
    fun everyProviderHasItsIcon() {
        for (id in listOf("claude", "codex", "agy", "ollama")) assertNotNull(programNamed(id)?.icon, id)
    }

    // ---- Resets

    @Test
    fun aResetCountsDownToItsTime() {
        val w = LimitWindow("5h", 50.0, resetIn = "9d", resetsAt = 10_000)
        assertEquals("2h 5m", w.resetsIn(askedS = 0, nowS = 10_000 - 7_500))
        assertEquals("1m", w.resetsIn(0, 9_999))
        // Started over: the time it had says nothing now, nor does what was left.
        assertNull(w.resetsIn(0, 10_000))
        assertNull(LimitWindow("5h", 0.0, resetsAt = 10_000).resetsIn(0, 20_000))
    }

    @Test
    fun withoutATimeItCountsDownFromWhenItWasAsked() {
        fun left(resetIn: String?, passed: Long) = LimitWindow("7d", 1.0, resetIn).resetsIn(5_000, 5_000 + passed)
        assertEquals("5d 23h", left("5d 23h", 0))
        assertEquals("5d 22h", left("5d 23h", 3_600))
        assertEquals("2h 15m", left("2h 15m", 0))
        assertEquals("1h 45m", left("2h 15m", 1_800))
        assertEquals("10m", left("40m", 1_800))
        assertNull(left("40m", 2_400))
        // Words we can't count are shown as they are.
        assertEquals("tomorrow", left("tomorrow", 9_999))
        assertNull(left("", 0))
        assertNull(left(null, 0))
        assertNull(parseLeft("soon"))
    }

    // ---- Asking

    @Test
    fun nothingShowsWithoutAMachineThatCanSay() {
        val fake = Fake()
        val vm = model(fake)
        vm.watch()
        vm.open()
        vm.refresh()
        assertFalse(vm.state.value.available)
        assertFalse(vm.state.value.open)
        assertEquals(emptyList(), fake.calls)
    }

    @Test
    fun askedOnceAsItsThereThenEveryFiveMinutesWhileWatched() {
        val fake = Fake()
        val vm = model(fake)
        fake.limitsTargets.value = listOf(alpha)
        assertEquals(listOf("a"), fake.calls)
        assertEquals("claude", vm.state.value.providers.single().id)
        // A reconnect alone is no reason to ask again.
        fake.limitsTargets.value = emptyList()
        fake.limitsTargets.value = listOf(alpha)
        now += 299
        vm.watch()
        assertEquals(1, fake.calls.size)
        vm.unwatch()
        now += 1
        assertEquals(1, fake.calls.size)
        vm.watch()
        assertEquals(listOf("a", "a"), fake.calls)
    }

    @Test
    fun theClockTicksOnlyWhileWatched() = runBlocking {
        withTimeout(10_000) {
            val fake = Fake(alpha)
            val vm = model(fake, tickMs = 5)
            // Two places at once: the strip and the sheet.
            vm.watch()
            vm.watch()
            vm.unwatch()
            now += 30
            vm.state.first { it.nowS == now }
            now += 300
            vm.state.first { it.askedS == now }
            assertEquals(2, fake.calls.size)
            vm.unwatch()
        }
    }

    @Test
    fun youCanAskTheProvidersThemselves() {
        val fake = Fake(alpha)
        val vm = model(fake)
        val gate = CompletableDeferred<Unit>().also { fake.gate = it }
        vm.refresh()
        assertTrue(vm.state.value.loading)
        assertEquals("claude", vm.state.value.providers.single().id)
        // Once is enough.
        vm.refresh()
        fake.answer = listOf(provider("codex", LimitWindow("7d", 1.0)))
        gate.complete(Unit)
        assertEquals(listOf("a", "a fresh"), fake.calls)
        assertFalse(vm.state.value.loading)
        assertEquals("codex", vm.state.value.providers.single().id)
    }

    @Test
    fun aFailureKeepsTheNumbersAndSaysWhy() {
        val fake = Fake(alpha)
        val vm = model(fake)
        fake.failure = IllegalStateException("no network")
        vm.refresh()
        assertEquals("no network", vm.state.value.error)
        assertEquals("claude", vm.state.value.providers.single().id)
        assertFalse(vm.state.value.loading)
        fake.failure = null
        vm.refresh()
        assertNull(vm.state.value.error)
    }

    @Test
    fun providersInTheirOrderUnlessTheyHaveNothingToSay() {
        val fake = Fake().apply {
            answer = listOf(provider("ollama", status = "needs-login"), provider("x", status = ""), provider("claude", LimitWindow("5h", 1.0), status = ""))
        }
        val vm = model(fake)
        fake.limitsTargets.value = listOf(alpha)
        assertEquals(listOf("ollama", "claude"), vm.state.value.providers.map { it.id })
    }

    @Test
    fun theMachineYouPickedWhileItsThere() {
        val fake = Fake(alpha, beta)
        val vm = model(fake)
        assertEquals(alpha, vm.state.value.machine)
        fake.answer = listOf(provider("agy", LimitWindow("Gemini 5h", 1.0)))
        vm.pick(beta)
        assertEquals(beta to "agy", vm.state.value.let { it.machine to it.providers.single().id })
        // Gone, the other one's numbers show, without asking again.
        fake.limitsTargets.value = listOf(alpha)
        assertEquals(alpha to "claude", vm.state.value.let { it.machine to it.providers.single().id })
        fake.limitsTargets.value = listOf(alpha, beta)
        assertEquals(beta, vm.state.value.machine)
        assertEquals(listOf("a", "beta"), fake.calls)
    }

    @Test
    fun theSheetClosesWithItsLastMachine() {
        val fake = Fake(alpha)
        val vm = model(fake)
        vm.open()
        assertTrue(vm.state.value.open)
        fake.limitsTargets.value = emptyList()
        assertFalse(vm.state.value.open)
        // It doesn't pop up again by itself.
        fake.limitsTargets.value = listOf(alpha)
        assertFalse(vm.state.value.open)
    }
}
