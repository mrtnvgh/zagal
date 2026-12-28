// What the phone asks of the hosts' `herdr-agents` (herdr.core's Agents.kt):
// the questions agents wait on, and the plans' limits. Also which machines
// have it at all, so a plain herdr-core host never shows what it can't do.
// App-wide addresses in, the core's own out (see `ref`), as in Actions.kt.

package dev.herdr.mobile.session

import herdr.core.AgentsApi
import herdr.core.AskTarget
import herdr.core.Client
import herdr.core.LimitProvider
import herdr.core.Survey
import herdr.core.SurveyAnswer
import herdr.core.agentsApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
) : Surveys {
    constructor(live: Live, scope: CoroutineScope) : this(live.session, live.clients, live::clientNow, scope)

    private val _apis = MutableStateFlow<Map<MachineKey, AgentsApi?>>(emptyMap())

    /**
     * What each connected machine's herdr-agents can do, null for one without
     * it. A machine that isn't in it hasn't answered yet. Asked once per connection.
     */
    val apis: StateFlow<Map<MachineKey, AgentsApi?>> = _apis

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

    /** Who to ask about a terminal, and what its core calls it. */
    fun resolve(address: String): Pair<Client, String> = client(hostOf(address)) to localOf(address)

    private fun client(host: String): Client =
        clientNow(host) ?: throw IllegalStateException("Not connected to ${host.substringAfter('@').substringBefore(':')}")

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

    /** What's used of each plan, by the logins on a host (or a machine it reaches). `fresh`: ask the providers again now. */
    suspend fun fetchLimits(host: String, fresh: Boolean = false, machine: String? = null): List<LimitProvider> =
        herdr.core.fetchLimits(client(host), machine, fresh)
}
