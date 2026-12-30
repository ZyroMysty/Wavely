plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

// AGP bringt sein eigenes Kotlin mit; NewPipeExtractor ist mit Kotlin 2.5 gebaut und braucht mindestens dieses
buildscript {
    dependencies {
        classpath(libs.kotlin.gradle.plugin)
    }
}
