plugins {
    alias(libs.plugins.android.library)
    `maven-publish`
}

group = property("GROUP") as String
version = property("VERSION_NAME") as String

android {
    namespace = "com.adnek"
    compileSdk = 36

    defaultConfig {
        minSdk = 23
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.all { it.systemProperty("adnek.version", version.toString()) }
    }

    lint {
        abortOnError = true
        warningsAsErrors = true
        // Version advice (new AGP, dependency or API levels) changes over time and would break CI without a code change.
        disable += setOf("GradleDependency", "AndroidGradlePluginVersion", "NewerVersionAvailable", "OldTargetApi")
    }

    publishing {
        singleVariant("release") { withSourcesJar() }
    }
}

kotlin {
    explicitApi()
}

dependencies {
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
                scm { url = "https://github.com/adnek-com/adnek-android" }
            }
        }
    }
}
