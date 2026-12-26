import java.util.Properties
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import java.util.zip.GZIPInputStream
import org.gradle.api.provider.Property
import org.gradle.process.ExecOperations
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

// The native build needs the exact NDK version pinned below, and AGP fails
// Gradle configuration outright when it is missing. Tooling runners without an
// NDK (GitHub's default-setup CodeQL scan, which has no editable workflow to
// install one) only trace Kotlin and Java, so drop the whole native block when
// the NDK is absent. Real builds install the pinned NDK and keep native code.
// AGP resolves a pinned version only from <sdk>/ndk/<version>, so a foreign
// ANDROID_NDK_HOME (CI images export one) must not enable the native block.
val pinnedNdk = "27.2.12479018"
val githubBuildProperties = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
// Load only from the ignored local build settings; never from public CI variables.
// Device Flow never embeds an OAuth client secret or auth backend.
val githubClientId = githubBuildProperties.getProperty("GITHUB_CLIENT_ID", "")
val distributionChannel = providers.gradleProperty("distribution").getOrElse("github")
require(distributionChannel in setOf("github", "play")) { "distribution must be github or play" }
// CI device tests (connectedDebugAndroidTest) run on x86_64 emulators:
// GitHub's ubuntu runners accelerate x86_64 only, so the arm64-v8a debug
// APK cannot install there and none of the instrumented tests run in CI.
// -Pah2.ciTestAbi=x86_64 swaps the ABI filter for that invocation only;
// every build without the property — release included — stays arm64-v8a.
// Only x86_64 is accepted: it is the one non-arm64 ABI CMake builds the
// full llama/Vulkan stack for (the 32-bit ABIs get GPU-unavailable stubs
// PrepareGpuRuntime cannot package), and a typo must fail here instead of
// producing a quietly wrong-ABI APK. The release-packaging refusal below
// keeps the property from ever stamping a shippable artifact x86_64, the
// same fail-closed shape as the release signing guard in buildTypes.
val ciTestAbi = providers.gradleProperty("ah2.ciTestAbi").orNull
require(ciTestAbi == null || ciTestAbi == "x86_64") {
    "ah2.ciTestAbi must be x86_64 (the CI emulator ABI); got '$ciTestAbi'"
}
if (ciTestAbi != null) {
    val packagingRelease = gradle.startParameter.taskNames.any { task ->
        task.substringAfterLast(':') in setOf(
            "assembleRelease", "bundleRelease", "packageRelease",
            "installRelease", "assembleUnsignedRelease",
        )
    }
    require(!packagingRelease) {
        "ah2.ciTestAbi is for CI device-test builds only; refusing to " +
            "package a release APK/AAB with ABI $ciTestAbi instead of arm64-v8a"
    }
}
val appAbi = ciTestAbi ?: "arm64-v8a"
require(githubClientId.matches(Regex("[A-Za-z0-9]*"))) { "Invalid GitHub OAuth Client ID" }
val hasNdk: Boolean = run {
    val sdk = System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }?.let { File(it) }
        ?: rootProject.file("local.properties").takeIf { it.exists() }
            ?.readLines()?.firstOrNull { it.trim().startsWith("sdk.dir=") }
            ?.substringAfter("=")?.trim()?.let { File(it) }
        ?: return@run false
    sdk.resolve("ndk/$pinnedNdk").isDirectory
}

