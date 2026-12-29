package herdr.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AgentsTest {
    /** A live terminal: `labels` without their `agents.`, `rest` as JSON fields. */
    private fun record(vararg labels: Pair<String, String>, rest: String = "") = TerminalRecord(
        JsonObject(
            compact.parseToJsonElement("""{"address":"t1","state":"live"${if (rest.isEmpty()) "" else ",$rest"}}""").jsonObject +
                ("labels" to JsonObject(labels.associate { (k, v) -> "agents.$k" to JsonPrimitive(v) })),
        ),
    )

    private fun state(state: String, msg: String? = null) =
        """"status":{"state":"$state","msg":${msg?.let { JsonPrimitive(it).toString() }}}"""

    @Test
    fun aModelsEffortIsTakenOffItsNameHoweverItIsWritten() {
        for ((written, name, effort) in listOf(
            Triple("qwen:120b:high", "qwen:120b", "high"),
            Triple("qwen:120b", "qwen:120b", null),
            Triple("GPT-5.2 (XHigh)", "GPT-5.2", "xhigh"),
            Triple("gpt-5-xhigh", "gpt-5", "xhigh"),
            Triple("Opus 4.5 high", "Opus 4.5", "high"),
            Triple("Gemini 3 Pro (High) · high", "Gemini 3 Pro", "high"),
            Triple("sonnet-low (high)", "sonnet-low", "high"), // a second one that differs is the name's
            Triple("  Sonnet \n 4.5 ", "Sonnet 4.5", null),
            Triple("high", "high", null),
            Triple("llama-flow", "llama-flow", null),
            Triple("", "", null),
        )) assertEquals(ModelInfo(name, effort), ModelInfo.of(written), written)
        assertEquals("qwen:120b · high", ModelInfo("qwen:120b", "high").text)
        assertEquals("", ModelInfo("", null).text)
    }

    @Test
    fun theLaunchSpecNamesTheModelUntilTheFirstFacts() {
        fun model(vararg l: Pair<String, String>) = factsOf(record(*l))!!.model
        assertEquals(ModelInfo("opus", "high"), model("as" to "claude/opus:high"))
        assertEquals(ModelInfo("qwen3:120b", null), model("as" to "pi/ollama-cloud/qwen3:120b"))
        assertEquals(ModelInfo("org/model", null), model("as" to "pi/org/model"))
        assertEquals(ModelInfo("Opus 4.5", null), model("as" to "claude/opus:high", "model" to "Opus 4.5"))
    }

    @Test
    fun contextSaysHowFullItIs() {
        val c = ContextUse.of("45678/200000")!!
        assertEquals("23%", c.text)
        assertEquals("46K / 200K tokens (23%)", c.summary)
        assertTrue(c.percent > 22.8 && c.percent < 22.9)
        assertEquals("999 / 1M tokens (0%)", ContextUse(999, 1_000_000).summary)
        assertEquals("1.5M / 2M tokens (75%)", ContextUse(1_500_000, 2_000_000).summary)
        for (bad in listOf(null, "", "1/0", "1", "a/b", "-1/5", "1/2/3", "99999999999999999999/5")) assertNull(ContextUse.of(bad), "$bad")
    }

    private val hook = arrayOf("started_ms" to "1000", "session" to "s", "harness" to "claude")
    private fun failed(turn: Int = 6, kind: String = "Quota") = "failure" to """["1000","s",$turn,"$kind"]"""

    // issues.rs: stop_failure_is_scoped_to_this_launch_session_and_turn
    @Test
    fun aHooksFailureOnlyCountsForItsLaunchSessionAndTurn() {
        fun of(state: String, vararg l: Pair<String, String>, turn: Int = 6) =
            failureOf(record(*l, rest = """"turn":$turn,${state(state)}"""))
        assertEquals(Failure.Quota, of("done", *hook, failed()))
        assertEquals(Failure.Quota, of("idle", *hook, failed()))
        assertEquals(Failure.Quota, of("error", *hook, failed()))
        assertNull(of("working", *hook, failed()))
        assertNull(of("done", *hook, failed(), turn = 7), "a later turn")
        assertNull(of("done", *hook, failed(), "started_ms" to "2000"), "another launch")
        assertNull(of("done", *hook, failed(), "session" to "other"), "another session")
        assertEquals(Failure.Rate, of("idle", *hook, failed(kind = "Rate"), "harness" to "agy"))
        for (h in listOf("codex", "pi")) {
            assertNull(of("idle", *hook, failed(), "harness" to h), "$h says error itself")
            assertEquals(Failure.Quota, of("error", *hook, failed(), "harness" to h))
        }
        assertNull(failureOf(record(*hook, failed(), rest = """"turn":6""")), "no status")
        for (bad in listOf("", "x", "{}", "[]", """["1000","s",6]""", """["1000","s","6","Quota"]""", """["1000","s",6,"Nope"]""", """[1000,"s",6,"Quota"]""", """["1000","s",6,[]]"""))
            assertNull(of("done", *hook, "failure" to bad), bad)
        assertNull(of("done", "harness" to "claude", "failure" to """["","",6,"Quota"]"""), "nothing to match")
    }

    // issues.rs: provider_failure_evidence_must_be_specific
    @Test
    fun onlyAnErrorsOwnMessageIsReadForWhatItWas() {
        fun of(msg: String) = failureOf(record(rest = state("error", msg)))
        for (msg in listOf(
            "429 Too Many Requests: {\"code\":\"insufficient_quota\"}",
            "You’ve hit your usage limit. Switch to another model now.",
            "You've reached your weekly quota limit. Resets Monday.",
            "You have exhausted your quota on this model.",
            "You've hit your monthly spend limit",
            "Credit balance is too low",
            "STOP_REASON_QUOTA_EXHAUSTED",
            "Quota exceeded",
        )) assertEquals(Failure.Quota, of(msg), msg)
        for (msg in listOf("429 Too Many Requests", "rate_limit_error", "Rate limit reached for requests per minute", "rate limit"))
            assertEquals(Failure.Rate, of(msg), msg)
        for (msg in listOf("Sign in required", "Invalid API key", "access token has expired", "not logged in"))
            assertEquals(Failure.Auth, of(msg), msg)
        for (msg in listOf("HTTP 429", "overloaded_error", "Disk quota exceeded", "could not load rate limits", "quota at 100%", ""))
            assertEquals(Failure.Other, of(msg), msg)
        assertNull(failureOf(record("harness" to "claude", rest = state("idle", "rate limit exceeded"))))
    }

    @Test
    fun failuresAreLabeledLikeTheDesktops() {
        assertEquals(
            listOf("quota" to "Quota exhausted", "rate" to "Rate limited", "auth" to "Authentication error", "err" to "Billing error", "err" to "Turn failed"),
            Failure.entries.map { it.label to it.text },
        )
        fun alert(msg: String?) = alertOf(record(rest = state("error", msg)))
        assertEquals(AgentAlert("rate", "Rate limited", AgentAlert.Kind.Failure), alert("429 too many requests"))
        assertEquals(AgentAlert("err", "Overloaded, try later", AgentAlert.Kind.Failure), alert("Overloaded,\n try later"))
        assertEquals(AgentAlert("err", "Turn failed", AgentAlert.Kind.Failure), alert(null))
    }

    @Test
    fun dialogsBlockFromTheirOwnRecordToo() {
        fun dialog(id: String, kind: String? = null, msg: String? = null) = alertOf(record(
            rest = """"status":{"state":"working"},"records":{"a":{"state":"idle"},"$id":{"state":"blocked","kind":${kind?.let { "\"$it\"" }},"msg":${msg?.let { "\"$it\"" }}}}""",
        ))!!.also { assertEquals(AgentAlert.Kind.Dialog, it.kind) }.let { it.label to it.text }
        assertEquals("trust" to "Needs you to trust the folder", dialog("startup/trust", "permission"))
        assertEquals("hooks" to "Needs you to review the hooks", dialog("startup/hooks", "permission"))
        assertEquals("update" to "Asks about an update", dialog("startup/update", "question"))
        assertEquals("perm" to "Needs your permission", dialog("tool", "permission"))
        assertEquals("auth" to "Run it?", dialog("login", "auth", "Run it?"))
        assertEquals("input" to "Needs your input", dialog("x", "elicitation"))
        assertEquals("input" to "Needs your input", dialog("x"))

        // The terminal's own status first.
        val both = record(rest = """"status":{"state":"blocked","kind":"auth"},"records":{"startup/trust":{"state":"blocked"}}""")
        assertEquals("", openDialog(both)?.id)
        assertEquals("auth", alertOf(both)?.label)
        // A dialog over a failure: only one of them can be acted on.
        assertEquals("perm", alertOf(record(rest = """"status":{"state":"error"},"records":{"x":{"state":"blocked","kind":"permission"}}"""))?.label)
        assertNull(openDialog(record(rest = state("error"))))
        assertNull(alertOf(record(rest = state("idle"))))
    }

    private val asking = arrayOf("question" to "q1", "pid" to "9", "session" to "s")

    @Test
    fun aQuestionWaitsUntilItIsAnswered() {
        assertEquals("q1", pendingQuestion(record(*asking)))
        assertEquals("q1", pendingQuestion(record(*asking, "answered" to "q0", "stopped" to "")))
        for (l in listOf("answered" to "q1", "role" to "~", "role" to "scout", "pid" to "", "session" to "", "stopped" to "1", "question" to ""))
            assertNull(pendingQuestion(record(*asking, l)), "$l")
        assertNull(pendingQuestion(record(*asking, rest = """"state":"finished"""")))
        assertEquals(AgentAlert("Ask", "Waiting for your answer", AgentAlert.Kind.Ask), alertOf(record(*asking, rest = state("blocked"))))
        assertEquals(AskTarget("beta/t1", "9", "s", "q1"), askTargetOf("beta/t1", record(*asking)))
        assertNull(askTargetOf("t1", record()))
    }

    @Test
    fun whatWaitsForYouIsBlockedWhateverTheProgramSays() {
        assertEquals(AgentState.Blocked, effectiveState(record(*asking, rest = state("working"))))
        assertEquals(AgentState.Blocked, effectiveState(record(rest = """"records":{"startup/trust":{"state":"blocked"}}""")))
        assertEquals(AgentState.Working, effectiveState(record(rest = state("working"))))
        assertEquals(AgentState.Error, effectiveState(record(rest = state("error"))))
        assertNull(effectiveState(record()))
    }

    @Test
    fun aMoveIsTold() {
        assertEquals(AgentAlert("→ beta", "Moving to @beta…", AgentAlert.Kind.Moving), alertOf(record("move" to "beta", rest = state("idle"))))
    }

    @Test
    fun factsAreTheLabelsRead() {
        val f = factsOf(record(
            "harness" to "claude", "role" to "scout", "session" to "s1", "lead" to "s0", "pid" to "42", "started_ms" to "1000",
            "model" to "Opus 4.5 (high)", "ctx" to "50/200", "cost" to "1.25", "task" to "Find\n the bug", "cwd" to "/src",
            "harnesses" to "claude,codex", "move" to "beta", "arriving" to "1", "stopped" to "1", "parked" to "1",
            "due" to "4", "background" to """["b1"]""", "answer" to "m1", "held" to "1",
            rest = """"turn":4,"cwd":"/home"""",
        ))
        assertEquals(
            AgentFacts(
                harness = "claude", role = "scout", session = "s1", lead = "s0", pid = "42", startedMs = 1000, turn = 4,
                model = ModelInfo("Opus 4.5", "high"), context = ContextUse(50, 200), cost = 1.25, task = "Find the bug",
                cwd = "/src", harnesses = listOf("claude", "codex"), move = "beta", arriving = true, stopped = true,
                parked = true, question = null, due = 4, background = true, answer = true, held = true,
            ),
            f,
        )
        assertTrue(f!!.isDue)
        assertFalse(factsOf(record("due" to "4", rest = """"turn":5"""))!!.isDue)
        assertNull(factsOf(record("due" to "nope", "pid" to "1"))!!.due)
        assertEquals("general", factsOf(record("role" to "~"))?.role)
        val main = assertNotNull(factsOf(record("harness" to "pi", "role" to "", rest = """"cwd":"/home"""")))
        assertNull(main.role)
        assertEquals("/home", main.cwd)
        assertEquals(emptyList(), main.harnesses)
        assertFalse(main.arriving || main.stopped || main.parked)
        assertEquals("q1", factsOf(record(*asking))?.question)
        assertNull(factsOf(record(*asking, "answered" to "q1"))?.question)
        assertNull(factsOf(record("cost" to "NaN", "pid" to "1"))?.cost)
        assertNull(factsOf(record()))
        assertNull(factsOf(record("session" to "")), "cleared")
        assertNull(factsOf(TerminalRecord(buildJsonObject { put("labels", buildJsonObject { put("herdr.pinned", "1") }) })))
    }

    private class Ran(val argv: List<String>, val on: String?, val input: String?, val timeout: Int?)

    /** herdr-agents on the other end: its args → code, stdout, stderr. */
    private suspend fun TestScope.agents(reply: (List<String>) -> Triple<Int, String, String>): Pair<List<Ran>, Client> {
        val ran = mutableListOf<Ran>()
        val core = FakeCore(this, mutableMapOf("machine.exec" to { p ->
            val argv = (p["argv"] as JsonArray).map { it.jsonPrimitive.content }
            ran += Ran(argv, p.string("on"), p.string("input")?.let { Base64.decode(it).decodeToString() }, p.long("timeout")?.toInt())
            assertEquals(listOf("env", "-u", "HERDR_AGENTS_ACTIVE", "herdr-agents"), argv.take(4))
            val (code, out, err) = reply(argv.drop(4))
            buildJsonObject {
                put("code", code)
                put("stdout", Base64.encode(out.encodeToByteArray()))
                put("stderr", Base64.encode(err.encodeToByteArray()))
                put("truncated", false)
                put("timed_out", false)
            }
        }))
        return ran to connect(core.duplex, dispatcher = StandardTestDispatcher(testScheduler))
    }

    private val survey = """{"id":"q1","questions":[
        {"question":"Where?","header":"Place","multiSelect":true,"options":[{"label":"Here","description":"d","preview":"p"},{"label":"There","new":1}]},
        {"question":"Sure?","options":[{"label":"Yes"},{"label":"No"}]}]}"""

    @Test
    fun aQuestionIsReadAnsweredAndCancelledOnItsOwnMachine() = runTest {
        val (ran, client) = agents { args -> Triple(0, if (args.last() == "get") "$survey\n" else "Answered.\n", "") }
        val target = AskTarget("beta/t7", "42", "s1", "q1")
        val got = loadSurvey(client, target)
        assertEquals(SurveyQuestion("Where?", "Place", true, listOf(SurveyOption("Here", "d", "p"), SurveyOption("There"))), got.questions[0])
        assertEquals(SurveyQuestion("Sure?", options = listOf(SurveyOption("Yes"), SurveyOption("No"))), got.questions[1])
        answerSurvey(client, target, listOf(SurveyAnswer(listOf(1, 0), ""), SurveyAnswer(emptyList(), "'☕' \$(x)")))
        cancelSurvey(client, target.copy(address = "t7"))
        assertEquals(
            listOf("get", "answer", "cancel").map { listOf("question", "t7", "42", "s1", "q1", it) },
            ran.map { it.argv.drop(4) },
        )
        assertEquals(listOf("beta", "beta", null), ran.map { it.on })
        // Both fields, always: herdr-agents refuses an answer without either.
        assertEquals(listOf("", """[{"selected":[1,0],"text":""},{"selected":[],"text":"'☕' $(x)"}]""", ""), ran.map { it.input })
    }

    @Test
    fun aQuestionThatIsGoneSaysSo() = runTest {
        val target = AskTarget("t7", "42", "s1", "q1")
        val (_, client) = agents { Triple(1, "", "herdr-agents: Already answered.\n") }
        val e = assertFailsWith<IllegalStateException> { answerSurvey(client, target, emptyList()) }
        assertEquals("Already answered.", e.message)
        assertTrue(isStaleQuestionError(e.message!!))
        val (_, other) = agents { Triple(0, survey, "") }
        val changed = assertFailsWith<IllegalStateException> { loadSurvey(other, target.copy(question = "q2")) }
        assertTrue(isStaleQuestionError(changed.message!!))
        for (m in listOf("The question changed or was answered elsewhere.", "Question expired.", "QUESTION CLOSED.", "Not a current user question."))
            assertTrue(isStaleQuestionError(m), m)
        for (m in listOf("Delivery uncertain. Check the terminal, then cancel to dismiss.", "No such option.", ""))
            assertFalse(isStaleQuestionError(m), m)
    }

    @Test
    fun whatHerdrAgentsCanDoFromAnyVersion() = runTest {
        val (ran, new) = agents { Triple(0, """{"version":"0.2.0","commands":["question","limits","adopt"],"more":1}""", "") }
        assertEquals(AgentsApi("0.2.0", setOf("question", "limits", "adopt")), agentsApi(new, "beta"))
        assertEquals("beta", ran.single().on)
        val (_, old) = agents { args -> if (args == listOf("--version")) Triple(0, "herdr-agents 0.1.0\n", "") else Triple(1, "", "herdr-agents: Usage: …") }
        assertEquals(AgentsApi("0.1.0", setOf("question", "limits", "control")), agentsApi(old))
        val (_, none) = agents { Triple(127, "", "env: ‘herdr-agents’: No such file or directory") }
        assertNull(agentsApi(none))
        suspend fun refusing(kind: String) = agentsApi(
            connect(
                FakeCore(this, mutableMapOf("machine.exec" to { _ -> throw fault(kind) })).duplex,
                dispatcher = StandardTestDispatcher(testScheduler),
            ),
        )
        assertNull(refusing("spawn_failed"), "no env there")
        assertFailsWith<RpcError>("away isn't absent") { refusing("unavailable") }
    }

    @Test
    fun limitsComeByProvider() = runTest {
        val (ran, client) = agents {
            Triple(0, """[{"id":"claude","label":"Claude","plan":"Max","status":"ok","windows":[{"tag":"5h","usedPercentage":9,"resetIn":"2h 5m"},{"tag":"7d","usedPercentage":14.5}]},
                {"label":"Ollama","status":"needs-login","note":"Sign in"}]""", "")
        }
        assertEquals(
            listOf(
                LimitProvider("claude", "Claude", "Max", "ok", "", listOf(LimitWindow("5h", 9.0, "2h 5m"), LimitWindow("7d", 14.5))),
                LimitProvider(label = "Ollama", status = "needs-login", note = "Sign in"),
            ),
            fetchLimits(client),
        )
        fetchLimits(client, "beta", fresh = true)
        assertEquals(listOf(listOf("limits"), listOf("limits", "--fresh")), ran.map { it.argv.drop(4) })
        assertEquals(listOf(null, "beta"), ran.map { it.on })
    }

    @Test
    fun limitWindowsSayWhenTheyReset() = runTest {
        val (_, client) = agents {
            Triple(0, """[{"id":"claude","windows":[{"tag":"5h","usedPercentage":9.5,"resetIn":"34m","resetsAt":1798385000},
                {"tag":"7d","usedPercentage":1,"resetsAt":null},{"tag":"old","usedPercentage":2,"resetIn":"1h"},{"tag":"new","usedPercentage":3,"resetsAt":5}]}]""", "")
        }
        val windows = fetchLimits(client).single().windows
        assertEquals(
            listOf(LimitWindow("5h", 9.5, "34m", 1798385000), LimitWindow("7d", 1.0), LimitWindow("old", 2.0, "1h"), LimitWindow("new", 3.0, null, 5)),
            windows,
        )
        assertEquals("34m", formatRemainingSeconds(windows[0].resetsAt!!, 1798385000 - 34 * 60))
        assertNull(formatRemainingSeconds(windows[3].resetsAt!!, 1798385000), "past")
    }

    // limits.rs `format_reset`
    @Test
    fun remainingTimeIsToldLikeHerdrAgentsDoes() {
        for ((seconds, text) in listOf(
            -1L to null, 0L to null, 1L to "1m", 60L to "1m", 61L to "2m", 3540L to "59m", 3541L to "1h", 3600L to "1h",
            7500L to "2h 5m", 86_399L to "1d", 86_400L to "1d", 90_000L to "1d 1h", 86_700L to "1d", 183_900L to "2d 3h",
        )) assertEquals(text, formatRemainingSeconds(1_000_000 + seconds, 1_000_000), "$seconds")
        assertNull(formatRemainingSeconds(Long.MIN_VALUE, Long.MAX_VALUE))
    }

    @Test
    fun anAddressIsBareOnItsOwnMachine() {
        assertEquals(listOf("t1", "t1", "t1"), listOf("t1", "beta/t1", "a/b/t1").map(::bareAddress))
    }

    private val token = "0123456789abcdef0123456789abcdef"

    /** Every command about a terminal, by name. */
    private val commands: Map<String, suspend (Client, String) -> Any> = mapOf(
        "stop-tree" to { c, a -> stopTree(c, a, "42", "s1") },
        "control" to { c, a -> reloadSettings(c, a, "42", "s1", 7) },
        "control-start" to { c, a -> controlStart(c, a, "42", "s1", 7, listOf("move-to-machine", "gamma", "/my src")) },
        "control-result" to { c, a -> controlResult(c, machineOf(a), "t5", token) },
        "pending" to { c, a -> pendingMessages(c, a) },
        "discard" to { c, a -> discardMessage(c, a, "m1") },
    )

    @Test
    fun commandsRunOnTheTerminalsOwnMachine() = runTest {
        val (ran, client) = agents { args ->
            Triple(0, when (args[0]) {
                "control-start" -> """{"job":"t5","token":"$token","more":1}"""
                "control-result" -> """{"done":false}"""
                "pending" -> "[]"
                "discard" -> ""
                else -> "Did ${args[0]}.\n"
            }, "")
        }
        val said = commands.mapValues { (_, run) -> run(client, "beta/t7").also { run(client, "t7") } }
        assertEquals(
            mapOf(
                "stop-tree" to "Did stop-tree.", "control" to "Did control.", "control-start" to ControlJob("t5", token),
                "control-result" to ControlOutcome(done = false), "pending" to emptyList<PendingMessage>(), "discard" to "",
            ),
            said,
        )
        val args = listOf(
            listOf("stop-tree", "t7", "42", "s1"),
            listOf("control", "t7", "42", "s1", "7", "reload-settings"),
            listOf("control-start", "t7", "42", "s1", "7", "move-to-machine", "gamma", "/my src"),
            listOf("control-result", "t5", token),
            listOf("pending", "t7", "--json"),
            listOf("discard", "t7", "m1"),
        )
        assertEquals(args.flatMap { listOf(it, it) }, ran.map { it.argv.drop(4) })
        assertEquals(args.flatMap { listOf("beta", null) }, ran.map { it.on })
        assertEquals(listOf(300, 60, 30, 20, 30, 30).flatMap { listOf(it, it) }, ran.map { it.timeout })
        assertTrue(ran.all { it.input == "" }, "an empty stdin, not none")
    }

    @Test
    fun aCommandThatFailsSaysWhyInItsOwnWords() = runTest {
        val (_, client) = agents { Triple(1, "ignored", "herdr-agents: The agent changed or is no longer idle.\n") }
        val (_, silent) = agents { Triple(3, "", "") }
        for ((name, run) in commands) {
            assertEquals("The agent changed or is no longer idle.", assertFailsWith<IllegalStateException>(name) { run(client, "beta/t7") }.message)
            assertEquals("herdr-agents failed (3)", assertFailsWith<IllegalStateException>(name) { run(silent, "t7") }.message)
        }
        // The call's own failure is not herdr-agents': polling may go on.
        val away = connect(
            FakeCore(this, mutableMapOf("machine.exec" to { _ -> throw fault("unavailable") })).duplex,
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        assertEquals("unavailable", assertFailsWith<RpcError> { controlResult(away, "beta", "t5", token) }.kind)
    }

    @Test
    fun aControlJobEndsWellOrBadly() = runTest {
        suspend fun outcome(json: String) = controlResult(agents { Triple(0, "$json\n", "") }.second, null, "t5", token)
        assertEquals(ControlOutcome(false), outcome("""{"done":false}"""))
        assertEquals(ControlOutcome(true, true, "Moved to beta."), outcome("""{"done":true,"ok":true,"message":"Moved to beta."}"""))
        assertEquals(ControlOutcome(true, false, "No\nroom."), outcome("""{"done":true,"ok":false,"message":"No\nroom.","more":1}"""))
    }

    @Test
    fun pendingMessagesKeepTheirTextAsWritten() = runTest {
        val text = "\nFirst line\n\n\n  indented \"☕\"\n"
        val json = JsonArray(listOf(
            buildJsonObject {
                put("id", "m1")
                put("to", "parent (s0)")
                put("state", "Uncertain (not retried)")
                put("text", text)
                put("more", 1)
            },
            buildJsonObject {
                put("id", "m2")
                put("to", "inbox")
                put("state", "Queued")
                put("text", "")
            },
        ))
        val (_, client) = agents { Triple(0, "$json\n", "") }
        assertEquals(
            listOf(PendingMessage("m1", "parent (s0)", "Uncertain (not retried)", text), PendingMessage("m2", "inbox", "Queued", "")),
            pendingMessages(client, "t7"),
        )
    }

    private fun uuid(n: Int) = "0198c0de-0000-7000-8000-00000000000$n"

    /** An ended main's terminal; `rest` as JSON fields. */
    private fun ended(address: String, session: String, vararg labels: Pair<String, String>, state: String = "finished", rest: String = "") =
        record("harness" to "claude", "session" to session, *labels, rest = """"address":"$address","state":"$state"${if (rest.isEmpty()) "" else ",$rest"}""")

    private suspend fun TestScope.listing(vararg records: TerminalRecord): Pair<List<JsonObject>, Client> {
        val asked = mutableListOf<JsonObject>()
        val core = FakeCore(this, mutableMapOf("terminal.list" to { p ->
            asked += p
            buildJsonObject { put("terminals", JsonArray(records.map { it.json })) }
        }))
        return asked to connect(core.duplex, dispatcher = StandardTestDispatcher(testScheduler))
    }

    @Test
    fun endedMainsAreTheOnesYouCanResume() = runTest {
        val (asked, client) = listing(
            ended("t1", uuid(1), "cwd" to "/src", "model" to "Opus 4.5 (high)", rest = """"name":"Fix it","title":"other","created_ms":5,"finished_ms":10"""),
            ended("t2", uuid(2), state = "live"),
            ended("t3", uuid(2), rest = """"finished_ms":90"""), // resumed in t2
            ended("t4", uuid(3), rest = """"finished_ms":90"""), // runs on another host
            ended("t5", uuid(4), "role" to "scout"),
            ended("t6", uuid(5), "role" to "~"),
            ended("t7", uuid(6), "stopped" to "1"),
            ended("t8", ""),
            ended("t9", "not-a-uuid"),
            ended("t10", uuid(7) + "0"),
            TerminalRecord(buildJsonObject { put("address", "t11"); put("state", "finished") }),
            ended("beta/t1", uuid(8).uppercase(), rest = """"title":"✳ Look\n around","cwd":"/home","created_ms":20"""),
        )
        assertEquals(
            listOf(
                EndedMain("beta/t1", uuid(8).uppercase(), "claude", "✳ Look around", "/home", ModelInfo("", null), null, 20),
                EndedMain("t1", uuid(1), "claude", "Fix it", "/src", ModelInfo("Opus 4.5", "high"), 10, 5),
            ),
            listEndedMains(client, setOf(uuid(3))),
        )
        assertEquals(listOf(buildJsonObject { put("all", true) }), asked)
        assertTrue(listEndedMains(client).any { it.address == "t4" }, "nobody said it runs")
    }

    @Test
    fun aConversationIsListedOnceWhereItEndedLast() = runTest {
        val (_, client) = listing(
            ended("t1", uuid(1), rest = """"finished_ms":10"""),
            ended("t2", uuid(1), rest = """"finished_ms":30,"created_ms":1"""),
            ended("t3", uuid(1), rest = """"created_ms":20"""),
            ended("t4", uuid(2)),
            ended("t5", uuid(3), rest = """"finished_ms":40"""),
            ended("t6", uuid(4), rest = """"created_ms":25"""),
        )
        assertEquals(listOf("t5", "t2", "t6", "t4"), listEndedMains(client).map { it.address })
        assertEquals(emptyList(), listEndedMains(listing().second))
    }

    @Test
    fun aMainIsResumedInANewTerminalOnItsMachine() = runTest {
        val herdr = FakeHerdr()
        val client = connect(FakeCore(this, herdr.handlers).duplex, dispatcher = StandardTestDispatcher(testScheduler))
        assertEquals("beta/t100", resumeMain(client, "beta/t7", "/my src"))
        assertEquals("t101", resumeMain(client, "t7", ""))
        val argv = JsonArray(listOf("env", "-u", "HERDR_AGENTS_ACTIVE", "herdr-agents", "resume", "t7").map(::JsonPrimitive))
        for (run in herdr.runs) {
            assertEquals(argv, run["argv"])
            assertEquals(buildJsonObject { put("herdr.seen", "0") }, run["labels"])
            assertEquals(true, run.bool("keep"))
            assertEquals("xterm-256color", run["env"]!!.jsonObject.string("TERM"))
        }
        assertEquals(listOf("beta", null), herdr.runs.map { it.string("on") })
        assertEquals(listOf("/my src", null), herdr.runs.map { it.string("cwd") })

        herdr.failing["terminal.run"] = "unavailable"
        assertEquals("unavailable", assertFailsWith<RpcError> { resumeMain(client, "beta/t7", "/") }.kind)
        herdr.handlers["terminal.run"] = { _ -> JsonObject(emptyMap()) }
        assertFailsWith<IllegalStateException> { resumeMain(client, "t7", "/") }
    }
}
