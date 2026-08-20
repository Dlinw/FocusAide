import org.gradle.api.tasks.compile.JavaCompile
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
}

group = "com.dlin.focusaide"
version = providers.gradleProperty("version").get()
val localIdePath = providers.gradleProperty("focusAide.localIdePath")

dependencies {
    implementation("org.jsoup:jsoup:1.22.2")
    implementation("org.xerial:sqlite-jdbc:3.53.2.0")

    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")

    intellijPlatform {
        localIdePath.orNull?.let(::local)
            ?: intellijIdea("2026.2")
        bundledPlugin("com.intellij.modules.jcef")
        testFramework(TestFrameworkType.Platform)
        pluginVerifier()
    }
}

kotlin {
    jvmToolchain(25)
    compilerOptions {
        jvmDefault.set(JvmDefaultMode.NO_COMPATIBILITY)
    }
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "262"
        }
    }
    pluginVerification {
        ides {
            if (localIdePath.isPresent) {
                local(localIdePath)
            } else {
                create(IntelliJPlatformType.IntellijIdea, "2026.2")
            }
        }
    }
}

tasks {
    withType<JavaCompile> {
        sourceCompatibility = "25"
        targetCompatibility = "25"
    }

    jar {
        from(rootProject.file("LICENSE")) {
            into("META-INF")
            rename { "LICENSE" }
        }
    }

    test {
        maxHeapSize = "2g"
    }
}
