import org.jetbrains.intellij.platform.gradle.extensions.intellijPlatform
import org.gradle.api.initialization.resolve.RepositoriesMode

rootProject.name = "FocusAide"

pluginManagement {
    plugins {
        id("org.jetbrains.kotlin.jvm") version "2.3.10"
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
    id("org.jetbrains.intellij.platform.settings") version "2.18.1"
}

@Suppress("UnstableApiUsage")
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        mavenCentral()
        intellijPlatform {
            defaultRepositories()
        }
    }
}
