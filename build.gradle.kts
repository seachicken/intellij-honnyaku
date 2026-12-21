import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.FailureLevel
import org.gradle.api.tasks.bundling.Zip
import org.jetbrains.changelog.markdownToHTML

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
    id("org.jetbrains.changelog") version "2.5.0"
}

kotlin { jvmToolchain(21) }

// Read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin.html
dependencies {
    testImplementation(libs.junit)

    // IntelliJ Platform Gradle Plugin Dependencies Extension - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html
    intellijPlatform {
        intellijIdea("2026.1")
        pluginVerifier("1.411")
        testFramework(TestFrameworkType.Platform)
        testBundledPlugin("org.jetbrains.plugins.yaml")
        bundledPlugin("org.jetbrains.plugins.textmate")

        // Add plugin dependencies for compilation here, for example:
        // bundledPlugin("com.intellij.java")
    }
}

version = providers.gradleProperty("pluginVersion").getOrElse(version.toString())

val verificationArchive = providers.gradleProperty("verificationArchive")
tasks.named<VerifyPluginTask>("verifyPlugin") {
    if (verificationArchive.isPresent) {
        archiveFile.set(layout.projectDirectory.file(verificationArchive.get()))
        // All native variants are checked against the same IDE installation.
        freeArgs.add("-ignore-os-arch")
    }
}

tasks.withType<Zip>().configureEach {
    filesMatching("**/bin/honnyaku") {
        permissions { unix("755") }
    }
}

intellijPlatform {
    pluginVerification {
        ides { current() }
        failureLevel = listOf(
            FailureLevel.COMPATIBILITY_PROBLEMS,
            FailureLevel.MISSING_DEPENDENCIES,
            FailureLevel.INTERNAL_API_USAGES,
            FailureLevel.OVERRIDE_ONLY_API_USAGES,
            FailureLevel.SCHEDULED_FOR_REMOVAL_API_USAGES,
        )
    }
    pluginConfiguration.description = providers.fileContents(layout.projectDirectory.file("README.md")).asText.map {
        val start = "<!-- Plugin description -->"
        val end = "<!-- Plugin description end -->"
        val lines = it.lines()
        val startIndex = lines.indexOf(start)
        val endIndex = lines.indexOf(end)

        if (startIndex < 0 || endIndex <= startIndex) {
            throw GradleException("Plugin description section not found in README.md:\n$start ... $end")
        }
        lines.subList(startIndex + 1, endIndex).joinToString("\n").let(::markdownToHTML)
    }
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
        channels = listOf(version.toString().substringAfter('-', "").substringBefore('.').ifEmpty { "default" })
    }
    pluginConfiguration.ideaVersion.sinceBuild = "261"
    pluginConfiguration.changeNotes = """
        <ul>
            <li>Automatically switch to an available Codex model that supports low reasoning when the saved model becomes unavailable.</li>
            <li>Show clearer errors for file and Air translations, with details you can copy from the Honnyaku panel.</li>
            <li>Fix an error that could occur when closing Honnyaku while the translation server was starting.</li>
        </ul>
    """.trimIndent()
    nativeVariants {
        enabled = true
        linux.x86_64.from(layout.buildDirectory.dir("honnyaku/linux-x86_64"))
        linux.arm64.from(layout.buildDirectory.dir("honnyaku/linux-arm64"))
        mac.x86_64.from(layout.buildDirectory.dir("honnyaku/mac-x86_64"))
        mac.arm64.from(layout.buildDirectory.dir("honnyaku/mac-arm64"))
        windows.x86_64.from(layout.buildDirectory.dir("honnyaku/windows-x86_64"))
        windows.arm64.from(layout.buildDirectory.dir("honnyaku/windows-arm64"))
    }
}
