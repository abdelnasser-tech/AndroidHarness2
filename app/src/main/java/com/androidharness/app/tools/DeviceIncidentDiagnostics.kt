package com.androidharness.app.tools

/**
 * v4.1-157 device-incident diagnostic helpers/templates.
 *
 * Pure runtime logic and read-only shell templates only: no frozen
 * prompt, tool schema, ordering, description, or routing bytes are
 * touched, and nothing here is wired into the tool registry. The
 * device-incident skill carries the same templates for the agent to
 * run through the existing shell tool; these helpers keep the exact
 * shapes unit-testable so an audit cannot silently regress them
 * (sampled table lists, module-file store_mode inference, dumpsys-only
 * deep-sleep claims, single-snapshot Bluetooth deltas, GPU max read
 * without its thermal/governor context).
 */
internal object DeviceIncidentDiagnostics {

    private fun shq(path: String): String = "'" + path.replace("'", "'\\''") + "'"

    /**
     * Namespace-first DB copy: the init-namespace path
     * (/proc/1/root/...) is tried before the local mount view, because
     * an app-namespace view can show a missing or empty database that
     * is not the live one. DB plus -wal/-shm are copied as one set to
     * an offline destination, hashed, then inventoried read-only with
     * the FULL table list and a row count for every table. No sampled
     * tables, no LIMIT. The live database is never opened or written.
     */
    fun namespaceFirstDbCopyScript(
        dbPath: String,
        destDir: String,
        userId: Int = 0,
    ): String {
        val rel = dbPath
            .removePrefix("/proc/1/root/")
            .removePrefix("data/user/$userId/")
            .removePrefix("/data/user/$userId/")
            .removePrefix("/data/data/")
            .removePrefix("data/data/")
            .removePrefix("/")
        val initPath = "/proc/1/root/data/user/$userId/$rel"
        val base = dbPath.substringAfterLast('/')
        val inventory = fullTableInventoryPython()
        // Built line by line, not trimIndent: the heredoc terminator
        // must sit at column 0 or the shell never ends the heredoc.
        return listOf(
            "echo 'db_copy=namespace_first init_before_local full_table_list_no_sampling'",
            "INIT=${shq(initPath)}",
            "LOCAL=${shq(dbPath)}",
            "DEST=${shq(destDir)}",
            "echo \"db_init_path=\$INIT\"",
            "echo \"db_local_path=\$LOCAL\"",
            "ls -laZ \"\$INIT\" \"\$INIT-wal\" \"\$INIT-shm\" 2>&1",
            "ls -laZ \"\$LOCAL\" \"\$LOCAL-wal\" \"\$LOCAL-shm\" 2>&1",
            "if [ -f \"\$INIT\" ]; then SRC=\"\$INIT\"; SRC_NS=init;",
            "elif [ -f \"\$LOCAL\" ]; then SRC=\"\$LOCAL\"; SRC_NS=local;",
            "else echo 'db_copy=UNPROVEN source_missing_in_both_namespaces'; exit 2; fi",
            "echo \"db_source_namespace=\$SRC_NS src=\$SRC\"",
            "mkdir -p \"\$DEST\" || exit 3",
            "for suffix in \"\" \"-wal\" \"-shm\"; do",
            "  if [ -f \"\$SRC\$suffix\" ]; then",
            "    cp \"\$SRC\$suffix\" \"\$DEST/$base\$suffix\" || exit 4",
            "    echo \"copied=$base\$suffix\"",
            "  else",
            "    echo \"sidecar_absent=\$suffix\"",
            "  fi",
            "done",
            "ls -l \"\$DEST/$base\" \"\$DEST/$base-wal\" \"\$DEST/$base-shm\" 2>&1",
            "sha256sum \"\$DEST/$base\" 2>&1",
            "python3 - \"\$DEST/$base\" <<'PY'",
            inventory,
            "PY",
            "echo 'db_copy_note=offline copy only, live DB untouched; if the owner was running the WAL set may be torn, quiesce the owner or repeat the copy and compare sha256 and size before trusting counts'",
        ).joinToString("\n")
    }

