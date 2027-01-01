// Top-level build file where you can add configuration options common to all sub-projects/modules.
buildscript {
    repositories {
        google()
        mavenCentral()
    }
    dependencies {
        // The Kotlin compiler built into the Android Gradle plugin is older than the one the
        // WorldWind 3D globe library was compiled with and cannot read it; use a newer one.
        classpath(libs.kotlin.gradle.plugin)
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
}
