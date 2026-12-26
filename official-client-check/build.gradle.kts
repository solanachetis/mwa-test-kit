plugins {
    id("com.android.library")
}

android {
    namespace = "io.github.solanachetis.mwatestkit.check"
    compileSdk = 37
    defaultConfig { minSdk = 24 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions.unitTests.isIncludeAndroidResources = true
}

kotlin {
    jvmToolchain(21)
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    testImplementation(project(":mwa-test-kit-core"))
    testImplementation(project(":mwa-test-kit-seeker-connect"))
    testImplementation("com.solanamobile:seeker-connect:${providers.gradleProperty("seekerConnect").getOrElse("0.3.0")}")
    testImplementation("com.solanamobile:mobile-wallet-adapter-clientlib:2.2.1")
    testImplementation("com.solanamobile:web3-solana:0.3.1")
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation(kotlin("test-junit"))
}