    /**
     * Full table inventory for an offline copy: integrity_check, the
     * complete ordered table list from sqlite_master, and a row count
     * for every table. Deliberately no LIMIT and no sampled subset:
     * a sampled list once hid which tables a staged DB actually had.
     */
    fun fullTableInventoryPython(): String = """
        import sqlite3, sys, urllib.parse
        p = sys.argv[1]
        c = sqlite3.connect('file:' + urllib.parse.quote(p) + '?mode=ro', uri=True)
        print('integrity_check=' + str(c.execute('PRAGMA integrity_check').fetchone()[0]))
        tables = [r[0] for r in c.execute(
            "SELECT name FROM sqlite_master WHERE type='table' "
            "AND name NOT LIKE 'sqlite_%' ORDER BY name")]
        print('table_count=%d' % len(tables))
        for t in tables:
            n = c.execute('SELECT COUNT(*) FROM "' + t.replace('"', '""') + '"').fetchone()[0]
            print('table %s rows=%d' % (t, n))
        print('full_table_list=' + ','.join(tables))
    """.trimIndent()

    /**
     * Samsung store_mode evidence is the sysfs node itself, read only.
     * Strictly read-only diagnostic: never write the store_mode,
     * batt_slate_mode, or test_mode nodes, and never run a Launch
     * Compatibility Check, which writes those charging nodes.
     * Module config files (last_check and friends) prove nothing about
     * the node: their absence once read as "not latched" while the
     * node state was the actual question. Never write the node to
     * clear it (a latched value did not clear by rewriting 0).
     * dumpsys battery rides along as charging-path context.
     */
    fun samsungStoreModeReadScript(): String = """
        echo 'store_mode_evidence=node_read_only strictly_read_only never_write_store_slate_test_nodes never_compat_check'
        found=0
        for node in /sys/class/power_supply/battery/store_mode /sys/devices/platform/battery/power_supply/battery/store_mode; do
          if [ -e "${'$'}node" ]; then
            found=1
            echo "store_mode_node=${'$'}node"
            ls -l "${'$'}node"
            echo "store_mode_value=$(cat "${'$'}node" 2>&1)"
          fi
        done
        [ "${'$'}found" = 1 ] || echo 'store_mode=UNPROVEN node_absent do_not_infer_from_module_files'
        dumpsys battery | grep -E 'AC powered|USB powered|Wireless powered|status:|level:|present:' | head -n 20
        echo 'store_mode_note=value 1 is a charging-path block candidate; strictly read-only, never write store_mode, batt_slate_mode, or test_mode, never run any Launch Compatibility Check; module config or last_check absence proves nothing about the node'
    """.trimIndent()

    /**
     * Deep-sleep evidence route: kernel suspend_stats first; when it
     * is unavailable (debugfs permission is the usual reason),
     * dumpsys power/battery/batterystats are alternatives for context
     * only. Screen off, doze, or a flat battery line do not prove
     * suspend, so the label stays UNPROVEN without kernel proof or a
     * wall-clock versus kernel-uptime delta over a screen-off
     * interval (uptime pauses in suspend, wall clock does not).
     */
    fun deepSleepEvidenceScript(): String = """
        echo 'deep_sleep_route=suspend_stats_first dumpsys_alternatives label_unproven_without_kernel_proof'
        echo "wall=$(date +%s)"
        echo "uptime=$(cat /proc/uptime)"
        found=0
        for f in /sys/kernel/debug/suspend_stats /d/suspend_stats /sys/power/suspend_stats; do
          if [ -r "${'$'}f" ]; then
            found=1
            echo "suspend_stats=${'$'}f"
            cat "${'$'}f"
          fi
        done
        [ "${'$'}found" = 1 ] || echo 'suspend_stats=UNAVAILABLE'
        echo '--- dumpsys power (alternative, not proof) ---'
        dumpsys power | grep -i -E 'mWakefulness|wake lock|wakelock|suspend|doze|mHolding' | head -n 60
        echo '--- dumpsys battery (alternative, not proof) ---'
        dumpsys battery | head -n 30
        echo '--- dumpsys batterystats (alternative, not proof) ---'
        dumpsys batterystats | grep -i -E 'suspend|doze|screen off|wakeup|deep sleep' | head -n 60
        echo 'deep_sleep=UNPROVEN unless suspend_stats success delta or wall-minus-uptime delta over a screen-off interval proves suspend; dumpsys power/battery alone is INFERRED at best'
    """.trimIndent()

