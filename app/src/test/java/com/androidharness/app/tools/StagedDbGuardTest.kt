package com.androidharness.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StagedDbGuardTest {

    @Test
    fun `empty zero-table DB passing integrity_check is rejected`() {
        val r = StagedDbGuard.verifyStagedDb(
            sourceSize = 236_105_728, stagedSize = 0, integrityCheck = "ok",
            sourceTables = setOf("files", "images"), stagedTables = emptySet(),
            targetBefore = 144_287, targetAfter = 0,
            nonTargetBefore = 34_676, nonTargetAfter = 34_676)
        assertFalse(r.ok)
        assertTrue(r.failures.any { "0 tables" in it })
        assertTrue(r.failures.any { "empty" in it })
    }

    @Test
    fun `staged purge shape passes all four checks`() {
        val r = StagedDbGuard.verifyStagedDb(
            sourceSize = 236_105_728, stagedSize = 128_565_248, integrityCheck = "ok",
            sourceTables = setOf("files", "images"), stagedTables = setOf("files", "images"),
            targetBefore = 144_287, targetAfter = 0,
            nonTargetBefore = 34_676, nonTargetAfter = 34_676)
        assertTrue(r.summary, r.ok)
        assertNotNull(r.sizeRatio)
        assertTrue(r.summary.contains("target_rows=144287->0"))
    }

    @Test
    fun `non-target row drift fails verifier`() {
        val r = StagedDbGuard.verifyStagedDb(
            sourceSize = 1000, stagedSize = 500, integrityCheck = "ok",
            sourceTables = setOf("files"), stagedTables = setOf("files"),
            targetBefore = 10, targetAfter = 0,
            nonTargetBefore = 90, nonTargetAfter = 89)
        assertFalse(r.ok)
    }

    @Test
    fun `wrapper exit 0 masking child rc is a structured failure`() {
        val note = ShellErrorClassifier.maskedChildFailure(
            0, "stage_python_rc=1\nintegrity_before: ok", "")
        assertNotNull(note)
        assertTrue(note!!.contains("stage_python_rc=1"))
        assertNull(ShellErrorClassifier.maskedChildFailure(0, "python_rc=0", ""))
        assertNull(ShellErrorClassifier.maskedChildFailure(1, "python_rc=1", ""))
    }

    @Test fun `expected probe rc and helpers v153`() {
        assertNull(ShellErrorClassifier.maskedChildFailure(0,
            "pm_path_rc=1\nGATE_BASELINE_DONE", "Error: No UID for com.dot.gallery",
            "pm path com.dot.gallery; echo pm_path_rc=\$?"))
        assertNotNull(ShellErrorClassifier.maskedChildFailure(0,"python_rc=1","","python3 x.py"))
        assertNotNull(ShellErrorClassifier.maskedChildFailure(0,
            "dot_export_rc=1\nGATE_BASELINE_DONE", "", "export; echo dot_export_rc=\$?"))
        for (label in listOf("dot_delete_rc","pidof_kill_rc","appop_set_rc","probe_write_rc")) {
            assertNotNull(ShellErrorClassifier.maskedChildFailure(0,
                "$label=1\nFREEZE_DONE", "", "x; echo $label=\$?"))
        }
        assertTrue(StagedDbGuard.packageEnabledRestoreCommands("com.x",0)[0].contains("default-state"))
        assertTrue(StagedDbGuard.packageEnabledRestoreCommands("com.x",4)[0].contains("disable-until-used"))
        assertFalse(StagedDbGuard.recountProtocolComplete(true,true,false,false))
        assertTrue(StagedDbGuard.recountProtocolComplete(true,false,false,true))
        val swap=StagedDbGuard.renameSwapCommands("/x/external.db","/tmp/s.db",
            StagedDbGuard.FileMeta(1,1,"0660","ctx"),true,"com.google.android.providers.media.module")
        assertTrue(swap[0].contains("ABORT_OWNER_RESPAWNED"))
    }
    @Test
    fun `transient vs terminal classification`() {
        assertEquals(ShellErrorClassifier.Kind.TRANSIENT,
            ShellErrorClassifier.classify("sqlite3 x.db", 1, "", "Error: database is locked")!!.kind)
        assertEquals(ShellErrorClassifier.Kind.TRANSIENT,
            ShellErrorClassifier.classify("content query", 1, "DeadObjectException", "")!!.kind)
        assertEquals(ShellErrorClassifier.Kind.TERMINAL,
            ShellErrorClassifier.classify("cat /data/user/0/x/external.db", 1, "", "Permission denied")!!.kind)
        assertEquals(ShellErrorClassifier.Kind.TERMINAL,
            ShellErrorClassifier.classify("run-as com.example cat x", 1, "", "run-as: package not debuggable")!!.kind)
        assertEquals(ShellErrorClassifier.Kind.TERMINAL,
            ShellErrorClassifier.classify(
                "content delete --uri content://media/external/file/1", 1, "", "error")!!.kind)
        assertEquals(ToolRetryability.TRANSIENT,
            ShellErrorClassifier.classify("sqlite3 x.db", 1, "", "database is locked")!!.retryability)
    }

    @Test
    fun `background am appops binder failure routes to foreground fallback`() {
        for ((command, output) in listOf(
            "am force-stop org.fossify.gallery" to
                "Error: Failed transaction (2147483646)",
            "appops set org.fossify.gallery MANAGE_EXTERNAL_STORAGE allow" to
                "java.lang.SecurityException: android.os.DeadObjectException",
            "/system/bin/am start -n org.fossify.gallery/.MainActivity" to
                "android.os.TransactionTooLargeException: data parcel size",
            "appops get org.fossify.gallery" to
                "Binder transaction failed",
        )) {
            val note = ShellErrorClassifier.binderTransactionNote(
                command, output, background = true)
            assertNotNull(command, note)
            assertTrue(note!!, note.contains("route guard"))
            assertTrue(note, note.contains("background route"))
            assertTrue(note, note.contains("foreground shell fallback"))
            assertTrue(note, note.contains("proves nothing"))
            // Foreground classification is transient with the same
            // fallback, not the generic provider-respawn story.
            val classified = ShellErrorClassifier.classify(command, 1, "", output)!!
            assertEquals(ShellErrorClassifier.Kind.TRANSIENT, classified.kind)
            assertTrue(classified.cause, classified.cause.contains("binder"))
            assertTrue(classified.nextProbe,
                classified.nextProbe.contains("foreground"))
        }
        // Not am/appops, or no binder signature: no route guard.
        assertNull(ShellErrorClassifier.binderTransactionNote(
            "content query --uri content://media/external/file",
            "DeadObjectException", background = true))
        assertNull(ShellErrorClassifier.binderTransactionNote(
            "am force-stop org.fossify.gallery",
            "Error: package not found", background = true))
        assertNull(ShellErrorClassifier.binderTransactionNote(
            "echo camera", "Failed transaction", background = true))
    }

    @Test
    fun `metadata restore uses exact saved chown chmod chcon`() {
        val meta = StagedDbGuard.FileMeta(10311, 10311, "0660",
            "u:object_r:privapp_data_file:s0:c55,c257,c512,c768")
        val cmds = StagedDbGuard.metadataRestoreCommands("/data/x/external.db", meta)
        assertEquals(listOf(
            "chown 10311:10311 '/data/x/external.db'",
            "chmod 0660 '/data/x/external.db'",
            "chcon 'u:object_r:privapp_data_file:s0:c55,c257,c512,c768' '/data/x/external.db'",
        ), cmds)
        val fallback = StagedDbGuard.metadataRestoreCommands(
            "/data/x/external.db", StagedDbGuard.FileMeta(null, null, null, null))
        assertEquals(listOf("restorecon '/data/x/external.db'"), fallback)
    }

    @Test
    fun `rename swap retains bak and rollback restores it`() {
        val meta = StagedDbGuard.FileMeta(10311, 10311, "0660", "u:object_r:privapp_data_file:s0")
        val swap = StagedDbGuard.renameSwapCommands(
            "/data/x/external.db", "/data/local/tmp/mp_stage/external.db", meta,
            checkpointVerified = true)
        assertTrue(swap[0].contains("external.db.bak-swap"))
        assertTrue(swap.any { it.startsWith("rm -f") && "-wal" in it })
        assertFalse(swap.any { "rm" in it && "bak-swap" in it })
        val noCheckpoint = StagedDbGuard.renameSwapCommands(
            "/data/x/external.db", "/tmp/s.db", meta, checkpointVerified = false)
        assertFalse(noCheckpoint.any { it.startsWith("rm -f") })
        val rollback = StagedDbGuard.renameSwapRollbackCommands("/data/x/external.db", meta)
        assertTrue(rollback.any { it.contains("mv '/data/x/external.db.bak-swap'") })
    }

    @Test
    fun `mount probe is read-only and compares namespaces`() {
        val script = StagedDbGuard.mountProbeScript(
            19074, "/data/user/0/com.google.android.providers.media.module/databases/external.db")
        assertTrue(script.contains("/proc/19074/mountinfo"))
        assertTrue(script.contains("/proc/1/root/data/user/0/com.google.android.providers.media.module/databases/external.db"))
        assertTrue(script.contains("ls -laZ"))
        assertTrue(script.contains("-wal"))
        assertFalse(script.contains("setenforce"))
        assertFalse(Regex("""\b(rm|mv|cp|chmod|chown|chcon)\b""").containsMatchIn(script))
    }

    @Test
    fun `trigger note names custom triggers and python hook limit`() {
        val note = StagedDbGuard.triggerNote("/x/external.db",
            listOf("files_DELETE", "plain_trigger", "images_INSERT"))
        assertTrue(note.contains("files_DELETE"))
        assertTrue(note.contains("images_INSERT"))
        assertFalse(note.contains("plain_trigger,"))
        assertTrue(note.contains("create_function"))
        assertTrue(note.contains("offline copy only"))
    }

    @Test
    fun `attributeerror nonetype classified nullable json`() {
        val c = ShellErrorClassifier.classify("python3 parse.py", 1, "",
            "AttributeError: 'NoneType' object has no attribute 'endswith'")
        assertTrue(c != null && c.kind == ShellErrorClassifier.Kind.TERMINAL)
        assertTrue(c!!.cause.contains("NoneType"))
        assertFalse(c.cause.contains("nullable JSON field used"))
        assertTrue(c.nextProbe.contains("filter None"))
    }

    @Test
    fun `filenotfound typo suggests sibling and variable even masked`() {
        // ZNodes typo, trailing date masks exit code to 0: note still
        // names ZNotes and the $VAULT variable defined in the command.
        val note = ShellErrorClassifier.fileNotFoundTypoNote(
            "VAULT=/storage/emulated/0/ZNotes; python3 - <<'PY'\n" +
                "open('/storage/emulated/0/ZNodes/note.md')\nPY\ndate",
            "Mon Dec 28 2026",
            "FileNotFoundError: [Errno 2] No such file or directory: " +
                "'/storage/emulated/0/ZNodes/note.md'",
            listSiblings = { parent ->
                if (parent == "/storage/emulated/0") listOf("ZNotes", "Download")
                else listOf("storage")
            },
        )
        assertTrue(note != null && note.contains("/storage/emulated/0/ZNotes/note.md"))
        assertTrue(note!!.contains("\$VAULT"))
        assertTrue(note.contains("os.environ"))
        assertTrue(note.contains("set -e"))
        assertTrue(note.contains("nothing was auto-substituted"))
    }

    @Test
    fun `filenotfound distant path silent ambiguous listed`() {
        val distant = ShellErrorClassifier.fileNotFoundTypoNote(
            "python3 x.py", "",
            "FileNotFoundError: [Errno 2] No such file or directory: " +
                "'/storage/emulated/0/Qwertyuiop/note.md'",
            listSiblings = { listOf("ZNotes", "Download") },
        )
        assertNull(distant)
        val ambiguous = ShellErrorClassifier.fileNotFoundTypoNote(
            "python3 x.py", "",
            "FileNotFoundError: [Errno 2] No such file or directory: " +
                "'/data/ZNodes/note.md'",
            listSiblings = { parent ->
                if (parent == "/data") listOf("ZNotes", "ZNodez", "Other")
                else listOf("data")
            },
        )
        assertTrue(ambiguous != null && ambiguous.contains("Ambiguous"))
        assertTrue(ambiguous!!.contains("/data/ZNotes/note.md"))
        assertTrue(ambiguous.contains("/data/ZNodez/note.md"))
        assertFalse(ambiguous.contains("Likely intended"))
    }

    @Test
    fun `bash cd typo suggests sibling even masked wrong directory`() {
        val note = ShellErrorClassifier.fileNotFoundTypoNote(
            "cd ../oaf-diag-work; git log --oneline -3; sha256sum x.apk",
            "19153d6 Obsidian Android Fixes 2.79",
            "bash: line 3: cd: ../oaf-diag-work: No such file or directory",
            listSiblings = { parent ->
                if (parent == "..") listOf("oaf-fix-work", "oaf-diag-wor", "other")
                else emptyList()
            },
        )
        assertTrue(note != null && note.contains("../oaf-diag-wor"))
        assertTrue(note!!.contains("wrong directory"))
        assertTrue(note.contains("absolute paths"))
        assertTrue(note.contains("nothing was auto-substituted"))
    }

    @Test
    fun `bash unrelated missing cd silent`() {
        val note = ShellErrorClassifier.fileNotFoundTypoNote(
            "cd ../qwertyuiop; date", "Mon Dec 28 2026",
            "bash: line 1: cd: ../qwertyuiop: No such file or directory",
            listSiblings = { listOf("oaf-fix-work", "other") },
        )
        assertNull(note)
    }

    @Test
    fun `typo variable parent prefix must match`() {
        // Similar leaf, wrong parent: not a candidate.
        val note = ShellErrorClassifier.fileNotFoundTypoNote(
            "OTHER=/elsewhere/place/ZNotes; python3 x.py; date", "",
            "FileNotFoundError: [Errno 2] No such file or directory: " +
                "'/storage/emulated/0/ZNodes/note.md'",
            listSiblings = { parent ->
                if (parent == "/storage/emulated/0") listOf("Download")
                else listOf("storage")
            },
        )
        assertNull(note)
    }

    @Test
    fun `typo beyond ten candidates silent`() {
        val many = (0..10).map { "ZNote$it" }
        val note = ShellErrorClassifier.fileNotFoundTypoNote(
            "python3 x.py", "",
            "FileNotFoundError: [Errno 2] No such file or directory: " +
                "'/data/ZNotes/note.md'",
            listSiblings = { parent -> if (parent == "/data") many else listOf("data") },
        )
        assertNull(note)
    }

    @Test fun `bare cd typo suggests sibling`() {
        val note = ShellErrorClassifier.fileNotFoundTypoNote(
            "cd diagwork; date", "",
            "bash: line 1: cd: diagwork: No such file or directory",
            listSiblings = { listOf("diagworks", "other") })
        assertTrue(note != null && note.contains("diagworks"))
    }
}
