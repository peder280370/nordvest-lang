package nv.compiler.backend

import nv.compiler.nir.Program
import java.io.File

/**
 * The C a program brings with it: the headers it names with `@include` and a function for each
 * `@c` or `@cpp` block. It travels at the top of the LLVM module as comment lines, so that one
 * `.ll` file is still the whole compiled program; [Toolchain.link] takes it out and compiles it.
 */
object CCompanion {
    private const val DIR = "; nv-c-dir: "
    private const val LIB = "; nv-link-lib: "
    private const val BEGIN = "; nv-c-begin "
    private const val END = "; nv-c-end"
    private const val LINE = "; |"

    private const val PRELUDE = """#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include <string.h>
#include <stdlib.h>
#include <stdio.h>
#include <math.h>
#ifdef __cplusplus
#include <algorithm>
#include <string>
#include <vector>
#include <iostream>
extern "C" {
#endif
const char *nv_str_cstr(void *s);
int64_t nv_array_len(void *a);
void *nv_array_raw(void *a);
#ifdef __cplusplus
}
#endif
"""

    /** The comment lines to put at the top of the module; empty for a program with no C. */
    fun header(p: Program): String {
        val sb = StringBuilder()
        p.linkLibs.forEach { sb.append(LIB).append(it).append('\n') }
        fun unit(lang: String, functions: List<String>, withIncludes: Boolean) {
            if (functions.isEmpty() && !(withIncludes && p.cIncludes.isNotEmpty())) return
            sb.append(BEGIN).append(lang).append('\n')
            val text = PRELUDE + p.cIncludes.joinToString("") { it + "\n" } + functions.joinToString("\n")
            text.trimEnd().lines().forEach { sb.append(LINE).append(it).append('\n') }
            sb.append(END).append('\n')
        }
        // Headers are compiled once: with the C blocks, or alone when there are only C++ blocks or none.
        unit("c", p.cFunctions, withIncludes = p.cppFunctions.isEmpty() || p.cFunctions.isNotEmpty())
        unit("c++", p.cppFunctions, withIncludes = p.cFunctions.isEmpty())
        // The kernels of `gpu` expressions are a file of their own, which Kernels wrote whole.
        p.kernelUnit?.let { text ->
            sb.append(BEGIN).append("kernel").append('\n')
            text.trimEnd().lines().forEach { sb.append(LINE).append(it).append('\n') }
            sb.append(END).append('\n')
        }
        if (sb.isNotEmpty()) p.cDir?.let { sb.insert(0, DIR + it + "\n") }
        return sb.toString()
    }

    class Parts(val dir: String?, val libs: List<String>, val c: String?, val cpp: String?, val kernels: String? = null)

    /** Reads back what [header] wrote into the module at [irFile]. */
    fun read(irFile: File): Parts {
        var dir: String? = null
        val libs = mutableListOf<String>()
        var c: String? = null; var cpp: String? = null; var kernels: String? = null
        var lang: String? = null
        val cur = StringBuilder()
        irFile.bufferedReader().use { r ->
            for (line in r.lineSequence()) {
                when {
                    lang != null && line.startsWith(LINE) -> cur.append(line.substring(LINE.length)).append('\n')
                    lang != null && line == END -> { when (lang) { "c" -> c = cur.toString(); "kernel" -> kernels = cur.toString(); else -> cpp = cur.toString() }; lang = null; cur.setLength(0) }
                    line.startsWith(BEGIN) -> lang = line.substring(BEGIN.length)
                    line.startsWith(DIR) -> dir = line.substring(DIR.length)
                    line.startsWith(LIB) -> libs += line.substring(LIB.length)
                    // The header ends where the module proper begins.
                    !line.startsWith(";") -> break
                }
            }
        }
        return Parts(dir, libs, c, cpp, kernels)
    }
}
