// Root build.gradle.kts
plugins {
    id("org.jetbrains.kotlin.multiplatform") version "2.5.0" apply false
    id("org.jetbrains.kotlin.android") version "2.5.0" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.5.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
    id("com.android.kotlin.multiplatform.library") version "9.5.3" apply false
    id("com.android.library") version "9.5.3" apply false
    id("com.android.application") version "9.5.3" apply false
    id("app.cash.sqldelight") version "2.4.1" apply false
    id("org.jetbrains.compose") version "1.13.0" apply false
}

allprojects {
    repositories {
        google()
        mavenCentral()
    }
}
