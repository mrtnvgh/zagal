// What the phone asks of the hosts' `herdr-agents` (herdr.core's Agents.kt):
// the questions agents wait on, the plans' limits, an agent's controls and the
// mains that ended. Also which machines have it at all, and which commands, so
// a plain herdr-core host never shows what it can't do.
// App-wide addresses in, the core's own out (see `ref`), as in Actions.kt.

package dev.herdr.mobile.session

import herdr.core.AgentsApi
import herdr.core.AskTarget
import herdr.core.Client
import herdr.core.ControlJob
import herdr.core.ControlOutcome
import herdr.core.EndedMain
import herdr.core.LimitProvider
import herdr.core.PendingMessage
import herdr.core.Survey
import herdr.core.SurveyAnswer
import herdr.core.agentsApi
import herdr.core.exec
import herdr.core.machineOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.ConcurrentHashMap

/** The question waiting in a terminal, if any, by its app-wide address. */
fun askTargetOf(t: Terminal): AskTarget? {
    val f = t.facts ?: return null
    return AskTarget(t.address, f.pid ?: return null, f.session ?: return null, f.question ?: return null)
}

/** The same question, whichever way its terminal is reached now. */
fun AskTarget.same(other: AskTarget?) = other != null && copy(address = other.address) == other

/** Answering agents' questions: [AgentOps] in the app, a fake in tests. Addresses are app-wide. */
interface Surveys {
    val session: StateFlow<Session>
    suspend fun loadSurvey(address: String, target: AskTarget): Survey
    suspend fun answerSurvey(address: String, target: AskTarget, answers: List<SurveyAnswer>)
    suspend fun cancelSurvey(address: String, target: AskTarget)
}

/** A machine: its host's id, and its name there (null: the host itself). */
typealias MachineKey = Pair<String, String?>

/** A machine to ask, and what to call it on screen. */
data class MachineTarget(val host: String, val machine: String?, val label: String)

/** What's used of the plans: [AgentOps] in the app, a fake in tests. */
interface LimitsSource {
    /** The connected machines that can say (`limits`), as they come and go. */
    val limitsTargets: Flow<List<MachineTarget>>

    /** What's used of each plan, by the logins on a host (or a machine it reaches). `fresh`: ask the providers again now. */
    suspend fun fetchLimits(host: String, fresh: Boolean = false, machine: String? = null): List<LimitProvider>
}

/** A main that ended, on the machine that can bring it back. */
data class AppEndedMain(
    /** App-wide. */
    val address: String,
    val host: String,
    /** The machine's name, to show. */
    val machine: String,
    /** As its host's core has it: what [TeamOps.resumeMain] takes. */
    val main: EndedMain,
)

/** What you can do to an agent and its team: [AgentOps] in the app, a fake in tests. Addresses are app-wide. */
interface TeamOps {
    val session: StateFlow<Session>
    val apis: StateFlow<Map<MachineKey, AgentsApi?>>

    /** Hosts with a machine that can `resume`. */
    fun resumeHosts(): List<String>
    suspend fun stopTree(address: String, pid: String, session: String): String
    suspend fun reloadSettings(address: String, pid: String, session: String, turn: Long): String
    suspend fun controlStart(address: String, pid: String, session: String, turn: Long, action: List<String>): ControlJob
    suspend fun controlResult(host: String, machine: String?, job: String, token: String): ControlOutcome
    suspend fun moveTargets(address: String): List<String>
    suspend fun pendingMessages(address: String): List<PendingMessage>
    suspend fun discardMessage(address: String, id: String): String

    /** `onProblem`: a host that couldn't say, while others did. */
    suspend fun listEndedMains(onProblem: (String) -> Unit = {}): List<AppEndedMain>
    suspend fun resumeMain(host: String, coreAddress: String, cwd: String): String
}

/** The phone has no connection to the host right now: nothing was asked of it. */
class NotConnectedException(host: String) :
    IllegalStateException("Not connected to ${host.substringAfter('@').substringBefore(':')}")

