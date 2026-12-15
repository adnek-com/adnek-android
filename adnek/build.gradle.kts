plugins {
    alias(libs.plugins.android.library)
    `maven-publish`
    signing
}

group = property("GROUP") as String
// `-Pversion=1.2.3` (JitPack passes the tag this way) or VERSION overrides gradle.properties.
version = findProperty("version")?.toString()?.takeIf { it != "unspecified" }
    ?: System.getenv("VERSION")?.takeIf { it.isNotBlank() }
    ?: property("VERSION_NAME") as String

android {
    namespace = "com.adnek"
    compileSdk = 36

    defaultConfig {
        minSdk = 23
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.all { it.systemProperty("adnek.version", property("VERSION_NAME") as String) }
        unitTests.isReturnDefaultValues = true // lets lifecycle tests create an Activity; core tests use no Android API
    }

    lint {
        abortOnError = true
        warningsAsErrors = true
        // Version advice (new AGP, dependency or API levels) changes over time and would break CI without a code change.
        disable += setOf("GradleDependency", "AndroidGradlePluginVersion", "NewerVersionAvailable", "OldTargetApi")
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
            withJavadocJar()
        }
    }
}

kotlin {
    explicitApi()
}

dependencies {
    // Optional: apps that want the Play install referrer add it themselves (PlayReferrer checks at runtime).
    compileOnly(libs.installreferrer)
    testImplementation(libs.junit)
    testImplementation(libs.json) // org.json is part of Android; JVM tests need a real implementation
}

publishing {
    publications {
        register<MavenPublication>("release") {
            artifactId = "adnek-android"
            afterEvaluate { from(components["release"]) }
            pom {
                name = "adnek-android"
                description = "Privacy-first app analytics for Android, for adnek."
                url = "https://github.com/adnek-com/adnek-android"
                licenses {
                    license {
                        name = "MIT"
                        url = "https://opensource.org/licenses/MIT"
                    }
                }
                developers {
                    developer {
                        id = "adnek"
                        name = "adnek contributors"
                        url = "https://github.com/adnek-com"
                    }
                }
                scm {
                    url = "https://github.com/adnek-com/adnek-android"
                    connection = "scm:git:https://github.com/adnek-com/adnek-android.git"
                    developerConnection = "scm:git:ssh://git@github.com/adnek-com/adnek-android.git"
                }
            }
        }
    }
    repositories {
        // A local Maven layout for the Central Portal upload (see CONTRIBUTING.md, "Releasing").
        maven {
            name = "staging"
            url = uri(layout.buildDirectory.dir("staging"))
        }
    }
}

// Signs only when a key is configured (ORG_GRADLE_PROJECT_signingKey / -PsigningKey, ASCII-armoured), so builds
// without keys (CI, JitPack, contributors) still publish unsigned to Maven Local.
val signingKey = providers.gradleProperty("signingKey").orNull
if (signingKey != null) {
    signing {
        useInMemoryPgpKeys(signingKey, providers.gradleProperty("signingPassword").orNull)
        sign(publishing.publications["release"])
    }
}
