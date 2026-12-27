package com.androidharness.app

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * Credentials, trust decisions and debug material must never leave the
 * device in a cloud backup or device transfer. Chats deliberately may:
 * PRIVACY.md says app data can be included in device/Google backups.
 */
class BackupRulesTest {
    private fun excludes(file: File, section: String? = null): Set<Pair<String, String>> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val roots = if (section == null) listOf(doc.documentElement)
            else listOf(doc.getElementsByTagName(section).item(0) as Element)
        return roots.flatMap { root ->
            val nodes = root.getElementsByTagName("exclude")
            (0 until nodes.length).map {
                val e = nodes.item(it) as Element
                e.getAttribute("domain") to e.getAttribute("path")
            }
        }.toSet()
    }

    private val required = setOf(
        "sharedpref" to "api_keys.xml",
        "sharedpref" to "api_keys_v2.xml",
        "sharedpref" to "wireless_adb.xml",
        "sharedpref" to "remembered_grants.xml",
        "sharedpref" to "nine_router.xml",
        "file" to "mcp-servers.json",
        "file" to "mcp-trust.json",
        "file" to "mcp-approvals.json",
        "file" to "9router",
        "file" to "plugins",
        "file" to "linux",
        "file" to "datastore",
        "file" to "telegram",
        "database" to "debug-log.db",
        "file" to "provider-debug-traces.enc",
        "file" to "cache-prefix-snapshots",
        "file" to "cache-state-v1.tsv",
        "file" to "workspace-file-history",
        "file" to "config-bindings.json",
        "file" to "config",
        "file" to "mass-backups",
        "file" to "github-projects",
        "file" to "shared-tools",
        "file" to "package-cache",
    )

    @Test
    fun legacyCloudBackupExcludesSecretsTrustAndDebugMaterial() {
        val actual = excludes(File("src/main/res/xml/backup_rules.xml"))
        assertTrue("missing: ${required - actual}", actual.containsAll(required))
    }

    @Test
    fun cloudBackupAndDeviceTransferExcludeTheSameMaterial() {
        val file = File("src/main/res/xml/data_extraction_rules.xml")
        val cloud = excludes(file, "cloud-backup")
        val transfer = excludes(file, "device-transfer")
        assertTrue("cloud missing: ${required - cloud}", cloud.containsAll(required))
        assertTrue("transfer missing: ${required - transfer}", transfer.containsAll(required))
    }

    @Test
    fun chatsAreNotExcluded() {
        val all = excludes(File("src/main/res/xml/backup_rules.xml")) +
            excludes(File("src/main/res/xml/data_extraction_rules.xml"), "cloud-backup") +
            excludes(File("src/main/res/xml/data_extraction_rules.xml"), "device-transfer")
        assertTrue(all.none { it.second.startsWith("harness.db") })
    }
}
