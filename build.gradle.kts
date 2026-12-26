import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication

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
    // JitPack builds from a tag and says under which coordinates it serves the result.
    if (System.getenv("JITPACK") == "true") {
        group = System.getenv("GROUP")
        version = System.getenv("VERSION")
    } else {
        group = "io.github.solanachetis"
    }

    // The two libraries. official-client-check is an Android module, never published.
    plugins.withId("org.jetbrains.kotlin.jvm") {
        apply(plugin = "maven-publish")
        extensions.configure<JavaPluginExtension> { withSourcesJar() }
        extensions.configure<PublishingExtension> {
            publications.create<MavenPublication>("release") {
                from(components["java"])
                pom {
                    name.set(project.name)
                    description.set(provider { project.description })
                    url.set("https://github.com/solanachetis/mwa-test-kit")
                    licenses {
                        license {
                            name.set("Apache License, Version 2.0")
                            url.set("https://www.apache.org/licenses/LICENSE-2.0")
                        }
                    }
                    scm { url.set("https://github.com/solanachetis/mwa-test-kit") }
                }
            }
        }
    }
}
