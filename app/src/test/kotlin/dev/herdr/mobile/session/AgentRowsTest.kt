package dev.herdr.mobile.session

import dev.herdr.mobile.agent
import dev.herdr.mobile.facts
import dev.herdr.mobile.snapshot
import herdr.core.Attention
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import herdr.core.Space as CoreSpace
import herdr.core.Tab as CoreTab
import herdr.core.Terminal as CoreTerminal

class AgentRowsTest {
    private val alpha = Host(id = "a", user = "dev", host = "alpha.test")

    private fun space(id: String, name: String, vararg terminals: String) =
        CoreSpace(id, name, name, null, "/home/dev/$name", listOf(CoreTab("tb1", "1", terminals.toList(), null)), null)

    private fun session(vararg terminals: CoreTerminal, spaces: List<CoreSpace> = emptyList()) =
        merge(listOf(alpha to snapshot(*terminals, spaces = spaces)), idle = false)

    private fun Session.rows(sort: String = BY_PRIORITY, folds: Map<String, Boolean> = emptyMap(), sections: Map<String, Boolean> = emptyMap()) =
        agentItems(sort, folds, sections).map {
            when (it) {
                is AgentItem.Section -> "# ${it.status ?: it.title} ${it.count}"
                is AgentItem.Agent -> localOf(it.lead.terminal.address) + if (it.folded) " folded" else ""
                is AgentItem.Helper -> "  ".repeat(it.depth) + localOf(it.terminal.address)
            }
        }

    @Test
    fun pinnedThenByWhatNeedsYou() {
        val s = session(
            agent("t1", "idle", seen = true),
            agent("t2", "working").copy(statusMs = 1),
            agent("t3", "working").copy(statusMs = 2),
            agent("t4", "blocked"),
            agent("t5", "idle"),
            agent("t6", "idle", seen = true).copy(pinned = true),
        )
        assertEquals(
            listOf("# Pinned 1", "t6", "# Blocked 1", "t4", "# Done 1", "t5", "# Working 2", "t3", "t2", "# Idle 1", "t1"),
            s.rows(sections = mapOf(IDLE_SECTION to false)),
        )
    }

    @Test
    fun idleStartsFoldedAndTheRestOpen() {
        val s = session(agent("t1", "idle", seen = true), agent("t2", "working"))
        assertEquals(listOf("# Working 1", "t2", "# Idle 1"), s.rows())
        val opened = emptyMap<String, Boolean>().withSection(IDLE_SECTION, folded = false)
        assertEquals(listOf("# Working 1", "t2", "# Idle 1", "t1"), s.rows(sections = opened))
        // Folded before folding was how it starts: still folded.
        assertEquals("# Idle 1", s.rows(sections = mapOf(IDLE_SECTION to true)).last())
        val both = opened.withSection("status:Working", folded = true)
        assertEquals(listOf("# Working 1", "# Idle 1", "t1"), s.rows(sections = both))
        // Back to how they start: nothing to keep.
        assertTrue(both.withSection(IDLE_SECTION, folded = true).withSection("status:Working", folded = false).isEmpty())
        // By space there's no idle section: a space's idle agents show.
        assertEquals(listOf("# one 1", "t1"), session(agent("t1", "idle", seen = true), spaces = listOf(space("sp1", "one", "t1"))).rows(BY_SPACE))
    }

    private val team = arrayOf(
        agent("t1", "idle", seen = true, facts = facts("s1")),
        agent("t2", "working", parent = "t1", facts = facts("h1", lead = "s1")),
        agent("t3", "idle", parent = "t2"),
        agent("t4", "idle", parent = "t1"),
    )

    @Test
    fun helpersAreUnderTheirLeadUntilFolded() {
        val s = session(*team)
        // Its helper works, so its team does.
        assertEquals(listOf("# Working 1", "t1", "  t2", "    t3", "  t4"), s.rows())
        assertEquals(listOf("# Working 1", "t1 folded"), s.rows(folds = mapOf("a t1" to true)))
        val lines = s.agentItems(BY_PRIORITY, emptyMap(), emptyMap()).filterIsInstance<AgentItem.Helper>().map { it.lines }
        assertEquals(listOf(listOf(true), listOf(true, false), listOf(false)), lines)
    }