/** The names in a `machine.list` reply that can be reached now; an agent's short-lived sandboxes aren't for you. */
internal fun connectedNames(reply: JsonElement): List<String> =
    ((reply as? JsonObject)?.get("machines") as? JsonArray).orEmpty().mapNotNull { m ->
        val o = m as? JsonObject ?: return@mapNotNull null
        val state = o["state"]?.jsonPrimitive?.contentOrNull
        val temporary = o["temporary"]?.jsonPrimitive?.booleanOrNull == true
        o["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() && !temporary && (state == null || state == "connected") }
    }

/** A probe that got no answer is tried again this many times, this far apart (longer each time). */
private const val PROBES = 3
private const val PROBE_MS = 5_000L

/** Questions kept to show again; there are never many at once. */
private const val PREVIEWS = 32

class AgentOps internal constructor(
    override val session: StateFlow<Session>,
    clients: Flow<Map<String, Client?>>,
    private val clientNow: (String) -> Client?,
    private val scope: CoroutineScope,
) : Surveys, LimitsSource, TeamOps {
    constructor(live: Live, scope: CoroutineScope) : this(live.session, live.clients, live::clientNow, scope)

    private val _apis = MutableStateFlow<Map<MachineKey, AgentsApi?>>(emptyMap())

    /**
     * What each connected machine's herdr-agents can do, null for one without
     * it. A machine that isn't in it hasn't answered yet. Asked once per connection.
     */
    override val apis: StateFlow<Map<MachineKey, AgentsApi?>> = _apis

    private class Probe(val client: Client, val job: Job)

    init {
        // Its own state: only this collector touches it.
        val probes = HashMap<MachineKey, Probe>()
        val machines = session.map { s ->
            s.machines.filter { it.state == MachineState.Connected }.mapTo(LinkedHashSet<MachineKey>()) { it.host to it.name }
        }.distinctUntilChanged()
        scope.launch {
            combine(machines, clients) { m, c -> m.mapNotNull { key -> c[key.first]?.let { key to it } }.toMap() }.collect { want ->
                // Gone, or connected again: what it had may have changed.
                for ((key, probe) in probes.toMap()) if (want[key] !== probe.client) {
                    probe.job.cancel()
                    probes -= key
                    _apis.update { it - key }
                }
                for ((key, client) in want) if (key !in probes) probes[key] = Probe(client, scope.launch { probe(key, client) })
            }
        }
    }

    private suspend fun probe(key: MachineKey, client: Client) {
        for (i in 1..PROBES) {
            try {
                val api = if (client.has("machine.exec")) agentsApi(client, key.second) else null
                return _apis.update { it + (key to api) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Nobody asked for this: nothing to show. Unknown until it answers.
                delay(PROBE_MS * i)
            }
        }
    }

    /** What a machine's herdr-agents can do; null without one, or before it answered. */
    fun apiFor(host: String, machine: String?): AgentsApi? = _apis.value[host to machine]

    /** Whether any connected machine runs herdr-agents. */
    fun hasAnyAgentsApi(): Boolean = _apis.value.values.any { it != null }

    /** Whether a machine's herdr-agents has a command. */
    fun supports(host: String, machine: String?, command: String): Boolean =
        apiFor(host, machine)?.commands?.contains(command) == true

    private fun able(s: Session, apis: Map<MachineKey, AgentsApi?>, command: String): List<Machine> =
        s.machines.filter { it.state == MachineState.Connected && apis[it.host to it.name]?.commands?.contains(command) == true }

    private fun limitsMachines(s: Session, apis: Map<MachineKey, AgentsApi?>) =
        able(s, apis, "limits").map { MachineTarget(it.host, it.name, it.label) }

    /** The connected machines that can say what's used of the plans. */
    fun limitsMachines(): List<MachineTarget> = limitsMachines(session.value, _apis.value)

    override val limitsTargets: Flow<List<MachineTarget>> = combine(session, _apis, ::limitsMachines).distinctUntilChanged()

    override fun resumeHosts(): List<String> = able(session.value, _apis.value, "resume").map { it.host }.distinct()

    /** Who to ask about a terminal, and what its core calls it. */
    fun resolve(address: String): Pair<Client, String> = client(hostOf(address)) to localOf(address)

    private fun client(host: String): Client =
        clientNow(host) ?: throw NotConnectedException(host)

    private inline fun <T> on(address: String, target: AskTarget, block: (Client, AskTarget) -> T): T {
        val (client, core) = resolve(address)
        return block(client, target.copy(address = core))
    }

    override suspend fun loadSurvey(address: String, target: AskTarget): Survey =
        on(address, target) { c, t -> herdr.core.loadSurvey(c, t) }.also { keep(target, it) }

    override suspend fun answerSurvey(address: String, target: AskTarget, answers: List<SurveyAnswer>) =
        on(address, target) { c, t -> herdr.core.answerSurvey(c, t, answers) }

    override suspend fun cancelSurvey(address: String, target: AskTarget) =
        on(address, target) { c, t -> herdr.core.cancelSurvey(c, t) }

    // First questions by target: a question's words never change.
    private val previews = ConcurrentHashMap<AskTarget, String>()

    private fun keep(target: AskTarget, survey: Survey): String? {
        val text = survey.questions.firstOrNull()?.question?.trim()?.ifEmpty { null } ?: return null
        if (previews.size >= PREVIEWS) previews.clear()
        previews[target] = text
        return text
    }

    /** What an agent asks first, for its alert; null when its host doesn't say in time. */
    suspend fun questionPreview(target: AskTarget, timeoutMs: Long = 8_000): String? = previews[target] ?: try {
        withTimeoutOrNull(timeoutMs) { keep(target, loadSurvey(target.address, target)) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    override suspend fun fetchLimits(host: String, fresh: Boolean, machine: String?): List<LimitProvider> =
        herdr.core.fetchLimits(client(host), machine, fresh)

    // ---- An agent and its team

    /** Stops an agent and everyone under it; what herdr-agents says about it. */
    override suspend fun stopTree(address: String, pid: String, session: String): String {
        val (client, core) = resolve(address)
        return herdr.core.stopTree(client, core, pid, session)
    }

    override suspend fun reloadSettings(address: String, pid: String, session: String, turn: Long): String {
        val (client, core) = resolve(address)
        return herdr.core.reloadSettings(client, core, pid, session, turn)
    }

    /** `action`: `handoff <cli>` or `move-to-machine <machine> <folder>`. Ask [controlResult] how it goes, on the same machine. */
    override suspend fun controlStart(address: String, pid: String, session: String, turn: Long, action: List<String>): ControlJob {
        val (client, core) = resolve(address)
        return herdr.core.controlStart(client, core, pid, session, turn, action)
    }

    override suspend fun controlResult(host: String, machine: String?, job: String, token: String): ControlOutcome =
        herdr.core.controlResult(client(host), machine, job, token)

    /**
     * Where an agent can move: the machines its own one is connected to, by
     * the names that one gives them. Not the phone's names, nor its host's:
     * herdr-agents looks the name up where the agent runs.
     */
    override suspend fun moveTargets(address: String): List<String> {
        val (client, core) = resolve(address)
        val machine = machineOf(core) ?: return connectedNames(client.call("machine.list"))
        val said = client.exec(listOf("hc", "machine", "ls", "--json"), on = machine)
        if (!said.ok) error(said.stderr.decodeToString().trim().ifEmpty { "Couldn't list $machine's machines" })
        return connectedNames(Json.parseToJsonElement(said.stdout.decodeToString()))
    }

    override suspend fun pendingMessages(address: String): List<PendingMessage> {
        val (client, core) = resolve(address)
        return herdr.core.pendingMessages(client, core)
    }

    override suspend fun discardMessage(address: String, id: String): String {
        val (client, core) = resolve(address)
        return herdr.core.discardMessage(client, core, id)
    }

    // ---- Mains that ended

    /**
     * The mains that can be resumed, on every host, the last to end first. A
     * conversation that runs anywhere the phone knows of isn't over: it may
     * have moved there. Throws only when no host could say.
     */
    override suspend fun listEndedMains(onProblem: (String) -> Unit): List<AppEndedMain> = coroutineScope {
        val s = session.value
        val live = s.terminals.mapNotNullTo(HashSet()) { it.facts?.session }
        val asked = resumeHosts().map { host ->
            host to async {
                try {
                    Result.success(herdr.core.listEndedMains(client(host), live))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
        }
        asked.map { it.second }.awaitAll()
        val answers = asked.map { (host, answer) -> host to answer.await() }
        if (answers.isNotEmpty() && answers.all { it.second.isFailure }) throw answers[0].second.exceptionOrNull()!!
        fun label(host: String, machine: String?) = s.machines.find { it.host == host && it.name == machine }?.label ?: machine ?: hostOf(host)
        for ((host, answer) in answers) answer.exceptionOrNull()?.let { onProblem("${label(host, null)}: ${it.reason}") }
        answers.flatMap { (host, answer) ->
            answer.getOrDefault(emptyList())
                // Its own machine has to bring it back. One the phone reaches another way is asked that way.
                .filter { supports(host, machineOf(it.address), "resume") }
                .map { AppEndedMain(ref(host, it.address), host, label(host, machineOf(it.address)), it) }
        }.sortedByDescending { it.main.finishedMs ?: it.main.createdMs ?: 0 }.distinctBy { it.main.session }
    }

    /** Brings one back in a new terminal: its app-wide address. */
    override suspend fun resumeMain(host: String, coreAddress: String, cwd: String): String =
        ref(host, herdr.core.resumeMain(client(host), coreAddress, cwd))
}
