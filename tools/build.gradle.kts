plugins {
    application
}

dependencies {
    implementation(project(":compiler"))
}

application {
    mainClass.set("nv.tools.MainKt")
}

// Build a fat JAR so the `nv` shell wrapper can invoke it standalone.
tasks.register<Jar>("fatJar") {
    archiveBaseName.set("nv")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes["Main-Class"] = "nv.tools.MainKt"
    }
    from(configurations.runtimeClasspath.get().map { if (it.isDirectory) it else zipTree(it) })
    with(tasks.jar.get())
    dependsOn(configurations.runtimeClasspath)
}

// A release: nv.jar with the launchers beside it, in a folder named after the version. The tar keeps
// the launcher executable and is the one for macOS and Linux; the zip is for Windows.
val release = rootProject.file("compiler/src/main/resources/nv/version.txt").readText().trim()
val releaseFiles = copySpec {
    into("nv-$release") {
        from(tasks.named("fatJar"))
        from(rootProject.file("nv")) { filePermissions { unix("rwxr-xr-x") } }
        from(rootProject.file("nv.cmd"))
    }
}
tasks.register<Tar>("releaseTar") {
    archiveBaseName.set("nv")
    archiveVersion.set(release)
    compression = Compression.GZIP
    archiveExtension.set("tar.gz")
    with(releaseFiles)
}
tasks.register<Zip>("releaseZip") {
    archiveBaseName.set("nv")
    archiveVersion.set(release)
    with(releaseFiles)
}
tasks.register("release") {
    dependsOn("releaseTar", "releaseZip")
}

// The files of the Visual Studio Code extension that are written from the compiler's tables
// (nv.compiler.editor.VsCode): the grammar and the language configuration. VsCodeFilesTest fails when they are stale.
tasks.register<JavaExec>("vscodeFiles") {
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("nv.tools.VsCodeFilesKt")
    args(rootProject.file("ide/nv-vscode").path)
}

// The pictures of code in README.md: an SVG beside each .nv file of docs/readme (nv.tools.CodePictures), since
// GitHub has no grammar for the language. CodePicturesTest fails when one is stale. The characters are drawn
// as shapes from two fonts, which are looked for where macOS and IntelliJ IDEA keep them.
tasks.register<JavaExec>("readmePictures") {
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("nv.tools.CodePicturesKt")
    systemProperty("java.awt.headless", "true")
    args(
        rootProject.file("docs/readme").path,
        providers.gradleProperty("codeFont").getOrElse("/Applications/IntelliJ IDEA.app/Contents/jbr/Contents/Home/lib/fonts/JetBrainsMono-Regular.ttf"),
        providers.gradleProperty("mathsFont").getOrElse("/System/Library/Fonts/Supplemental/STIXTwoMath.otf"),
    )
}
