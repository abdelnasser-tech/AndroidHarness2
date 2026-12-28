package com.androidharness.app.tools

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceIncidentDiagnosticsTest {

    private fun skill(): String = listOf(
        File("src/main/assets/skills/device-incident/SKILL.md"),
        File("app/src/main/assets/skills/device-incident/SKILL.md"),
    ).first { it.exists() }.readText()

    @Test fun namespaceFirstDbCopyFullTableListNoSampling() {
        val script = DeviceIncidentDiagnostics.namespaceFirstDbCopyScript(
            "/data/user/0/com.example/databases/external.db",
            "/data/local/tmp/db_copy",
        )
        // Init namespace is tried before the local view.
        assertTrue(script.contains(
            "/proc/1/root/data/user/0/com.example/databases/external.db"))
        assertTrue(script.indexOf("SRC_NS=init") <
            script.indexOf("SRC_NS=local"))
        assertTrue(script.contains("db_source_namespace="))
        // DB plus both sidecars copied as one set, then hashed.
        assertTrue(script.contains("\"-wal\""))
        assertTrue(script.contains("\"-shm\""))
        assertTrue(script.contains("sha256sum"))
        assertTrue(script.contains("ls -laZ"))
        // Full inventory: every table, ordered, counted, no sampling.
        assertTrue(script.contains("sqlite_master"))
        assertTrue(script.contains("type='table'"))
        assertTrue(script.contains("ORDER BY name"))
        assertTrue(script.contains("full_table_list="))
        assertTrue(script.contains("table_count="))
        assertTrue(script.contains("mode=ro"))
        assertFalse(script.contains("LIMIT"))
        // Heredoc terminator at column 0 or the shell never ends it.
        assertTrue(script.lines().any { it == "PY" })
        // Live DB is never written by the template.
        assertFalse(script.contains("content delete"))
        val skill = skill()
        assertTrue(skill.contains("/proc/1/root/data/user/0/"))
        assertTrue(skill.contains("FULL table list"))
        assertTrue(skill.contains("Never sample tables"))
        assertFalse(skill.contains("LIMIT"))
    }

    @Test fun samsungStoreModeReadsNodeNeverWritesOrCompatChecks() {
        val script = DeviceIncidentDiagnostics.samsungStoreModeReadScript()
        assertTrue(script.contains(
            "/sys/class/power_supply/battery/store_mode"))
        assertTrue(script.contains("cat \"\$node\""))
        assertTrue(script.contains("store_mode_value="))
        assertTrue(script.contains("UNPROVEN"))
        assertTrue(script.contains("do_not_infer_from_module_files"))
        // Strictly read-only: never writes store, slate, or test
        // nodes, no compat check, no module-file read.
        assertTrue(script.contains("strictly_read_only"))
        assertTrue(script.contains("never_write_store_slate_test_nodes"))
        assertTrue(script.contains("never write store_mode, batt_slate_mode, or test_mode"))
        assertFalse(script.contains("> \"\$node\""))
        assertFalse(script.contains("echo 0 >"))
        assertFalse(script.contains("echo 1 >"))
        assertFalse(Regex(""">\\s*\"?\\S*(store_mode|batt_slate_mode|test_mode)""")
            .containsMatchIn(script))
        assertFalse(Regex("""\\btee\\b[^'\\n]*(store_mode|batt_slate_mode|test_mode)""")
            .containsMatchIn(script))
        // last_check is named only in the do-not-infer note, never read.
        assertFalse(script.contains("/data/adb"))
        assertFalse(Regex("""cat[^'\n]*last_check""").containsMatchIn(script))
        assertTrue(script.contains("never run any Launch Compatibility Check"))
        val skill = skill()
        assertTrue(skill.contains("Module config files"))
        assertTrue(skill.contains("Strictly read-only diagnostic"))
        assertTrue(skill.contains(
            "never write store_mode, batt_slate_mode, or test_mode"))
        assertTrue(skill.contains("never run a Launch"))
        assertTrue(skill.contains("store_mode=UNPROVEN"))
    }

    @Test fun deepSleepRouteLabelsDumpsysOnlyUnproven() {
        val script = DeviceIncidentDiagnostics.deepSleepEvidenceScript()
        assertTrue(script.contains("/sys/kernel/debug/suspend_stats"))
        assertTrue(script.contains("suspend_stats=UNAVAILABLE"))
        assertTrue(script.contains("dumpsys power"))
        assertTrue(script.contains("dumpsys battery"))
        assertTrue(script.contains("dumpsys batterystats"))
        assertTrue(script.contains("deep_sleep=UNPROVEN"))
        assertTrue(script.contains("/proc/uptime"))
        assertTrue(DeviceIncidentDiagnostics.deepSleepLabel(
            suspendSuccessDelta = 3,
            wallMinusUptimeDeltaSec = null,
            dumpsysOnly = false).startsWith("VERIFIED"))
        assertTrue(DeviceIncidentDiagnostics.deepSleepLabel(
            suspendSuccessDelta = 0,
            wallMinusUptimeDeltaSec = null,
            dumpsysOnly = false).contains("no successful suspend"))
        assertTrue(DeviceIncidentDiagnostics.deepSleepLabel(
            suspendSuccessDelta = null,
            wallMinusUptimeDeltaSec = 600,
            dumpsysOnly = false).startsWith("VERIFIED"))
        assertTrue(DeviceIncidentDiagnostics.deepSleepLabel(
            suspendSuccessDelta = null,
            wallMinusUptimeDeltaSec = null,
            dumpsysOnly = true).startsWith("UNPROVEN"))
        val skill = skill()
        assertTrue(skill.contains("label deep sleep UNPROVEN"))
        assertTrue(skill.contains("dumpsys power"))
    }

    @Test fun bluetoothBondedDeltaAndFlap() {
        val script = DeviceIncidentDiagnostics.bluetoothBondedSnapshotScript()
        assertTrue(script.contains("dumpsys bluetooth_manager"))
        assertTrue(script.contains("pidof com.android.bluetooth"))
        assertTrue(script.contains("never_toggle"))
        assertFalse(script.contains("svc bluetooth"))
        assertFalse(script.contains("settings put"))

        val dump = """
            Adapter state: ON
            Bonded devices:
              AA:BB:CC:DD:EE:01 [BR/EDR] Buds
              AA:BB:CC:DD:EE:02 [LE] Watch
            Connected devices:
              AA:BB:CC:DD:EE:03 Phone
        """.trimIndent()
        val bonded = DeviceIncidentDiagnostics.parseBondedDevices(dump)
        assertEquals(setOf("AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:02"),
            bonded.keys)
        assertEquals("Buds", bonded["AA:BB:CC:DD:EE:01"])

        fun snap(label: String, devices: Map<String, String>,
            pid: Int = 100, state: String = "ON") =
            DeviceIncidentDiagnostics.BluetoothSnapshot(label, devices, state, pid)

        val buds = mapOf("AA:BB:CC:DD:EE:01" to "Buds")
        val both = buds + ("AA:BB:CC:DD:EE:02" to "Watch")
        // Removed bond: named, masked, re-pair owed, not flap.
        val removed = DeviceIncidentDiagnostics.diagnoseBluetooth(
            listOf(snap("a", both), snap("b", buds)))
        assertEquals(setOf("AA:BB:CC:DD:EE:02"), removed.removed.keys)
        assertFalse(removed.flap)
        assertTrue(removed.summary.contains("Watch"))
        assertTrue(removed.summary.contains("re-pair"))
        assertFalse(removed.summary.contains("AA:BB:CC:DD:EE:02"))
        // Oscillation is flap.
        val flap = DeviceIncidentDiagnostics.diagnoseBluetooth(
            listOf(snap("a", both), snap("b", buds), snap("c", both)))
        assertTrue(flap.flap)
        assertEquals(listOf(2, 1, 2), flap.bondedCounts)
        // PID turnover twice is flap even with a stable bonded set.
        val pidFlap = DeviceIncidentDiagnostics.diagnoseBluetooth(
            listOf(snap("a", both, pid = 100), snap("b", both, pid = 101),
                snap("c", both, pid = 102)))
        assertTrue(pidFlap.flap)
        // Stable set and single-sample honesty.
        val stable = DeviceIncidentDiagnostics.diagnoseBluetooth(
            listOf(snap("a", both), snap("b", both)))
        assertFalse(stable.flap)
        assertTrue(stable.summary.contains("stable"))
        val single = DeviceIncidentDiagnostics.diagnoseBluetooth(
            listOf(snap("a", both)))
        assertTrue(single.summary.contains("UNPROVEN"))
        val skill = skill()
        assertTrue(skill.contains("bonded delta"))
        assertTrue(skill.contains("owed a re-pair"))
    }

    @Test fun gpuMaxSemanticsNeedWholeBatch() {
        val script = DeviceIncidentDiagnostics.gpuDiagnosticsScript()
        for (field in listOf("thermal_pwrlevel", "gpuclk", "min_gpuclk",
            "max_gpuclk", "gpu_available_frequencies",
            "devfreq/cur_freq", "devfreq/min_freq", "devfreq/max_freq",
            "devfreq/governor", "dumpsys thermalservice")) {
            assertTrue(field, script.contains(field))
        }
        assertTrue(script.contains("not the hardware maximum"))
        assertTrue(script.contains("higher means a lower clock ceiling"))
        // No writes to GPU nodes.
        assertFalse(script.contains("> \"\$base"))

        // Thermally capped ceiling: pwrlevel inverse, cur at max.
        val capped = DeviceIncidentDiagnostics.diagnoseGpu(
            DeviceIncidentDiagnostics.GpuReading(
                thermalPwrlevel = 9, curMhz = 525, minMhz = 160,
                maxMhz = 525, governor = "msm-adreno-tz",
                thermalStatus = 4))
        assertTrue(capped.complete)
        assertEquals(true, capped.atCeiling)
        assertTrue(capped.summary.contains("thermally voted ceiling"))
        assertTrue(capped.summary.contains("not hardware max"))
        assertTrue(capped.summary.contains("governor=msm-adreno-tz"))
        assertTrue(capped.summary.contains("thermal_status=4"))
        // Below ceiling: max is not limiting this sample.
        val below = DeviceIncidentDiagnostics.diagnoseGpu(
            DeviceIncidentDiagnostics.GpuReading(
                thermalPwrlevel = 6, curMhz = 400, minMhz = 160,
                maxMhz = 734, governor = "msm-adreno-tz",
                thermalStatus = 2))
        assertEquals(false, below.atCeiling)
        assertTrue(below.summary.contains("not limiting"))
        // Missing any field: UNPROVEN, missing named.
        val incomplete = DeviceIncidentDiagnostics.diagnoseGpu(
            DeviceIncidentDiagnostics.GpuReading(
                thermalPwrlevel = 9, curMhz = null, minMhz = null,
                maxMhz = 525, governor = null, thermalStatus = null))
        assertFalse(incomplete.complete)
        assertTrue(incomplete.summary.contains("UNPROVEN"))
        assertTrue(incomplete.summary.contains("governor"))
        assertTrue(incomplete.summary.contains("thermal_status"))
        val skill = skill()
        assertTrue(skill.contains("GPU max semantics"))
        assertTrue(skill.contains("thermal_pwrlevel is inverse"))
    }
}
