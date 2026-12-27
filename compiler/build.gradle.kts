// Nordvest compiler. The standard library sources (stdlib/std/*.nv) and the C runtime
// (src/main/resources/nv/runtime) are packaged as resources.
sourceSets {
    main {
        resources.srcDir("../stdlib")
    }
}

// `nv example` prints the conformance programs, found through the rows of docs/status.md that name them.
// A resource directory cannot be listed at run time, so the names are written beside the programs.
tasks.processResources {
    val programs = fileTree("../tests/conformance") { include("*.nv") }
    inputs.files(programs)
    from("../tests/conformance") { into("nv/examples"); include("*.nv", "*.expected") }
    from("../docs/status.md") { into("nv") }
    doLast {
        File(destinationDir, "nv/examples/index.txt").writeText(programs.files.map { it.nameWithoutExtension }.sorted().joinToString("\n") + "\n")
    }
}
