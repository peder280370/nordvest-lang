plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    idea
}

// Folders IntelliJ should not index. The first holds the Visual Studio Code that the extension's
// tests download, whose own package.json makes the IDE ask for "npm install".
idea {
    module {
        excludeDirs.addAll(files(
            "ide/nv-vscode/.vscode-test",
            "ide/nv-vscode/dist",
            "ide/nv-vscode/server",
        ))
    }
}

subprojects {
    apply(plugin = "org.jetbrains.kotlin.jvm")

    repositories {
        mavenCentral()
    }

    configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
        jvmToolchain(25)
    }

    dependencies {
        "implementation"(rootProject.libs.kotlin.stdlib)
        "testImplementation"(rootProject.libs.junit.jupiter)
        "testRuntimeOnly"(rootProject.libs.junit.jupiter.engine)
        // Gradle 9 no longer supplies the launcher itself; its version comes from JUnit's own platform.
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }

    tasks.withType<Test> {
        useJUnitPlatform()
    }
}
