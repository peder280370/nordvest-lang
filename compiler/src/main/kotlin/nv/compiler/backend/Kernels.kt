package nv.compiler.backend

import nv.compiler.nir.*
import nv.compiler.parser.BinaryOp
import java.io.File

/**
 * Writes the `gpu` expressions of a program: each body once, as text that is both Metal Shading
 * Language and C. With one set of definitions in front it is the source the graphics processor
 * compiles when the expression first runs, and with another it is the kernel's twin, a C function
 * that computes the same on the CPU, for a machine with no such processor and for NV_GPU=off.
 *
 * Inside a kernel `float` is 32 bits wide, which is what graphics processors compute with, and
 * `int` stays 64. A kernel cannot panic where it runs: what would have panicked leaves a code in
 * `nv_err` and carries on with a zero, and the runtime raises the panic afterwards (nv_gpu.c).
 *
 * The result is one C file ([Program.kernelUnit]) that travels with the module as the program's
 * other C does ([CCompanion]). What a kernel may contain is decided here, by what this can write:
 * numbers, bools and vectors, `if`, loops, the functions it calls, and reads of Buffers.
 */
class Kernels(private val program: Program, private val errors: MutableList<Diagnostic>) {
    /** Why a body cannot be a kernel, in words that follow "it". */
    private class No(val why: String, val whole: Boolean = false) : Exception(why)
    private fun no(why: String): Nothing = throw No(why)

    fun write() {
        val units = StringBuilder()
        for (k in program.kernels) {
            try { units.append(One(k).text()) }
            catch (e: No) { errors += Diagnostic("this gpu expression cannot run on a graphics processor: it ${e.why}", k.span, k.file) }
        }
        program.kernelUnit = C_PRELUDE + SHARED + units
    }

