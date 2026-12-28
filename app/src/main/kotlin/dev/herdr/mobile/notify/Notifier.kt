// Herdr's attention alerts on the phone: a notification with the desktop's
// sound when an agent asks you something, needs you or finished while you
// weren't looking (what rings: Watch.kt), and the ongoing one the service
// shows while agents work. One Android channel for the alerts, silent: the app
// plays the sound itself, so each kind keeps its own and Settings can turn it off.

package dev.herdr.mobile.notify

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.herdr.mobile.BuildConfig
import dev.herdr.mobile.MainActivity
import dev.herdr.mobile.R
import dev.herdr.mobile.session.AgentOps
import dev.herdr.mobile.session.Live
import dev.herdr.mobile.session.Session
import dev.herdr.mobile.session.Store
import dev.herdr.mobile.session.hostOf
import dev.herdr.mobile.session.localOf
import herdr.core.AskTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// Box drawing and blocks: a TUI's frames and bars, nothing to read.
private val CHROME = Regex("""[\s\u2500-\u259F]*""")

/**
 * The end of what a terminal shows (`terminal.read`), for an alert: its last
 * lines with words in them, frames and their side borders left out.
 */
fun previewOf(screen: String, lines: Int = 6): String? =
    screen.lines()
        .map { it.trim().trim('│', '┃', '|').trim() }
        .filter { it.isNotEmpty() && !CHROME.matches(it) }
        .takeLast(lines)
        .joinToString("\n")
        .ifEmpty { null }

/** How long a lead whose helpers just finished gets to carry on before it's news: it usually wakes up to read them. */
private const val WAKE_MS = 5_000L

