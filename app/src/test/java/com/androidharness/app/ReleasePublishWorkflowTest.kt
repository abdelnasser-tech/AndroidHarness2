package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pins for GitHub Release publication in the release workflow.
 *
 * Publication must not weaken signing isolation: the sign job stays
 * checkout-free and read-only with the keystore, and publishing is a
 * separate job after the gate that is the only `contents: write`
 * holder, references no signing secret, and runs no repo code (no
 * checkout, no Gradle) next to the write token. The published asset is
 * the signed APK re-verified in the publish job, named with version
 * and ABI, with notes from that version's CHANGELOG section; an
 * existing same-version release is never clobbered.
 */
class ReleasePublishWorkflowTest {
    // Comment lines stripped before pinning: workflow comments
    // explain the isolation rules in prose, and a comment
    // mentioning a secret/checkout/write grant must neither
    // satisfy nor trip a code pin.
    private val workflow =
        File("../.github/workflows/androidharness2-build.yml").readLines()
            .filterNot { it.trimStart().startsWith("#") }
            .joinToString("\n")

    /** Text of one top-level job, from its `  name:` line to the next job. */
    private fun jobBlock(name: String): String {
        val start = workflow.indexOf("\n  $name:\n")
        assertTrue("job $name missing", start >= 0)
        val rest = workflow.substring(start + 1)
        val next = Regex("""(?m)^  [a-z][a-z0-9-]*:\n""")
            .find(rest, startIndex = name.length + 4)
        return if (next == null) rest else rest.substring(0, next.range.first)
    }

    @Test
    fun publishIsSeparateJobAfterGateWithOnlyWriteGrant() {
        val publish = jobBlock("publish")
        assertTrue(publish.contains("needs: [gate]"))
        assertTrue(publish.contains("permissions:\n      contents: write"))
        // Exactly one write grant in the whole workflow (indented
        // permission line, not comment prose), and the workflow-level
        // default stays read-only.
        assertEquals(
            1,
            workflow.split("\n      contents: write").size - 1,
        )
        assertTrue(
            workflow.contains("permissions:\n  contents: read"),
        )
        // Main-only and opt-out-able per dispatch, default on.
        assertTrue(workflow.contains("publish_release:"))
        assertTrue(workflow.contains("type: boolean"))
        assertTrue(workflow.contains("default: true"))
        assertTrue(
            publish.contains(
                "if: \${{ inputs.publish_release && " +
                    "github.ref == 'refs/heads/main' }}",
            ),
        )
    }

    @Test
    fun signJobIsolationUnchangedByPublication() {
        val sign = jobBlock("sign")
        // No checkout, no write token, read-only: the keystore job is
        // exactly as isolated as before publication existed.
        assertFalse(sign.contains("actions/checkout"))
        assertFalse(sign.contains("contents: write"))
        assertTrue(sign.contains("contents: read"))
        assertFalse(sign.contains("github.token"))
        assertFalse(sign.contains("gh release"))
        assertTrue(sign.contains("needs: [assemble, test]"))
        assertTrue(sign.contains("secrets.APP2_KEYSTORE_BASE64"))
    }

    @Test
    fun publishJobHoldsNoSigningMaterialAndRunsNoRepoCode() {
        val publish = jobBlock("publish")
        // No signing secret of any kind next to the write token.
        assertFalse(publish.contains("APP2_"))
        assertFalse(publish.contains("secrets."))
        assertTrue(publish.contains("GH_TOKEN: \${{ github.token }}"))
        // No repo code executes in the write-token job: no checkout,
        // no Gradle; changelog/Gradle version are read as data.
        assertFalse(publish.contains("actions/checkout"))
        assertFalse(publish.contains("gradlew"))
        assertTrue(publish.contains("contents/CHANGELOG.md?ref="))
        assertTrue(publish.contains("contents/app/build.gradle.kts?ref="))
        // It publishes the signed artifact, never the unsigned one.
        assertTrue(publish.contains("name: androidharness2-release-apk\n"))
        assertFalse(publish.contains("androidharness2-release-apk-unsigned"))
    }

    @Test
    fun publishReverifiesApkAndCrossChecksVersion() {
        val publish = jobBlock("publish")
        assertTrue(publish.contains("com.androidharness.app2"))
        // Same pinned signer digest the sign job's identity gate uses.
        val digest =
            "ade62a2a5fb32585a4bbe2642c3c0aa79d6910e7a49e9d57bef5cfe0bf05aa25"
        assertEquals(2, workflow.split(digest).size - 1)
        assertTrue(publish.contains(digest))
        // Missing verification tools fail, never skip.
        assertTrue(publish.contains("publish verification cannot run"))
        // APK version must equal Gradle versionName/versionCode, and
        // the version shape is validated before tag/path use.
        assertTrue(publish.contains("GRADLE_VERSION"))
        assertTrue(publish.contains("GRADLE_CODE"))
        assertTrue(publish.contains("""^[0-9]+\.[0-9]+-[0-9]+$"""))
    }