    /** Label a deep-sleep claim from the evidence actually in hand. */
    fun deepSleepLabel(
        suspendSuccessDelta: Long?,
        wallMinusUptimeDeltaSec: Long?,
        dumpsysOnly: Boolean,
    ): String = when {
        suspendSuccessDelta != null && suspendSuccessDelta > 0 ->
            "VERIFIED deep sleep: suspend_stats success delta " +
                "$suspendSuccessDelta over the interval"
        suspendSuccessDelta != null ->
            "VERIFIED no successful suspend in the interval: " +
                "suspend_stats success delta 0"
        wallMinusUptimeDeltaSec != null && wallMinusUptimeDeltaSec >= 10 ->
            "VERIFIED suspend occurred: wall clock advanced " +
                "${wallMinusUptimeDeltaSec}s more than kernel uptime " +
                "over the interval, approximately that long in suspend"
        dumpsysOnly ->
            "UNPROVEN deep sleep: dumpsys power/battery evidence only; " +
                "screen off or doze does not prove suspend"
        else ->
            "UNPROVEN deep sleep: no suspend_stats, no wall/uptime " +
                "delta, dumpsys alone cannot prove it"
    }

    /** One Bluetooth bonded-state sample. [bonded] is MAC to name. */
    data class BluetoothSnapshot(
        val label: String,
        val bonded: Map<String, String>,
        val adapterState: String? = null,
        val bluetoothPid: Int? = null,
    )

    data class BluetoothDiagnosis(
        val added: Map<String, String>,
        val removed: Map<String, String>,
        val bondedCounts: List<Int>,
        val flap: Boolean,
        val summary: String,
    )

    /**
     * Read-only bonded delta/flap sampling: repeated bounded
     * dumpsys bluetooth_manager samples with wall time and the
     * bluetooth process PID, plus one bounded crash-line check.
     * Never toggles Bluetooth, never unpairs, never restarts the
     * stack as a diagnostic: a removed bond is reported for re-pair,
     * not healed over.
     */
    fun bluetoothBondedSnapshotScript(samples: Int = 3, intervalSec: Int = 5): String = """
        echo 'bluetooth_bonded_diag=read_only never_toggle never_unpair'
        i=1
        while [ "${'$'}i" -le $samples ]; do
          echo "sample=${'$'}i wall=$(date +%s) bluetooth_pid=$(pidof com.android.bluetooth)"
          out=$(dumpsys bluetooth_manager)
          printf '%s\n' "${'$'}out" | grep -i -E 'adapter state|state:|bonded|enabled' | head -n 80
          i=${'$'}((i + 1))
          [ "${'$'}i" -le $samples ] && sleep $intervalSec
        done
        logcat -d -t 200 | grep -i -E 'bluetooth.*(crash|died|fatal)|com.android.bluetooth.*died' | head -n 20
        echo 'bluetooth_note=compare bonded sets across samples; a bond present then absent is removed and owed a re-pair, count or PID oscillation is flap; one sample proves no delta'
    """.trimIndent()

    private val macRegex = Regex("""\b([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})\b""")

    /**
     * Bonded MAC to name from dumpsys bluetooth_manager text. Only
     * the bonded section counts; connected/paired-history mentions
     * elsewhere in the dump are not bonds.
     */
    fun parseBondedDevices(dumpsysText: String): Map<String, String> {
        val bonded = linkedMapOf<String, String>()
        var inBonded = false
        for (rawLine in dumpsysText.lines()) {
            val line = rawLine.trim()
            val lower = line.lowercase()
            if ("bonded" in lower) {
                inBonded = true
            } else if (inBonded && line.isEmpty()) {
                inBonded = false
                continue
            } else if (inBonded && !rawLine.startsWith(" ") &&
                !rawLine.startsWith("\t") && line.endsWith(":") &&
                !macRegex.containsMatchIn(line)
            ) {
                inBonded = false
                continue
            }
            if (!inBonded) continue
            for (match in macRegex.findAll(line)) {
                val mac = match.value.uppercase()
                val name = line.substring(match.range.last + 1)
                    .replace(Regex("""\[[^\]]*]"""), " ")
                    .trim(' ', '-', ':', '(', ')')
                    .ifBlank { bonded[mac] ?: "" }
                bonded[mac] = name
            }
        }
        return bonded
    }

    private fun maskedMac(mac: String): String {
        val parts = mac.split(":")
        return if (parts.size == 6) {
            "**:**:**:**:${parts[4]}:${parts[5]}"
        } else {
            "**"
        }
    }