class Notifier(
    private val context: Context,
    private val live: Live,
    private val agents: AgentOps,
    private val store: Store,
    private val scope: CoroutineScope,
) {
    /** Whether the app is on screen (MainActivity started). */
    val foreground = MutableStateFlow(false)

    private val _working = MutableStateFlow<List<Working>>(emptyList())

    /** Agents working now, across hosts: the service's notification lists them. */
    val working: StateFlow<List<Working>> = _working

    private val watch = Watch()

    private val manager = context.getSystemService(NotificationManager::class.java)

    private class Posted(val ring: Ring, val preview: String?)

    /** Alerts on screen, by terminal ([Ring.uid]), to take back once seen, answered or busy again. */
    private val posted = HashMap<String, Posted>()

    init {
        channels()
        scope.launch {
            combine(live.session, live.visible, foreground, ::Triple).collect { (session, visible, front) ->
                tend(session) { front && it in visible }
            }
        }
        // Switched off: what's on screen goes too.
        scope.launch {
            store.prefs.collect { if (!it.notifications) posted.keys.toList().forEach(::cancel) }
        }
        // What's on the lock screen follows the switch at once.
        scope.launch {
            store.prefs.map { it.alertPreviewOnLockScreen }.distinctUntilChanged().drop(1).collect {
                // Not the ones you swiped away.
                val up = manager.activeNotifications.mapNotNullTo(HashSet()) { it.tag }
                for (p in posted.values.toList()) if (p.ring.uid in up) post(p.ring, p.preview, quietly = true)
            }
        }
    }

    /** Opted in (Settings) and allowed by Android. */
    private val on: Boolean get() = store.prefs.value.notifications && allowed()

    private fun tend(session: Session, looking: (String) -> Boolean) {
        val t = watch.tend(session, looking)
        t.settled.forEach(::cancel)
        for (r in t.rings) {
            if (!r.unsettled) give(r)
            else scope.launch {
                delay(WAKE_MS)
                if (watch.stands(r)) give(r)
            }
        }
        _working.value = t.working
    }

    private fun give(r: Ring) {
        if (!on) return
        // Corrects one that's up: nothing new to hear. One that waited to be given is given corrected.
        val corrects = r.correction && r.uid in posted
        if (r.correction && !corrects && !r.unsettled) return
        // Looking at one that needs you: the desktop rings, but there's nothing to show.
        if (!r.looking) {
            post(r, null, quietly = corrects)
            scope.launch {
                val preview = if (r.question != null) agents.questionPreview(r.question) else screen(r.address)
                // Taken back, or another alert's by now.
                if (preview != null && posted[r.uid]?.ring === r) post(r, preview, quietly = true)
            }
        }
        if (!corrects) ring(if (r.alert == Alert.Done) R.raw.done else R.raw.request)
    }

    /** What the agent shows now (what it asks, or how it finished), if its host answers. */
    private suspend fun screen(address: String): String? {
        val client = live.clientNow(hostOf(address)) ?: return null
        val read = try {
            client.call("terminal.read", buildJsonObject { put("terminal", localOf(address)) })
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        return ((read as? JsonObject)?.get("text") as? JsonPrimitive)?.content?.let(::previewOf)
    }

    /** Posts an alert, or updates it in place: `quietly`, without a second heads-up. */
    private fun post(r: Ring, preview: String?, quietly: Boolean) {
        if (!allowed()) return
        val bare = store.prefs.value.alertPreviewOnLockScreen
        val n = NotificationCompat.Builder(context, ALERTS)
            .setSmallIcon(R.drawable.ic_stat_herdr)
            .setContentTitle(r.title)
            .setContentText(r.text(preview))
            .apply { preview?.let { setStyle(NotificationCompat.BigTextStyle().bigText(r.fullText(it))) } }
            .setOnlyAlertOnce(quietly)
            .setCategory(if (r.alert == Alert.Done) NotificationCompat.CATEGORY_STATUS else NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(if (r.question != null) ask(context, r.question) else open(context, r.address))
            .setGroup(GROUP)
            .setAutoCancel(true)
            .setVisibility(if (bare) NotificationCompat.VISIBILITY_PUBLIC else NotificationCompat.VISIBILITY_PRIVATE)
            .apply { if (!bare) setPublicVersion(redacted(r)) }
            .build()
        posted[r.uid] = Posted(r, preview)
        @Suppress("MissingPermission")
        NotificationManagerCompat.from(context).apply {
            notify(r.uid, ALERT_ID, n)
            notify(SUMMARY_ID, summary())
        }
    }

    /** What a locked screen shows of an alert: that there is one. */
    private fun redacted(r: Ring) = NotificationCompat.Builder(context, ALERTS)
        .setSmallIcon(R.drawable.ic_stat_herdr)
        .setContentTitle(r.redacted)
        .build()

    /** What the alerts fold under, two or more at once. */
    private fun summary() = NotificationCompat.Builder(context, ALERTS)
        .setSmallIcon(R.drawable.ic_stat_herdr)
        .setContentTitle(if (posted.size == 1) "1 agent" else "${posted.size} agents")
        .setContentIntent(open(context, null))
        .setGroup(GROUP)
        .setGroupSummary(true)
        .setAutoCancel(true)
        // A number: nothing to hide.
        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        .build()

    private fun cancel(uid: String) {
        if (posted.remove(uid) == null) return
        NotificationManagerCompat.from(context).apply {
            cancel(uid, ALERT_ID)
            if (posted.isEmpty()) cancel(SUMMARY_ID)
        }
    }

    /**
     * The desktop's sound for an alert, unless it's off in Settings, the
     * alerts channel is switched off in Android's, or Do Not Disturb is on.
     */
    private fun ring(sound: Int) {
        if (!store.prefs.value.sounds) return
        if (manager.getNotificationChannel(ALERTS)?.importance == NotificationManager.IMPORTANCE_NONE) return
        if (manager.currentInterruptionFilter > NotificationManager.INTERRUPTION_FILTER_ALL) return
        val player = MediaPlayer.create(context, sound, attributes, 0) ?: return
        player.setOnCompletionListener { it.release() }
        player.start()
    }

    /** Android lets the app notify: granted (13+) and not switched off for it. */
    fun allowed() = NotificationManagerCompat.from(context).areNotificationsEnabled()

    private fun channels() {
        // Before one channel: a needs-you and a done one, each with its sound.
        listOf("needs_you", "done").forEach(manager::deleteNotificationChannel)
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(ALERTS, "Agents", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "An agent asks, needs you or finished"
                    setSound(null, null)
                },
                NotificationChannel(WORKING, "Working", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Agents at work"
                    setShowBadge(false)
                },
            ),
        )
    }

    companion object {
        const val ALERTS = "agents"
        const val WORKING = "working"
        private const val ALERT_ID = 1
        private const val SUMMARY_ID = 3
        private const val GROUP = "agents"

        private val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        /** Opens the app on `address` (a terminal), or on the agents list. */
        fun open(context: Context, address: String?): PendingIntent =
            link(context, if (address == null) "agents" else "terminal?address=${Uri.encode(address)}")

        /** Opens the question itself, to answer. */
        private fun ask(context: Context, target: AskTarget): PendingIntent =
            link(context, "ask?address=${Uri.encode(target.address)}&question=${Uri.encode(target.question)}")

        private fun link(context: Context, to: String): PendingIntent = PendingIntent.getActivity(
            context,
            to.hashCode(),
            Intent(Intent.ACTION_VIEW, Uri.parse("${BuildConfig.SCHEME}://$to"), context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
