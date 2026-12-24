package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pins for dependency pinning.
 *
 * libsu is the one JitPack dependency: JitPack builds artifacts on
 * demand from a git tag, so it gets the strongest pin available today —
 * JitPack scoped to its group in settings, and a strict version
 * constraint no transitive request can move. Full dependency locking
 * and SHA-256 verification metadata are generated on CI by the
 * dependency-pins workflow (they need a complete Gradle resolution and
 * must never be hand-written); these pins keep that generation path,
 * the all-or-nothing activation gate in the root build file, and the
 * honest "not active yet" documentation from rotting away before the
 * generated files land.
 */
class DependencyPinsTest {
    // Comment lines are stripped before pinning code: a comment
    // mentioning a required/forbidden thing is not the thing, and
    // must neither satisfy a pin whose code was deleted nor trip
    // a forbidden-string pin (both happened in earlier rounds).
    // CONTRIBUTING stays raw: there the prose is the subject.
    private fun codeOnly(path: String): String =
        File(path).readLines()
            .filterNot {
                val line = it.trimStart()
                line.startsWith("#") || line.startsWith("//")
            }
            .joinToString("\n")

    private val appBuild = codeOnly("build.gradle.kts")
    private val settings = codeOnly("../settings.gradle.kts")
    private val catalog = codeOnly("../gradle/libs.versions.toml")
    private val workflow = codeOnly("../.github/workflows/dependency-pins.yml")
    private val initScript =
        codeOnly("../.github/scripts/dependency-locking.init.gradle")
    private val contributing = File("../CONTRIBUTING.md").readText()
    private val rootBuild = codeOnly("../build.gradle.kts")

    @Test
    fun jitpackStaysScopedToLibsuGroup() {
        assertTrue(settings.contains("maven(\"https://jitpack.io\")"))
        assertTrue(
            settings.contains(
                "content { includeGroup(\"com.github.topjohnwu.libsu\") }",
            ),
        )
        assertTrue(
            settings.contains(
                "repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)",
            ),
        )
    }

