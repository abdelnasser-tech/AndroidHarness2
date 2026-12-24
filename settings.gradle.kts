pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    // All repositories live here, nowhere else: a module adding its own
    // repo would bypass the scoped-JitPack rule below unnoticed.
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io") { content { includeGroup("com.github.topjohnwu.libsu") } }
    }
}
rootProject.name = "AndroidHarness"
include(":app")
if (providers.gradleProperty("distribution").orNull == "play") include(":local_gpu")
