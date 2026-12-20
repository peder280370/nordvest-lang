import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.0"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "nv.intellij"
version = "0.1.0-SNAPSHOT"

kotlin {
    jvmToolchain(25)
}

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        intellijIdea("2026.2.3")
        // NordvestPluginTest opens files in a headless IDE.
        testFramework(TestFrameworkType.Platform)
    }
    // The Nordvest compiler, in process: see settings.gradle.kts. The IDE brings the Kotlin library.
    implementation("nv:compiler") {
        exclude(group = "org.jetbrains.kotlin")
        exclude(group = "org.jetbrains", module = "annotations")
    }
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

intellijPlatform {
    pluginConfiguration {
        name = "Nordvest Language"
        version = project.version.toString()
        description = """
            IntelliJ plugin for the Nordvest programming language.

            The plugin contains the Nordvest compiler and asks it directly: there is no
            language server to start.

            Features:
            - Syntax colouring by the compiler's own lexer, and by meaning: types,
              functions and contextual words such as requires and ensures
            - Mathematical symbol input: type \forall&lt;Space&gt; → ∀, or -&gt; → →
            - Alt+\ opens a searchable symbol picker
            - Errors with their quick fixes, hover, go to declaration, usages in the
              file, completion and formatting
            - Structure view, Go to Symbol and Go to Class
            - Run configurations: nv run / nv test with gutter ▶ icons
        """.trimIndent()
        ideaVersion {
            sinceBuild = "262"
            untilBuild = provider { null }
        }
    }
}
