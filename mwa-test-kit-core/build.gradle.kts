import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("org.jetbrains.kotlin.jvm")
}

description = "A fake Solana wallet for tests, speaking Mobile Wallet Adapter. No Android, no emulator. Unofficial."

kotlin {
    explicitApi()
    jvmToolchain(21)
    // Apps still on Kotlin 2.2 must be able to use the library.
    coreLibrariesVersion = "2.2.21"
    compilerOptions {
        languageVersion.set(KotlinVersion.KOTLIN_2_2)
        apiVersion.set(KotlinVersion.KOTLIN_2_2)
        jvmTarget.set(JvmTarget.JVM_17)
        freeCompilerArgs.add("-Xjdk-release=17")
        allWarningsAsErrors.set(true)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    // Ed25519. The JDK has it too, but Robolectric replaces the JDK's security providers.
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    testImplementation(kotlin("test"))
    // Builds real transactions, so that our reader is not tested on our own idea of them.
    testImplementation("com.solanamobile:web3-solana:0.3.1")
}

tasks.test {
    useJUnitPlatform()
}
