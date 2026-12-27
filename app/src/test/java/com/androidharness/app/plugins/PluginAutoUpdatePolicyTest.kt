package com.androidharness.app.plugins

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.serialization.json.Json

class PluginAutoUpdatePolicyTest {
    private fun record(
        id: String,
        scope: String = "global",
        kind: String = "github",
        enabled: Boolean = true,
        autoUpdate: Boolean = true,
        autoUpdateOptInAt: Long = 1,
        checkedAt: Long = 0,
        name: String = id,
        description: String = "",
        ref: String = "",
        projectOverrides: Map<String, Boolean> = emptyMap(),
    ) = InstalledPlugin(
        id = id, name = name, version = "1.0.0", description = description,
        origin = PluginOrigin(kind, "owner/$id", ref), revision = "abc",
        scope = scope, scopeLabel = scope, directory = "00000000-0000-0000-0000-000000000000",
        digest = "digest", enabled = enabled, autoUpdate = autoUpdate,
        autoUpdateOptInAt = autoUpdateOptInAt, checkedAt = checkedAt,
        projectOverrides = projectOverrides,
    )

    @Test fun updatesFilterShowsGlobalAndProjectPlugins() {
        // Regression: "updates" fell through to the project-scope branch, so a
        // global plugin with an update (the common case) showed an empty list
        // while the banner counted it.
        val global = record("global-one")
        val project = record("project-one", scope = "project:abc")
        val current = record("current")
        val visible = PluginAutoUpdatePolicy.visible(
            listOf(global, project, current), "updates", "project:abc",
            setOf("global-one", "project-one"), "",
        )
        assertEquals(listOf("global-one", "project-one"), visible.map { it.id })
    }

    @Test fun scopeFiltersStillSeparateGlobalAndProject() {
        val global = record("g")
        val project = record("p", scope = "project:abc")
        val other = record("o", scope = "project:xyz")
        val all = listOf(global, project, other)
        assertEquals(listOf("g"), PluginAutoUpdatePolicy.visible(all, "global", "project:abc", emptySet(), "").map { it.id })
        assertEquals(listOf("p"), PluginAutoUpdatePolicy.visible(all, "project", "project:abc", emptySet(), "").map { it.id })
        assertEquals(3, PluginAutoUpdatePolicy.visible(all, "all", "project:abc", emptySet(), "").size)
    }

    @Test fun visibleAppliesSearchWords() {
        val a = record("a", name = "academy-guide", description = "Claude courses")
        val b = record("b", name = "other", description = "nothing")
        assertEquals(
            listOf("a"),
            PluginAutoUpdatePolicy.visible(listOf(a, b), "all", null, emptySet(), "academy courses").map { it.id },
        )
    }

    @Test fun eligibleCoversGlobalAndProjectButNotDisabled() {
        val now = 100_000_000L
        val every = 6 * 60 * 60 * 1000L
        assertTrue(PluginAutoUpdatePolicy.eligible(record("g"), now, every))
        assertTrue(PluginAutoUpdatePolicy.eligible(record("p", scope = "project:abc"), now, every))
        // A disabled plugin's code is not refreshed in the background, even
        // with its toggle on and even under an explicit update-all.
        assertFalse(PluginAutoUpdatePolicy.eligible(record("d", enabled = false), now, every))
        assertFalse(PluginAutoUpdatePolicy.eligible(record("d", enabled = false), now, every, force = true))
        // Switched on for one project counts as enabled somewhere.
        assertTrue(PluginAutoUpdatePolicy.eligible(
            record("o", enabled = false, projectOverrides = mapOf("project:abc" to true)), now, every))
        assertFalse(PluginAutoUpdatePolicy.eligible(
            record("o", enabled = false, projectOverrides = mapOf("project:abc" to false)), now, every))
        assertTrue(PluginAutoUpdatePolicy.eligible(record("n", kind = "npm"), now, every))
        assertTrue(PluginAutoUpdatePolicy.eligible(record("t", kind = "git"), now, every))
    }

    @Test fun newInstallsDefaultAutoUpdateOff() {
        // The model default is what a fresh install (and a stored record
        // without the field) gets; PluginStore.install only preserves an
        // existing record's stored choice.
        val fresh = InstalledPlugin(
            id = "fresh", name = "fresh", version = "1.0.0", description = "",
            origin = PluginOrigin("github", "owner/fresh"), revision = "abc",
            scope = "global", scopeLabel = "global",
            directory = "00000000-0000-0000-0000-000000000000", digest = "digest",
        )
        assertFalse(fresh.autoUpdate)
        assertFalse(PluginAutoUpdatePolicy.willAutoUpdate(fresh))
    }

