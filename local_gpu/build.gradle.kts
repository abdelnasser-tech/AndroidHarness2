plugins { alias(libs.plugins.android.dynamic.feature) }
android {
    namespace = "com.androidharness.gpu"
    compileSdk = 37
    // Match the app module: AndroidHarness 2 ships arm64-v8a only, and
    // the generated gpuDelivery jniLibs only contain that ABI.
    defaultConfig {
        minSdk = 26
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    buildTypes { release { isMinifyEnabled = false } }
    for (name in listOf("debug", "release")) sourceSets.getByName(name).jniLibs.srcDir("../app/build/generated/gpuDelivery/$name/jniLibs")
}
dependencies { implementation(project(":app")) }
tasks.configureEach {
    when (name) {
        "mergeDebugJniLibFolders" -> dependsOn(":app:prepareGpuRuntimeDebug")
        "mergeReleaseJniLibFolders" -> dependsOn(":app:prepareGpuRuntimeRelease")
    }
}
