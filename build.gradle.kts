plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.jetbrains.kotlin.compose) apply false
}

tasks.register<Delete>("clean") {
    delete(layout.buildDirectory)
}