    @Test
    fun libsuIsStrictlyPinnedToCatalogVersion() {
        val catalogVersion = Regex("""(?m)^libsu = "([^"]+)"""")
            .find(catalog)?.groupValues?.get(1)
        assertTrue("libsu version missing from catalog", catalogVersion != null)
        val strictPins = Regex("""strictly\("([^"]+)"\)""")
            .findAll(appBuild).map { it.groupValues[1] }.toList()
        // core and service, both strict, both the catalog version.
        assertEquals(listOf(catalogVersion, catalogVersion), strictPins)
        assertTrue(appBuild.contains("implementation(libs.libsu.core) {"))
        assertTrue(appBuild.contains("implementation(libs.libsu.service) {"))
    }

    @Test
    fun ciGeneratesLockfilesAndVerificationMetadata() {
        // Manual dispatch only, read-only: generation uploads an
        // artifact for human review, it never commits pins itself.
        assertTrue(workflow.contains("workflow_dispatch:"))
        assertTrue(workflow.contains("contents: read"))
        assertTrue(workflow.contains("dependencies --write-locks"))
        assertTrue(workflow.contains("-Pdistribution=play"))
        assertTrue(workflow.contains("--write-verification-metadata sha256"))
        // assembleRelease fails without the production keystore by
        // design; generation must use the unsigned-release path.
        assertTrue(workflow.contains(":app:assembleUnsignedRelease"))
        assertTrue(workflow.contains("unsigned-release.init.gradle"))
        // :local_gpu:assembleRelease in the play step puts the bare
        // name assembleRelease in the task list and trips the app
        // module's missing-keystore signing gate at configuration
        // time (run 51609617724); the play invocation must carry
        // -PallowDebugSignedRelease, mirrored in CONTRIBUTING.
        val playStep = workflow.substringAfter(
            "Generate verification metadata (play distribution)")
            .substringBefore("Check libsu is pinned")
        assertTrue(playStep.contains(":local_gpu:assembleRelease"))
        assertTrue(playStep.contains("-PallowDebugSignedRelease"))
        assertTrue(contributing.contains("-PallowDebugSignedRelease"))
        // The generated pins must prove libsu is actually pinned, and
        // a missing file must fail the run, not upload a partial set.
        assertTrue(workflow.contains("com.github.topjohnwu.libsu"))
        assertTrue(workflow.contains("if-no-files-found: error"))
        assertTrue(workflow.contains("gradle/verification-metadata.xml"))
    }

    @Test
    fun activationIsGatedAllOrNothingOnGeneratedPins() {
        // The activation change must be safe to merge before the pins
        // exist and must turn on by itself when they land: all four
        // files gate lockAllConfigurations, a partial set fails
        // configuration instead of building half-pinned.
        for (pin in listOf(
            "app/gradle.lockfile",
            "app/gradle-play.lockfile",
            "local_gpu/gradle-play.lockfile",
            "gradle/verification-metadata.xml",
        )) {
            assertTrue("gate missing $pin", rootBuild.contains("\"$pin\""))
            assertTrue("workflow missing $pin", workflow.contains(pin))
        }
        assertTrue(rootBuild.contains("presentPinFiles.isEmpty()"))
        assertTrue(
            rootBuild.contains(
                "presentPinFiles.size == dependencyPinFiles.size",
            ),
        )
        assertTrue(rootBuild.contains("lockAllConfigurations()"))
        assertTrue(rootBuild.contains("Partial dependency pins"))
        // CONTRIBUTING carries the exact integrator steps.
        assertTrue(contributing.contains("all-or-nothing"))
        assertTrue(contributing.contains("Commit all four files together"))
    }

    @Test
    fun workflowCheckRequiresLibsuLockedAndVerified() {
        // One grep over both files would pass with libsu in only one;
        // the check step must grep each file separately and require
        // every pin file non-empty.
        assertTrue(
            workflow.contains(
                "grep \"com.github.topjohnwu.libsu:core:\" app/gradle.lockfile",
            ),
        )
        assertTrue(
            workflow.contains(
                "grep \"com.github.topjohnwu.libsu:service:\" app/gradle.lockfile",
            ),
        )
        assertTrue(workflow.contains("[ ! -s \"\$f\" ]"))
    }

    @Test
    fun emptyPinFileCountsAsMissing() {
        // A truncated committed pin must trip the partial-set failure,
        // not activate locking against empty lock state.
        assertTrue(rootBuild.contains("file(it).length() > 0"))
        assertTrue(contributing.contains("each is non-empty"))
        // Rollback is all-four-together, same as activation.
        assertTrue(contributing.contains("deleting all four together"))
    }

    @Test
    fun verificationGenerationCoversAndroidTest() {
        // device-smoke runs connectedDebugAndroidTest; if generation
        // omitted androidTest artifacts, checksum verification would
        // break that workflow the moment pins are committed while
        // PR/release builds stayed green.
        assertTrue(workflow.contains(":app:assembleDebugAndroidTest"))
        assertTrue(contributing.contains(":app:assembleDebugAndroidTest"))
        // Mirrors device-smoke's emulator ABI, in its own invocation:
        // ciTestAbi refuses release packaging, so it must not share
        // the assembleUnsignedRelease step.
        assertTrue(workflow.contains("-Pah2.ciTestAbi=x86_64"))
        assertTrue(contributing.contains("-Pah2.ciTestAbi=x86_64"))
        val androidTestStep = workflow.substringAfter(
            "Generate verification metadata (androidTest")
            .substringBefore("Generate verification metadata (play")
        // Task invocation, not the bare word: the play step's
        // leading comment (inside this slice) mentions
        // assembleUnsignedRelease while explaining the signing gate.
        assertFalse(
            androidTestStep.contains(":app:assembleUnsignedRelease"),
        )
        // Check step proves androidTest artifacts actually landed in
        // the metadata, and stale pre-androidTest artifacts are
        // called out as regenerate-don't-commit.
        assertTrue(
            workflow.contains(
                "grep \"androidx.test\" gradle/verification-metadata.xml",
            ),
        )
        assertTrue(contributing.contains("is stale"))
        assertTrue(contributing.contains("Device smoke tests (emulator)"))
    }

    @Test
    fun lockfileGenerationIsProjectQualifiedPerDistribution() {
        // Unqualified `dependencies` runs only on the root project
        // (Gradle dependency-locking docs), and root has no project
        // dependencies: generation must name :app (and :local_gpu
        // for play) or their lockfiles are never written.
        assertTrue(workflow.contains(":app:dependencies --write-locks"))
        assertTrue(workflow.contains(":local_gpu:dependencies --write-locks"))
        assertTrue(contributing.contains(":app:dependencies --write-locks"))
        // One app lockfile cannot serve both distributions: the play
        // graph adds feature-delivery and lock entries must match
        // the resolved graph. Init script and root gate must agree
        // on the play lockfile name.
        assertTrue(initScript.contains("gradle-play.lockfile"))
        assertTrue(rootBuild.contains("gradle-play.lockfile"))
        assertTrue(
            workflow.contains(
                "grep \"com.google.android.play:feature-delivery:\"",
            ),
        )
        // Regeneration after activation must not fail against the
        // old committed verification metadata.
        assertTrue(workflow.contains("--dependency-verification off"))
        assertTrue(contributing.contains("--dependency-verification off"))
        // Artifact is bound to the dispatched commit; a stale
        // artifact from an older run must not be committable.
        assertTrue(workflow.contains("dependency-pins-\${{ github.sha }}"))
        assertTrue(contributing.contains("dependency-pins-<commit-sha>"))
        // Strict mode: missing lock state fails loud at activation
        // instead of resolving unlocked silently.
        assertTrue(rootBuild.contains("LockMode.STRICT"))
    }

    @Test
    fun lockingActivationStaysInGenerationInitScript() {
        assertTrue(initScript.contains("lockAllConfigurations()"))
        assertTrue(workflow.contains("dependency-locking.init.gradle"))
        // Docs must not claim locking is active before the generated
        // files are committed; that false claim is what this slice
        // exists to correct.
        assertTrue(contributing.contains("are **not active yet**"))
    }

    @Test
    fun firstRunTimeoutsFailureArtifactAndStrayLockfiles() {
        // Every step is time-bounded inside the job cap; a hung
        // Gradle invocation must not eat the whole dispatch.
        assertTrue(workflow.contains("timeout-minutes: 180"))
        assertTrue(
            Regex("timeout-minutes:").findAll(workflow).count() >= 14,
        )
        // Secret-free and read-only: generation never sees signing
        // material and never commits (signing isolation).
        assertFalse(workflow.contains("secrets."))
        assertFalse(workflow.contains("contents: write"))
        // Missing/empty pins are named before any grep runs, so a
        // negated grep on a missing file cannot invert to success.
        assertTrue(
            workflow.indexOf("Generated pin file missing or empty") <
                workflow.indexOf("com.github.topjohnwu.libsu:core:"),
        )
        // Stray lockfiles the gate does not cover must fail the
        // check: root play lockfile (init script renames root too)
        // and a non-play local_gpu lockfile.
        assertTrue(workflow.contains("[ -f gradle-play.lockfile ]"))
        assertTrue(workflow.contains("[ -f local_gpu/gradle.lockfile ]"))
        // Re-run replaces the sha-bound artifact; a failed run
        // still uploads partial pins under a -failed- name that
        // CONTRIBUTING says never to commit.
        assertTrue(workflow.contains("overwrite: true"))
        assertTrue(workflow.contains("retention-days: 90"))
        assertTrue(workflow.contains("if: failure()"))
        assertTrue(
            workflow.contains(
                "dependency-pins-failed-\${{ github.sha }}",
            ),
        )
        assertTrue(contributing.contains("dependency-pins-failed-"))
        // Digests let the reviewer prove the downloaded artifact
        // matches this run's output; NDK cache key is shared with
        // the main build workflow.
        assertTrue(workflow.contains("sha256sum app/gradle.lockfile"))
        // No "! grep" checks: errexit never fires on a command
        // whose status is inverted with !, so a negated grep check
        // passes silently (the feature-delivery split check was
        // toothless in exactly this way). Explicit if/exit only.
        // Comment lines are stripped first: the workflow comment
        // explaining this rule mentions the negated form by name,
        // and a bare-word pin false-positives on it.
        val workflowCode = workflow.lineSequence()
            .filterNot { it.trimStart().startsWith("#") }
            .joinToString("\n")
        assertFalse(workflowCode.contains("! grep"))
        assertTrue(
            workflow.contains(
                "key: ndk-27.2.12479018-\${{ runner.os }}",
            ),
        )
    }

    @Test
    fun generationBypassesPartialPinGateOnlyInPinsWorkflow() {
        // Generation writes the three lockfiles before the
        // verification metadata exists, so without a bypass the
        // verification steps would see a partial pin set (3 of 4)
        // and the root gate would fail configuration before
        // metadata generation could run -- the first-ever dispatch
        // could never succeed. Every Gradle invocation in the
        // pins workflow (and the CONTRIBUTING local commands)
        // must carry the bypass, and no other workflow may: a
        // normal build passing it would silently unpin itself.
        assertTrue(rootBuild.contains("generatingDependencyPins"))
        assertTrue(
            rootBuild.contains(
                "providers.gradleProperty(\"ah2.generatingDependencyPins\")",
            ),
        )
        val gradleLines = workflow.lineSequence()
            .filter { it.contains("./gradlew") }.toList()
        assertEquals(5, gradleLines.size)
        for (line in gradleLines) {
            assertTrue(
                line,
                line.contains("-Pah2.generatingDependencyPins=true"),
            )
        }
        assertEquals(
            5,
            contributing.lineSequence()
                .count { it.startsWith("./gradlew -Pah2.generatingDependencyPins=true") },
        )
        for (other in listOf(
            "androidharness2-build", "device-smoke",
            "pr-build", "nightly", "gpu-runtime",
        )) {
            assertFalse(
                other,
                codeOnly("../.github/workflows/$other.yml")
                    .contains("generatingDependencyPins"),
            )
        }
        // Completeness floors in the check step: greps prove
        // specific entries, the floors prove the whole graph
        // resolved (catalog alone names 54 libraries).
        assertTrue(workflow.contains("locked modules"))
        assertTrue(workflow.contains("only \$modules modules"))
        assertTrue(workflow.contains("only \$components components"))
        assertEquals(
            2,
            Regex("-lt 50").findAll(workflow).count(),
        )
    }
}
