plugins {
    id("com.android.library") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    // Maven Central through the Central Portal. 0.34.0 is the last release that runs on Gradle 8.11 / AGP 8.7.
    id("com.vanniktech.maven.publish") version "0.34.0" apply false
}