    private inner class One(val k: Kernel) {
        val id = k.symbol
        val caps = k.captures
        val capName = HashMap<Any, String>().also { m -> caps.forEachIndexed { i, c -> m[c] = "c$i" } }
        val fns = StringBuilder()
        /** The structs of the program that the kernel computes with, as it declares them. */
        val types = StringBuilder()
        val structNames = HashMap<ClassInfo, String>()
        /**
         * A second name for a struct: where the program binds one without copying it (the temporary of
         * `s.field = v`), the two are one object, and here, where a struct is a value, one variable.
         */
        val same = HashMap<Var, String>()
        /** The variable that such a second name stands for, and the parameters of the function being written. */
        val root = HashMap<Var, Var>()
        val given = HashSet<Var>()
        val fnNames = HashMap<FnInfo, String>()
        val writing = HashSet<FnInfo>()
        var fnCount = 0

        /** The statements being written, innermost last; an expression that needs a statement puts it here. */
        val out = ArrayDeque<StringBuilder>()
        var depth = 1
        /** The loops around the statement being written: label and the text of what runs before the next round. */
        val loops = ArrayDeque<Pair<String?, String>>()
        /** What a `return` of the function being written does after its value is in hand, and its zero. */
        var retTy: Ty = TUnit
        var exit: FnExit? = null
        var inBody = false
        var tmp = 0

        fun line(s: String) { out.last().append("    ".repeat(depth)).append(s).append('\n') }
        fun <T> into(sb: StringBuilder, block: () -> T): T { out.addLast(sb); try { return block() } finally { out.removeLast() } }
        fun fresh() = "t${tmp++}"

        fun tyOf(t: Ty): String = when (val h = t.zonk().head()) {
            TInt -> "nv_int"; TFloat -> "float"; TBool -> "bool"
            is TVec -> if (h.float && (h.lanes == 2 || h.lanes == 4)) "float${h.lanes}" else no("uses ${h.name}; a kernel has f64x2 and f64x4, which are 32 bits a lane there")
            is TClass -> struct(h)
            else -> no("uses a value of type ${t.zonk().show()}; a kernel computes with int, float, bool, f64x2, f64x4 and structs of those")
        }
        fun zero(t: Ty): String = when (val c = tyOf(t)) { "nv_int" -> "0"; "float" -> "0.0f"; "bool" -> "false"; "float2" -> "nv_f2s(0.0f)"; "float4" -> "nv_f4s(0.0f)"; else -> "${c}_zero()" }

        /**
         * A struct of the program as a struct of the kernel, passed and returned by value as the language has it:
         * its fields are f0, f1, … in the order of the declaration, each a number, a bool or another such struct.
         */
        fun struct(t: TClass): String {
            val ci = t.info
            structNames[ci]?.let { return it }
            if (!ci.isValueType) no("uses an object of type ${t.zonk().show()}; a kernel computes with numbers, and with structs of numbers")
            if (ci.typeParams.isNotEmpty()) no("uses the generic struct ${ci.name}")
            if (ci.fields.isEmpty()) no("uses the struct ${ci.name}, which has no fields")
            val name = "${id}_s${structNames.size}"
            structNames[ci] = name
            val fields = try { ci.fields.map { f -> tyOf(f.ty) } } catch (e: No) { throw No("uses the struct ${ci.name}, whose field ${e.why.removePrefix("uses ")}", whole = e.whole) }
            types.append("typedef struct $name {").append(fields.withIndex().joinToString("") { (i, f) -> " $f f$i;" }).append(" } $name;\n")
            types.append("static inline $name ${name}_zero(void) { $name r;")
                .append(ci.fields.withIndex().joinToString("") { (i, f) -> " r.f$i = ${zero(f.ty)};" }).append(" return r; }\n")
            return name
        }

        /** `obj.field`, for a struct: [e] is the load of one of its words. */
        fun field(e: XLoad): String {
            val t = e.obj.ty.zonk().head() as? TClass
            if (t == null || !t.info.isValueType) no("reads a field of an object or a part of a tuple; a kernel computes with numbers, and with structs of numbers")
            struct(t)
            return "${x(e.obj)}.f${e.index - 2}"
        }
        fun isVoid(t: Ty) = t.zonk().head().let { it == TUnit || it == TNever }
        fun elemOf(b: TBuffer) = when (b.kind) { "f32" -> "float"; "i32" -> "int"; else -> "float4" }

        /** A Buffer, which only a name can stand for: its pointer, and its length under the same name with `_n`. */
        fun buffer(x: X): String = when (val e = if (x is XLazy) x.force() else x) {
            is XLocal -> capName[e.v] ?: if (e.v.boxed) no("reads the Buffer '${e.v.name}' through a variable that a lambda shares") else "v${e.v.id}"
            is XGlobal -> capName[e.g] ?: no("reads the global '${e.g.shown}'")
            else -> no("reads a Buffer that is not a plain name; give it one with `let` in front of the gpu expression")
        }

        fun param(name: String, t: Ty): String = when (val h = t.zonk().head()) {
            is TBuffer -> "NV_IN(${elemOf(h)}) $name, nv_int ${name}_n"
            else -> "${tyOf(t)} $name"
        }
        fun passed(name: String, t: Ty) = if (t.zonk().head() is TBuffer) "$name, ${name}_n" else name
        fun capTy(c: Any): Ty = if (c is Var) c.ty else (c as Global).ty
        fun capShown(c: Any) = if (c is Var) c.name else (c as Global).shown
        /** Every function of a kernel takes what the expression captured, so that any of them can read a global. */
        val ambientParams by lazy {
            caps.joinToString("") { c ->
                val t = capTy(c).zonk().head()
                if (t !is TBuffer && t != TInt && t != TFloat && t != TBool) no("reads '${capShown(c)}', which is ${capTy(c).zonk().show()}; a kernel takes int, float, bool and Buffer values from outside")
                param(capName[c]!!, capTy(c)) + ", "
            }
        }
        val ambientArgs by lazy { caps.joinToString("") { c -> passed(capName[c]!!, capTy(c)) + ", " } }

        // ── expressions ───────────────────────────────────────────────────

        fun floatLit(v: Double): String = when {
            v.isNaN() -> "NAN"
            v == Double.POSITIVE_INFINITY -> "INFINITY"
            v == Double.NEGATIVE_INFINITY -> "(-INFINITY)"
            else -> v.toFloat().let { f -> if (f.isInfinite()) (if (f > 0) "INFINITY" else "(-INFINITY)") else "${f}f" }
        }

        fun x(e: X): String = when (e) {
            is XInt -> if (e.v == Long.MIN_VALUE) "((nv_int)(-9223372036854775807L - 1))" else "((nv_int)${e.v}L)"
            is XFloat -> floatLit(e.v)
            is XBool -> if (e.v) "true" else "false"
            XUnit -> ""
            is XLocal -> {
                if (e.v.ty.zonk().head() is TBuffer) no("uses the Buffer '${e.v.name}' as a value; a kernel reads its elements and its length")
                if (e.v.boxed && e.v !in capName) no("uses '${e.v.name}', a variable that a lambda shares")
                capName[e.v] ?: same[e.v] ?: "v${e.v.id}"
            }
            is XGlobal -> capName[e.g] ?: no("reads the global '${e.g.shown}'")
            is XLazy -> x(e.force())
            is XConv -> when (e.kind) {
                Conv.INT_TO_FLOAT -> if (e.x.ty.zonk().head() == TFloat) x(e.x) else "((float)${x(e.x)})"
                Conv.FLOAT_TO_INT -> if (e.x.ty.zonk().head() == TInt) x(e.x) else "((nv_int)${x(e.x)})"
                Conv.RETYPE -> if (tyOf(e.ty) == tyOf(e.x.ty)) x(e.x) else no("turns ${e.x.ty.zonk().show()} into ${e.ty.zonk().show()}")
                else -> {
                    val inner = e.x.let { if (it is XLazy) it.force() else it }
                    if (e.kind == Conv.FROM_WORD && inner is XLoad) return field(inner)
                    if (inner is XRt && inner.name.startsWith("nv_array")) no("reads an array; a kernel reads a Buffer, which `Buffer.from(xs)` in front of the gpu expression makes of one")
                    no("passes a value through a generic function or collection")
                }
            }
            is XNeg -> if (e.x.ty.zonk().head() == TInt) "NV_SUB(0, ${x(e.x)})" else "(-${x(e.x)})"
            is XNot -> "(!${x(e.x)})"
            is XBitNot -> "(~${x(e.x)})"
            is XBin -> bin(e)
            is XBlock -> { e.stmts.forEach { s(it) }; x(e.result) }
            is XIf -> choice(e)
            is XCall -> call(e)
            is XRt -> runtime(e)
            is XPrim -> prim(e)
            is XStr -> no("uses a string")
            is XNull, is XIsNull -> no("uses nil")
            is XClosure, is XFnRef, is XCallClosure -> no("uses a function as a value")
            is XCallDyn -> no("calls the method '${e.sel}', which is chosen while the program runs")
            is XLoad -> field(e)
            is XAsm -> no("contains @asm")
            else -> no("uses something a kernel has no form for")
        }

        fun bin(e: XBin): String {
            lifted[e]?.let { return it }
            val t = e.l.ty.zonk().head()
            val a = x(e.l); val b = x(e.r)
            fun plain(op: String) = "($a $op $b)"
            fun compare(): String? = when (e.op) {
                BinaryOp.EQ -> plain("=="); BinaryOp.NEQ -> plain("!="); BinaryOp.LT -> plain("<")
                BinaryOp.GT -> plain(">"); BinaryOp.LEQ -> plain("<="); BinaryOp.GEQ -> plain(">="); else -> null
            }
            return when (t) {
                is TVec -> when (e.op) { BinaryOp.PLUS -> plain("+"); BinaryOp.MINUS -> plain("-"); BinaryOp.STAR -> plain("*"); BinaryOp.SLASH -> plain("/"); else -> no("uses ${e.op} on a vector") }
                TFloat -> compare() ?: when (e.op) {
                    BinaryOp.PLUS -> plain("+"); BinaryOp.MINUS -> plain("-"); BinaryOp.STAR -> plain("*"); BinaryOp.SLASH -> plain("/")
                    BinaryOp.MOD -> "nv_frem($a, $b)"; BinaryOp.INT_DIV -> "nv_floor($a / $b)"; BinaryOp.POWER -> "nv_pow($a, $b)"
                    else -> no("uses ${e.op} on a float")
                }
                TBool -> when (e.op) {
                    BinaryOp.EQ -> plain("=="); BinaryOp.NEQ, BinaryOp.BIT_XOR -> plain("!=")
                    BinaryOp.AND, BinaryOp.BIT_AND -> plain("&&"); BinaryOp.OR, BinaryOp.BIT_OR -> plain("||")
                    else -> no("uses ${e.op} on a bool")
                }
                TInt -> compare() ?: when (e.op) {
                    BinaryOp.PLUS -> "NV_ADD($a, $b)"; BinaryOp.MINUS -> "NV_SUB($a, $b)"; BinaryOp.STAR -> "NV_MUL($a, $b)"
                    BinaryOp.INT_DIV, BinaryOp.SLASH -> "nv_idiv($a, $b, nv_err)"; BinaryOp.MOD -> "nv_imod($a, $b, nv_err)"
                    BinaryOp.POWER -> "nv_ipow($a, $b, nv_err)"
                    BinaryOp.BIT_AND -> plain("&"); BinaryOp.BIT_OR -> plain("|"); BinaryOp.BIT_XOR -> plain("^")
                    BinaryOp.LSHIFT -> "((nv_int)((nv_uint)$a << $b))"; BinaryOp.RSHIFT -> plain(">>")
                    else -> no("uses ${e.op} on an int")
                }
                else -> no("uses ${e.op} on ${e.l.ty.zonk().show()}; a kernel computes with int, float, bool and vectors")
            }
        }

        /** `if c then a else b`: `c ? a : b` where neither side needs a statement, and an `if` that fills a variable otherwise. */
        fun choice(e: XIf): String {
            val c = x(e.c)
            val sa = StringBuilder(); val sb = StringBuilder()
            depth++
            val a = into(sa) { x(e.a) }; val b = into(sb) { x(e.b) }
            depth--
            val void = isVoid(e.ty)
            if (sa.isEmpty() && sb.isEmpty() && !void && a.isNotEmpty() && b.isNotEmpty()) return "($c ? $a : $b)"
            val t = if (void) "" else fresh().also { line("${tyOf(e.ty)} $it = ${zero(e.ty)};") }
            line("if ($c) {")
            out.last().append(sa); if (!void && a.isNotEmpty()) { depth++; line("$t = $a;"); depth-- }
            line("} else {")
            out.last().append(sb); if (!void && b.isNotEmpty()) { depth++; line("$t = $b;"); depth-- }
            line("}")
            return t
        }

        fun call(e: XCall): String {
            val f = e.fn
            if (e.slot != null) no("takes apart the nil that '${f.name}' may give")
            f.cSymbol?.let { sym ->
                val m = MATHS[sym] ?: no("calls '${f.name}', which is C (@extern)")
                return "$m(${e.args.joinToString(", ") { x(it) }})"
            }
            val args = e.args.map { a -> if (a.ty.zonk().head() is TBuffer) buffer(a).let { "$it, ${it}_n" } else x(a) }
            return "${function(f)}(${args.joinToString("") { "$it, " }}${ambientArgs}nv_err)"
        }

        /** The kernel's copy of a function of the program, written the first time it is called. */
        fun function(f: FnInfo): String {
            fnNames[f]?.let { return it }
            val fn = f.body ?: no("calls '${f.name}', which has no body to write for the graphics processor")
            if (!writing.add(f)) throw No("calls '${f.name}', which calls itself; a graphics processor has no stack for that", whole = true)
            if (f.typeParams.isNotEmpty() || f.owner?.typeParams?.isNotEmpty() == true) no("calls '${f.name}', which is generic")
            if (fn.coroutine || f.isSequence) no("calls '${f.name}', which yields a sequence")
            if (fn.env != null) no("calls a lambda")
            for (p in fn.params) if (p.boxed) no("calls '${f.name}', whose parameter '${p.name}' a lambda shares")
            val name = "${id}_f${fnCount++}"
            val saved = Triple(retTy, exit, inBody); val savedDepth = depth; val savedLoops = ArrayList(loops)
            retTy = f.ret; exit = fn.exit; inBody = false; depth = 1; loops.clear()
            val givenBefore = HashSet(given); given.clear(); given.addAll(fn.params)
            val body = StringBuilder()
            try {
                val params = fn.params.filter { !isVoid(it.ty) }.joinToString("") { param("v${it.id}", it.ty) + ", " }
                into(body) {
                    fn.body.forEach { s(it) }
                    if (!isVoid(f.ret)) line("return ${zero(f.ret)};")
                }
                fns.append("static ${if (isVoid(f.ret)) "void" else tyOf(f.ret)} $name($params${ambientParams}NV_ERR nv_err) {\n").append(body).append("}\n")
            } catch (e: No) {
                throw if (e.whole) e else No("calls '${f.name}', which ${e.why}")
            } finally { retTy = saved.first; exit = saved.second; inBody = saved.third; depth = savedDepth; loops.clear(); loops.addAll(savedLoops); writing.remove(f); given.clear(); given.addAll(givenBefore) }
            fnNames[f] = name
            return name
        }

        fun runtime(e: XRt): String {
            fun arg(i: Int) = x(e.args[i])
            MATHS[e.name]?.let { m -> return "$m(${e.args.joinToString(", ") { x(it) }})" }
            return when (e.name) {
                // A struct is a value here: a new one is its fields at zero, and a copy is the value again.
                "nv_new" -> (e.ty.zonk().head() as? TClass)?.takeIf { it.info.isValueType }?.let { zero(it) } ?: no("makes an object; a kernel computes with numbers, and with structs of numbers")
                "nv_clone" -> x(e.args[0])
                "nv_buffer_get_f" -> direct[e] ?: buffer(e.args[0]).let { b -> "nv_get_f($b, ${b}_n, ${arg(1)}, nv_err)" }
                "nv_buffer_get_i" -> direct[e]?.let { "((nv_int)$it)" } ?: buffer(e.args[0]).let { b -> "nv_get_i($b, ${b}_n, ${arg(1)}, nv_err)" }
                "nv_buffer_len" -> buffer(e.args[0]) + "_n"
                "nv_check_index" -> { line("nv_check(${arg(0)}, ${arg(1)}, nv_err);"); "" }
                else -> {
                    // A panic, an assertion or a contract that failed: the kernel says so and gives up on this element.
                    if (e.noreturn || e.name == "nv_panic" || e.name == "nv_panic_c") { fail(); return "" }
                    no(Runtime.notInKernel(e.name))
                }
            }
        }

        fun fail() {
            line("*nv_err |= 8;")
            line(if (isVoid(retTy)) "return;" else "return ${zero(retTy)};")
        }

        fun prim(e: XPrim): String {
            fun arg(i: Int) = x(e.args[i])
            fun vec(i: Int) = (e.args[i].ty.zonk().head() as TVec).also { tyOf(it) }
            return when (e.op) {
                "int.wadd" -> "NV_ADD(${arg(0)}, ${arg(1)})"
                "int.wsub" -> "NV_SUB(${arg(0)}, ${arg(1)})"
                "int.wmul" -> "NV_MUL(${arg(0)}, ${arg(1)})"
                "vec.make" -> { tyOf(e.ty); "nv_f${e.args.size}(${e.args.joinToString(", ") { x(it) }})" }
                "vec.splat" -> { tyOf(e.ty); "nv_f${(e.ty.zonk().head() as TVec).lanes}s(${arg(0)})" }
                "vec.get" -> { val v = vec(0); val t = fresh(); line("float${v.lanes} $t = ${arg(0)};"); "$t[${arg(1)} & ${v.lanes - 1}]" }
                "vec.reduce" -> "nv_f${vec(0).lanes}_${e.extra}(${arg(0)})"
                "buf.get4" -> direct[e] ?: buffer(e.args[0]).let { b -> "nv_get_f4($b, ${b}_n, ${arg(1)}, nv_err)" }
                "buf.set4" -> no("changes a Buffer; a kernel only reads them, and what it computes is its element")
                else -> no(if (e.op.startsWith("ptr.")) "reads or writes through a pointer" else "uses ${e.op.substringAfter('.')}, which a kernel has no form for")
            }
        }

        // ── statements ────────────────────────────────────────────────────

        fun block(stmts: List<S>) { depth++; stmts.forEach { s(it) }; depth-- }

        private fun assigned(stmts: List<S>, v: Var): Boolean = stmts.any {
            when (it) {
                is SAssign -> it.v === v
                is SIf -> assigned(it.then, v) || assigned(it.els, v)
                is SWhile -> assigned(it.body, v) || assigned(it.step, v)
                is SBlock -> assigned(it.body, v)
                else -> false
            }
        }

        /** The divisions that are computed once before the loop they stand in, each with the name of what holds its value. */
        private val lifted = java.util.IdentityHashMap<XBin, String>()

        /**
         * The `÷` and `%` of whole numbers in the body of a counted loop that every turn computes and that come to
         * the same in every turn: their operands are numbers and variables the loop leaves alone. Such a division
         * is a call that may note an error, so the compiler of the device does not move it out of the loop itself,
         * and on a graphics processor a division of 64 bits in an inner loop costs several times the rest of it.
         * Only what a turn reaches whatever its values are is taken (nothing under an `if`, after `∧` or `∨`, or
         * behind a statement that may leave), so a loop that runs at all notes the same errors as before, and one
         * that runs no turn computes none of them.
         */
        private fun steadyDivisions(st: SWhile, c: Var): List<XBin> {
            val made = HashSet<Var>()
            scan(st.body + st.step) { if (it is SLet) made += it.v }
            fun steady(e: X): Boolean = when (e) {
                is XInt -> true
                is XLocal -> e.v !== c && e.v !in made && !e.v.boxed && e.v.ty.zonk().head() == TInt && !assigned(st.body, e.v) && !assigned(st.step, e.v)
                is XBin -> e.ty.zonk().head() == TInt && e.l.ty.zonk().head() == TInt &&
                    e.op in setOf(BinaryOp.PLUS, BinaryOp.MINUS, BinaryOp.STAR, BinaryOp.INT_DIV, BinaryOp.MOD) && steady(e.l) && steady(e.r)
                else -> false
            }
            val found = ArrayList<XBin>()
            fun seek(e: X) {
                when (e) {
                    is XLazy -> seek(e.force())
                    is XBin -> when {
                        e.op in setOf(BinaryOp.AND, BinaryOp.OR, BinaryOp.BIT_AND, BinaryOp.BIT_OR) -> seek(e.l)
                        (e.op == BinaryOp.INT_DIV || e.op == BinaryOp.MOD) && steady(e) -> found += e
                        else -> { seek(e.l); seek(e.r) }
                    }
                    is XNeg -> seek(e.x)
                    is XNot -> seek(e.x)
                    is XConv -> seek(e.x)
                    is XCall -> e.args.forEach { seek(it) }
                    is XRt -> e.args.forEach { seek(it) }
                    else -> {}
                }
            }
            for (s in st.body) when (s) {
                is SLine -> {}
                is SLet -> s.init?.let { seek(it) }
                is SAssign -> seek(s.x)
                is SExpr -> seek(s.x)
                else -> break
            }
            return found
        }

        /** The reads of a Buffer that the loop being written makes without a check, each with what is written for it. */
        private val direct = java.util.IdentityHashMap<X, String>()

        /**
         * The reads of Buffers in the body of a counted loop whose index is `a + c·b`, with c the counter and a and b
         * made by `+ - *` of numbers and variables that the loop leaves alone: `x[i * d + k]` in a sum over k. Where
         * the first and the last such index are inside the Buffer, every one between them is, whichever of them a
         * turn comes to read: so one test in front of the loop stands for the check of every read, and the indices
         * are counted in 32 bits. An index in the inner loop of a sum is otherwise two operations of 64 bits, a
         * comparison and a choice for every element read, which on a graphics processor cost more than the sum.
         */
        private fun evenReads(st: SWhile, c: Var): List<Read> {
            val made = HashSet<Var>()
            scan(st.body + st.step) { if (it is SLet) made += it.v }
            fun untouched(v: Var) = !v.boxed && !assigned(st.body, v) && !assigned(st.step, v)
            val known = HashMap<Var, Along>()
            fun add(p: String, q: String) = "NV_ADD($p, $q)"
            fun along(e: X): Along? = when (e) {
                is XLazy -> along(e.force())
                is XInt -> Along(x(e), null)
                is XLocal -> when {
                    e.v === c -> Along("((nv_int)0L)", "((nv_int)1L)")
                    e.v in known -> known[e.v]
                    e.v !in made && e.v.ty.zonk().head() == TInt && untouched(e.v) -> Along(x(e), null)
                    else -> null
                }
                is XBin -> {
                    val held = lifted[e]
                    val l = if (held == null && e.ty.zonk().head() == TInt && e.l.ty.zonk().head() == TInt) along(e.l) else null
                    val r = if (l != null) along(e.r) else null
                    when {
                        held != null -> Along(held, null)
                        l == null || r == null -> null
                        e.op == BinaryOp.PLUS -> Along(add(l.a, r.a), if (l.b == null) r.b else if (r.b == null) l.b else add(l.b, r.b))
                        e.op == BinaryOp.MINUS -> Along("NV_SUB(${l.a}, ${r.a})", if (r.b == null) l.b else "NV_SUB(${l.b ?: "((nv_int)0L)"}, ${r.b})")
                        e.op == BinaryOp.STAR && r.b == null -> Along("NV_MUL(${l.a}, ${r.a})", l.b?.let { "NV_MUL($it, ${r.a})" })
                        e.op == BinaryOp.STAR && l.b == null -> Along("NV_MUL(${l.a}, ${r.a})", r.b?.let { "NV_MUL(${l.a}, $it)" })
                        else -> null
                    }
                }
                else -> null
            }
            // A `let` of the body that is such a value too, as the copy of the counter that a sum makes.
            for (s in st.body) if (s is SLet && s.v.ty.zonk().head() == TInt && untouched(s.v)) s.init?.let { along(it) }?.let { known[s.v] = it }
            val found = ArrayList<Read>()
            scan(st.body) { e ->
                val read = (e is XRt && (e.name == "nv_buffer_get_f" || e.name == "nv_buffer_get_i")) || (e is XPrim && e.op == "buf.get4")
                if (!read) return@scan
                val args = if (e is XRt) e.args else (e as XPrim).args
                val from = args[0].let { if (it is XLazy) it.force() else it }
                val name = when (from) {
                    is XLocal -> capName[from.v] ?: if (from.v.boxed || from.v in made || !untouched(from.v)) null else "v${from.v.id}"
                    is XGlobal -> capName[from.g]
                    else -> null
                }
                val index = along(args[1])
                if (name != null && index != null) found += Read(e as X, name, index)
            }
            return found
        }

        /**
         * A loop that counts a variable up by one to a bound that stays put, which is what a `for` over an interval
         * and a `∑` are, is written with a counter of 32 bits: it runs at twice the speed on a graphics processor.
         * True when [st] was such a loop and has been written.
         */
        private fun counted(st: SWhile): Boolean {
            val cond = st.cond as? XBin ?: return false
            if (cond.op != BinaryOp.LT && cond.op != BinaryOp.LEQ) return false
            val c = (cond.l as? XLocal)?.v ?: return false
            val bound = cond.r
            val h = (bound as? XLocal)?.v
            if (h == null && bound !is XInt) return false
            val step = st.step.singleOrNull() as? SAssign ?: return false
            val by = step.x as? XBin ?: return false
            if (step.v !== c || by.op != BinaryOp.PLUS || (by.l as? XLocal)?.v !== c || (by.r as? XInt)?.v != 1L) return false
            if (c.ty.zonk().head() != TInt || c.boxed || c in capName || assigned(st.body, c)) return false
            if (h != null && (h === c || h.boxed || assigned(st.body, h))) return false
            val lo = fresh(); val n = fresh(); val k = fresh()
            line("{")
            depth++
            line("nv_int $lo = v${c.id};")
            line("unsigned int $n = nv_trip($lo, ${x(bound)}, ${if (cond.op == BinaryOp.LEQ) 1 else 0}, nv_err), $k = 0;")
            val steady = steadyDivisions(st, c)
            for (e in steady) {
                val name = fresh()
                line("nv_int $name = 0;")
                line("if ($n > 0) $name = ${bin(e)};")
                lifted[e] = name
            }
            fun turns() {
                line("for (; $k < $n; $k++) {")
                depth++
                line("v${c.id} = $lo + (nv_int)$k;")
                loops.addLast(st.label to "")
                st.body.forEach { s(it) }
                loops.removeLast()
                depth--
                line("}")
            }
            // Only the innermost loop is written twice, so a kernel is at most twice as long.
            var inner = true
            scan(st.body) { if (it is SWhile) inner = false }
            val reads = if (inner) evenReads(st, c) else emptyList()
            if (reads.isEmpty()) turns()
            else {
                val ok = fresh()
                val at = reads.map { fresh() to fresh() }
                line("bool $ok = $n > 0;")
                for ((i, r) in reads.withIndex()) {
                    val (first, by) = at[i]
                    line("int $first = 0, $by = 0;")
                    line("if ($ok) $ok = nv_even(${r.index.a}, ${r.index.b ?: "((nv_int)0L)"}, $lo, $n, ${r.buffer}_n, &$first, &$by);")
                }
                line("if ($ok) {")
                depth++
                for ((i, r) in reads.withIndex()) direct[r.node] = "${r.buffer}[NV_AT(${at[i].first} + (int)$k * ${at[i].second})]"
                try { turns() } finally { reads.forEach { direct.remove(it.node) } }
                depth--
                line("} else {")
                depth++
                turns()
                depth--
                line("}")
            }
            steady.forEach { lifted.remove(it) }
            line("if ($k == $n) v${c.id} = NV_ADD($lo, (nv_int)$n);")
            depth--
            line("}")
            return true
        }

        fun s(st: S) {
            when (st) {
                is SLine, SUnreachable -> {}
                is SLet -> {
                    if (st.v.boxed) no("declares '${st.v.name}', which a lambda shares")
                    if (isVoid(st.v.ty)) { st.init?.let { x(it) }; return }
                    val from = st.init.let { if (it is XLazy) it.force() else it }
                    if (from is XLocal && from.v !in capName && st.v.ty.isStruct()) { tyOf(st.v.ty); same[st.v] = x(from); root[st.v] = root[from.v] ?: from.v; return }
                    val init = st.init?.let { x(it) }
                    line("${tyOf(st.v.ty)} v${st.v.id} = ${if (init.isNullOrEmpty()) zero(st.v.ty) else init};")
                }
                is SAssign -> {
                    if (st.v in capName) no("assigns '${st.v.name}', a variable outside the gpu expression; what a kernel computes is its element")
                    if (st.v.boxed) no("assigns '${st.v.name}', which a lambda shares")
                    val v = x(st.x)
                    if (v.isNotEmpty()) line("${same[st.v] ?: "v${st.v.id}"} = $v;")
                }
                is SExpr -> { val v = x(st.x); if (v.isNotEmpty()) line("(void)($v);") }
                is SIf -> {
                    line("if (${x(st.c)}) {"); block(st.then)
                    if (st.els.isNotEmpty()) { line("} else {"); block(st.els) }
                    line("}")
                }
                is SBlock -> { line("{"); block(st.body); line("}") }
                is SWhile -> if (!counted(st)) {
                    line("for (;;) {")
                    depth++
                    st.cond?.let { c -> line("if (!${x(c)}) break;") }
                    val step = StringBuilder()
                    into(step) { st.step.forEach { s(it) } }
                    loops.addLast(st.label to step.toString())
                    st.body.forEach { s(it) }
                    loops.removeLast()
                    out.last().append(step)
                    depth--
                    line("}")
                }
                is SBreak, is SContinue -> {
                    val want = if (st is SBreak) st.label else (st as SContinue).label
                    val target = if (want == null) loops.lastOrNull { it.first?.startsWith("$") != true } else loops.lastOrNull { it.first == want }
                    if (target == null || target !== loops.last()) no("leaves or continues a loop from inside another loop")
                    if (st is SBreak) line("break;")
                    else { out.last().append(target.second); line("continue;") }
                }
                is SReturn -> {
                    if (inBody) no("returns from the function around it")
                    val post = exit
                    val v = st.x?.let { x(it) } ?: ""
                    if (post != null) {
                        exit = null
                        try {
                            post.value?.let { pv -> line("${tyOf(pv.ty)} v${pv.id} = ${v.ifEmpty { zero(pv.ty) }};") }
                            post.checks.forEach { s(it) }
                            line(if (post.value != null) "return v${post.value.id};" else "return;")
                        } finally { exit = post }
                    } else line(if (v.isEmpty() || isVoid(retTy)) (if (isVoid(retTy)) "return;" else "return ${zero(retTy)};") else "return $v;")
                }
                is SDefer -> no("uses defer")
                is SAssignGlobal -> no("assigns the global '${st.g.shown}'")
                is SStore -> {
                    val obj = st.obj.let { if (it is XLazy) it.force() else it }
                    val t = obj.ty.zonk().head() as? TClass
                    if (obj !is XLocal || t == null || !t.info.isValueType) no("changes a field of an object")
                    // Outside a kernel the caller would see the change, since a struct is passed as it is and copied where it is kept.
                    if ((root[obj.v] ?: obj.v) in given) no("changes a field of '${obj.v.name}', a struct it was given; a kernel passes a struct as a value, so copy it first (`var c = ${obj.v.name}`) and give the copy back")
                    struct(t)
                    val v = st.x.let { if (it is XLazy) it.force() else it }.let { if (it is XConv && it.kind == Conv.TO_WORD) it.x else it }
                    line("${x(obj)}.f${st.index - 2} = ${x(v)};")
                }
                is SBindCell -> no("shares a variable with a lambda")
                is SCBlock -> no("contains an @c block")
            }
        }
        // ── the kernel ────────────────────────────────────────────────────

        fun text(): String {
            val out0 = when (k.out) { "f32" -> "float"; "i32" -> "int"; "f32x4" -> "float4"; else -> "nv_int" }
            val term = k.body.ty
            val body = StringBuilder()
            retTy = term; inBody = true
            into(body) { val v = x(k.body); line("return ${v.ifEmpty { zero(term) }};") }
            val idx = k.indices.joinToString("") { "nv_int v${it.id}, " }
            val elem = "static ${tyOf(term)} ${id}_elem($idx${ambientParams}NV_ERR nv_err) {\n$body}\n"
            val two = k.indices.size == 2
            fun elemCall(i: String, j: String) = "${id}_elem($i, ${if (two) "$j, " else ""}${ambientArgs}nv_err)"
            fun store(at: String, v: String) = "nv_out[$at] = ${if (k.out == "i32") "nv_fit($v, nv_err)" else v};"
            /** One group of a reduction: its terms combined into `acc`. */
            fun group(i0: String, n: String, one: String) = buildString {
                val acc = if (k.out == "f32") "float" else "nv_int"
                val init = when (k.op) { Kernel.SUM -> "0"; Kernel.PRODUCT -> "1"; Kernel.ALL -> "1"; else -> "0" }
                append("        nv_int nv_lo = nv_g * NV_GROUP, nv_hi = nv_lo + NV_GROUP < $n ? nv_lo + NV_GROUP : $n, nv_one = $one;\n")
                append("        $acc nv_acc = $init;\n")
                // Metal's compiler fails on a sum of whole numbers that it can work out without the loop, since the
                // closed form wants more than 64 bits (docs/status.md, known limits). So the index passes through a value it cannot
                // know: the second range, which a reduction does not have and the runtime sets to 1.
                append("        for (int nv_k = 0; nv_k < (int)(nv_hi - nv_lo); nv_k++) {\n")
                val t = elemCall("(($i0 + nv_lo + (nv_int)nv_k) ^ (nv_one - 1))", "")
                append("            " + when (k.op) {
                    Kernel.SUM -> if (k.out == "f32") "nv_acc += $t;" else "nv_acc = NV_ADD(nv_acc, $t);"
                    Kernel.PRODUCT -> if (k.out == "f32") "nv_acc *= $t;" else "nv_acc = NV_MUL(nv_acc, $t);"
                    Kernel.ALL -> "if (!$t) { nv_acc = 0; break; }"
                    else -> "if ($t) { nv_acc = 1; break; }"
                } + "\n")
                append("        }\n        nv_out[nv_g] = nv_acc;\n")
            }

            // The source for the graphics processor: the values it takes arrive in one block, a word each.
            val metal = StringBuilder(METAL_PRELUDE).append(SHARED).append(types).append(fns).append(elem)
            metal.append("struct NvU { nv_int i0, j0, ni, nj;")
            caps.forEachIndexed { i, c -> metal.append(when (capTy(c).zonk().head()) { TFloat -> " float c$i; int c${i}_;"; is TBuffer -> " nv_int c${i}_n;"; else -> " nv_int c$i;" }) }
            metal.append(" };\n")
            // In each function a captured value is a variable of its own name, so the names are set up here from the block.
            metal.append("kernel void nv_kernel(device $out0 *nv_out [[buffer(0)]], device int *nv_bad [[buffer(1)]], constant NvU &nv_u [[buffer(2)]]")
            var slot = 3
            caps.forEachIndexed { i, c -> (capTy(c).zonk().head() as? TBuffer)?.let { b -> metal.append(", device const ${elemOf(b)} *c$i [[buffer(${slot++})]]") } }
            metal.append(", uint2 nv_at [[thread_position_in_grid]]) {\n")
            // What goes wrong is noted in a variable of the thread, which costs nothing, and stored once at the end.
            metal.append("    int nv_flag = 0; thread int *nv_err = &nv_flag;\n")
            caps.forEachIndexed { i, c -> metal.append(when (capTy(c).zonk().head()) {
                TFloat -> "    float c$i = nv_u.c$i;\n"; TBool -> "    bool c$i = nv_u.c$i != 0;\n"; is TBuffer -> "    nv_int c${i}_n = nv_u.c${i}_n;\n"; else -> "    nv_int c$i = nv_u.c$i;\n" }) }
            if (k.op == Kernel.MAP) {
                if (two) metal.append("    nv_int nv_r = (nv_int)nv_at.y, nv_q = (nv_int)nv_at.x;\n    ${store("nv_r * nv_u.nj + nv_q", elemCall("nv_u.i0 + nv_r", "nv_u.j0 + nv_q"))}\n")
                else metal.append("    nv_int nv_r = (nv_int)nv_at.x;\n    ${store("nv_r", elemCall("nv_u.i0 + nv_r", ""))}\n")
            } else metal.append("    nv_int nv_g = (nv_int)nv_at.x;\n    {\n").append(group("nv_u.i0", "nv_u.ni", "nv_u.nj")).append("    }\n")
            metal.append("    if (nv_flag) nv_bad[0] = nv_flag;\n}\n")

            // The twin: the same functions, and a loop over the rows or groups it is asked for.
            val c = StringBuilder("\n/* ${File(k.file).name}:${k.span?.start?.line ?: 0} */\n").append(types).append(fns).append(elem)
            c.append("static void ${id}_twin(int64_t nv_i0, int64_t nv_j0, int64_t nv_ni, int64_t nv_nj, int64_t nv_from, int64_t nv_to, void *nv_out_, const int64_t *nv_a, int32_t *nv_bad) {\n")
            c.append("    int32_t nv_flag = 0, *nv_err = &nv_flag;\n")
            c.append("    $out0 *nv_out = nv_out_; (void)nv_j0; (void)nv_ni; (void)nv_nj; (void)nv_a;\n")
            caps.forEachIndexed { i, cap -> c.append(when (val t = capTy(cap).zonk().head()) {
                TFloat -> "    float c$i = (float)nv_word_f(nv_a[$i]);\n"
                TBool -> "    bool c$i = nv_a[$i] != 0;\n"
                is TBuffer -> "    const ${elemOf(t)} *c$i = nv_buffer_data((void *)(intptr_t)nv_a[$i]); nv_int c${i}_n = nv_buffer_len((void *)(intptr_t)nv_a[$i]);\n"
                else -> "    nv_int c$i = nv_a[$i];\n" }) }
            if (k.op == Kernel.MAP) {
                c.append("    for (nv_int nv_r = nv_from; nv_r < nv_to; nv_r++)")
                if (two) c.append(" for (nv_int nv_q = 0; nv_q < nv_nj; nv_q++) ${store("nv_r * nv_nj + nv_q", elemCall("nv_i0 + nv_r", "nv_j0 + nv_q"))}\n")
                else c.append(" ${store("nv_r", elemCall("nv_i0 + nv_r", ""))}\n")
            } else c.append("    for (nv_int nv_g = nv_from; nv_g < nv_to; nv_g++) {\n").append(group("nv_i0", "nv_ni", "nv_nj")).append("    }\n")
            c.append("    if (nv_flag) *nv_bad = nv_flag;\n}\n")
            c.append("static const char ${id}_source[] =\n")
            metal.lines().forEach { l -> if (l.isNotEmpty()) c.append("    \"").append(l.replace("\\", "\\\\").replace("\"", "\\\"")).append("\\n\"\n") }
            c.append("    ;\n")
            val kinds = caps.joinToString("") { cap -> when (capTy(cap).zonk().head()) { TFloat -> "f"; TBool -> "b"; is TBuffer -> "B"; else -> "i" } }
            val where = "${File(k.file).name}:${k.span?.start?.line ?: 0}".replace("\\", "/").replace("\"", "'")
            val outCode = when (k.out) { "f32" -> 0; "i32" -> 1; "f32x4" -> 2; else -> 3 }
            c.append("NV_ONE NvKernel ${id} = { \"$where\", ${id}_source, ${id}_twin, NV_BACKEND, ${k.indices.size}, $outCode, ${k.op}, \"$kinds\", 0 };\n")
            return c.toString()
        }
    }

