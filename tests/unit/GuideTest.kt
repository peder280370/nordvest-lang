package nv.tests

import nv.compiler.Compiler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** `nv guide` shows only what runs: each program in it is compiled, run, and compared with the output printed under it. */
class GuideTest : NvCompilerTestBase() {

    private val programs = Regex("```nv\n(.*?)```\n\n```output\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(Compiler.guide).map { it.groupValues[1] to it.groupValues[2] }.toList()

    @Test fun `every program has its output beside it`() {
        assertTrue(programs.size >= 10, "found ${programs.size} programs")
        assertEquals(Regex("```nv\n").findAll(Compiler.guide).count(), programs.size, "a program without an output block")
    }

    @Test fun `every program compiles`() {
        for ((src, _) in programs) compileOk(src)
    }

    @Test fun `every program prints what the guide says`() {
        for ((src, output) in programs) assertEquals(output.trimEnd(), runProgramOrSkip(compileOk(src)).trimEnd(), src)
    }
}
