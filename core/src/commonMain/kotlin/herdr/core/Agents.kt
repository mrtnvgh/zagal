// What `herdr-agents` says about the agents it runs: its `agents.*` labels
// read by the rules of its sidebar on the desktop (herdr-agents-sidebar/
// main.js) and its own (herdr-agents/src/issues.rs, questions.rs), and the
// commands the phone gives it (`question`, `limits`, `control`, `pending`...).

package herdr.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private const val PREFIX = "agents."
private val SPACES = Regex("""\s+""")

private fun line(s: String?): String = s.orEmpty().replace(SPACES, " ").trim()

/** An `agents.*` label's words on one line; null when it's missing or blank. */
private fun TerminalRecord.agents(key: String): String? = line(labels[PREFIX + key]).ifEmpty { null }

/** The label as written: what's compared, never shown. */
private fun TerminalRecord.raw(key: String): String = labels[PREFIX + key].orEmpty()

/** A model without its effort: `qwen:120b` at `high`. */
data class ModelInfo(val name: String, val effort: String?) {
    val text: String get() = listOfNotNull(name.ifEmpty { null }, effort).joinToString(" · ")

    companion object {
        private const val LEVELS = "off|minimal|none|low|medium|high|xhigh"
        private val EFFORT = Regex(
            """^(.*[^\s:·-])(?:\s*\(($LEVELS)\)|[\s:·-]+($LEVELS))$""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Harnesses write the effort as "(XHigh)", "-xhigh", " high" or ":high",
         * sometimes twice. Only known efforts count: the colon in `qwen:120b` is
         * part of the id.
         */
        fun of(model: String): ModelInfo {
            var name = line(model)
            var effort: String? = null
            while (true) {
                val groups = EFFORT.find(name)?.groups ?: break
                val level = (groups[2] ?: groups[3])!!.value.lowercase()
                if (effort != null && level != effort) break
                effort = level
                name = groups[1]!!.value
            }
            return ModelInfo(name, effort)
        }

        private val LAUNCHER = Regex("^[^/]+/(?:ollama-cloud/)?")

        /** `agents.model`; until the first facts arrive, the launch spec (`agents.as`). */
        internal fun of(record: TerminalRecord) =
            of(record.agents("model") ?: record.agents("as").orEmpty().replace(LAUNCHER, ""))
    }
}

/** How full the context window is (`agents.ctx`, `<used>/<limit>` tokens). */
data class ContextUse(val used: Long, val limit: Long) {
    val percent: Double get() = 100.0 * used / limit
    val text: String get() = "${percent.roundToInt()}%"
    val summary: String get() = "${tokens(used)} / ${tokens(limit)} tokens ($text)"

    companion object {
        private val USE = Regex("""^(\d+)/(\d+)$""")

        fun of(label: String?): ContextUse? {
            val (used, limit) = USE.find(label.orEmpty())?.destructured ?: return null
            return ContextUse(used.toLongOrNull() ?: return null, limit.toLongOrNull()?.takeIf { it > 0 } ?: return null)
        }

        private fun tokens(n: Long): String {
            if (n < 1000) return "$n"
            if (n < 1_000_000) return "${(n / 1e3).roundToLong()}K"
            val tenths = (n / 1e5).roundToLong()
            return if (tenths % 10 == 0L) "${tenths / 10}M" else "${tenths / 10}.${tenths % 10}M"
        }
    }
}

/** Why a turn failed: [label] on the row, [text] in full. */
enum class Failure(val label: String, val text: String) {
    Quota("quota", "Quota exhausted"),
    Rate("rate", "Rate limited"),
    Auth("auth", "Authentication error"),
    Billing("err", "Billing error"),
    Other("err", "Turn failed");

    companion object {
        // issues.rs `classify`: a provider's own diagnostics, not advice or a stray number.
        private fun any(vararg parts: String) = Regex(parts.joinToString("|"), RegexOption.IGNORE_CASE)

        private val QUOTA = any(
            """\b(?:insufficient_quota|credit_balance_exhausted|(?:stop_reason_)?quota_(?:exhausted|exceeded)""",
            """(?:organization_)?usage_limit_(?:reached|exceeded)|billing_hard_limit_reached""",
            """(?:hit|reached|exceeded|exhausted)\s+(?:your|the)\s+(?:(?:current|session|weekly|monthly|daily|chatgpt)\s+)?(?:usage\s+limit|quota|spend\s+(?:limit|cap))""",
            """(?:hit|reached)\s+your\s+(?:weekly|monthly|daily|session)\s+limit""",
            """(?:usage\s+limit|credit\s+limit|spend\s+cap)\s+(?:exceeded|reached)""",
            """out\s+of\s+(?:(?:usage\s+)?credits|extra\s+usage)""",
            """credit\s+balance\s+is\s+too\s+low|insufficient\s+credits)\b""",
            """(?:^|:\s*|")quota\s+(?:exceeded|exhausted)\b""",
        )
        private val RATE = any(
            """\b(?:(?:route_)?rate[_\s-]?limit(?:ed|ing|[_\s-](?:error|exceeded|reached))""",
            """too\s+many\s+requests|exceed(?:s|ed)?\s+(?:your\s+)?(?:organization's\s+)?rate\s+limit""",
            """requests\s+per\s+minute\s+exceeded)\b""",
            """^rate[_\s-]limit[.!]?$""",
        )
        private val AUTH = any(
            """\b(?:invalid_api_key|authentication_error|authentication\s+(?:failed|required)""",
            """(?:login|sign[\s-]in)\s+required|not\s+(?:logged\s+in|authenticated)""",
            """(?:invalid|missing|no)\s+api\s+key|api\s+key\s+(?:is\s+)?(?:invalid|missing)""",
            """(?:access|refresh)\s+token\s+(?:has\s+)?expired)\b""",
        )

        /** What an error's own message says it is; null when it doesn't. */
        fun classify(message: String): Failure? = when {
            QUOTA.containsMatchIn(message) -> Quota
            RATE.containsMatchIn(message) -> Rate
            AUTH.containsMatchIn(message) -> Auth
            else -> null
        }
    }
}

// `agents.failure` is `[launch, session, turn, kind]` and only counts for the
// launch, session and turn it was written in.
private fun hookFailure(record: TerminalRecord): Failure? {
    val label = record.raw("failure").ifEmpty { return null }
    val parts = (runCatching { lenient.parseToJsonElement(label) }.getOrNull() as? JsonArray)
        ?.map { it as? JsonPrimitive ?: return null } ?: return null
    if (parts.size != 4) return null
    val (launch, session, turn, kind) = parts
    fun matches(p: JsonPrimitive, key: String) = p.isString && p.content.isNotEmpty() && p.content == record.raw(key)
    if (!matches(launch, "started_ms") || !matches(session, "session")) return null
    if (turn.isString || turn.longOrNull != record.turn || !kind.isString) return null
    return Failure.entries.find { it.name == kind.content }
}

/**
 * Why the last turn failed. An error says so itself; claude and agy can also
 * be back at their prompt after a failure, which only their hook tells.
 */
fun failureOf(record: TerminalRecord): Failure? {
    val status = record.status ?: return null
    return when (AgentState.of(status.state)) {
        AgentState.Error -> hookFailure(record) ?: Failure.classify(line(status.msg)) ?: Failure.Other
        AgentState.Idle, AgentState.Done -> hookFailure(record).takeIf { record.raw("harness") in setOf("claude", "agy") }
        else -> null
    }
}

/** A blocked status and the id of its record ("" for the terminal's own). */
data class Dialog(val id: String, val status: Status)

/**
 * The dialog waiting in it. A dialog can have its own record, next to the root
 * status or before there is one (a folder trust prompt): either blocks it.
 */
fun openDialog(record: TerminalRecord): Dialog? {
    fun blocked(s: Status) = AgentState.of(s.state) == AgentState.Blocked
    record.status?.takeIf(::blocked)?.let { return Dialog("", it) }
    return record.records.entries.firstOrNull { blocked(it.value) }?.let { Dialog(it.key, it.value) }
}

/** The id of the question a main asks you, until it's answered. Helpers can't ask. */
fun pendingQuestion(record: TerminalRecord): String? = record.raw("question").takeIf { id ->
    record.state == "live" && id.isNotBlank() && id != record.raw("answered") && record.raw("role").isBlank() &&
        record.raw("pid").isNotBlank() && record.raw("session").isNotBlank() && record.raw("stopped") != "1"
}

/** The program's word, or blocked while a question or dialog of its own waits for you. */
fun effectiveState(record: TerminalRecord): AgentState? =
    if (pendingQuestion(record) != null || openDialog(record) != null) AgentState.Blocked
    else record.status?.state?.let(AgentState::of)

/** Why a terminal itself needs attention, regardless of its helpers: [label] on the row, [text] in full. */
data class AgentAlert(val label: String, val text: String, val kind: Kind) {
    enum class Kind { Ask, Dialog, Failure, Moving, Background, Reply }
}

private val REASONS = mapOf(
    "startup/trust" to ("trust" to "Needs you to trust the folder"),
    "startup/hooks" to ("hooks" to "Needs you to review the hooks"),
    "startup/update" to ("update" to "Asks about an update"),
    "permission" to ("perm" to "Needs your permission"),
    "auth" to ("auth" to "Needs you to sign in"),
)

fun alertOf(record: TerminalRecord): AgentAlert? {
    if (pendingQuestion(record) != null) return AgentAlert("Ask", "Waiting for your answer", AgentAlert.Kind.Ask)
    openDialog(record)?.let { (id, status) ->
        val (label, text) = REASONS[id] ?: REASONS[status.kind] ?: ("input" to "Needs your input")
        return AgentAlert(label, line(status.msg).ifEmpty { text }, AgentAlert.Kind.Dialog)
    }
    failureOf(record)?.let { failure ->
        // An error we can't name says it in its own words.
        val own = if (failure == Failure.Other) line(record.status?.msg) else ""
        return AgentAlert(failure.label, own.ifEmpty { failure.text }, AgentAlert.Kind.Failure)
    }
    return record.agents("move")?.let { AgentAlert("→ $it", "Moving to @$it…", AgentAlert.Kind.Moving) }
}

/** What herdr-agents says about a terminal it runs. */
data class AgentFacts(
    /** The CLI: `claude`, `codex`, `agy`, `pi`. */
    val harness: String?,
    /** A helper's role (`general` when it has no named one); null for a main. */
    val role: String?,
    /** Its conversation. */
    val session: String?,
    /** The conversation it works for. */
    val lead: String?,
    val pid: String?,
    val startedMs: Long?,
    val turn: Long,
    val model: ModelInfo,
    val context: ContextUse?,
    /** US dollars so far. */
    val cost: Double?,
    val task: String?,
    /** Where it was started, else where the terminal is. */
    val cwd: String?,
    /** The CLIs this one may be handed to. Empty: any. */
    val harnesses: List<String>,
    /** The machine it's moving to. */
    val move: String?,
    /** A copy still coming in from another machine: not the conversation yet. */
    val arriving: Boolean,
    val stopped: Boolean,
    /** Asleep after a long idle time; a message brings it back. */
    val parked: Boolean,
    /** The id of the question waiting for you ([pendingQuestion]). */
    val question: String?,
    /** The turn after which a delivered message's reply is due (`agents.due`). */
    val due: Long? = null,
    /** Waiting on background tasks after the turn ended (`agents.background`). */
    val background: Boolean = false,
    /** Has a final reply queued in its outbox (`agents.answer`). */
    val answer: Boolean = false,
    /** Has a final reply held until background work or helpers end (`agents.held`). */
    val held: Boolean = false,
) {
    /** A message was sent and the next turn hasn't finished yet (`agents.due`). */
    val isDue: Boolean get() = due != null && turn <= due
}

private val DIGITS = Regex("""^\d+$""")

/** Null when it has no `agents.*` labels (cleared ones are empty). */
fun factsOf(record: TerminalRecord): AgentFacts? {
    if (record.labels.none { (key, value) -> key.startsWith(PREFIX) && value.isNotBlank() }) return null
    return AgentFacts(
        harness = record.agents("harness"),
        role = record.agents("role")?.let { if (it == "~") "general" else it },
        session = record.agents("session"),
        lead = record.agents("lead"),
        pid = record.agents("pid"),
        startedMs = record.agents("started_ms")?.toLongOrNull(),
        turn = record.turn,
        model = ModelInfo.of(record),
        context = ContextUse.of(record.agents("ctx")),
        cost = record.agents("cost")?.toDoubleOrNull()?.takeIf { it.isFinite() },
        task = record.agents("task"),
        cwd = record.raw("cwd").ifEmpty { record.foreground?.cwd.orEmpty() }.ifEmpty { record.cwd }.ifEmpty { null },
        harnesses = record.raw("harnesses").split(',').map { it.trim() }.filter { it.isNotEmpty() },
        move = record.agents("move"),
        arriving = record.agents("arriving") != null,
        stopped = record.agents("stopped") == "1",
        parked = record.agents("parked") == "1",
        question = pendingQuestion(record),
        due = record.raw("due").takeIf(DIGITS::matches)?.toLongOrNull(),
        background = record.agents("background") != null,
        answer = record.agents("answer") != null,
        held = record.agents("held") != null,
    )
}

// ---- Commands

@Serializable
data class Survey(val id: String, val questions: List<SurveyQuestion>)

@Serializable
data class SurveyQuestion(
    val question: String,
    val header: String = "",
    val multiSelect: Boolean = false,
    val options: List<SurveyOption>,
)

@Serializable
data class SurveyOption(val label: String, val description: String = "", val preview: String = "")

/**
 * One question's answer: the chosen options' positions, and your own words
 * ("" for none). No defaults: they'd be left out of the JSON, and
 * herdr-agents wants both fields.
 */
@Serializable
data class SurveyAnswer(val selected: List<Int>, val text: String)

/** The question as it was shown: herdr-agents refuses when any of it has changed. */
data class AskTarget(val address: String, val pid: String, val session: String, val question: String)

/** The question waiting in a terminal (`address` as calls take it), if any. */
fun askTargetOf(address: String, record: TerminalRecord): AskTarget? = pendingQuestion(record)?.let {
    AskTarget(address, record.raw("pid"), record.raw("session"), it)
}

/** What a machine's herdr-agents can do. */
@Serializable
data class AgentsApi(val version: String, val commands: Set<String>)

/**
 * A usage window: `tag` names it (`5h`, `7d`). [resetIn] was said when the
 * numbers were read; [resetsAt] (unix seconds, newer versions) keeps counting:
 * see [formatRemainingSeconds].
 */
@Serializable
data class LimitWindow(
    val tag: String,
    val usedPercentage: Double,
    val resetIn: String? = null,
    val resetsAt: Long? = null,
)

@Serializable
data class LimitProvider(
    val id: String = "",
    val label: String = "",
    val plan: String? = null,
    /** `ok`, or why there are no fresh numbers (`needs-login`, `unavailable`). */
    val status: String = "",
    val note: String = "",
    val windows: List<LimitWindow> = emptyList(),
)

/** A control running on the agent's machine: ask for its [controlResult] there. */
@Serializable
data class ControlJob(val job: String, val token: String)

/** [ok] and [message] only count once it's [done]. */
@Serializable
data class ControlOutcome(val done: Boolean, val ok: Boolean = false, val message: String = "")

/** An undelivered message; `state` in herdr-agents' own words, `text` as written. */
@Serializable
data class PendingMessage(val id: String, val to: String, val state: String, val text: String)

/** A main that ended with its conversation saved: [resumeMain] brings it back. */
data class EndedMain(
    val address: String,
    val session: String,
    val harness: String,
    /** The terminal's name, else its last title; can be empty. */
    val name: String,
    val cwd: String,
    val model: ModelInfo,
    val finishedMs: Long?,
    val createdMs: Long?,
)

// What versions without `api` can do.
private val BASIC = setOf("question", "limits", "control")

/**
 * Runs herdr-agents. It refuses the user's commands from inside an agent, so
 * one that started this core must not leave its mark (HERDR_AGENTS_ACTIVE).
 */
private suspend fun agents(client: Client, on: String?, args: List<String>, input: ByteArray? = null, timeoutS: Int = 30) =
    client.exec(listOf("env", "-u", "HERDR_AGENTS_ACTIVE", "herdr-agents") + args, on = on, input = input, timeoutS = timeoutS)

/** Its stdout, or its own words for what went wrong (thrown). */
private fun ExecResult.said(): String {
    if (!ok) {
        val why = stderr.decodeToString().ifBlank { stdout.decodeToString() }.trim().removePrefix("herdr-agents: ")
        error(why.ifEmpty { "herdr-agents failed ($code)" })
    }
    if (truncated) error("herdr-agents said more than the core passes on")
    return stdout.decodeToString().trim()
}

/** Null when the machine has no herdr-agents. */
suspend fun agentsApi(client: Client, on: String? = null): AgentsApi? {
    val api = try {
        agents(client, on, listOf("api"))
    } catch (e: RpcError) {
        // Not even `env`: Windows.
        if (e.kind == "spawn_failed") return null
        throw e
    }
    // `env` can't find it.
    if (api.code == 127) return null
    if (api.ok) {
        runCatching { lenient.decodeFromString(AgentsApi.serializer(), api.said()) }.getOrNull()?.let { return it }
    }
    val version = agents(client, on, listOf("--version"))
    if (!version.ok) return null
    return AgentsApi(version.said().removePrefix("herdr-agents").trim(), BASIC)
}

// `question` reads its stdin to the end, so there always is one.
private suspend fun question(client: Client, target: AskTarget, op: String, input: ByteArray = ByteArray(0)): String {
    val machine = machineOf(target.address)
    val args = listOf("question", local(target.address, machine), target.pid, target.session, target.question, op)
    return agents(client, machine, args, input).said()
}

/** The questions behind a pending question's id. */
suspend fun loadSurvey(client: Client, target: AskTarget): Survey {
    val survey = lenient.decodeFromString(Survey.serializer(), question(client, target, "get"))
    if (survey.id != target.question) error("The question changed.")
    return survey
}

/** Answers every question, in order. Throws when it's no longer asked: see [isStaleQuestionError]. */
suspend fun answerSurvey(client: Client, target: AskTarget, answers: List<SurveyAnswer>) {
    val json = compact.encodeToString(ListSerializer(SurveyAnswer.serializer()), answers)
    question(client, target, "answer", json.encodeToByteArray())
}

/** Tells the agent you won't answer. */
suspend fun cancelSurvey(client: Client, target: AskTarget) {
    question(client, target, "cancel")
}

private val STALE = Regex(
    "already answered|answered elsewhere|question (changed|expired|closed)|not a current user question",
    RegexOption.IGNORE_CASE,
)

/** The question was answered or withdrawn meanwhile (another screen): close it, nothing failed. */
fun isStaleQuestionError(message: String): Boolean = STALE.containsMatchIn(message)

/** What's used of each provider's plan, by the logins on `on`. `fresh`: ask them again now. */
suspend fun fetchLimits(client: Client, on: String? = null, fresh: Boolean = false): List<LimitProvider> {
    // It asks several providers, some through their own CLI (15 s each).
    val out = agents(client, on, listOfNotNull("limits", "--fresh".takeIf { fresh }), timeoutS = 60).said()
    return lenient.decodeFromString(ListSerializer(LimitProvider.serializer()), out)
}

/**
 * Time left until `resetsAtSec` in herdr-agents' words (limits.rs
 * `format_reset`: minutes round up): `2d 3h`, `2h 5m`, `34m`. Null once it's past.
 */
fun formatRemainingSeconds(resetsAtSec: Long, nowSec: Long): String? {
    if (resetsAtSec <= nowSec) return null
    val minutes = (resetsAtSec - nowSec + 59) / 60
    val days = minutes / 1440
    val hours = minutes % 1440 / 60
    val mins = minutes % 60
    val parts = if (days > 0) listOf(days to "d", hours to "h") else listOf(hours to "h", mins to "m")
    return parts.filter { it.first > 0 }.joinToString(" ") { (n, unit) -> "$n$unit" }
}

/** The address on its own machine, as herdr-agents there takes it: `beta/t1` → `t1`. */
fun bareAddress(address: String): String = local(address, machineOf(address))

/** Runs a command about one terminal on that terminal's machine. */
private suspend fun about(client: Client, address: String, command: String, args: List<String>, timeoutS: Int): String =
    agents(client, machineOf(address), listOf(command, bareAddress(address)) + args, ByteArray(0), timeoutS).said()

/** Stops an agent and all its helpers. Returns what herdr-agents says about it. */
suspend fun stopTree(client: Client, address: String, pid: String, session: String): String =
    about(client, address, "stop-tree", listOf(pid, session), timeoutS = 300)

/** Makes an idle agent read its settings again. Refused when it changed since `turn`. */
suspend fun reloadSettings(client: Client, address: String, pid: String, session: String, turn: Long): String =
    about(client, address, "control", listOf(pid, session, "$turn", "reload-settings"), timeoutS = 60)

/** Starts a control that takes longer than a call (`handoff`, `move-to-machine`): poll [controlResult]. */
suspend fun controlStart(
    client: Client,
    address: String,
    pid: String,
    session: String,
    turn: Long,
    action: List<String>,
): ControlJob {
    val out = about(client, address, "control-start", listOf(pid, session, "$turn") + action, timeoutS = 30)
    return lenient.decodeFromString(ControlJob.serializer(), out)
}

/**
 * How a [controlStart] job is doing; `on`: the machine it was started on. An
 * [IllegalStateException] is herdr-agents' own (the job ended unclearly, or is
 * gone): final, stop polling. An [RpcError] is only the call's.
 */
suspend fun controlResult(client: Client, on: String?, job: String, token: String): ControlOutcome {
    val out = agents(client, on, listOf("control-result", job, token), ByteArray(0), timeoutS = 20).said()
    return lenient.decodeFromString(ControlOutcome.serializer(), out)
}

/** What an agent sent, or was sent, that hasn't arrived yet. */
suspend fun pendingMessages(client: Client, address: String): List<PendingMessage> =
    lenient.decodeFromString(
        ListSerializer(PendingMessage.serializer()),
        about(client, address, "pending", listOf("--json"), timeoutS = 30),
    )

/** Drops one of the [pendingMessages]. */
suspend fun discardMessage(client: Client, address: String, id: String): String =
    about(client, address, "discard", listOf(id), timeoutS = 30)

private val UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

/**
 * The mains that ended and can be resumed, the last to end first, one per
 * conversation. Not those stopped on purpose, nor a conversation that runs in
 * a live terminal, here or among `liveSessions` (what other hosts run).
 */
suspend fun listEndedMains(client: Client, liveSessions: Set<String> = emptySet()): List<EndedMain> {
    val reply = client.call("terminal.list", buildJsonObject { put("all", true) })
    val (live, ended) = compact.decodeFromJsonElement(Snapshot.serializer(), reply).terminals
        .partition { it.state == "live" }
    val running = liveSessions + live.mapNotNull { factsOf(it)?.session }
    return ended.mapNotNull { r ->
        val facts = factsOf(r)?.takeIf { it.role == null && !it.stopped } ?: return@mapNotNull null
        val session = facts.session?.takeIf { UUID.matches(it) && it !in running } ?: return@mapNotNull null
        EndedMain(
            address = r.address,
            session = session,
            harness = facts.harness.orEmpty(),
            name = line(r.name).ifEmpty { line(r.title) },
            cwd = facts.cwd.orEmpty(),
            model = facts.model,
            finishedMs = r.finishedMs,
            createdMs = r.createdMs,
        )
    }.sortedByDescending { it.finishedMs ?: it.createdMs ?: 0 }.distinctBy { it.session }
}

/**
 * Brings an ended main's conversation back in a new terminal on its machine and
 * returns that terminal's address. herdr-agents wants a terminal for this, so
 * it's run in one: a refusal shows there, not here.
 */
suspend fun resumeMain(client: Client, address: String, cwd: String): String {
    if (!client.has("terminal.run")) error("this core can't terminal.run")
    val machine = machineOf(address)
    val argv = listOf("env", "-u", "HERDR_AGENTS_ACTIVE", "herdr-agents", "resume", bareAddress(address))
    val r = client.call("terminal.run", buildJsonObject {
        put("argv", JsonArray(argv.map(::JsonPrimitive)))
        put("cwd", if (cwd.isEmpty()) JsonNull else JsonPrimitive(cwd))
        put("env", ENV)
        put("labels", buildJsonObject { put("herdr.seen", "0") })
        put("on", machine?.let(::JsonPrimitive) ?: JsonNull)
        put("keep", true)
    }) as? JsonObject
    val created = r?.string("address")?.ifEmpty { null } ?: error("terminal.run: no address in reply")
    return qualify(local(created, machine), machine)
}