android {
    if (distributionChannel == "play") dynamicFeatures += setOf(":local_gpu")
    sourceSets.getByName("main").java.srcDir("src/${distributionChannel}Delivery/java")
    namespace = "com.androidharness.app"
    // The in-app picker must be able to switch languages without a Play download.
    bundle { language { enableSplit = false } }
    compileSdk = 37
    if (hasNdk) {
        ndkVersion = pinnedNdk
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    } else {
        logger.warn("app: NDK $pinnedNdk not found, configuring without native code (libharness_local.so)")
    }

    defaultConfig {
        // AndroidHarness 2: side-by-side with the original com.androidharness.app.
        applicationId = "com.androidharness.app2"
        minSdk = 26
        targetSdk = 36
        versionCode = 147
        versionName = "4.1-107"
        buildConfigField("String", "GITHUB_CLIENT_ID", "\"$githubClientId\"")
        buildConfigField("boolean", "PLAY_DISTRIBUTION", (distributionChannel == "play").toString())
        // Forensics provenance: CI embeds the exact head; local builds say unknown.
        buildConfigField("String", "GIT_HEAD",
            "\"" + (System.getenv("AH2_GIT_HEAD") ?: System.getenv("GITHUB_SHA") ?: "unknown")
                .filter { it.isLetterOrDigit() }.take(40).ifEmpty { "unknown" } + "\"")
        // arm64-v8a only per user decision Dec 19, 2026 (Galaxy S25
        // Ultra): smaller APK, native build one ABI instead of four.
        // appAbi is arm64-v8a unless -Pah2.ciTestAbi=x86_64 swaps it
        // for a CI emulator device-test build (see ciTestAbi above);
        // release packaging refuses the property outright.
        // Unconditional, not inside hasNdk, so dependency AAR native
        // libs are filtered too even on NDK-less tooling runs. No
        // splits block: a single-ABI APK needs no ABI split, and
        // bundle language split stays disabled above.
        ndk { abiFilters += listOf(appAbi) }
        if (hasNdk) {
            externalNativeBuild {
                cmake {
                    arguments += listOf("-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON", "-DHARNESS_GPU_OUTPUT=${layout.buildDirectory.dir("generated/gpuNative").get().asFile}")
                    // CI sets AH2_CCACHE=1 with a cached ~/.ccache so the
                    // llama.cpp native build (the ~22 minute assemble step)
                    // reuses objects across runs. Local builds unchanged.
                    if (System.getenv("AH2_CCACHE") == "1") {
                        arguments += listOf(
                            "-DCMAKE_C_COMPILER_LAUNCHER=ccache",
                            "-DCMAKE_CXX_COMPILER_LAUNCHER=ccache",
                        )
                    }
                }
            }
        }
        // Instrumented tests drive the real WebView (screenshots, history,
        // promise staging), which no JVM test can exercise.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        manifestPlaceholders["localImportFixtureEnabled"] = !providers.gradleProperty("cardBenchmark").isPresent
    }

    testOptions {
        // Instrumented tests drive real activities through the
        // accessibility tree and poll with deadlines; the app is
        // animation-heavy, so on an emulator every tap would race a
        // fade. AGP zeroes the window/transition/animator scales on
        // the device for connected tests and restores them after.
        // No effect on unit tests or the shipped APK.
        animationsDisabled = true
        unitTests {
            // JVM unit tests run against the Android stub jar, where
            // android.util.Log and friends throw "not mocked" instead of
            // logging. Cache/usage diagnostics in the provider stream path
            // must never fail a test (CI run 13: 17 failures, one root
            // cause) or production parsing. Return defaults from stubs;
            // assertions are unchanged.
            isReturnDefaultValues = true
        }
    }

    signingConfigs {
        getByName("debug") {
            // Prefer the stable debug key kept in the gitignored signing-keys/
            // folder. AGP's default path is machine-dependent (it resolved to
            // ~/.config/.android on this box and silently generated a fresh
            // key there), and a stray debug keystore makes every install on a
            // device that already has the app fail with a signature mismatch.
            val stableDebugKey = rootProject.file("signing-keys/debug.keystore")
            if (stableDebugKey.exists()) {
                storeFile = stableDebugKey
            }
        }
        // Dedicated AndroidHarness 2 key. The keystore and passwords are never
        // committed: CI injects them from Actions secrets into signing-keys/
        // (gitignored) plus environment variables.
        create("app2") {
            val app2Key = rootProject.file("signing-keys/app2.keystore")
            if (app2Key.exists()) {
                storeFile = app2Key
                storePassword = System.getenv("APP2_STORE_PASSWORD")
                keyAlias = "androidharness2"
                keyPassword = System.getenv("APP2_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // A release APK must carry the production app2 signature or
            // say so out loud. Silently falling back to the debug key
            // produced an installable-looking release that could never
            // update a production install (signature mismatch) and could
            // be mistaken for a real release. Without the keystore the
            // release build type is unsigned and assemble/bundle fail
            // below, unless the caller explicitly opts in with
            // -PallowDebugSignedRelease (local smoke builds only; CI
            // injects the real keystore from secrets).
            val hasApp2Key = rootProject.file("signing-keys/app2.keystore").exists()
            val allowDebugSignedRelease =
                providers.gradleProperty("allowDebugSignedRelease").isPresent ||
                    providers.gradleProperty("cardBenchmark").isPresent
            signingConfig = when {
                hasApp2Key -> signingConfigs.getByName("app2")
                allowDebugSignedRelease -> signingConfigs.getByName("debug")
                else -> null
            }
            if (!hasApp2Key && !allowDebugSignedRelease) {
                val packagingRelease = gradle.startParameter.taskNames.any { task ->
                    val name = task.substringAfterLast(':')
                    // Explicit release packaging only: generic
                    // assemble/build (CodeQL and other tooling runners
                    // without the keystore) must still configure, and
                    // AGP names their output -unsigned, never a
                    // plausible-looking signed release.
                    name in setOf("assembleRelease", "bundleRelease", "packageRelease")
                }
                if (packagingRelease) {
                    throw GradleException(
                        "Release signing keystore signing-keys/app2.keystore is missing, " +
                            "so a release APK/AAB would be unsigned or debug-signed. " +
                            "Restore the production keystore, or pass " +
                            "-PallowDebugSignedRelease for a local-only debug-signed " +
                            "release build that cannot update production installs.")
                }
            }
            // R8 phase B: shrink only. proguard-rules.pro sets
            // -dontoptimize and -dontobfuscate, so this removes dead
            // code/resources but renames nothing: every name-based entry
            // point (JNI RegisterNatives, Shizuku/root user services,
            // WorkManager persisted worker names, JS interfaces) keeps
            // its exact name, and stack traces stay readable. The OOMs
            // that disabled minify (runs 15/18/19/21) were 4-ABI builds
            // before the arm64-only switch, ccache, and the 6g assemble
            // JVM; if R8 OOMs again, flipping these two flags back is
            // the whole revert. Obfuscation/optimization stay off until
            // a minified build is device-verified. R8ShrinkPhaseBTest
            // pins this shape.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            // No suffix: every AndroidHarness 2 build is exactly
            // com.androidharness.app2, distinct from the original app.
        }
        // Opt-in, non-debuggable release-equivalent window for card frame measurements.
        // Test hosts never enter the normal release APK.
        if (providers.gradleProperty("cardBenchmark").isPresent) {
            create("benchmark") {
                initWith(getByName("release"))
                applicationIdSuffix = ".benchmark"
                matchingFallbacks += "release"
                isDebuggable = false
            }
        }
    }

    if (providers.gradleProperty("cardBenchmark").isPresent) {
        testBuildType = "benchmark"
        sourceSets.getByName("benchmark") {
            java.srcDir("src/debug/java")
            manifest.srcFile("src/debug/AndroidManifest.xml")
        }
    }

    lint {
        // lintVitalAnalyzeRelease crashes inside lint's own JavaDoc parser
        // (NoSuchMethodError in JavaDocParser.parseDataItem while analyzing
        // HarnessUserService.kt), an AGP/lint bug, not a lint finding. Skip
        // the release lint gate until the toolchain bug is fixed.
        checkReleaseBuilds = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
        aidl = true
        // BoringSSL ships as a prefab package for the on-device ADB pairing SPAKE2 step.
        prefab = true
    }

    packaging {
        // Delivered separately by Play or the pinned GitHub runtime package.
        jniLibs.excludes += "**/libggml-vulkan.so"
        jniLibs.excludes += "**/libharness_gpu_unavailable.so"
        // Compress native libraries in the APK and extract them at
        // install instead of storing them page-aligned for direct
        // mmap. The arm64 stack (llama/ggml/mtmd, ML Kit OCR,
        // Conscrypt) is ~28 MB stored and ~11 MB deflated, so the
        // delivered APK shrinks by roughly 17 MB (4.1-90 measured:
        // 69.9 MB total, 28.5 MB of it stored .so files). The cost
        // is one extraction at install and the extracted copy on
        // disk beside the APK; every loader here uses
        // System.loadLibrary or the linker search path, both of
        // which resolve the extracted directory, and the downloaded
        // Vulkan backend already loads from filesDir either way.
        // Reverting this one line restores stored/mmap packaging.
        jniLibs.useLegacyPackaging = true
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES", "META-INF/LICENSE", "META-INF/LICENSE.txt", "META-INF/NOTICE", "META-INF/NOTICE.txt",
                "META-INF/LICENSE.md", "META-INF/LICENSE-notice.md", "META-INF/NOTICE.md",
                // Bouncy Castle ships ~1.2 MB of incompressible Picnic
                // PQC parameter matrices as jar resources. The app
                // uses BC only to build the ADB pairing certificate
                // (AdbKey), never Picnic signatures, and R8 resource
                // shrinking does not reach inside dependency jars.
                "org/bouncycastle/pqc/legacy/picnic/**",
                // Coroutine debug probes and Kotlin tooling metadata
                // are build-time aids, never read at runtime.
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
                // Protobuf descriptor sources; the runtime uses the
                // generated classes, not the .proto text.
                "google/protobuf/*.proto",
            )
        }
    }
}

