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

rootProject.name = "pubweb-push-android"
include(":push")

// The push library depends on `ai.pubweb:analytics`, and that coordinate is what its POM says. For local development and
// the tests, a checkout of pubweb-analytics beside this repository (or the folder given in `pubweb.analyticsAndroidDir`)
// builds it from source instead. Without one, Gradle takes the published artifact from Maven Central.
val analyticsBuild = file(providers.gradleProperty("pubweb.analyticsAndroidDir").getOrElse("../../pubweb-analytics/android"))
if (analyticsBuild.resolve("settings.gradle.kts").isFile) {
    includeBuild(analyticsBuild) {
        dependencySubstitution {
            substitute(module("ai.pubweb:analytics")).using(project(":analytics"))
        }
    }
}
