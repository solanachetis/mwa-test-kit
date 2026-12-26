pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "mwa-test-kit"

include(":mwa-test-kit-core")
include(":mwa-test-kit-seeker-connect")
// Tests only, never published: Solana Mobile's own client talks to our fake wallet. JitPack has no Android SDK 37.
if (System.getenv("JITPACK") != "true") include(":official-client-check")