// AGP's own tooling drags in old copies of libraries we never ship. The Unified
// Test Platform pulls gRPC's netty 4.1.93/4.1.110, and the lint tool carries
// AGP's crypto, HTTP and XML jars. All of these configurations exist to run the
// build or tests, never to build the APK, so lifting them here touches nothing
// the app ships. Each group moves together on purpose: mixing 4.1.x netty
// modules across a version boundary breaks at runtime.
configurations.configureEach {
    if (name.startsWith("unified-test-platform") || name == "androidLintTool") {
        resolutionStrategy.eachDependency {
            when {
                requested.group == "io.netty" -> useVersion("4.1.137.Final")
                requested.group == "org.bouncycastle" -> useVersion("1.85")
                requested.name == "httpclient" -> useVersion("4.5.14")
                requested.name == "commons-lang3" -> useVersion("3.18.0")
                // CVE-2026-102554: 33.7.2 bounds the collections deserialization
                // arrays that 33.4 and 33.6 sized from attacker-declared counts.
                requested.group == "com.google.guava" && requested.name == "guava" -> useVersion("33.7.2-jre")
            }
        }
    }
}

dependencies {
    implementation(libs.backdrop)
    if (distributionChannel == "play") implementation(libs.play.feature.delivery)
    constraints {
        // libsu is the one JitPack dependency (settings.gradle.kts scopes
        // JitPack to its group). JitPack builds artifacts on demand from
        // a git tag, so a transitive request must never be able to move
        // it: strictly pins core/service to the catalog version until
        // dependency locking + verification metadata land (see
        // "Dependency updates" in CONTRIBUTING.md; generation runs in
        // the dependency-pins workflow because it needs a full Gradle
        // resolution). Keep the literal in step with `libsu` in
        // gradle/libs.versions.toml — DependencyPinsTest pins both.
        implementation(libs.libsu.core) {
            version { strictly("6.0.0") }
            because("JitPack-only dependency; never float off the reviewed tag")
        }
        implementation(libs.libsu.service) {
            version { strictly("6.0.0") }
            because("JitPack-only dependency; never float off the reviewed tag")
        }
        // dev.cel asks for Guava 33.6 and room-compiler for 33.2.1. 33.7.2 is
        // the first release that stops sizing collection arrays from the
        // declared element count during deserialization (CVE-2026-102554).
        implementation(libs.guava)
        ksp(libs.guava)
    }
    ksp(libs.room.compiler)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.material.kolor)
    implementation(libs.compose.material.icons.extended)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.core.ktx)
    implementation(libs.mlkit.text.recognition)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.navigation.compose)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    implementation(libs.datastore.preferences)
    implementation(libs.work.runtime.ktx)
    implementation(libs.documentfile)
    // Custom Tabs for the MCP OAuth authorize screen.
    implementation(libs.browser)
    // WebViewAssetLoader: serves workspace files to the agent browser over a
    // stable https origin without any sockets.
    implementation(libs.webkit)
    implementation(libs.security.crypto)
    implementation(libs.biometric)
    implementation(libs.fragment.ktx)
    implementation(libs.appcompat)

    implementation(libs.jsch)
    // Ed25519 SSH keys on Android versions without a matching platform provider.
    implementation(libs.bouncycastle.bcprov)
    implementation(libs.conscrypt.android)
    // Self-signed certificates for the local ADB key used by wireless pairing.
    implementation(libs.bouncycastle.bcpkix)
    // SPAKE2 for Android 11+ wireless debugging pairing, compiled into libadb.so.
    implementation(libs.boringssl)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.javascriptengine)
    // CEL compiles and checks optional per-model reasoning request mappings on device.
    implementation(libs.cel)
    implementation(libs.coroutines.android)
    implementation(libs.commons.compress)
    implementation(libs.commons.net)
    implementation(libs.xz)
    implementation(libs.libsu.core)
    implementation(libs.libsu.service)
    implementation(libs.dhizuku.api)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    // In-app code editor (gutter, undo/redo, search engine) for the file manager.
    implementation(libs.sora.editor)

    testImplementation(libs.junit)
    testImplementation(libs.json)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
}

