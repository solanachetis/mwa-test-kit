import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("org.jetbrains.kotlin.jvm")
}

description = "Plugs the fake wallet of mwa-test-kit into Seeker Connect. No Android, no emulator. Unofficial."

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

// Another version to test with: -PseekerConnect=0.3.0
val seekerConnect = providers.gradleProperty("seekerConnect").getOrElse("0.2.0")

dependencies {
    api(project(":mwa-test-kit-core"))
    // The oldest version that works, so that an app's tests keep the version the app ships.
    api("com.solanamobile:seeker-connect-core:0.2.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    testImplementation("com.solanamobile:web3-solana:0.3.1")
    testImplementation(testFixtures("com.solanamobile:seeker-connect-core:$seekerConnect"))
}

tasks.test {
    useJUnit()
    filter {
        // These official tests ask the wallet to sign four meaningless bytes as if they were a transaction. FakeWallet
        // refuses them, as a real wallet must. SeekerConnectTest covers the same behavior with real transactions.
        excludeTestsMatching("*OfficialContractTest.signTransactions returns the signed transaction bytes")
        excludeTestsMatching("*OfficialContractTest.signAndSendTransactions returns the transaction signatures")
        excludeTestsMatching("*OfficialContractTest.fails with request-declined when the wallet declines to sign")
    }
}
