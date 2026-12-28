import com.vanniktech.maven.publish.AndroidSingleVariantLibrary

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("com.vanniktech.maven.publish")
}

// One version: the one the library sends as `sdk_version`.
val sdkVersion = Regex("""SDK_VERSION = "([^"]+)"""")
    .find(file("src/main/kotlin/ai/pubweb/push/Model.kt").readText())!!.groupValues[1]

android {
    namespace = "ai.pubweb.push"
    compileSdk = 35

    defaultConfig {
        minSdk = 24
        targetSdk = 35
        // R8 in the app keeps the two Firebase members the runtime check looks for, and accepts an app without Firebase.
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

// Only when set: WireRecordingTest writes the requests it sent to this file. A variable of its own, so that a push
// recording never mixes with an analytics one (PUBWEB_WIRE_OUT).
val wireOut = providers.environmentVariable("PUBWEB_PUSH_WIRE_OUT")
tasks.withType<Test>().configureEach {
    if (wireOut.isPresent) environment("PUBWEB_PUSH_WIRE_OUT", wireOut.get())
    val recording = wireOut.isPresent
    outputs.upToDateWhen { !recording }
}

dependencies {
    // PushBridge level 1 is in analytics 0.2.0; level 2 (notificationOpened with c and d) in 0.3.0. In a local checkout
    // settings.gradle.kts builds it from source.
    implementation("ai.pubweb:analytics:0.3.0")
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("androidx.lifecycle:lifecycle-common:2.8.7")
    // The app declares firebase-messaging 25.1.0 or later itself; the library only compiles against it and finds it at run
    // time (`provider_missing` without it). compileOnly: it is not in the POM, so the app's own version is the one used.
    compileOnly("com.google.firebase:firebase-messaging:25.1.0")
    compileOnly("com.google.android.gms:play-services-tasks:18.4.0")
    // Compile only, as in main: the tests name RemoteMessage, and still run as an app without Firebase.
    testCompileOnly("com.google.firebase:firebase-messaging:25.1.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.arch.core:core-runtime:2.2.0")
}

// Maven Central (Central Portal). Credentials and the signing key come only from Gradle properties or the environment
// (`mavenCentralUsername`, `mavenCentralPassword`, `signingInMemoryKey`, `signingInMemoryKeyId`,
// `signingInMemoryKeyPassword`), never from a file of this repository.
mavenPublishing {
    configure(AndroidSingleVariantLibrary(variant = "release", sourcesJar = true, publishJavadocJar = true))
    coordinates("ai.pubweb", "push", sdkVersion)
    publishToMavenCentral()
    signAllPublications()
    pom {
        name.set("PubWeb Push")
        description.set(
            "PubWeb Push for Android: registers the device's Firebase address with PubWeb, draws PubWeb notifications and " +
                "counts their opens. Needs ai.pubweb:analytics and the app's own com.google.firebase:firebase-messaging " +
                "25.1.0 or later.",
        )
        inceptionYear.set("2026")
        url.set("https://github.com/PubWeb-ai/pubweb-push")
        licenses {
            license {
                name.set("PubWeb SDK License (proprietary)")
                url.set("https://github.com/PubWeb-ai/pubweb-push/blob/main/LICENSE")
                distribution.set("repo")
            }
        }
        developers {
            developer {
                id.set("pubweb")
                name.set("PubWeb")
                organization.set("PubWeb")
                organizationUrl.set("https://pubweb.ai")
            }
        }
        scm {
            url.set("https://github.com/PubWeb-ai/pubweb-push")
            connection.set("scm:git:https://github.com/PubWeb-ai/pubweb-push.git")
            developerConnection.set("scm:git:ssh://git@github.com/PubWeb-ai/pubweb-push.git")
        }
    }
}