// The hash is bundled in the base app, so neither a changed release manifest nor
// a replaced download can authorize different executable code.
abstract class PrepareGpuRuntime @Inject constructor(private val execOps: ExecOperations) : DefaultTask() {
    @get:Input abstract val gpuAbi: Property<String>
    @get:InputDirectory abstract val nativeDirectory: DirectoryProperty
    @get:Optional @get:InputDirectory abstract val externalPackages: DirectoryProperty
    @get:InputFile abstract val stripTool: RegularFileProperty
    @get:OutputDirectory abstract val assetDirectory: DirectoryProperty
    @get:OutputDirectory abstract val packageDirectory: DirectoryProperty
    @get:OutputDirectory abstract val featureDirectory: DirectoryProperty

    @TaskAction fun prepare() {
        listOf(assetDirectory, packageDirectory, featureDirectory).forEach { it.get().asFile.deleteRecursively(); it.get().asFile.mkdirs() }
        // Exactly the one ABI abiFilters built: arm64-v8a normally,
        // x86_64 under -Pah2.ciTestAbi for CI emulator device tests.
        // The armeabi-v7a/x86 GPU-unavailable stubs are never built,
        // so copying them here would fail assemble. CMake gates the
        // Vulkan backend to arm64-v8a/x86_64 and the stub to the
        // other ABIs, so libggml-vulkan.so exists for either value.
        for (abi in listOf(gpuAbi.get())) {
            val source = nativeDirectory.file("$abi/libggml-vulkan.so").get().asFile
            val library = featureDirectory.file("$abi/libggml-vulkan.so").get().asFile
            library.parentFile.mkdirs()
            val external = externalPackages.orNull?.asFile
            val supplied = external?.let { folder ->
                val manifest = folder.resolve("manifest.json").readText()
                check(manifest.contains("19cce6919992fdffd92e0ac152caaf1e2b8f254e")) { "GPU package revision must match this app's ggml core" }
                val pattern = Regex("\"asset\"\\s*:\\s*\"(gpu-$abi-[a-f0-9]{64}\\.so\\.gz)\"")
                folder.resolve(pattern.findAll(manifest).single().groupValues[1])
            }
            if (supplied == null) {
                check(source.isFile) { "GPU backend for $abi was not built" }
                source.copyTo(library, overwrite = true)
                execOps.exec { commandLine(stripTool.get().asFile, "--strip-unneeded", library) }.assertNormalExitValue()
            } else GZIPInputStream(supplied.inputStream()).use { input -> library.outputStream().use { output ->
                var bytes = 0L; val buffer = ByteArray(65536)
                while (true) { val size = input.read(buffer); if (size < 0) break; bytes += size; check(bytes <= 134217728); output.write(buffer, 0, size) }
            } }
            val digest = MessageDigest.getInstance("SHA-256").digest(library.readBytes()).joinToString("") { "%02x".format(it) }
            val name = "gpu-$abi-$digest.so.gz"
            if (supplied == null) GZIPOutputStream(packageDirectory.file(name).get().asFile.outputStream()).use { output -> library.inputStream().use { it.copyTo(output) } }
            else { check(supplied.name == name) { "GPU package hash does not match its filename" }; supplied.copyTo(packageDirectory.file(name).get().asFile, overwrite = true) }
            val manifest = assetDirectory.file("gpu-runtime/$abi.json").get().asFile
            manifest.parentFile.mkdirs()
            manifest.writeText("""{"schema":1,"abi":"$abi","sha256":"$digest","bytes":${library.length()},"asset":"$name","downloadBytes":${packageDirectory.file(name).get().asFile.length()}}""")
        }
    }
}