    @Test
    fun aHelperThatNeedsYouIsNeverFoldedAway() {
        val s = session(*team, agent("t5", "blocked", parent = "t3"))
        assertEquals(listOf("# Blocked 1", "t1", "  t2", "    t3", "      t5", "  t4"), s.rows(folds = mapOf("a t1" to true)))
        assertEquals(1, s.needYou())
    }

    @Test
    fun aPinnedHelperHasItsOwnRowToo() {
        val s = session(*team.also { it[1] = it[1].copy(pinned = true) })
        assertEquals(listOf("# Pinned 1", "t2", "  t3", "# Working 1", "t1", "  t2", "    t3", "  t4"), s.rows())
        val keys = s.agentItems(BY_PRIORITY, emptyMap(), emptyMap()).map { it.key }
        assertEquals(keys.distinct(), keys)
    }

    @Test
    fun bySpaceInTheSessionsOrderThenByMachine() {
        val s = session(
            agent("t1", "idle", space = null),
            agent("t2", "blocked", space = "sp2"),
            agent("t3", "idle", space = "sp1"),
            // hc-tui's own space, which no layout has.
            agent("t4", "working", space = "elsewhere"),
            spaces = listOf(space("sp1", "one", "t3"), space("sp2", "two", "t2")),
        )
        assertEquals(listOf("# one 1", "t3", "# two 1", "t2", "# alpha 2", "t1", "t4"), s.rows(BY_SPACE))
        val section = s.agentItems(BY_SPACE, emptyMap(), mapOf("space:a sp2" to true)).filterIsInstance<AgentItem.Section>()[1]
        assertFalse(section.open)
        assertEquals(Attention.Blocked, section.top.state)
    }

    @Test
    fun rowsThatWouldReadTheSameAreToldApart() {
        val s = session(
            agent("t1", "idle").copy(detail = null), agent("t2", "idle").copy(detail = null, tab = null), agent("t3", "idle"),
            spaces = listOf(space("sp1", "one", "t1", "t3")),
        )
        val names = s.agentItems(BY_PRIORITY, emptyMap(), emptyMap()).filterIsInstance<AgentItem.Agent>()
            .associate { localOf(it.lead.terminal.address) to (it.title to it.detail) }
        assertEquals(mapOf("t1" to ("one" to "1"), "t2" to ("one" to "t2"), "t3" to ("one" to "task t3")), names)
    }

    @Test
    fun aHelperElsewhereSaysWhere() {
        val s = session(
            agent("t1", "idle", facts = facts("s1", cwd = "/home/dev/one")),
            agent("t2", "idle", parent = "t1", facts = facts("h1", lead = "s1", cwd = "/home/dev/other/src")),
            agent("t3", "idle", parent = "t1", facts = facts("h2", lead = "s1", cwd = "/home/dev/one/src")),
            spaces = listOf(space("sp1", "one", "t1")),
        )
        val folders = s.agentItems(BY_PRIORITY, emptyMap(), emptyMap()).filterIsInstance<AgentItem.Helper>().map { it.folder }
        assertEquals(listOf<String?>("src", null), folders)
    }

    @Test
    fun aShellAnAgentLeftIsNotAnAgent() {
        val shell = agent("t1", null, facts = facts("s1")).let { it.copy(agent = null, shown = it.shown.copy(agent = false)) }
        assertEquals(emptyList(), session(shell).leads())
    }

    @Test
    fun onlyFoldsThatCanStillMatterAreKept() {
        val s = session(*team)
        val folds = mapOf("a gone" to true, "b t1" to true, "a t2" to true)
        assertEquals(setOf("b t1", "a t2", "a t1"), s.foldsWith(folds, "a t1", folded = true).keys)
        assertEquals(setOf("b t1"), s.foldsWith(folds, "a t2", folded = false).keys)
        assertTrue(s.foldsWith(emptyMap(), "a t1", folded = false).isEmpty())
    }

    @Test
    fun aLeadWithBackgroundOrReportingHelperStaysInWorking() {
        val bg = session(
            agent("t1", "idle", seen = true, facts = facts("s1")),
            agent("t2", "idle", parent = "t1", facts = facts("h1", lead = "s1").copy(background = true)),
        )
        assertEquals(listOf("# Working 1", "t1", "  t2"), bg.rows())

        val rep = session(
            agent("t1", "idle", seen = true, facts = facts("s1")),
            agent("t2", "idle", parent = "t1", facts = facts("h1", lead = "s1").copy(answer = true)),
        )
        assertEquals(listOf("# Working 1", "t1", "  t2"), rep.rows())
    }
}
