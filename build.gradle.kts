import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.FailureLevel

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.21"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "zephyrdebug"
// CI passes -PpluginVersion=<tag without the "v">; CLion only offers an update when the version increases.
version = providers.gradleProperty("pluginVersion").getOrElse("0.1.0")

// Compile and verify against the local CLion if `clionPath` exists, otherwise (CI) download `clionVersion`.
val localClion = providers.gradleProperty("clionPath").orNull?.let(::file)?.takeIf { it.isDirectory }
val clionVersion = providers.gradleProperty("clionVersion").get()

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        // https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html
        if (localClion != null) local(localClion) else create(IntelliJPlatformType.CLion, clionVersion)
        bundledPlugins(
            "com.intellij.clion",
            "com.intellij.cmake",
            "com.intellij.nativeDebug",
            "com.intellij.clion.embedded",
            // WestSettings: the "Enable sysbuild" action of SysbuildHint.kt.
            "com.intellij.clion.west",
        )
        // Optional dependency (marketplace plugin): Serial Monitor tabs are closed while flashing, see
        // SerialMonitorFlashPortGuard.kt.
        plugin("SerialPortMonitor", providers.gradleProperty("serialPortMonitorVersion").get())
        // Compile classpath only: these content modules are internal (namespace "jetbrains"), so plugin.xml
        // uses classic <depends> on their owning plugins instead (verified with ./gradlew verifyPlugin).
        bundledModules(
            "intellij.cmake.core",
            "intellij.clion.embedded.debugtargets",
            "intellij.platform.debugger",
            "intellij.clion.toolchains",
            "intellij.cidr.workspaceModel",
            "intellij.clion.execution",
            "intellij.cidr.runner",
            "intellij.cidr.execution",
            "intellij.cidr.debugger.profiles.backend",
            "intellij.platform.execution",
            "intellij.libraries.snakeyaml",
            "intellij.libraries.kotlinx.serialization.core",
            "intellij.libraries.kotlinx.serialization.json",
        )
        testFramework(TestFrameworkType.Platform)
        pluginVerifier()
    }
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    // CLion 2026.3 runs on JBR 25.
    jvmToolchain(25)
}

intellijPlatform {
    buildSearchableOptions = false
    pluginVerification {
        // CPPEnvironmentCustomizer (venv on PATH) is @Internal: reported, but not a build failure.
        failureLevel = listOf(
            FailureLevel.COMPATIBILITY_PROBLEMS,
            FailureLevel.INVALID_PLUGIN,
            FailureLevel.MISSING_DEPENDENCIES,
        )
        ides {
            if (localClion != null) local(localClion) else create(IntelliJPlatformType.CLion, clionVersion)
        }
    }
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "263"
            untilBuild = provider { null }
        }
    }
}

// Sandbox IDE with JetBrains' Robot Server plugin (HTTP API on :8082) for UI automation and inspection.
// https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-testing-extension.html
val runIdeForUiTests by intellijPlatformTesting.runIde.registering {
    localClion?.let { localPath = it }
    task {
        jvmArgumentProviders += CommandLineArgumentProvider {
            listOf(
                "-Drobot-server.port=8082",
                "-Djb.privacy.policy.text=<!--999.999-->",
                "-Djb.consents.confirmation.enabled=false",
                "-Dide.show.tips.on.startup.default.value=false",
                "-Didea.trust.all.projects=true",
                "-Dide.mac.message.dialogs.as.sheets=false",
            )
        }
        providers.gradleProperty("uiTestProject").orNull?.let { args(it) }
    }
    plugins {
        robotServerPlugin()
    }
}
