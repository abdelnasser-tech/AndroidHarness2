buildscript {
    dependencies {
        constraints {
            // Everything AGP pulls in for its own tooling: crypto for apksig,
            // HTTP for the SDK loader, XML for proguard, and the rest. None of
            // it reaches the app, so lifting these touches no shipped code.
            listOf(
                "org.bouncycastle:bcprov-jdk18on:1.85" to "CVE-2026-8763 and the 1.85 cert name-constraints bypass",
                "org.bouncycastle:bcpkix-jdk18on:1.85" to "aligned with bcprov",
                "org.bouncycastle:bcutil-jdk18on:1.85" to "aligned with bcprov",
                "org.jdom:jdom2:2.0.6.1" to "CVE-2021-33813",
                "org.bitbucket.b_c:jose4j:0.9.6" to "CVE-2024-29371",
                "org.apache.httpcomponents:httpclient:4.5.14" to "CVE-2020-13956",
                "org.apache.commons:commons-lang3:3.18.0" to "CVE-2025-48924",
                "com.google.guava:guava:33.7.2-jre" to "CVE-2026-102554 deserialization heap exhaustion",
            ).forEach { (gav, cve) ->
                add("classpath", gav) { because(cve) }
            }
        }
    }
}

plugins {
    alias(libs.plugins.android.dynamic.feature) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
}

// Dependency locking activation, gated on the generated pins.
//
// Locking is NOT active yet: no gradle.lockfile or
// gradle/verification-metadata.xml is committed, and enabling
// lockAllConfigurations() unconditionally before those generated files
// land would fail every build for missing lock state. So activation is
// conditional and all-or-nothing:
//
//   - none of the four pin files present  -> locking stays off
//     (today's state; the JitPack libsu artifacts are strictly pinned
//     in app/build.gradle.kts instead);
//   - all four present                    -> lockAllConfigurations()
//     on every project, and Gradle's own verification activates from
//     gradle/verification-metadata.xml with no further switch;
//   - some but not all present            -> configuration fails
//     loudly, naming the missing files, instead of silently building
//     half-pinned.
//
// That makes the activation change safe to merge before the pins
// exist, and makes committing the reviewed artifact from the
// dependency-pins workflow (.github/workflows/dependency-pins.yml)
// the single step that turns locking + verification on — the two can
// never land apart. Never hand-write the pin files; regenerate them
// (see "Dependency updates" in CONTRIBUTING.md for the exact
// integrator steps).
// No root lockfile: the root project has no project dependencies
// (its buildscript classpath cannot be locked; verification
// metadata covers it), and the generation workflow fails if a root
// lockfile with module entries ever appears. App gets one lockfile
// per distribution because the play graph adds feature-delivery and
// lock entries must match the resolved graph; local_gpu only exists
// in the play distribution, so only its play lockfile is gated.
val dependencyPinFiles = listOf(
    "app/gradle.lockfile",
    "app/gradle-play.lockfile",
    "local_gpu/gradle-play.lockfile",
    "gradle/verification-metadata.xml",
)
// Non-empty required: a truncated/empty committed pin file must count
// as missing and trip the partial-set failure below, not activate
// locking against empty lock state with a confusing resolution error.
val presentPinFiles = dependencyPinFiles.filter {
    file(it).isFile && file(it).length() > 0
}
// Generation necessarily passes through partial states: the pins
// workflow writes the three lockfiles first, so its verification
// steps would see 3 of 4 pins and trip the partial-set failure
// below before verification-metadata.xml exists (and, mirrored,
// metadata-first ordering would trip it the other way). The
// workflow therefore passes this property on every Gradle
// invocation; it disables both the partial-set failure and
// activation from any already-committed pins, so regeneration
// resolves the new graph instead of the old locked one (the
// lockfile steps re-enable locking via the init script). Only
// the dependency-pins workflow and the CONTRIBUTING local
// commands may pass it -- DependencyPinsTest pins that no other
// workflow does, so normal builds can never bypass the gate.
val generatingDependencyPins =
    providers.gradleProperty("ah2.generatingDependencyPins").orNull == "true"
when {
    generatingDependencyPins -> Unit // generation in progress; see above
    presentPinFiles.isEmpty() -> Unit // pins not landed yet; see above
    presentPinFiles.size == dependencyPinFiles.size -> allprojects {
        extensions.configure<org.gradle.api.artifacts.dsl.DependencyLockingHandler> {
            lockAllConfigurations()
            // STRICT: a locked configuration with no lock state
            // fails instead of resolving unlocked silently, so a
            // generation coverage hole is loud on the activation PR.
            lockMode.set(
                org.gradle.api.artifacts.dsl.LockMode.STRICT,
            )
            if (providers.gradleProperty("distribution").orNull == "play") {
                lockFile.set(
                    layout.projectDirectory.file("gradle-play.lockfile"),
                )
            }
        }
    }
    else -> throw org.gradle.api.GradleException(
        "Partial dependency pins: present $presentPinFiles, missing " +
            "${dependencyPinFiles - presentPinFiles.toSet()}. Commit all " +
            "four generated files together (dependency-pins workflow " +
            "artifact) or none; see CONTRIBUTING.md \"Dependency updates\".",
    )
}