    companion object {
        /** The functions of C's maths library a kernel may call, under the names the definitions in front give them. */
        private val MATHS = listOf(
            "sqrt", "sin", "cos", "tan", "asin", "acos", "atan", "sinh", "cosh", "tanh", "exp", "log", "log2", "log10",
            "floor", "ceil", "round", "trunc", "cbrt", "fabs", "pow", "atan2", "fmod",
        ).associateWith { "nv_$it" }

        /** What the body of a kernel reads from outside it, in the order of first use: variables of the function around it, and globals. */
        fun capturesOf(k: Kernel): List<Any> {
            val found = LinkedHashSet<Any>()
            val declared = HashSet<Var>(k.indices)
            val seen = HashSet<FnInfo>()
            fun visit(stmts: List<S>, own: Boolean) {
                scan(stmts) { n ->
                    when (n) {
                        is SLet -> declared += n.v
                        is XLocal -> if (own && n.v !in declared) found += n.v
                        is XGlobal -> found += n.g
                        is XCall -> n.fn.body?.let { fn -> if (seen.add(n.fn)) visit(fn.body + (fn.exit?.checks ?: emptyList()), false) }
                        else -> {}
                    }
                }
            }
            visit(listOf(SExpr(k.body)), true)
            return found.toList()
        }

        /** In front of the twins: C's names for what the shared text uses. */
        private val C_PRELUDE = """/* The kernels of this program's gpu expressions: written by nv, compiled for the CPU here, and
 * each with its source for the graphics processor as a string. */
#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include <math.h>
typedef int64_t nv_int;
typedef uint64_t nv_uint;
typedef float float2 __attribute__((ext_vector_type(2)));
typedef float float4 __attribute__((ext_vector_type(4)));
#define NV_IN(T) const T *
#define NV_ERR int32_t *
#define NV_OUT(T) T *
#define NV_AT(i) (i)
#define nv_f2(a, b) ((float2){ (a), (b) })
#define nv_f2s(a) ((float2){ (a), (a) })
#define nv_f4(a, b, c, d) ((float4){ (a), (b), (c), (d) })
#define nv_f4s(a) ((float4){ (a), (a), (a), (a) })
#define nv_sqrt sqrtf
#define nv_sin sinf
#define nv_cos cosf
#define nv_tan tanf
#define nv_asin asinf
#define nv_acos acosf
#define nv_atan atanf
#define nv_atan2 atan2f
#define nv_sinh sinhf
#define nv_cosh coshf
#define nv_tanh tanhf
#define nv_exp expf
#define nv_log logf
#define nv_log2 log2f
#define nv_log10 log10f
#define nv_floor floorf
#define nv_ceil ceilf
#define nv_round roundf
#define nv_trunc truncf
#define nv_cbrt cbrtf
#define nv_fabs fabsf
#define nv_pow powf
#define nv_fmod fmodf
void *nv_buffer_data(void *b);
int64_t nv_buffer_len(void *b);
static inline double nv_word_f(int64_t w) { union { double d; int64_t w; } u; u.w = w; return u.d; }
typedef struct NvKernel NvKernel;
typedef void (*NvTwin)(int64_t, int64_t, int64_t, int64_t, int64_t, int64_t, void *, const int64_t *, int32_t *);
typedef int (*NvBackend)(NvKernel *, int64_t, int64_t, int64_t, int64_t, void *, int64_t, int64_t, const int64_t *, int32_t *);
struct NvKernel { const char *where; const char *source; NvTwin twin; NvBackend backend; int64_t dims, out, op; const char *args; void *state; };
/* A file that is compiled into two modules of a build brings its kernels to both: the linker keeps one. */
#if defined(_WIN32)
#define NV_ONE __declspec(selectany)
#else
#define NV_ONE __attribute__((weak))
#endif
#if defined(__APPLE__)
int nv_metal_run(NvKernel *, int64_t, int64_t, int64_t, int64_t, void *, int64_t, int64_t, const int64_t *, int32_t *);
#define NV_BACKEND nv_metal_run
#else
#define NV_BACKEND 0
#endif
"""

        /** In front of the source for the graphics processor: Metal's names for the same. */
        private val METAL_PRELUDE = """#include <metal_stdlib>
using namespace metal;
typedef long nv_int;
typedef ulong nv_uint;
#define NV_IN(T) device const T *
#define NV_ERR thread int *
#define NV_OUT(T) thread T *
#pragma clang fp contract(off)
#define NV_AT(i) ((unsigned int)(i))
#define nv_f2(a, b) float2((a), (b))
#define nv_f2s(a) float2((a))
#define nv_f4(a, b, c, d) float4((a), (b), (c), (d))
#define nv_f4s(a) float4((a))
#define nv_sqrt sqrt
#define nv_sin sin
#define nv_cos cos
#define nv_tan tan
#define nv_asin asin
#define nv_acos acos
#define nv_atan atan
#define nv_atan2 atan2
#define nv_sinh sinh
#define nv_cosh cosh
#define nv_exp exp
#define nv_log log
#define nv_log2 log2
#define nv_log10 log10
#define nv_floor floor
#define nv_ceil ceil
#define nv_round round
#define nv_trunc trunc
#define nv_fabs fabs
#define nv_pow pow
#define nv_fmod fmod
static inline float nv_cbrt(float x) { return x < 0.0f ? -pow(-x, 1.0f / 3.0f) : pow(x, 1.0f / 3.0f); }
/* Metal's tanh is 0 at 44 and no number from 45: it divides two powers that no longer fit. Beyond 10 the
 * answer in 32 bits is 1 or -1 exactly, which is what the C library gives. */
static inline float nv_tanh(float x) { return fabs(x) > 10.0f ? (x < 0.0f ? -1.0f : 1.0f) : tanh(x); }
"""

        /** What both read: arithmetic on `int` as the language defines it, and the reads that can go wrong. */
        private val SHARED = """#define NV_GROUP 1024
#define NV_ADD(a, b) ((nv_int)((nv_uint)(a) + (nv_uint)(b)))
#define NV_SUB(a, b) ((nv_int)((nv_uint)(a) - (nv_uint)(b)))
#define NV_MUL(a, b) ((nv_int)((nv_uint)(a) * (nv_uint)(b)))
/* Two numbers that are not negative and fit 32 bits, which is what an index and a width are, are divided
 * in 32 bits: a graphics processor has no division of 64 bits and makes one of many steps. */
#define NV_SMALL(a, b) ((nv_uint)((a) | (b)) < 0x80000000u && (b) != 0)
static inline nv_int nv_idiv(nv_int a, nv_int b, NV_ERR e) {
    if (NV_SMALL(a, b)) return (nv_int)((unsigned int)a / (unsigned int)b);
    if (b == 0) { *e |= 2; return 0; }
    if (b == -1) return NV_SUB(0, a);
    nv_int q = a / b;
    if ((a % b != 0) && ((a < 0) != (b < 0))) q--;
    return q;
}
static inline nv_int nv_imod(nv_int a, nv_int b, NV_ERR e) {
    if (NV_SMALL(a, b)) return (nv_int)((unsigned int)a % (unsigned int)b);
    if (b == 0) { *e |= 2; return 0; }
    if (b == -1) return 0;
    nv_int r = a % b;
    return (r != 0 && ((r < 0) != (b < 0))) ? r + b : r;
}
static inline float nv_frem(float a, float b) {
    float r = nv_fmod(a, b);
    return ((r != 0 && ((r < 0) != (b < 0))) ? r + b : r) + 0.0f;
}
static inline nv_int nv_ipow(nv_int b, nv_int x, NV_ERR e) {
    if (x < 0) { *e |= 16; return 0; }
    nv_int r = 1;
    while (x) { if (x & 1) r = NV_MUL(r, b); b = NV_MUL(b, b); x >>= 1; }
    return r;
}
static inline int nv_fit(nv_int v, NV_ERR e) { if (v != (nv_int)(int)v) { *e |= 4; return 0; } return (int)v; }
static inline void nv_check(nv_int i, nv_int n, NV_ERR e) { *e |= (int)((nv_uint)i >= (nv_uint)n); }
/* A read without a branch: a wrong index is noted and reads element 0, which every Buffer has room for. */
static inline float nv_get_f(NV_IN(float) p, nv_int n, nv_int i, NV_ERR e) { bool bad = (nv_uint)i >= (nv_uint)n; *e |= (int)bad; return p[bad ? 0 : NV_AT(i)]; }
static inline nv_int nv_get_i(NV_IN(int) p, nv_int n, nv_int i, NV_ERR e) { bool bad = (nv_uint)i >= (nv_uint)n; *e |= (int)bad; return (nv_int)p[bad ? 0 : NV_AT(i)]; }
static inline float4 nv_get_f4(NV_IN(float4) p, nv_int n, nv_int i, NV_ERR e) { bool bad = (nv_uint)i >= (nv_uint)n; *e |= (int)bad; return p[bad ? 0 : NV_AT(i)]; }
/* The indices a + (lo + k)·b for k in [0, n[, n at least 1: true where the first and the last are inside a
 * Buffer of `len` elements and all of it is counted in 32 bits, and then `first` and `by` are the index at
 * k = 0 and what a turn adds to it. Nothing overflows on the way: with the first index and n below 2^31 and
 * the step inside 32 bits, the last index is computed exactly. */
static inline bool nv_even(nv_int a, nv_int b, nv_int lo, unsigned int n, nv_int len, NV_OUT(int) first, NV_OUT(int) by) {
    nv_int f = NV_ADD(a, NV_MUL(lo, b));
    if (len > 0x7fffffff || (nv_uint)f >= (nv_uint)len || b > 0x7fffffff || b < -0x7fffffff) return false;
    nv_int l = f + (nv_int)(n - 1) * b;
    if ((nv_uint)l >= (nv_uint)len) return false;
    *first = (int)f; *by = (int)b;
    return true;
}
/* How often a counted loop runs. A graphics processor counts in 32 bits far faster than in 64. */
static inline unsigned int nv_trip(nv_int lo, nv_int hi, nv_int closed, NV_ERR e) {
    if (hi < lo || (hi == lo && !closed)) return 0;
    nv_uint d = (nv_uint)hi - (nv_uint)lo + (nv_uint)closed;
    if (d == 0 || d > 0x7fffffffu) { *e |= 32; return 0; }
    return (unsigned int)d;
}
static inline float nv_f2_add(float2 v) { return v[0] + v[1]; }
static inline float nv_f2_mul(float2 v) { return v[0] * v[1]; }
static inline float nv_f2_min(float2 v) { return v[0] < v[1] ? v[0] : v[1]; }
static inline float nv_f2_max(float2 v) { return v[0] > v[1] ? v[0] : v[1]; }
static inline float nv_f4_add(float4 v) { return (v[0] + v[1]) + (v[2] + v[3]); }
static inline float nv_f4_mul(float4 v) { return (v[0] * v[1]) * (v[2] * v[3]); }
static inline float nv_f4_min(float4 v) { float a = v[0] < v[1] ? v[0] : v[1], b = v[2] < v[3] ? v[2] : v[3]; return a < b ? a : b; }
static inline float nv_f4_max(float4 v) { float a = v[0] > v[1] ? v[0] : v[1], b = v[2] > v[3] ? v[2] : v[3]; return a > b ? a : b; }
"""
    }
}

/** `a + c·b` for the counter c of a loop, as C of 64 bits; `b` is nil where the counter has no part in it. */
private class Along(val a: String, val b: String?)

/** A read of a Buffer whose index goes evenly with the counter of the loop it stands in. */
private class Read(val node: X, val buffer: String, val index: Along)
