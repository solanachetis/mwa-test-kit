// The Android plugin brings its own Kotlin compiler: this one replaces it.
buildscript {
    repositories { mavenCentral() }
    dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21") }
}

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.21" apply false
    id("com.android.library") version "9.3.2" apply false
}

subprojects {
    group = "io.github.solanachetis"
}
