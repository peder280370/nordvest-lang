package nv.tools

import nv.compiler.editor.VsCode
import java.io.File

/** Writes the generated files of the Visual Studio Code extension into the directory given. */
fun main(args: Array<String>) {
    val dir = File(args.firstOrNull() ?: error("usage: VsCodeFiles <directory of the extension>"))
    for ((path, text) in VsCode.files) {
        val file = File(dir, path)
        file.parentFile.mkdirs()
        if (!file.exists() || file.readText() != text) { file.writeText(text); println("wrote $file") }
    }
}
