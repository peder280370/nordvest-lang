package nv.compiler.nir

import nv.compiler.lexer.SourceSpan

/**
 * NIR: the typed, desugared program the elaborator hands to the back end.
 *
 * Everything language-level is gone by this point: pattern matching is tests
 * and jumps, for loops are while loops, methods are functions taking self,
 * lambdas are lifted functions plus a closure object, and values that cross a
 * generic boundary are converted to and from words explicitly ([XConv]).
 */
class Var(val name: String, var ty: Ty, val mutable: Boolean = true) {
    /** Captured by a closure: lives in a heap cell shared with the closure. */
    var boxed = false
    /** Where it was declared, for editor tooling. */
    var span: SourceSpan? = null
    var file: String? = null
    val id = next++
    companion object { private var next = 0 }
    override fun toString() = "$name#$id"
}

/** A top-level `let` or `var`: [name] is its symbol, with the module it is in; [shown] is the name as written. */
class Global(val name: String, var ty: Ty, val shown: String = name) {
    val llvmName get() = "nv.g.$name"
    /** Defined in another module of the build. */
    var external = false
    /** Not to be seen outside the module: a global that a compiled package does not export. */
    var hidden = false
}

sealed class X { abstract val ty: Ty }

class XInt(val v: Long, override val ty: Ty = TInt) : X()
class XFloat(val v: Double) : X() { override val ty get() = TFloat }
class XBool(val v: Boolean) : X() { override val ty get() = TBool }
class XStr(val v: String) : X() { override val ty get() = TStr }
class XNull(override val ty: Ty) : X()
object XUnit : X() { override val ty get() = TUnit }
class XLocal(val v: Var) : X() { override val ty get() = v.ty }
/** The address of a local variable, for a runtime function that writes its result there. */
class XAddr(val v: Var) : X() { override val ty get() = TRaw }
class XGlobal(val g: Global) : X() { override val ty get() = g.ty }
/** Direct call. Arguments already have the callee's declared representations. */
class XCall(val fn: FnInfo, val args: List<X>, override val ty: Ty) : X() {
    /** Where the value goes when the call is to the function's `$into` form; the call is then a bool: was there one. */
    var slot: X? = null
}
/** Call of a C runtime function. Argument and result LLVM types come from the node types. */
class XRt(val name: String, val args: List<X>, override val ty: Ty, val noreturn: Boolean = false) : X()
/** Call through a closure object; arguments and result are words. */
class XCallClosure(val f: X, val args: List<X>) : X() { override val ty get() = TWord }
/** Dynamic dispatch by selector; arguments and result are words. */
class XCallDyn(val recv: X, val sel: String, val args: List<X>) : X() { override val ty get() = TWord }
/** Load the word at [index] (in 8-byte words from the object start). */
class XLoad(val obj: X, val index: Int) : X() { override val ty get() = TWord }
enum class Conv { TO_WORD, FROM_WORD, INT_TO_FLOAT, FLOAT_TO_INT, RETYPE }
class XConv(val kind: Conv, val x: X, override val ty: Ty) : X()
/** Arithmetic, comparison or bitwise operation on primitives or strings; resolved by operand type at emission. */
class XBin(val op: nv.compiler.parser.BinaryOp, val l: X, val r: X, override val ty: Ty, val span: SourceSpan?) : X()
class XNeg(val x: X) : X() { override val ty get() = x.ty }
class XNot(val x: X) : X() { override val ty get() = TBool }
class XBitNot(val x: X) : X() { override val ty get() = TInt }
class XIf(val c: X, val a: X, val b: X, override val ty: Ty) : X()
class XBlock(val stmts: List<S>, val result: X) : X() { override val ty get() = result.ty }
class XIsNull(val x: X) : X() { override val ty get() = TBool }
/** Closure over a lifted function; [captures] are the variables shared with it. */
class XClosure(val fn: FnInfo, val captures: List<Var>, override val ty: Ty) : X()
/** Closure object for a named function (uses its word thunk, no captures). */
class XFnRef(val fn: FnInfo, override val ty: Ty) : X()
class XTypeInfo(val cls: ClassInfo) : X() { override val ty get() = TRaw }
class XEnumDesc(val e: EnumInfo) : X() { override val ty get() = TRaw }
/** Address of a runtime global such as nv_desc_int. */
class XSym(val name: String) : X() { override val ty get() = TRaw }
class XSel(val name: String) : X() { override val ty get() = TRaw }
/** Static array of descriptor pointers (for tuples). */
class XDescArray(val items: List<X>) : X() { override val ty get() = TRaw }
/** Inline assembly with operands: see the emitter. */
class XAsm(val template: String, val inputs: List<Pair<String, X>>, val output: String?, val clobbers: List<String>, override val ty: Ty) : X()

/**
 * An operation below the object model, emitted inline: pointer loads, stores and offsets, and SIMD
 * vector construction, memory access and reductions. [op] names it; see the emitter's `emitPrim`.
 */
class XPrim(val op: String, val args: List<X>, override val ty: Ty, val extra: String = "") : X()