    /**
     * Bonded delta and flap across samples. Flap is oscillation, not
     * a single change: bonded count direction reverses, a bond is
     * removed and returns (or the reverse), the bluetooth PID turns
     * over at least twice, or the adapter state toggles at least
     * three times. One sample can prove no delta and says so.
     */
    fun diagnoseBluetooth(snapshots: List<BluetoothSnapshot>): BluetoothDiagnosis {
        if (snapshots.size < 2) {
            val count = snapshots.firstOrNull()?.bonded?.size ?: 0
            return BluetoothDiagnosis(
                added = emptyMap(), removed = emptyMap(),
                bondedCounts = snapshots.map { it.bonded.size },
                flap = false,
                summary = "bluetooth_bonded=UNPROVEN delta: single sample " +
                    "bonded_count=$count; take at least two samples " +
                    "before claiming a bond was added or removed",
            )
        }
        val first = snapshots.first().bonded
        val last = snapshots.last().bonded
        val added = last.filterKeys { it !in first }
        val removed = first.filterKeys { it !in last }
        val counts = snapshots.map { it.bonded.size }
        val diffs = counts.zipWithNext { a, b -> b - a }.filter { it != 0 }
        val countReversal = diffs.zipWithNext { a, b -> a * b < 0 }.any { it }
        val bondReturned = snapshots.drop(1).dropLast(1).any { mid ->
            first.keys.any { it !in mid.bonded && it in last } ||
                last.keys.any { it in mid.bonded && it !in first }
        }
        val pids = snapshots.mapNotNull { it.bluetoothPid }
        val pidChanges = pids.zipWithNext { a, b -> a != b }.count { it }
        val states = snapshots.mapNotNull { it.adapterState }
        val stateChanges = states.zipWithNext { a, b -> a != b }.count { it }
        val flap = countReversal || bondReturned || pidChanges >= 2 ||
            stateChanges >= 3
        fun describe(devices: Map<String, String>): String =
            if (devices.isEmpty()) "none" else devices.entries.joinToString(",") {
                "${it.value.ifBlank { "unnamed" }}(${maskedMac(it.key)})"
            }
        val summary = "bluetooth_bonded_counts=${counts.joinToString("->")} " +
            "added=${describe(added)} removed=${describe(removed)} " +
            "flap=$flap pid_changes=$pidChanges " +
            "adapter_state_changes=$stateChanges" +
            when {
                flap -> "; VERIFIED flap/oscillation across samples, " +
                    "do not toggle or unpair as a diagnostic"
                removed.isNotEmpty() -> "; VERIFIED bond removed, " +
                    "re-pair is owed for the removed device"
                added.isNotEmpty() -> "; VERIFIED bond added"
                else -> "; VERIFIED stable bonded set across samples"
            }
        return BluetoothDiagnosis(added, removed, counts, flap, summary)
    }

    /** One GPU sample: every field read in the same batch. */
    data class GpuReading(
        val thermalPwrlevel: Int?,
        val curMhz: Long?,
        val minMhz: Long?,
        val maxMhz: Long?,
        val governor: String?,
        val thermalStatus: Int?,
    )

    data class GpuDiagnosis(
        val complete: Boolean,
        val atCeiling: Boolean?,
        val summary: String,
    )

    /**
     * GPU max semantics in one batch: thermal_pwrlevel, current,
     * min, and max clocks, devfreq governor, and ThermalStatus
     * together, with available frequencies for the hardware ladder.
     * max_gpuclk/max_freq is the current ceiling under the active
     * votes, not proof of the hardware maximum and not by itself a
     * governor cap; thermal_pwrlevel is inverse (higher level,
     * lower clock ceiling).
     */
    fun gpuDiagnosticsScript(): String = """
        echo 'gpu_diag=one_batch pwrlevel_cur_min_max_governor_thermal_together'
        echo "wall=$(date +%s)"
        base=/sys/class/kgsl/kgsl-3d0
        for f in thermal_pwrlevel gpuclk min_gpuclk max_gpuclk num_pwrlevels gpu_available_frequencies gpu_busy_percentage devfreq/cur_freq devfreq/min_freq devfreq/max_freq devfreq/governor devfreq/available_governors; do
          if [ -r "${'$'}base/${'$'}f" ]; then
            echo "${'$'}f=$(cat "${'$'}base/${'$'}f")"
          else
            echo "${'$'}f=UNAVAILABLE"
          fi
        done
        dumpsys thermalservice | grep -i -E 'thermal status|status:|skin|battery' | head -n 40
        dumpsys battery | grep -E 'level:|temperature:|status:' | head -n 10
        echo 'gpu_max_note=max_gpuclk and devfreq max_freq are the current ceiling under active votes, not the hardware maximum; thermal_pwrlevel higher means a lower clock ceiling; name no cause from max or pwrlevel alone'
    """.trimIndent()

