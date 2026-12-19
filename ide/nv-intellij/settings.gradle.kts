rootProject.name = "nv-intellij"

// The compiler is a library of this plugin: the lexer, the parser, the analysis and the formatter
// are the ones `nv` runs. It is built from the repository this directory lies in.
includeBuild("../..") {
    dependencySubstitution {
        substitute(module("nv:compiler")).using(project(":compiler"))
    }
}