if (hasNdk) androidComponents.onVariants { variant ->
    val capital = variant.name.replaceFirstChar { it.uppercaseChar() }
    val sdk = githubBuildProperties.getProperty("sdk.dir") ?: System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
    val strip = fileTree("$sdk/ndk/$pinnedNdk/toolchains/llvm/prebuilt") { include("*/bin/llvm-strip", "*/bin/llvm-strip.exe") }.singleFile
    val prepare = tasks.register<PrepareGpuRuntime>("prepareGpuRuntime$capital") {
        gpuAbi.set(appAbi)
        dependsOn(tasks.matching { it.name == "externalNativeBuild$capital" })
        nativeDirectory.set(layout.buildDirectory.dir("generated/gpuNative/${if (variant.buildType == "debug") "Debug" else "RelWithDebInfo"}"))
        providers.gradleProperty("gpuRuntimePackages").orNull?.let { externalPackages.set(file(it)) }
        stripTool.set(strip)
        assetDirectory.set(layout.buildDirectory.dir("generated/gpuDelivery/${variant.name}/assets"))
        packageDirectory.set(layout.buildDirectory.dir("outputs/gpuRuntime/${variant.name}"))
        featureDirectory.set(layout.buildDirectory.dir("generated/gpuDelivery/${variant.name}/jniLibs"))
    }
    // Play authenticates native splits itself; its base APK has no download manifest.
    if (distributionChannel == "github") variant.sources.assets?.addGeneratedSourceDirectory(prepare, PrepareGpuRuntime::assetDirectory)
}