    /**
     * Interpret one GPU sample. Any missing field makes the sample
     * UNPROVEN for cause: pwrlevel without cur/max, max without
     * governor, or clocks without ThermalStatus each invite a wrong
     * single-node story.
     */
    fun diagnoseGpu(reading: GpuReading): GpuDiagnosis {
        val missing = mutableListOf<String>()
        if (reading.thermalPwrlevel == null) missing += "thermal_pwrlevel"
        if (reading.curMhz == null) missing += "cur"
        if (reading.minMhz == null) missing += "min"
        if (reading.maxMhz == null) missing += "max"
        if (reading.governor.isNullOrBlank()) missing += "governor"
        if (reading.thermalStatus == null) missing += "thermal_status"
        if (missing.isNotEmpty()) {
            return GpuDiagnosis(
                complete = false, atCeiling = null,
                summary = "gpu=UNPROVEN incomplete sample missing=" +
                    missing.joinToString(",") +
                    "; read pwrlevel, cur/min/max, governor, and " +
                    "ThermalStatus together before naming a cause",
            )
        }
        val pwrlevel = reading.thermalPwrlevel!!
        val cur = reading.curMhz!!
        val min = reading.minMhz!!
        val max = reading.maxMhz!!
        val atCeiling = cur >= max
        val thermalVote = pwrlevel > 0
        val summary = "gpu thermal_pwrlevel=$pwrlevel cur_mhz=$cur " +
            "min_mhz=$min max_mhz=$max governor=${reading.governor} " +
            "thermal_status=${reading.thermalStatus}; " +
            when {
                thermalVote && atCeiling ->
                    "VERIFIED at a thermally voted ceiling: pwrlevel " +
                        "above 0 is an active thermal vote (higher " +
                        "level, lower ceiling) and cur is at max; max " +
                        "here is the capped ceiling, not hardware max"
                thermalVote ->
                    "thermal vote active (pwrlevel above 0, inverse " +
                        "scale) but cur is below max, so the ceiling " +
                        "is not limiting this sample; max is still the " +
                        "capped ceiling, not hardware max"
                atCeiling ->
                    "at the current ceiling with no thermal vote in " +
                        "this sample; governor/policy ceiling is " +
                        "INFERRED, hardware max needs " +
                        "gpu_available_frequencies"
                else ->
                    "below the current ceiling with no thermal vote " +
                        "in this sample; max semantics are not " +
                        "limiting this sample"
            }
        return GpuDiagnosis(complete = true, atCeiling = atCeiling, summary = summary)
    }

    /**
     * Fossify folder-set semantics. included_folders is the
     * restriction: absent or empty means ALL folders (no
     * restriction), non-empty means restricted to exactly those
     * folders. ever_shown_folders is history (folders shown at some
     * point), never a restriction, and is reported as a count only:
     * dumping its path list once flooded the result and buried the
     * included_folders answer. [included] null means the key is
     * absent from the prefs file, which is not the same evidence as
     * a present empty set even though both mean unrestricted.
     */
    fun diagnoseFolderSets(
        included: List<String>?,
        everShownCount: Int?,
    ): String {
        val includedPart = when {
            included == null ->
                "included_folders=absent (default empty: ALL folders, " +
                    "no restriction)"
            included.isEmpty() ->
                "included_folders count=0 (empty: ALL folders, " +
                    "no restriction)"
            else ->
                "included_folders count=${included.size} " +
                    "(restricted to exactly these folders): " +
                    included.take(SharedPrefsXml.MAX_SET_VALUES_SHOWN)
                        .joinToString(", ", "[", "") +
                    if (included.size > SharedPrefsXml.MAX_SET_VALUES_SHOWN)
                        ", ... omitted " +
                            "${included.size - SharedPrefsXml.MAX_SET_VALUES_SHOWN}" +
                            " of ${included.size} values]"
                    else "]"
        }
        val everPart = if (everShownCount == null)
            "ever_shown_folders=absent"
        else
            "ever_shown_folders count=$everShownCount (history only, " +
                "counts only, not a restriction)"
        return "$includedPart; $everPart"
    }

