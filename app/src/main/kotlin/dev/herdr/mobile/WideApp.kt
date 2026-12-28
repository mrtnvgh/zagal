// The tablet's one screen, as the desktop's main layout: a sidebar (brand and
// connection, spaces over agents, usage limits and settings at the foot) beside the open
// terminal and its tabs. The phone's lists and terminal, arranged side by side.
// The sidebar folds to a rail, as the desktop's does.

package dev.herdr.mobile

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.herdr.mobile.session.Prefs
import dev.herdr.mobile.ui.AgentsList
import dev.herdr.mobile.ui.ConnectionBadge
import dev.herdr.mobile.ui.LimitsViewModel
import dev.herdr.mobile.ui.Lucide
import dev.herdr.mobile.ui.ResumeButton
import dev.herdr.mobile.ui.SettingsScreen
import dev.herdr.mobile.ui.SortButton
import dev.herdr.mobile.ui.SpacesList
import dev.herdr.mobile.ui.TeamActionsViewModel
import dev.herdr.mobile.ui.TerminalHost
import dev.herdr.mobile.ui.TerminalScreen
import dev.herdr.mobile.ui.UsageLimitsBlock

/** The sidebar's width: the desktop's 268 and what bigger touch targets add. And its rail's. */
private val SIDEBAR = 300.dp
private val RAIL = 64.dp

@Composable
fun WideApp(
    main: MainViewModel,
    limits: LimitsViewModel,
    team: TeamActionsViewModel,
    host: TerminalHost,
    prefs: Prefs,
    onAsk: (String) -> Unit,
) {
    val session by main.session.collectAsStateWithLifecycle()
    var settings by rememberSaveable { mutableStateOf(false) }
    val rail = !prefs.sidebar
    val width by animateDpAsState(if (rail) RAIL else SIDEBAR, label = "sidebar")
    val open: (String) -> Unit = { address ->
        main.select(address)
        main.start()
        settings = false
    }

    LaunchedEffect(team) { team.opened.collect(open) }

    // Links (a notification, zagal://…) pick what the one screen shows.
    fun follow(intent: Intent?) {
        val uri = intent?.data?.takeIf { it.scheme == BuildConfig.SCHEME } ?: return
        when (uri.host) {
            "terminal" -> uri.getQueryParameter("address")?.let(open) ?: run { settings = false }
            "settings" -> settings = true
            // The question's sheet opens over whatever is here (MainActivity.kt).
            "ask" -> {}
            else -> settings = false
        }
    }
    // Back closes Settings first, as leaving it on the phone does.
    BackHandler(enabled = settings) { settings = false }
    val activity = LocalActivity.current
    LaunchedEffect(Unit) { follow(activity?.intent) }
    OnNewIntent(::follow)

    Row(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars)) {
        Column(Modifier.width(width).fillMaxHeight()) {
            Row(
                Modifier.fillMaxWidth().height(46.dp).padding(start = if (rail) 0.dp else 16.dp, end = if (rail) 0.dp else 4.dp),
                horizontalArrangement = if (rail) Arrangement.Center else Arrangement.Start,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!rail) {
                    Image(painterResource(R.drawable.zagal_mark), null, Modifier.size(20.dp))
                    Text(
                        "Zagal",
                        Modifier.padding(start = 8.dp).weight(1f),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                    ConnectionBadge(session.host, session.connection, end = 0.dp)
                }
                IconButton(main::toggleSidebar) {
                    Icon(Lucide.PanelLeft, if (rail) "Show sidebar" else "Hide sidebar", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Section("Spaces", rail, Modifier.weight(1f)) { SpacesList(appViewModel(), open, dense = true, rail = rail) }
            HorizontalDivider()
            val agents: AgentsViewModel = appViewModel()
            Section("Agents", rail, Modifier.weight(1f), actions = {
                ResumeButton(team, Modifier.size(32.dp))
                SortButton(agents, Modifier.size(32.dp))
            }) {
                AgentsList(agents, open, onAsk, team::open, onAddHost = { settings = true }, dense = true, rail = rail)
            }
            HorizontalDivider()
            val limited by limits.state.collectAsStateWithLifecycle()
            if (limited.available) {
                UsageLimitsBlock(limits, prefs.limitsCollapsed, rail, main::toggleLimits)
                HorizontalDivider()
            }
            val footer = Modifier.selectable(settings, role = Role.Tab) { settings = !settings }
            val on = if (settings) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface
            if (rail) {
                Box(Modifier.fillMaxWidth().height(56.dp), contentAlignment = Alignment.Center) {
                    Box(
                        Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)).background(on).then(footer),
                        contentAlignment = Alignment.Center,
                    ) { Icon(Lucide.Settings, "Settings", Modifier.size(18.dp)) }
                }
            } else {
                ListItem(
                    headlineContent = { Text("Settings", maxLines = 1) },
                    leadingContent = { Icon(Lucide.Settings, null, Modifier.size(18.dp)) },
                    colors = ListItemDefaults.colors(containerColor = on),
                    modifier = footer,
                )
            }
        }
        VerticalDivider()
        // Settings sits on the surface its rows and fields are drawn on, as on the phone.
        val pane = if (settings) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceDim
        Surface(Modifier.weight(1f).fillMaxHeight(), color = pane) {
            if (settings) {
                SettingsScreen(appViewModel())
            } else {
                Box {
                    TerminalScreen(appViewModel(), host, prefs, open, onAsk, onBack = {}, header = false)
                    Opening(main)
                }
            }
        }
    }
}

/** A titled half of the sidebar (untitled on the rail), its `actions` by the title; its list scrolls on its own. */
@Composable
private fun Section(
    title: String,
    rail: Boolean,
    modifier: Modifier = Modifier,
    actions: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    Column(modifier) {
        if (rail) Spacer(Modifier.height(8.dp))
        else Row(Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(start = 16.dp, top = 4.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                title,
                Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            actions()
        }
        Box(Modifier.weight(1f)) { content() }
    }
}