    @Test fun pinnedPluginsNeverAutoUpdate() {
        val now = 100_000_000L
        val every = 6 * 60 * 60 * 1000L
        val sha = "0123456789abcdef0123456789abcdef01234567"
        for ((kind, ref) in listOf(
            "npm" to "7.1.0", "npm" to "v7.1.0", "github" to "v7.1.0",
            "git" to "7.1.0", "github" to sha, "npm" to "7.1.0-beta.1",
            "npm" to "=7.1.0", "github" to "v7.1", "github" to "v7",
            "git" to "abc1234", "github" to "0123abc",
        )) {
            val pinned = record("pin", kind = kind, ref = ref)
            assertTrue("$kind $ref", PluginAutoUpdatePolicy.isPinned(pinned.origin))
            assertFalse("$kind $ref", PluginAutoUpdatePolicy.eligible(pinned, now, every))
            assertFalse("$kind $ref", PluginAutoUpdatePolicy.eligible(pinned, now, every, force = true))
            assertEquals("$kind $ref", 0L, PluginAutoUpdatePolicy.nextAttemptAt(pinned, now, every))
        }
        // Moving refs are not pins and stay eligible.
        for ((kind, ref) in listOf(
            "npm" to "latest", "npm" to "beta", "github" to "main", "github" to "",
            "github" to "2024", "git" to "release/2024",
        )) {
            val moving = record("mv", kind = kind, ref = ref)
            assertFalse("$kind $ref", PluginAutoUpdatePolicy.isPinned(moving.origin))
            assertTrue("$kind $ref", PluginAutoUpdatePolicy.eligible(moving, now, every))
        }
        // Prompt-on-open and due() skip pinned and disabled alike.
        val pinned = record("pin", ref = "v7.1.0")
        val disabled = record("dis", enabled = false)
        val moving = record("mv", ref = "main")
        assertEquals(setOf("mv"), PluginAutoUpdatePolicy.promptUpdateIds(
            listOf(pinned, disabled, moving), setOf("pin", "dis", "mv")))
        assertEquals(listOf("mv"), PluginAutoUpdatePolicy.due(
            listOf(pinned, disabled, moving), now, every, force = true).map { it.id })
        // The status line names why, instead of promising a retry.
        assertTrue(PluginAutoUpdatePolicy.updateStatusLines(pinned, 0).toMap()["Next check"]!!
            .contains("pinned to v7.1.0"))
        assertEquals("plugin disabled",
            PluginAutoUpdatePolicy.updateStatusLines(disabled, 0).toMap()["Next check"])
    }

    @Test fun toggleOffAndLocalSourcesNeverAutoUpdate() {
        val now = 100_000_000L
        val every = 6 * 60 * 60 * 1000L
        assertFalse(PluginAutoUpdatePolicy.eligible(record("off", autoUpdate = false), now, every))
        assertFalse(PluginAutoUpdatePolicy.eligible(record("off", autoUpdate = false), now, every, force = true))
        for (kind in listOf("archive", "folder", "builtin", "installer", "mcp", "url")) {
            assertFalse(kind, PluginAutoUpdatePolicy.eligible(record("x", kind = kind), now, every, force = true))
        }
    }

    @Test fun intervalGateAndForce() {
        val every = 6 * 60 * 60 * 1000L
        val checked = record("c", checkedAt = 1_000_000L)
        assertFalse(PluginAutoUpdatePolicy.eligible(checked, 1_000_000L + every, every))
        assertTrue(PluginAutoUpdatePolicy.eligible(checked, 1_000_001L + every, every))
        assertTrue(PluginAutoUpdatePolicy.eligible(checked, 1_000_000L, every, force = true))
        assertEquals(
            listOf("c"),
            PluginAutoUpdatePolicy.due(listOf(checked, record("off", autoUpdate = false)), 1_000_000L, every, force = true).map { it.id },
        )
    }

    @Test fun foregroundTriggerIsThrottled() {
        val interval = PluginAutoUpdatePolicy.FOREGROUND_INTERVAL_MS
        assertTrue(PluginAutoUpdatePolicy.foregroundDue(0, 1_000_000L))
        assertFalse(PluginAutoUpdatePolicy.foregroundDue(1_000_000L, 1_000_000L + interval - 1))
        assertTrue(PluginAutoUpdatePolicy.foregroundDue(1_000_000L, 1_000_000L + interval))
    }