    @Test
    fun releaseAssetAndNotesComeFromSignedApkAndChangelog() {
        val publish = jobBlock("publish")
        // Version+ABI asset name and a SHA-256 sidecar.
        assertTrue(
            publish.contains(
                "ASSET=\"AndroidHarness2-\${VERSION}-arm64-v8a.apk\"",
            ),
        )
        assertTrue(publish.contains("\${ASSET}.sha256"))
        assertTrue(publish.contains("sha256sum"))
        // Notes are this version's changelog section only, and a
        // missing section refuses publication.
        assertTrue(
            publish.contains(
                "head=\"## \${VERSION} (versionCode \${CODE})\"",
            ),
        )
        assertTrue(publish.contains("refusing to publish without notes"))
        assertTrue(publish.contains("--notes-file /tmp/notes.md"))
        // Tag/title/target are pinned to the verified version and the
        // dispatched commit.
        assertTrue(publish.contains("TAG=\"v\${VERSION}\""))
        assertTrue(publish.contains("--target \"\${GITHUB_SHA}\""))
        assertTrue(
            publish.contains("--title \"AndroidHarness 2 \${VERSION}\""),
        )
        assertTrue(publish.contains("gh release create"))
        assertTrue(publish.contains("--latest"))
    }

    @Test
    fun existingReleaseIsNeverClobbered() {
        val publish = jobBlock("publish")
        assertFalse(publish.contains("--clobber"))
        assertFalse(workflow.contains("softprops"))
        assertFalse(workflow.contains("action-gh-release"))
        // Idempotent only on identical asset digest; different bytes
        // under the same version fail for a human to resolve.
        assertTrue(publish.contains("gh release view \"\${TAG}\""))
        assertTrue(publish.contains("already published with identical"))
        assertTrue(publish.contains("Refusing to overwrite"))
        // A pre-existing tag must name the dispatched commit.
        assertTrue(publish.contains("commits/\${TAG}"))
        assertTrue(publish.contains("not dispatched commit"))
    }

    @Test
    fun assembleHoldsNoSecretAndGpuPublishIsIsolated() {
        // The assemble job executes Gradle/dependency code, so it
        // must hold no secret at all -- including the GPU publish
        // token, which used to ride a step in that job. GPU
        // publication is its own no-checkout job, and the gate
        // needs it so a GPU publish failure still blocks release
        // publication exactly as it did from inside assemble.
        val assemble = jobBlock("assemble")
        assertFalse(assemble.contains("secrets."))
        assertFalse(assemble.contains("AH2_GPU_PUBLISH_TOKEN"))
        val gpu = jobBlock("gpu-publish")
        assertTrue(gpu.contains("needs: [assemble]"))
        assertTrue(gpu.contains("contents: read"))
        assertFalse(gpu.contains("contents: write"))
        assertFalse(gpu.contains("actions/checkout"))
        assertFalse(gpu.contains("gradlew"))
        assertFalse(gpu.contains("APP2_"))
        assertTrue(gpu.contains("secrets.AH2_GPU_PUBLISH_TOKEN"))
        assertTrue(gpu.contains("name: androidharness2-gpu-runtime"))
        // Missing package fails instead of warning past: the
        // artifact upload in assemble is if-no-files-found error.
        assertTrue(assemble.contains("if-no-files-found: error"))
        assertTrue(gpu.contains("No GPU runtime package"))
        val gate = jobBlock("gate")
        assertTrue(
            gate.contains("needs: [test, assemble, sign, gpu-publish]"),
        )
    }

    @Test
    fun rerunSafeArtifactsVersionedSignedNameAndJobCaps() {
        // Every upload replaces on re-run instead of failing on
        // an artifact name conflict (the flaky-failure re-run is
        // exactly when this matters).
        val uploads = Regex("uses: actions/upload-artifact@")
            .findAll(workflow).count()
        assertEquals(
            uploads,
            Regex("overwrite: true").findAll(workflow).count(),
        )
        assertTrue(uploads >= 5)
        // Signed artifact file already carries version + ABI and
        // a sha256 sidecar; publish tolerates the pre-named file
        // instead of mv-ing it onto itself.
        val sign = jobBlock("sign")
        assertTrue(
            sign.contains(
                "ASSET=\"AndroidHarness2-\${VERSION}-arm64-v8a.apk\"",
            ),
        )
        assertTrue(sign.contains("\${ASSET}.sha256"))
        assertTrue(sign.contains("path: signed/*"))
        assertTrue(sign.contains("timeout-minutes: 30"))
        val publish = jobBlock("publish")
        assertTrue(
            publish.contains(
                "if [ \"\${APK}\" != \"signed/\${ASSET}\" ]",
            ),
        )
        // Job cap must not land inside gh release create.
        assertTrue(publish.contains("timeout-minutes: 20"))
        // Identity gate names unparseable/duplicate libraries
        // instead of dying as a bare traceback or parsing the
        // wrong duplicate entry.
        assertTrue(sign.contains("Duplicate native library entries"))
        assertTrue(sign.contains("unparseable ELF"))
        // No negated-grep checks anywhere in the workflow: under
        // set -e a standalone "! grep" never fails the step.
        // (The publish notes check is an if-condition, where the
        // negation is the condition itself, not a check.)
        for (line in workflow.lineSequence()) {
            val trimmed = line.trim()
            assertFalse(line, trimmed.startsWith("! grep"))
        }
    }
}
