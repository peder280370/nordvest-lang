package nv.tests

import nv.compiler.lexer.Lexer
import nv.compiler.parser.AstPrinter
import nv.compiler.parser.ParseResult
import nv.compiler.parser.Parser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The S-expression form of the syntax tree, for whole files. A change to `AstPrinter` changes the text expected here. */
class AstPrinterTest {

    private fun printed(src: String): String {
        val file = when (val r = Parser(Lexer(src).tokenize(), "<test>").parse()) {
            is ParseResult.Success   -> r.file
            is ParseResult.Recovered -> r.file
            is ParseResult.Failure   -> throw AssertionError("Parse failed: ${r.errors.first().message}")
        }
        return AstPrinter.print(file).trim()
    }

    @Test fun `functions with parameters, a return type and visibility`() {
        assertEquals("""
(SourceFile
  (FunctionDecl name="square" vis=FILE_PRIVATE
    (Param name="x" type=(NamedType "float"))
    returnType=(NamedType "float")
    body=[(Return (STAR (Ident "x") (Ident "x")))])
  (FunctionDecl name="add" vis=FILE_PRIVATE
    (Param name="a" type=(NamedType "int"))
    (Param name="b" type=(NamedType "int"))
    returnType=(NamedType "int")
    body=[(Return (PLUS (Ident "a") (Ident "b")))])
  (FunctionDecl name="greet" vis=PUBLIC
    (Param name="name" type=(NamedType "str"))
    returnType=(NamedType "str")
    body=[(Return (StrLit parts=[text("Hello, "), interp((Ident "name")), text("!")]))]))
        """.trimIndent(), printed("""
fn square(x: float) → float
    → x * x

fn add(a: int, b: int) → int
    → a + b

pub fn greet(name: str) → str
    → "Hello, {name}!"
        """.trimIndent()))
    }

    @Test fun `contract clauses, and requires as an ordinary name`() {
        assertEquals("""
(SourceFile
  (FunctionDecl name="isqrt" vis=FILE_PRIVATE
    (Param name="n" type=(NamedType "int"))
    returnType=(NamedType "int")
    requires=(GEQ (Ident "n") (IntLit "0"))
    ensures=(LEQ (POWER (Ident "result") (IntLit "2")) (Ident "n"))
    body=[(VarStmt r init=(IntLit "0")), (While cond=(LEQ (POWER (Paren (PLUS (Ident "r") (IntLit "1"))) (IntLit "2")) (Ident "n")) body=[(Assign ASSIGN (Ident "r") (PLUS (Ident "r") (IntLit "1")))]), (Return (Ident "r"))])
  (FunctionDecl name="names" vis=FILE_PRIVATE
    body=[(VarStmt requires init=(IntLit "1")), (Assign ASSIGN (Ident "requires") (IntLit "2"))]))
        """.trimIndent(), printed("""
fn isqrt(n: int) → int
    requires n ≥ 0
    ensures result^2 ≤ n
    var r = 0
    while (r + 1)^2 ≤ n
        r = r + 1
    → r

fn names()
    var requires = 1
    requires = 2
        """.trimIndent()))
    }
}