    @Test fun updateOriginKeepsExactPinsAndMovingRefs() {
        // An exact-version pin is a deliberate choice of that code: no
        // update path rewrites it to npm latest or the default branch.
        assertEquals("7.1.0",
            PluginAutoUpdatePolicy.updateOrigin(PluginOrigin("npm", "rea-agents", "7.1.0")).ref)
        assertEquals("v7.1.0",
            PluginAutoUpdatePolicy.updateOrigin(PluginOrigin("npm", "rea-agents", "v7.1.0")).ref)
        assertEquals("v7.1.0",
            PluginAutoUpdatePolicy.updateOrigin(PluginOrigin("github", "morluto/rea", "v7.1.0")).ref)
        assertEquals("7.1.0",
            PluginAutoUpdatePolicy.updateOrigin(PluginOrigin("git", "https://example.com/rea", "7.1.0")).ref)
        // Moving refs already track updates and stay as chosen.
        assertEquals("latest",
            PluginAutoUpdatePolicy.updateOrigin(PluginOrigin("npm", "rea-agents", "latest")).ref)
        assertEquals("beta",
            PluginAutoUpdatePolicy.updateOrigin(PluginOrigin("npm", "rea-agents", "beta")).ref)
        assertEquals("main",
            PluginAutoUpdatePolicy.updateOrigin(PluginOrigin("github", "morluto/rea", "main")).ref)
        assertEquals("",
            PluginAutoUpdatePolicy.updateOrigin(PluginOrigin("github", "morluto/rea", "")).ref)
        // Other kinds are untouched.
        assertEquals("7.1.0",
            PluginAutoUpdatePolicy.updateOrigin(PluginOrigin("archive", "file.zip", "7.1.0")).ref)
        // Identity fields survive untouched.
        val pinned = PluginAutoUpdatePolicy.updateOrigin(
            PluginOrigin("github", "morluto/rea", "v7.1.0", "plugins/rea", "{}", "market", "rea"))
        assertEquals("v7.1.0", pinned.ref)
        assertEquals("plugins/rea", pinned.subdirectory)
        assertEquals("rea", pinned.name)
    }

    @Test fun sameRevisionShortCircuitsAndDetailsFieldsAreComplete() {
        val sha = "719bc4d770751e89b8937629f83a2f87bcdef070"
        assertTrue(PluginAutoUpdatePolicy.sameRevision(sha, sha))
        assertFalse(PluginAutoUpdatePolicy.sameRevision(sha, sha.dropLast(1) + "1"))
        assertFalse(PluginAutoUpdatePolicy.sameRevision("", sha))
        assertTrue(PluginAutoUpdatePolicy.sameRevision(sha.take(7), sha))
        assertFalse(PluginAutoUpdatePolicy.sameRevision("719bc4", sha))
        val academy = record("academy-guide", checkedAt = 1_000_000L).copy(
            version = "0.0.0", revision = sha, remoteRevision = sha,
            lastUpdateAttemptAt = 1_000_000L, lastUpdateResult = "up to date",
            lastUpdatePhase = "checking remote revision",
        )
        val lines = PluginAutoUpdatePolicy.updateStatusLines(academy, 2_000_000L).toMap()
        assertEquals(sha, lines["Installed revision"])
        assertEquals(sha, lines["Remote revision"])
        assertTrue(lines["Last checked"]!!.isNotBlank())
        assertTrue(lines["Last update attempt"]!!.isNotBlank())
        assertEquals("up to date", lines["Last update result"])
        assertEquals("checking remote revision", lines["Last update phase"])
        assertTrue(lines["Next check"]!!.isNotBlank())
    }

    @Test fun branchTrackedPromptUpdateAndNextAttempt() {
        val every = 6 * 60 * 60 * 1000L
        val rea = record("rea", checkedAt = 1_000_000L).copy(
            origin = PluginOrigin("github", "morluto/rea", "main"),
            revision = "0123456789abcdef0123456789abcdef01234567", version = "7.1.0")
        val off = record("off", autoUpdate = false)
        // Catalog proved an update and the toggle is on: prompt despite the gate.
        assertEquals(setOf("rea"),
            PluginAutoUpdatePolicy.promptUpdateIds(listOf(rea, off), setOf("rea", "off")))
        assertFalse(PluginAutoUpdatePolicy.eligible(rea, 1_000_000L, every))
        assertTrue(PluginAutoUpdatePolicy.eligible(rea, 1_000_000L, every, force = true))
        assertEquals(1_000_000L + every,
            PluginAutoUpdatePolicy.nextAttemptAt(rea, 1_000_000L, every))
        assertEquals(0L, PluginAutoUpdatePolicy.nextAttemptAt(rea, 1_000_000L + every, every))
        assertEquals("0123456", PluginAutoUpdatePolicy.shortRevision(rea.revision))
        assertEquals("7.1.0", PluginAutoUpdatePolicy.shortRevision("7.1.0"))
    }