/** A node whose shape depends on types that inference had not settled when it was built. Forced at emission. */
class XLazy(override val ty: Ty, private val build: () -> X) : X() {
    private var cached: X? = null
    fun force(): X = cached ?: build().also { cached = it }
}

/**
 * A `gpu` expression: [body] is computed once for each index and never emitted as LLVM, since
 * [nv.compiler.backend.Kernels] writes it as source for the graphics processor and as C for the
 * CPU. [captures] are the variables and globals of the program that the body and the functions it
 * calls read, in the order the run-time call passes their values; known once the body is settled.
 */
class Kernel(val symbol: String, val op: Int, val indices: List<Var>, val body: X, val file: String, val span: SourceSpan?) {
    val captures: List<Any> by lazy { nv.compiler.backend.Kernels.capturesOf(this) }
    /** What it fills: "f32", "i32", "f32x4", or "i64" for the partial results of a reduction over whole numbers. */
    var out = ""
    companion object { const val MAP = 0; const val SUM = 1; const val PRODUCT = 2; const val ALL = 3; const val ANY = 4 }
}

sealed class S
class SLet(val v: Var, val init: X?) : S()
/** Bind [v], which must be boxed, to an existing cell (closure capture). */
class SBindCell(val v: Var, val cell: X) : S()
class SAssign(val v: Var, val x: X) : S()
class SAssignGlobal(val g: Global, val x: X) : S()
class SStore(val obj: X, val index: Int, val x: X) : S()
class SExpr(val x: X) : S()
class SIf(val c: X, val then: List<S>, val els: List<S>) : S()
/** Loop. [step] runs after the body and on `continue`. */
class SWhile(val cond: X?, val body: List<S>, val label: String?, val step: List<S> = emptyList()) : S()
class SBreak(val label: String?) : S()
class SContinue(val label: String?) : S()
class SReturn(val x: X?) : S()
class SDefer(val body: List<S>) : S()
class SBlock(val body: List<S>) : S()
/** The statements that follow come from this source line. Only present when debug information is on. */
class SLine(val line: Int) : S()
/** Calls the C function generated for an `@c` block, passing the address of each of [vars]. */
class SCBlock(val symbol: String, val vars: List<Var>) : S()
object SUnreachable : S()

/**
 * What a function with `ensures` clauses does on every return: the value goes into [value]
 * (absent when the function returns nothing), then [checks] run, then it returns.
 */
class FnExit(val value: Var?, val checks: List<S>)

class Fn(val info: FnInfo, val params: List<Var>, var body: List<S>) {
    var exit: FnExit? = null
    /** Source file and line of the declaration, for debug information. */
    var file: String? = null
    var line = 0
    /** For a lambda, which has no declaration of its own: the file and line it is written at, for the record of calls. */
    var writtenIn: String? = null
    var writtenAt = 0
    /** Closure environment parameter for lifted lambdas. */
    var env: Var? = null
    /** The body of a generator function: emitted as a coroutine that stops at each `yield`. */
    var coroutine = false
    /** The name the record of calls gives it, where that is not the function's own: a generator's body is its function. */
    var shownAs: String? = null
}

class Program {
    val fns = mutableListOf<Fn>()
    val classes = mutableListOf<ClassInfo>()
    val enums = mutableListOf<EnumInfo>()
    val globals = mutableListOf<Global>()
    @Suppress("unused") val externs = mutableListOf<FnInfo>()
    var globalInit: List<S> = emptyList()
    var main: FnInfo? = null
    /**
     * For the module of one package, compiled without the program that uses it (PLAN.txt M13): the
     * name of the function that sets its globals up, which that program's `main` calls. Such a module has no `main`.
     */
    var packageInit: String? = null
    /** The package's name as part of a C symbol, for such a module. */
    var packageTag: String? = null
    /** The set-up functions of the compiled packages the program links, each after those it depends on. */
    var inits: List<String> = emptyList()
    /** The build has more than one module, so what they share must have one definition: globals are visible to the linker. */
    var modules = false
    /** The code files of those packages, which the link takes with this module. */
    var linked: List<String> = emptyList()
    val tests = mutableListOf<FnInfo>()
    var testMode = false
    var targetArch = ""
    /** Emit DWARF line tables. */
    var debugInfo = false
    /**
     * Keep a record of the calls in progress and the line each has reached, so that a panic can
     * say where it happened. Off in a release build.
     */
    var trace = true
    /** Built with `--checked`: `+`, `-`, `*`, `^` and negation on `int` panic when the result does not fit. */
    var checked = false
    /** The C the program carries: headers named by `@include`, and one function per `@c` or `@cpp` block. */
    val cIncludes = LinkedHashSet<String>()
    val cFunctions = mutableListOf<String>()
    val cppFunctions = mutableListOf<String>()
    /** The `gpu` expressions, in the order they were met. */
    val kernels = mutableListOf<Kernel>()
    /** The C file that holds them, each with its source for the graphics processor: written by [nv.compiler.backend.Kernels]. */
    var kernelUnit: String? = null
    /** Directory `@include` paths are relative to. */
    var cDir: String? = null
    /** Libraries named by `@extern(lib: ...)`. */
    val linkLibs = LinkedHashSet<String>()
}
