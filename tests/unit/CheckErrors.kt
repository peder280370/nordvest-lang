package nv.tests

import nv.compiler.CompileError
import nv.compiler.CompileResult
import nv.compiler.Compiler

/** The errors the compiler reports for [src], without linking it. Empty when it compiles. */
fun checkErrors(src: String): List<CompileError> = when (val r = Compiler.compile(src, "<test>")) {
    is CompileResult.Failure -> r.errors
    else -> emptyList()
}