    @Test fun legacyUnconfirmedAutoUpdateIsQuarantined() {
        val now = 100_000_000L
        val every = 6 * 60 * 60 * 1000L
        // Stored true with no opt-in stamp: indistinguishable from the old
        // default-on, so it never updates by itself until confirmed.
        val legacy = record("legacy", autoUpdateOptInAt = 0)
        assertTrue(legacy.autoUpdateUnconfirmed)
        assertFalse(PluginAutoUpdatePolicy.willAutoUpdate(legacy))
        assertFalse(PluginAutoUpdatePolicy.eligible(legacy, now, every))
        assertFalse(PluginAutoUpdatePolicy.eligible(legacy, now, every, force = true))
        assertTrue(PluginAutoUpdatePolicy.due(listOf(legacy), now, every, force = true).isEmpty())
        assertTrue(PluginAutoUpdatePolicy.promptUpdateIds(listOf(legacy), setOf("legacy")).isEmpty())
        assertEquals(0L, PluginAutoUpdatePolicy.nextAttemptAt(legacy, now, every))
        assertEquals("automatic update paused — confirm in Plugins",
            PluginAutoUpdatePolicy.updateStatusLines(legacy, 0).toMap()["Next check"])
        // Confirmed records behave exactly as before.
        val confirmed = record("confirmed", autoUpdateOptInAt = 42)
        assertFalse(confirmed.autoUpdateUnconfirmed)
        assertTrue(PluginAutoUpdatePolicy.eligible(confirmed, now, every, force = true))
        // Off is off, stamp or not; off was always deliberate.
        assertFalse(record("off", autoUpdate = false, autoUpdateOptInAt = 0).autoUpdateUnconfirmed)
        assertFalse(PluginAutoUpdatePolicy.eligible(
            record("off", autoUpdate = false, autoUpdateOptInAt = 42), now, every, force = true))
    }

    @Test fun legacyRegistryRecordWithoutOptInFieldDecodesUnconfirmed() {
        // The actual migration path: a pre-4.1-82 installed.json record has
        // autoUpdate=true and no autoUpdateOptInAt field at all.
        val legacy = Json.decodeFromString<InstalledPlugin>(
            """{"id":"x","name":"x","version":"1.0.0","description":"",
            "origin":{"kind":"github","target":"owner/x"},
            "revision":"abc","scope":"global","scopeLabel":"global",
            "directory":"00000000-0000-0000-0000-000000000000","digest":"d",
            "autoUpdate":true}""")
        assertTrue(legacy.autoUpdate)
        assertEquals(0L, legacy.autoUpdateOptInAt)
        assertTrue(legacy.autoUpdateUnconfirmed)
        assertFalse(PluginAutoUpdatePolicy.willAutoUpdate(legacy))
    }

    @Test fun sameAutoUpdateSourceOnlyForSameRepositoryAndMovingRef() {
        val main = PluginOrigin("github", "Owner/Repo", "main", "plugins/x")
        // Same source, cosmetic differences only.
        assertTrue(PluginAutoUpdatePolicy.sameAutoUpdateSource(main, main.copy(target = "owner/repo.git", subdirectory = "/plugins/x/")))
        assertTrue(PluginAutoUpdatePolicy.sameAutoUpdateSource(PluginOrigin("npm", "pkg", ""), PluginOrigin("npm", "pkg", "latest")))
        // Landing on a pin keeps consent; the pin itself never auto-updates.
        assertTrue(PluginAutoUpdatePolicy.sameAutoUpdateSource(main, main.copy(ref = "0123456789abcdef0123456789abcdef01234567")))
        assertTrue(PluginAutoUpdatePolicy.sameAutoUpdateSource(PluginOrigin("npm", "pkg", "latest"), PluginOrigin("npm", "pkg", "2.0.0")))
        // A different repository, subfolder, kind or moving ref is a new source.
        assertFalse(PluginAutoUpdatePolicy.sameAutoUpdateSource(main, main.copy(target = "evil/repo")))
        assertFalse(PluginAutoUpdatePolicy.sameAutoUpdateSource(main, main.copy(subdirectory = "plugins/y")))
        assertFalse(PluginAutoUpdatePolicy.sameAutoUpdateSource(main, PluginOrigin("npm", "repo", "latest")))
        assertFalse(PluginAutoUpdatePolicy.sameAutoUpdateSource(main, main.copy(ref = "develop")))
        // Moving off a pin onto a moving ref must be confirmed again.
        assertFalse(PluginAutoUpdatePolicy.sameAutoUpdateSource(PluginOrigin("npm", "pkg", "1.0.0"), PluginOrigin("npm", "pkg", "latest")))
        assertFalse(PluginAutoUpdatePolicy.sameAutoUpdateSource(PluginOrigin("npm", "pkg", "beta"), PluginOrigin("npm", "pkg", "latest")))
    }
}