    /**
     * Read-only SharedPrefs folder-set probe. A <set> element's own
     * text is only pretty-print whitespace: values live in its
     * <string> children, so the probe reads child text, never the
     * set element text (reading the element text once read a
     * populated included_folders as empty, flipping restricted to
     * all). ever_shown_folders prints its count only.
     */
    fun sharedPrefsFolderSetsScript(prefsPath: String): String = listOf(
        "echo 'folder_sets=sharedprefs_set_string_children ever_shown_count_only'",
        "python3 - ${shq(prefsPath)} <<'PY'",
        """
        import sys, xml.etree.ElementTree as ET
        root = ET.parse(sys.argv[1]).getroot()
        def set_values(name):
            el = root.find("set[@name='%s']" % name)
            if el is None:
                return None
            # Values are the <string> children; el.text is whitespace.
            return [c.text or '' for c in el if c.tag == 'string']
        included = set_values('included_folders')
        ever = set_values('ever_shown_folders')
        if included is None:
            print('included_folders=absent (default empty: ALL folders, no restriction)')
        elif not included:
            print('included_folders count=0 (empty: ALL folders, no restriction)')
        else:
            print('included_folders count=%d (restricted to exactly these folders)' % len(included))
            for v in included[:20]:
                print('included_folder=' + v)
            if len(included) > 20:
                print('included_folders omitted=%d of %d' % (len(included) - 20, len(included)))
        if ever is None:
            print('ever_shown_folders=absent')
        else:
            print('ever_shown_folders count=%d (history only, counts only, not a restriction)' % len(ever))
        """.trimIndent(),
        "PY",
    ).joinToString("\n")

    /** Longest single sleep chunk in a sampling wait. */
    const val MAX_SLEEP_CHUNK_SEC = 60

    /**
     * Split a sampling wait into chunks of at most
     * [MAX_SLEEP_CHUNK_SEC] seconds summing to [totalSec]. One long
     * silent sleep produces no output and no CPU, so the hang guard
     * kills it as hung well before its timeout; chunked sleeps with
     * an advancing progress line between chunks prove the wait is
     * alive sampling, not a deadlock.
     */
    fun chunkedSleepChunks(
        totalSec: Int,
        chunkSec: Int = MAX_SLEEP_CHUNK_SEC,
    ): List<Int> {
        require(totalSec >= 0) { "totalSec must be >= 0" }
        val chunk = chunkSec.coerceIn(1, MAX_SLEEP_CHUNK_SEC)
        val chunks = mutableListOf<Int>()
        var remaining = totalSec
        while (remaining > 0) {
            val next = minOf(chunk, remaining)
            chunks += next
            remaining -= next
        }
        return chunks
    }

    /**
     * Sampling wait as <=60s sleep chunks, each preceded by the
     * sample command and an advancing `progress: elapsed/total`
     * line (the fraction the hang guard credits). No single sleep
     * exceeds [MAX_SLEEP_CHUNK_SEC], however long the total wait.
     */
    fun chunkedSleepSamplingScript(
        totalSec: Int,
        sampleCommand: String = "echo \"wall=$(date +%s) uptime=$(cat /proc/uptime)\"",
        chunkSec: Int = MAX_SLEEP_CHUNK_SEC,
    ): String {
        val chunk = chunkSec.coerceIn(1, MAX_SLEEP_CHUNK_SEC)
        return """
            echo 'sleep_sampling=chunked_le_${MAX_SLEEP_CHUNK_SEC}s progress_each_chunk'
            total=$totalSec
            chunk_max=$chunk
            elapsed=0
            while [ "${'$'}elapsed" -lt "${'$'}total" ]; do
              echo "progress: ${'$'}elapsed/${'$'}total"
              $sampleCommand
              remaining=${'$'}((total - elapsed))
              chunk=${'$'}remaining
              [ "${'$'}chunk" -gt "${'$'}chunk_max" ] && chunk=${'$'}chunk_max
              sleep "${'$'}chunk"
              elapsed=${'$'}((elapsed + chunk))
            done
            echo "progress: ${'$'}total/${'$'}total"
            $sampleCommand
        """.trimIndent()
    }
}
