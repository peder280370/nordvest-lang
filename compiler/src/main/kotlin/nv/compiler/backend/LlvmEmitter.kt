package nv.compiler.backend

import nv.compiler.nir.*
import nv.compiler.parser.BinaryOp

/**
 * Translates NIR to textual LLVM IR (opaque pointers).
 *
 * This is a mechanical translation: every node already carries its type, and
 * each type has exactly one LLVM representation ([Ty.repr]). The emitter makes
 * no decisions about the language.
 */
class LlvmEmitter(private val program: Program, private val targetTriple: String? = null) {

    private val out = StringBuilder()
    private val globals = StringBuilder()
    private val declares = LinkedHashMap<String, String>()
    private val strings = LinkedHashMap<String, String>()
    private val cstrings = LinkedHashMap<String, String>()
    private val descArrays = mutableListOf<String>()
    private val fnByInfo = HashMap<FnInfo, Fn>()
    private val thunksNeeded = LinkedHashSet<FnInfo>()
    private val thunksDone = HashSet<FnInfo>()
    private var uid = 0

    // per-function state
    private lateinit var body: StringBuilder
    private lateinit var allocas: StringBuilder
    private var tmp = 0
    private var lbl = 0
    private var terminated = false
    private val slots = HashMap<Var, String>()
    private var retRepr = "void"
    private class Loop(val label: String?, val contLabel: String, val endLabel: String, val depth: Int)
    private val loops = ArrayDeque<Loop>()
    private val deferScopes = ArrayDeque<MutableList<List<S>>>()

    private val defined = HashSet<String>()

    fun emit(): String {
        program.fns.forEach { fnByInfo[it.info] = it; defined += it.info.llvmName }
        if (program.debugInfo) debugPrelude(
            program.fns.firstOrNull { it.info === program.main }?.file ?: program.fns.firstNotNullOfOrNull { it.file } ?: "program.nv")
        program.fns.forEach { emitFn(it); if (it.info.into && !it.coroutine) emitFn(it, into = true) }
        emitGlobalInit()
        if (program.packageInit == null) emitMain()
        program.enums.forEach { if (it.external) globals.appendLine("@${q(it.llvmName)} = external constant { i64, ptr, i64 }") else emitEnumDesc(it) }
        program.classes.forEach { if (it.external) globals.appendLine("@${q(it.llvmName)} = external constant { ptr, ptr, i64, i64, ptr, ptr, ptr, i64, ptr }") else emitTypeInfo(it) }
        // Method tables, closures and function references have asked for word-ABI entry points by now.
        while (true) {
            val next = thunksNeeded.firstOrNull { it !in thunksDone } ?: break
            emitThunk(next)
        }
        for (g in program.globals) {
            val r = g.ty.repr()
            if (r == "void") continue
            // In a build of several modules a global is one that the others may name.
            if (g.external) globals.appendLine("@${q(g.llvmName)} = external global $r")
            else globals.appendLine("@${q(g.llvmName)} = ${if (program.modules && !g.hidden) "" else "internal "}global $r ${zero(r)}${debugGlobal(g)}")
        }
        if (program.debugInfo) metadata[DI_UNIT] = compileUnit()
        val sb = StringBuilder()
        sb.appendLine("; Nordvest module")
        for (m in program.linked) sb.appendLine("${Toolchain.LINKED}$m")
        sb.append(CCompanion.header(program))
        if (targetTriple != null) sb.appendLine("target triple = \"$targetTriple\"")
        sb.appendLine()
        for (n in RUNTIME_GLOBALS) sb.appendLine("@$n = external global i8")
        // The descriptors of the program's kernels are in the C that travels with the module (Kernels).
        for (k in program.kernels) sb.appendLine("@${k.symbol} = external global i8")
        if (program.trace) sb.appendLine("@nv_trace_top = external thread_local global ptr")
        sb.appendLine()
        sb.append(globals).appendLine()
        declares.values.forEach { sb.appendLine(it) }
        sb.appendLine().append(out)
        if (program.debugInfo && metadata.isNotEmpty()) sb.appendLine("!llvm.dbg.cu = !{!$DI_UNIT}").appendLine("!llvm.module.flags = !{!1, !2}")
        metadata.forEachIndexed { i, m -> sb.appendLine("!$i = $m") }
        return sb.toString()
    }

    // ── names and constants ───────────────────────────────────────────────

    private fun q(name: String) = if (name.all { it.isLetterOrDigit() || it == '_' || it == '.' || it == '$' }) name else "\"${name.replace("\\", "\\5C").replace("\"", "\\22")}\""
    private fun zero(r: String) = when { r == "ptr" -> "null"; r == "double" -> "0.0"; r == "i1" -> "false"; r.startsWith("<") -> "zeroinitializer"; else -> "0" }
    private fun t() = "%t${tmp++}"
    private fun label(base: String) = "$base.${lbl++}"

    private fun bytes(s: String): Pair<String, Int> {
        val b = s.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder()
        for (x in b) {
            val c = x.toInt() and 0xFF
            if (c in 0x20..0x7E && c != '"'.code && c != '\\'.code) sb.append(c.toChar())
            else sb.append('\\').append("%02X".format(c))
        }
        return sb.toString() to b.size
    }

    private fun strConst(s: String): String = strings.getOrPut(s) {
        val name = "@.s.${strings.size}"
        val (enc, n) = bytes(s)
        globals.appendLine("$name = private constant { i64, ptr, i64, [${n + 1} x i8] } { i64 -1, ptr @nv_type_str, i64 $n, [${n + 1} x i8] c\"$enc\\00\" }")
        name
    }

    private fun cstr(s: String): String = cstrings.getOrPut(s) {
        val name = "@.c.${cstrings.size}"
        val (enc, n) = bytes(s)
        globals.appendLine("$name = private unnamed_addr constant [${n + 1} x i8] c\"$enc\\00\"")
        name
    }

    private fun declare(name: String, ret: String, args: List<String>, attrs: String = "") {
        if (name in declares) return
        if (name in defined) return
        declares[name] = "declare ${rz(ret)} @${q(name)}(${args.joinToString(", ") { pz(it) }})$attrs"
    }

    private fun staticDesc(ty: Ty): String = when (val h = ty.zonk().head()) {
        TInt, TWord, is TParam, is TMeta -> "@nv_desc_int"
        TFloat -> "@nv_desc_float"
        TBool -> "@nv_desc_bool"
        TChar -> "@nv_desc_char"
        TUnit, TNever -> "@nv_desc_unit"
        is TEnum -> "@${q(h.info.llvmName)}"
        is TClass -> if (h.info.isValueType) "@nv_desc_struct" else "@nv_desc_ref"
        is TNullable -> "@nv_desc_opt"
        else -> "@nv_desc_ref"
    }

    private fun pz(r: String) = if (r == "i1") "i1 zeroext" else r
    private fun rz(r: String) = if (r == "i1") "zeroext i1" else r

    // ── instruction helpers ───────────────────────────────────────────────

    private fun ins(s: String) { if (!terminated) body.append("  ").append(s).appendLine(dbg) }
    private fun startBlock(l: String) { body.append(l).appendLine(":"); terminated = false }
    private fun br(l: String) { if (!terminated) { body.append("  br label %$l").appendLine(dbg); terminated = true } }
    private fun condBr(c: String, a: String, b: String) { if (!terminated) { body.append("  br i1 $c, label %$a, label %$b").appendLine(dbg); terminated = true } }

    // ── debug information ─────────────────────────────────────────────────
    // Each function gets a DISubprogram, each instruction the line of the statement it came from, and
    // each named variable a description of where it lives and what it is ([DebugTypes]). Functions
    // without a source position (closures, generated code) get none of this.

    private val metadata = mutableListOf<String>()
    private val diFiles = HashMap<String, Int>()
    private val diLines = HashMap<Pair<Int, Int>, Int>()
    /** Metadata id of the function being emitted, or -1. */
    private var diScope = -1
    /** Suffix for instructions: `, !dbg !N`, or empty. */
    private var dbg = ""

    private fun md(text: String): Int { metadata += text; return metadata.size - 1 }
    private val diTypes = DebugTypes(::md) { id, text -> metadata[id] = text }
    private val diGlobals = mutableListOf<Int>()
    private var diMainFile = -1

    /** A variable the programmer wrote, as opposed to one the elaborator made up. */
    private fun named(name: String) = name != "_" && !name.startsWith("$")

    /**
     * Tells the debugger that [v] lives in [slot]. A captured variable lives in a heap cell the slot
     * points to, past the cell's header. [arg] is its position among the parameters, from 1, or 0.
     */
    private fun debugVar(v: Var, slot: String, arg: Int) {
        if (diScope < 0) return
        // The descriptor of a type parameter is kept visible: with it the debugger can show a value of that type.
        val descriptor = v.name.startsWith("\$d.")
        if (!named(v.name) && !descriptor) return
        val type = (if (descriptor) diTypes.rawPointer else diTypes.of(v.ty)) ?: return
        val line = v.span?.start?.line?.takeIf { it > 0 && (v.file == null || v.file == curFile) } ?: curLine
        val file = diFile(curFile ?: return)
        val variable = md("!DILocalVariable(name: \"${DebugTypes.str(v.name)}\", ${if (arg > 0) "arg: $arg, " else ""}scope: !$diScope, file: !$file, line: $line, type: !$type" +
            "${if (descriptor) ", flags: DIFlagArtificial" else ""})")
        val at = diLines.getOrPut(diScope to line) { md("!DILocation(line: $line, column: 1, scope: !$diScope)") }
        val where = if (v.boxed) "!DIExpression(DW_OP_deref, DW_OP_plus_uconst, 16)" else "!DIExpression()"
        declares.getOrPut("llvm.dbg.declare") { "declare void @llvm.dbg.declare(metadata, metadata, metadata)" }
        allocas.appendLine("  call void @llvm.dbg.declare(metadata ptr $slot, metadata !$variable, metadata $where), !dbg !$at")
    }

    /** ` , !dbg !N` for the definition of the global [g]. */
    private fun debugGlobal(g: Global): String {
        if (!program.debugInfo) return ""
        val name = g.shown
        val type = diTypes.of(g.ty) ?: return ""
        if (!named(name)) return ""
        val variable = md("distinct !DIGlobalVariable(name: \"${DebugTypes.str(name)}\", linkageName: \"${DebugTypes.str(g.llvmName)}\", scope: !$DI_UNIT, file: !$diMainFile, " +
            "type: !$type, isLocal: true, isDefinition: true)")
        val id = md("!DIGlobalVariableExpression(var: !$variable, expr: !DIExpression())")
        diGlobals += id
        return ", !dbg !$id"
    }

    private fun compileUnit() = "distinct !DICompileUnit(language: DW_LANG_C99, file: !$diMainFile, producer: \"nv\", isOptimized: false, runtimeVersion: 0, " +
        "emissionKind: FullDebug, globals: !${md(diGlobals.joinToString(", ", "!{", "}") { "!$it" })})"
    private fun mdStr(s: String) = s.replace("\\", "\\5C").replace("\"", "\\22")

    private fun diFile(path: String): Int = diFiles.getOrPut(path) {
        val f = java.io.File(path)
        val dir = f.absoluteFile.parent ?: "."
        md("!DIFile(filename: \"${mdStr(f.name)}\", directory: \"${mdStr(dir)}\")")
    }

    /** The source line being translated, and its file: where an error found here is reported. */
    private var curLine = 0
    private var curFile: String? = null

    private fun setLine(line: Int) {
        curLine = line
        if (diScope < 0) return
        val id = diLines.getOrPut(diScope to line) { md("!DILocation(line: $line, column: 1, scope: !$diScope)") }
        dbg = ", !dbg !$id"
    }

    /** Starts debug information for [fn]; returns the ` !dbg !N` to put on its `define`, or "". */
    private fun beginDebug(fn: Fn): String {
        diScope = -1; dbg = ""
        val path = fn.file
        if (!program.debugInfo || path == null || fn.line <= 0) return ""
        val file = diFile(path)
        val shown = (fn.info.owner?.let { it.name + "." } ?: "") + fn.info.name
        // No linkageName: a debugger would show it in place of the name, having nothing to demangle it with.
        diScope = md("distinct !DISubprogram(name: \"${mdStr(shown)}\", scope: !$file, file: !$file, " +
            "line: ${fn.line}, type: !$DI_FN_TYPE, scopeLine: ${fn.line}, spFlags: DISPFlagDefinition, unit: !$DI_UNIT)")
        setLine(fn.line)
        return " !dbg !$diScope"
    }

    private fun debugPrelude(mainPath: String) {
        // Fixed positions: see DI_UNIT and DI_FN_TYPE.
        md("PLACEHOLDER")
        md("!{i32 2, !\"Debug Info Version\", i32 3}")
        md("!{i32 2, !\"Dwarf Version\", i32 4}")
        md("!DISubroutineType(types: !4)")
        md("!{null}")
        diMainFile = diFile(mainPath)   // the unit itself is written last, when the globals are known
    }

    private fun call(name: String, ret: String, args: List<Pair<String, String>>, noreturn: Boolean = false): String {
        declare(name, ret, args.map { it.first })
        val a = args.joinToString(", ") { "${pz(it.first)} ${it.second}" }
        if (ret == "void") { ins("call void @${q(name)}($a)"); if (noreturn) { ins("unreachable"); terminated = true; startBlock(label("dead")) }; return "" }
        val r = t(); ins("$r = call ${rz(ret)} @${q(name)}($a)"); return r
    }

    private fun toWord(v: String, r: String): String = when (r) {
        "i64" -> v
        "double" -> t().also { ins("$it = bitcast double $v to i64") }
        "i1" -> t().also { ins("$it = zext i1 $v to i64") }
        "ptr" -> t().also { ins("$it = ptrtoint ptr $v to i64") }
        else -> if (r.startsWith("<")) simdEscape() else "0"
    }

    private fun simdEscape(): Nothing = throw ElabError(
        "a SIMD vector lives in registers: it cannot be stored in an array, a field or a captured variable, or passed where a generic value is expected; use .store or .toArray",
        if (curLine > 0) nv.compiler.lexer.SourceLocation(0, curLine, 1).let { nv.compiler.lexer.SourceSpan(it, it) } else null, curFile)

    private fun fromWord(v: String, r: String): String = when (r) {
        "i64" -> v
        "double" -> t().also { ins("$it = bitcast i64 $v to double") }
        "i1" -> t().also { ins("$it = trunc i64 $v to i1") }
        "ptr" -> t().also { ins("$it = inttoptr i64 $v to ptr") }
        else -> if (r.startsWith("<")) simdEscape() else ""
    }

    /**
     * The address of element [i] of the NvArray [a], after the bounds check.
     * An NvArray is { header (2 words), len, cap, data, elem }.
     */
    private fun arrayElement(a: String, i: String): String {
        val len = t(); ins("$len = load i64, ptr ${wordPtr(a, 2)}${word(2)}")
        val ok = t(); ins("$ok = icmp ult i64 $i, $len")
        val inside = label("inb"); val outside = label("oob")
        condBr(ok, inside, outside)
        startBlock(outside)
        call("nv_array_bounds", "void", listOf("i64" to i, "i64" to len), noreturn = true)
        br(inside)
        startBlock(inside)
        val data = t(); ins("$data = load ptr, ptr ${wordPtr(a, 4)}${word(4)}")
        return t().also { ins("$it = getelementptr i64, ptr $data, i64 $i") }
    }

    private fun emitLoop(s: SWhile, fastBound: Pair<Var, String>?) {
        val lc = label("cond"); val lb = label("body"); val ls = label("step"); val le = label("end")
        br(lc); startBlock(lc)
        if (fastBound != null) {
            val closed = (s.cond as XBin).op == BinaryOp.LEQ
            val i = emitX(XLocal(fastBound.first))
            val c = t(); ins("$c = icmp ${if (closed) "sle" else "slt"} i64 $i, ${fastBound.second}")
            condBr(c, lb, le)
        } else if (s.cond != null) { val c = emitX(s.cond); condBr(c, lb, le) } else br(lb)
        startBlock(lb)
        loops.addLast(Loop(s.label, ls, le, deferScopes.size))
        emitScoped(s.body)
        loops.removeLast()
        br(ls); startBlock(ls)
        s.step.forEach { emitStmt(it) }
        br(lc); startBlock(le)
    }

    // ── bounds checks moved in front of a loop ────────────────────────────
    //
    // `for j in [lo, hi[` over `xs[base + j]` checks the index on every pass, and a loop with a way out to
    // a panic in its body is one Clang does not vectorise. Where a counted loop calls nothing, it is emitted
    // twice. In front goes one test per array: are the first and the last index it will use inside the
    // array? If so the copy without checks runs, reading each array's storage through an address loaded
    // once. If not the original runs and panics where it always did.

    /** An array indexed by the loop counter plus or minus something the loop does not change. */
    private class Span(val array: X, val base: X?, val minus: Boolean)
    private class HoistPlan(val counter: Var, val bound: X, val closed: Boolean, val spans: List<Span>, val sites: List<Pair<XRt, Int>>)

    /** While the unchecked copy of a loop is emitted: the indexing nodes checked in front of it, and their storage. */
    private var hoisted: Map<XRt, String> = emptyMap()

    private fun hoistPlan(s: SWhile): HoistPlan? {
        val cond = s.cond as? XBin ?: return null
        if (cond.op != BinaryOp.LT && cond.op != BinaryOp.LEQ) return null
        val counter = (cond.l as? XLocal)?.v ?: return null
        if (counter.boxed || counter.ty.zonk().head() != TInt) return null
        val step = s.step.singleOrNull() as? SAssign ?: return null
        val inc = step.x as? XBin ?: return null
        if (step.v !== counter || inc.op != BinaryOp.PLUS || (inc.l as? XLocal)?.v !== counter || (inc.r as? XInt)?.v != 1L) return null

        // Anything that might call into code that shortens or replaces an array rules the loop out.
        val assigned = HashSet<Var>(); val declared = HashSet<Var>(); val assignedGlobals = HashSet<Global>()
        /** Variables the body gives one value and never changes: the temporaries of `xs[i] += v`, and `j` itself. */
        val defined = HashMap<Var, X>(); val redeclared = HashSet<Var>()
        val indexings = ArrayList<XRt>()
        var plain = true
        lateinit var stmt: (S) -> Unit
        fun walk(e: X) {
            when (e) {
                is XInt, is XFloat, is XBool, is XStr, is XNull, XUnit, is XLocal, is XGlobal, is XSym, is XSel, is XTypeInfo, is XEnumDesc -> {}
                is XLoad -> walk(e.obj)
                is XConv -> walk(e.x)
                is XBin -> { walk(e.l); walk(e.r) }
                is XNeg -> walk(e.x)
                is XNot -> walk(e.x)
                is XBitNot -> walk(e.x)
                is XIsNull -> walk(e.x)
                is XIf -> { walk(e.c); walk(e.a); walk(e.b) }
                is XBlock -> { e.stmts.forEach { stmt(it) }; walk(e.result) }
                is XLazy -> walk(e.force())
                is XRt -> when (e.name) {
                    "nv_array_get", "nv_array_set" -> { indexings += e; e.args.forEach { walk(it) } }
                    "nv_array_len" -> e.args.forEach { walk(it) }
                    else -> plain = false
                }
                is XPrim -> if (e.op in setOf("int.wadd", "int.wsub", "int.wmul")) e.args.forEach { walk(it) } else plain = false
                else -> plain = false
            }
        }
        stmt = { q ->
            when (q) {
                is SLet -> {
                    if (!declared.add(q.v)) redeclared += q.v
                    q.init?.let { defined[q.v] = it; walk(it) }
                }
                is SAssign -> { assigned += q.v; walk(q.x) }
                is SAssignGlobal -> { assignedGlobals += q.g; walk(q.x) }
                is SStore -> { walk(q.obj); walk(q.x) }
                is SExpr -> walk(q.x)
                is SIf -> { walk(q.c); q.then.forEach { stmt(it) }; q.els.forEach { stmt(it) } }
                is SBlock -> q.body.forEach { stmt(it) }
                is SReturn -> q.x?.let { walk(it) }
                is SLine, is SBreak, is SContinue, SUnreachable -> {}
                else -> plain = false           // an inner loop, a defer, a C block
            }
        }
        s.body.forEach { stmt(it) }
        if (!plain || indexings.isEmpty() || counter in assigned || counter in declared) return null

        fun isInt(t: Ty) = t.zonk().head() == TInt
        fun fixed(e: X): Boolean = when (e) {
            is XInt -> true
            is XLocal -> !e.v.boxed && e.v !in assigned && e.v !in declared && isInt(e.v.ty)
            is XGlobal -> e.g !in assignedGlobals && isInt(e.g.ty)
            is XBin -> (e.op == BinaryOp.PLUS || e.op == BinaryOp.MINUS || e.op == BinaryOp.STAR) && isInt(e.ty) && fixed(e.l) && fixed(e.r)
            is XLazy -> fixed(e.force())
            else -> false
        }
        fun key(e: X?): String = when (e) {
            null -> ""
            is XInt -> e.v.toString()
            is XLocal -> "v${e.v.id}"
            is XGlobal -> "g${e.g.name}"
            is XBin -> "(${key(e.l)} ${e.op} ${key(e.r)})"
            is XLazy -> key(e.force())
            else -> "?"
        }
        fun peel(e: X): X = when {
            e is XLazy -> peel(e.force())
            e is XLocal && !e.v.boxed && e.v !in assigned && e.v !in redeclared -> defined[e.v]?.let { peel(it) } ?: e
            else -> e
        }
        fun isCounter(e: X) = peel(e).let { it is XLocal && it.v === counter }
        if (!fixed(cond.r)) return null

        val spans = ArrayList<Span>(); val index = HashMap<String, Int>(); val sites = ArrayList<Pair<XRt, Int>>()
        for (site in indexings) {
            val array = peel(site.args[0])
            val arrayFixed = when (array) {
                is XLocal -> !array.v.boxed && array.v !in assigned && array.v !in declared
                is XGlobal -> array.g !in assignedGlobals
                else -> false
            }
            if (!arrayFixed) continue
            val i = peel(site.args[1])
            val span = when {
                isCounter(i) -> Span(array, null, false)
                i is XBin && i.op == BinaryOp.PLUS && isCounter(i.l) && fixed(i.r) -> Span(array, i.r, false)
                i is XBin && i.op == BinaryOp.PLUS && isCounter(i.r) && fixed(i.l) -> Span(array, i.l, false)
                i is XBin && i.op == BinaryOp.MINUS && isCounter(i.l) && fixed(i.r) -> Span(array, i.r, true)
                else -> continue
            }
            val k = (if (array is XLocal) "v${array.v.id}" else "g${(array as XGlobal).g.name}") + (if (span.minus) "-" else "+") + key(span.base)
            sites += site to index.getOrPut(k) { spans += span; spans.size - 1 }
        }
        if (spans.isEmpty() || spans.size > 8) return null
        return HoistPlan(counter, cond.r, cond.op == BinaryOp.LEQ, spans, sites)
    }

    private fun emitHoisted(s: SWhile, plan: HoistPlan) {
        if (!zeroWord) { zeroWord = true; globals.appendLine("@nv.zero = internal constant i64 0") }
        val first = emitX(XLocal(plan.counter)); val bound = emitX(plan.bound)
        val runs = t(); ins("$runs = icmp ${if (plan.closed) "sle" else "slt"} i64 $first, $bound")
        val check = label("hoist"); val fast = label("fast"); val slow = label("slow"); val done = label("done")
        condBr(runs, check, slow)
        startBlock(check)
        val last = if (plan.closed) bound else t().also { ins("$it = add i64 $bound, -1") }
        var ok = "true"
        val storage = plan.spans.map { span ->
            val a = emitX(span.array)
            val absent = t(); ins("$absent = icmp eq ptr $a, null")
            val lenAt = t(); ins("$lenAt = select i1 $absent, ptr @nv.zero, ptr ${wordPtr(a, 2)}")
            val len = t(); ins("$len = load i64, ptr $lenAt${word(2)}")
            val dataAt = t(); ins("$dataAt = select i1 $absent, ptr @nv.zero, ptr ${wordPtr(a, 4)}")
            val data = t(); ins("$data = load ptr, ptr $dataAt${word(4)}")
            val base = span.base?.let { emitX(it) }
            val op = if (span.minus) "sub" else "add"
            val lo = if (base == null) first else t().also { ins("$it = $op i64 $first, $base") }
            val hi = if (base == null) last else t().also { ins("$it = $op i64 $last, $base") }
            // Both ends inside the array, and the far end not below the near one: nothing wrapped round.
            for (c in listOf("icmp ult i64 $lo, $len", "icmp ult i64 $hi, $len", "icmp sle i64 $lo, $hi")) {
                val r = t(); ins("$r = $c")
                ok = t().also { ins("$it = and i1 $ok, $r") }
            }
            data
        }
        condBr(ok, fast, slow)
        startBlock(fast)
        hoisted = plan.sites.associate { (site, i) -> site to storage[i] }
        emitLoop(s, plan.counter to bound)
        hoisted = emptyMap()
        br(done)
        startBlock(slow)
        emitLoop(s, null)
        br(done)
        startBlock(done)
    }

    /** Where element [i] of the array indexed by [site] is: checked here, unless that was done in front of the loop. */
    private fun elementOf(site: XRt, a: String, i: String): String {
        val data = hoisted[site] ?: return arrayElement(a, i)
        return t().also { ins("$it = getelementptr i64, ptr $data, i64 $i") }
    }

    /** The length of [a]; an absent array has length 0. */
    private fun arrayLength(a: String): String {
        if (!zeroWord) { zeroWord = true; globals.appendLine("@nv.zero = internal constant i64 0") }
        val absent = t(); ins("$absent = icmp eq ptr $a, null")
        val at = t(); ins("$at = select i1 $absent, ptr @nv.zero, ptr ${wordPtr(a, 2)}")
        return t().also { ins("$it = load i64, ptr $at${word(2)}") }
    }
    private var zeroWord = false

    // ── what cannot overlap ───────────────────────────────────────────────
    //
    // Clang must assume that a store through one pointer changes what any other pointer reads, so it reloads
    // an array's length after every element it writes. Each load and store of a word of an object is
    // therefore tagged with the word's index, and each access to an array element with `elem`: accesses with
    // different tags never touch the same memory, because objects do not overlap and an array's elements are
    // a block of their own. Words 0 and 1, and anything reached through a `ptr<T>` or a vector, carry no tag
    // and may be anything.

    private val tbaaTags = HashMap<String, Int>()
    private var tbaaRoot = -1
    private fun tbaa(kind: String): String {
        if (tbaaRoot < 0) tbaaRoot = md("!{!\"nv\"}")
        val tag = tbaaTags.getOrPut(kind) {
            val type = md("!{!\"nv.$kind\", !$tbaaRoot, i64 0}")
            md("!{!$type, !$type, i64 0}")
        }
        return ", !tbaa !$tag"
    }
    /** The tag of word [index] of an object. */
    private fun word(index: Int) = if (index < 2) "" else tbaa("w$index")

    private fun wordPtr(obj: String, index: Int): String {
        if (index == 0) return obj
        val p = t(); ins("$p = getelementptr i64, ptr $obj, i64 $index"); return p
    }

    // ── functions ─────────────────────────────────────────────────────────

    private fun sig(fn: Fn) = fn.params.filter { it.ty.repr() != "void" }

    /** The postconditions of the function being emitted; cleared while they are themselves emitted. */
    private var exit: FnExit? = null

    /**
     * True while the function being emitted has a frame in the record of calls in progress.
     * The frame is { the caller's frame, the function's name and file, the line reached }: it is
     * linked in on entry, unlinked before every `ret`, and read by `nv_panic` in the runtime.
     */
    private var traced = false

    private fun beginTrace(fn: Fn) {
        traced = program.trace
        if (!traced) return
        val shown = fn.shownAs ?: ((fn.info.owner?.let { it.name + "." } ?: "") + fn.info.name)
        val where = "@.t.${traceInfos++}"
        val line = if (fn.line > 0) fn.line else fn.writtenAt
        globals.appendLine("$where = private unnamed_addr constant { ptr, ptr } { ptr ${cstr(shown)}, ptr ${cstr(fn.file ?: fn.writtenIn ?: "")} }")
        allocas.appendLine("  %trace = alloca { ptr, ptr, i32 }")
        if (coroutine) {
            // The frame is in the coroutine and is linked in only while the body runs: see suspend().
            traceWhere = where; return
        }
        allocas.appendLine("  %trace.up = load ptr, ptr @nv_trace_top")
        allocas.appendLine("  store ptr %trace.up, ptr %trace")
        allocas.appendLine("  %trace.where = getelementptr { ptr, ptr, i32 }, ptr %trace, i32 0, i32 1")
        allocas.appendLine("  store ptr $where, ptr %trace.where")
        allocas.appendLine("  %trace.line = getelementptr { ptr, ptr, i32 }, ptr %trace, i32 0, i32 2")
        allocas.appendLine("  store i32 $line, ptr %trace.line")
        allocas.appendLine("  store ptr %trace, ptr @nv_trace_top")
    }
    private var traceInfos = 0

    /** Before a `ret`: the caller's frame is the innermost again. */
    private fun endTrace() {
        if (!traced) return
        if (coroutine) { declare("nv_trace_leave", "void", listOf("ptr")); ins("call void @nv_trace_leave(ptr %trace)") }
        else ins("store ptr %trace.up, ptr @nv_trace_top")
    }

    /**
     * True while the body of a generator function is being emitted. It is an LLVM coroutine: Clang
     * turns it into a function that allocates a frame for its variables (on the collected heap) and
     * returns it, and one that the runtime calls to run the body up to its next `yield`
     * (`gen_pull` in nv_conc.c). The value yielded is left in `%coro.promise`.
     */
    private var coroutine = false
    private var traceWhere = ""

    private fun coroutineIntrinsics() {
        declares.getOrPut("llvm.coro.id") { "declare token @llvm.coro.id(i32, ptr, ptr, ptr)" }
        declares.getOrPut("llvm.coro.size.i64") { "declare i64 @llvm.coro.size.i64()" }
        declares.getOrPut("llvm.coro.begin") { "declare ptr @llvm.coro.begin(token, ptr)" }
        declares.getOrPut("llvm.coro.suspend") { "declare i8 @llvm.coro.suspend(token, i1)" }
        declares.getOrPut("llvm.coro.free") { "declare ptr @llvm.coro.free(token, ptr)" }
        // The form of LLVM 15 to 17; a later LLVM reads it and adds what it has since been given.
        declares.getOrPut("llvm.coro.end") { "declare i1 @llvm.coro.end(ptr, i1)" }
        declare("nv_alloc", "ptr", listOf("i64"))
    }

    /** Hands control back to whoever asked for a value, and carries on from here when the next is asked for. */
    private fun suspend() {
        endTrace()
        val s = t(); val on = label("coro.resume")
        ins("$s = call i8 @llvm.coro.suspend(token none, i1 false)")
        ins("switch i8 $s, label %coro.ret [i8 0, label %$on i8 1, label %coro.cleanup]")
        terminated = true
        startBlock(on)
        if (traced) { declare("nv_trace_enter", "void", listOf("ptr")); ins("call void @nv_trace_enter(ptr %trace)") }
    }

    /**
     * True while a function that returns a boxed `T?` is emitted in its second form, `<name>$into`: it
     * returns whether there is a value and writes the value through its last parameter, `%into.out`.
     */
    private var intoForm = false

    /** What `return x` is in that form: the value stored, and whether there was one. */
    private fun emitInto(x: X?): String = when {
        x == null || x is XNull -> "false"
        x is XRt && x.name == "nv_box" -> { val v = emitX(x.args[0]); ins("store i64 $v, ptr %into.out"); "true" }
        x is XLazy -> emitInto(x.force())
        x is XConv && x.kind == Conv.RETYPE && x.x.ty.zonk().repr() == "ptr" -> emitInto(x.x)
        x is XBlock -> { x.stmts.forEach { emitStmt(it) }; emitInto(x.result) }
        x is XIf -> {
            val slot = "%if.${uid++}".also { allocas.appendLine("  $it = alloca i1") }
            val c = emitX(x.c)
            val a = label("ift"); val b = label("iff"); val e = label("ifend")
            condBr(c, a, b)
            startBlock(a); val va = emitInto(x.a); if (!terminated) ins("store i1 $va, ptr $slot"); br(e)
            startBlock(b); val vb = emitInto(x.b); if (!terminated) ins("store i1 $vb, ptr $slot"); br(e)
            startBlock(e)
            t().also { ins("$it = load i1, ptr $slot") }
        }
        else -> unboxInto(emitX(x), "%into.out")
    }

    /** A boxed `T?` taken apart: the value written to [out], and whether there was one. */
    private fun unboxInto(p: String, out: String): String {
        val isNil = t(); ins("$isNil = icmp eq ptr $p, null")
        val some = label("some"); val done = label("taken")
        condBr(isNil, done, some)
        startBlock(some)
        val v = t(); ins("$v = load i64, ptr ${wordPtr(p, 2)}${word(2)}")
        ins("store i64 $v, ptr $out")
        br(done)
        startBlock(done)
        return t().also { ins("$it = xor i1 $isNil, true") }
    }

    private fun emitFn(fn: Fn, into: Boolean = false) {
        body = StringBuilder(); allocas = StringBuilder(); tmp = 0; lbl = 0; terminated = false
        curLine = fn.line; curFile = fn.file
        intoForm = into
        val dbgDefine = if (into) "".also { diScope = -1; dbg = "" } else beginDebug(fn)
        coroutine = fn.coroutine
        beginTrace(fn)
        slots.clear(); loops.clear(); deferScopes.clear()
        retRepr = fn.info.ret.zonk().repr()
        exit = fn.exit
        val ps = sig(fn)
        val header = (ps.map { "${pz(it.ty.repr())} %a.${it.id}" } + (if (into) listOf("ptr %into.out") else emptyList())).joinToString(", ")
        if (into) retRepr = "i1"
        if (coroutine) {
            coroutineIntrinsics()
            allocas.appendLine("  %coro.promise = alloca i64")
            ins("%coro.id = call token @llvm.coro.id(i32 0, ptr %coro.promise, ptr null, ptr null)")
            ins("%coro.size = call i64 @llvm.coro.size.i64()")
            ins("%coro.mem = call ptr @nv_alloc(i64 %coro.size)")
            ins("%coro.hdl = call ptr @llvm.coro.begin(token %coro.id, ptr %coro.mem)")
        }
        for ((i, p) in ps.withIndex()) {
            val slot = slotOf(p, i + 1)
            if (p.boxed) {
                val w = toWord("%a.${p.id}", p.ty.repr())
                val c = call("nv_cell_new", "ptr", listOf("i64" to w))
                ins("store ptr $c, ptr $slot")
            } else ins("store ${p.ty.repr()} %a.${p.id}, ptr $slot")
        }
        deferScopes.addLast(mutableListOf())
        if (coroutine) {
            // Nothing of the body runs until the first value is asked for.
            val wasTraced = traced; traced = false
            suspend()
            traced = wasTraced
            if (traced) {
                ins("%trace.where = getelementptr { ptr, ptr, i32 }, ptr %trace, i32 0, i32 1")
                ins("store ptr $traceWhere, ptr %trace.where")
                ins("%trace.line = getelementptr { ptr, ptr, i32 }, ptr %trace, i32 0, i32 2")
                ins("store i32 ${if (fn.line > 0) fn.line else fn.writtenAt}, ptr %trace.line")
                declare("nv_trace_enter", "void", listOf("ptr")); ins("call void @nv_trace_enter(ptr %trace)")
            }
        }
        fn.body.forEach { emitStmt(it) }
        if (!terminated) {
            runDefers(0)
            endTrace()
            if (coroutine) br("coro.final") else if (retRepr == "void") ins("ret void") else ins("ret $retRepr ${zero(retRepr)}")
        }
        intoForm = false
        if (coroutine) {
            terminated = true
            startBlock("coro.final")
            ins("%coro.last = call i8 @llvm.coro.suspend(token none, i1 true)")
            ins("switch i8 %coro.last, label %coro.ret [i8 0, label %coro.never i8 1, label %coro.cleanup]")
            terminated = true; startBlock("coro.never")
            ins("unreachable")
            terminated = true; startBlock("coro.cleanup")
            // The frame is the collector's to reclaim.
            ins("%coro.freed = call ptr @llvm.coro.free(token %coro.id, ptr %coro.hdl)")
            br("coro.ret")
            startBlock("coro.ret")
            ins("%coro.ended = call i1 @llvm.coro.end(ptr %coro.hdl, i1 false)")
            ins("ret ptr %coro.hdl")
            retRepr = "ptr"
        }
        val attrs = if (coroutine) " presplitcoroutine" else ""
        traced = false; coroutine = false
        out.appendLine("define ${if (fn.info.hidden) "internal " else ""}${rz(retRepr)} @${q(fn.info.llvmName + if (into) "\$into" else "")}($header)$attrs$dbgDefine {")
        out.appendLine("entry:").append(allocas).append(body).appendLine("}").appendLine()
        diScope = -1; dbg = ""
    }

    private fun slotOf(v: Var, arg: Int = 0): String = slots.getOrPut(v) {
        val name = "%v.${v.id}"
        val r = if (v.boxed) "ptr" else v.ty.repr()
        if (r != "void") {
            allocas.appendLine("  $name = alloca $r")
            if (diScope >= 0) {
                // A debugger may look at a variable before its declaration has run: it must not find a stray pointer.
                allocas.appendLine("  store $r ${zero(r)}, ptr $name")
                debugVar(v, name, arg)
            }
        }
        name
    }

    /** Word-ABI entry point: (ptr self_or_env, i64...) → i64. */
    private fun emitThunk(info: FnInfo) {
        thunksDone += info
        val fn = fnByInfo[info]
        val real: List<String>       // LLVM types of the real function's parameters
        val firstIsCtx: Boolean      // the real function takes self/env first
        if (fn != null) {
            real = sig(fn).map { it.ty.repr() }
            firstIsCtx = fn.env != null || info.hasSelf
        } else if (info.external) {
            // In another module, with the arguments a function of the language takes: the object, a descriptor for each type parameter, the rest.
            if (info.decl is nv.compiler.nir.Elaborator.ExtFn) error("a function that a compiled package adds to a type cannot be passed as a value yet: wrap it, `x → x.${info.name}()`")
            real = listOfNotNull(if (info.hasSelf) "ptr" else null) + info.typeParams.map { TRaw.repr() } + info.params.map { it.ty.repr() }.filter { it != "void" }
            firstIsCtx = info.hasSelf
            declare(info.llvmName, info.ret.repr(), real)
        } else {
            real = info.params.map { it.ty.repr() }.filter { it != "void" }
            firstIsCtx = false
            declare(info.cSymbol ?: info.llvmName, info.ret.repr(), real)
        }
        val rest = if (firstIsCtx) real.drop(1) else real
        body = StringBuilder(); tmp = 0; terminated = false
        val args = mutableListOf<String>()
        if (firstIsCtx) args += "ptr %ctx"
        rest.forEachIndexed { i, r -> args += "${pz(r)} ${fromWord("%w$i", r)}" }
        val ret = if (fn?.coroutine == true) "ptr" else info.ret.zonk().repr()
        val target = "@${q(if (fn != null) info.llvmName else (info.cSymbol ?: info.llvmName))}"
        if (ret == "void") { ins("call void $target(${args.joinToString(", ")})"); ins("ret i64 0") }
        else { val r = t(); ins("$r = call ${rz(ret)} $target(${args.joinToString(", ")})"); ins("ret i64 ${toWord(r, ret)}") }
        val ps = (listOf("ptr %ctx") + rest.indices.map { "i64 %w$it" }).joinToString(", ")
        out.appendLine("define internal i64 @${q(info.llvmName + "\$w")}($ps) {").appendLine("entry:").append(body).appendLine("}").appendLine()
    }

    private fun thunkOf(info: FnInfo): String { thunksNeeded += info; return "@${q(info.llvmName + "\$w")}" }

    private fun emitGlobalInit() {
        val pkg = program.packageInit
        val info = FnInfo("\$init", if (pkg != null) "$pkg.globals" else "nv.init", emptyList(), emptyList(), TUnit, null, null)
        info.hidden = pkg != null
        emitFn(Fn(info, emptyList(), program.globalInit))
        if (pkg == null) return
        // A package's module has no `main`: the program that links it calls this once, before its own globals are set.
        val sb = StringBuilder()
        sb.appendLine("define void @${q(pkg)}() {").appendLine("entry:")
        roots(sb)
        sb.appendLine("  call void @${q(info.llvmName)}()").appendLine("  ret void").appendLine("}").appendLine()
        out.append(sb)
    }

    /** The collector cannot see the module's globals unless it is told where they are. */
    private fun roots(sb: StringBuilder) {
        val roots = program.globals.filter { g -> !g.external && (g.ty.repr() == "ptr" || g.ty.repr() == "i64" && g.ty.zonk().head().let { it != TInt && it != TChar && it !is TEnum }) }
        if (roots.isNotEmpty()) declare("nv_gc_add_root", "void", listOf("ptr", "i64"))
        for (g in roots) sb.appendLine("  call void @nv_gc_add_root(ptr @${q(g.llvmName)}, i64 8)")
    }

    private fun emitMain() {
        val sb = StringBuilder()
        declare("nv_rt_init", "void", listOf("i32", "ptr"))
        sb.appendLine("define i32 @main(i32 %argc, ptr %argv) {").appendLine("entry:")
        sb.appendLine("  call void @nv_rt_init(i32 %argc, ptr %argv)")
        roots(sb)
        // The compiled packages first, each after those it depends on, as Go sets its packages up.
        for (i in program.inits) { declare(i, "void", emptyList()); sb.appendLine("  call void @${q(i)}()") }
        sb.appendLine("  call void @nv.init()")
        if (program.testMode) {
            declare("nv_test_begin", "void", listOf("i64"))
            declare("nv_test_run", "void", listOf("ptr", "ptr"))
            declare("nv_test_finish", "i32", emptyList())
            sb.appendLine("  call void @nv_test_begin(i64 ${program.tests.size})")
            for (tf in program.tests) sb.appendLine("  call void @nv_test_run(ptr ${strConst(tf.testName ?: tf.name)}, ptr ${thunkOf(tf)})")
            sb.appendLine("  %rc = call i32 @nv_test_finish()").appendLine("  ret i32 %rc")
        } else {
            val m = program.main
            if (m != null) {
                val r = m.ret.zonk().repr()
                if (r == "ptr") {
                    declare("nv_main_result", "i32", listOf("ptr"))
                    sb.appendLine("  %r = call ptr @${q(m.llvmName)}()").appendLine("  %rc = call i32 @nv_main_result(ptr %r)")
                    sb.appendLine("  call void @nv_rt_exit()").appendLine("  ret i32 %rc")
                } else {
                    sb.appendLine(if (r == "void") "  call void @${q(m.llvmName)}()" else "  %r = call $r @${q(m.llvmName)}()")
                    sb.appendLine("  call void @nv_rt_exit()").appendLine("  ret i32 0")
                }
                declare("nv_rt_exit", "void", emptyList())
            } else sb.appendLine("  ret i32 0")
        }
        sb.appendLine("}").appendLine()
        out.append(sb)
    }

    // ── type information ──────────────────────────────────────────────────

    /** A descriptor that several modules define is kept once by the linker; one a package does not export stays in its module. */
    private fun linkage(shared: Boolean, hidden: Boolean) = if (shared) "linkonce_odr " else if (hidden) "internal " else ""

    private fun emitEnumDesc(e: EnumInfo) {
        val names = e.cases.map { cstr(it) }
        val arr = "@${q(e.llvmName + ".names")}"
        globals.appendLine("$arr = private constant [${names.size} x ptr] [${names.joinToString(", ") { "ptr $it" }}]")
        globals.appendLine("@${q(e.llvmName)} = ${linkage(e.shared, e.hidden)}constant { i64, ptr, i64 } { i64 5, ptr $arr, i64 ${names.size} }")
    }

    private fun emitTypeInfo(c: ClassInfo) {
        val base = "@${q(c.llvmName)}"
        val n = c.fields.size
        var fnames = "null"; var fdescs = "null"
        if (n > 0) {
            fnames = "@${q(c.llvmName + ".fn")}"; fdescs = "@${q(c.llvmName + ".fd")}"
            // A compiled package keeps the names of its private fields to itself: an object printed shows them as its interface does.
            val closed = program.packageInit != null && !c.shared
            val shown = c.fields.mapIndexed { i, f -> if (closed && f.visibility != nv.compiler.parser.Visibility.PUBLIC && !f.name.startsWith("$")) "_p$i" else f.name }
            globals.appendLine("$fnames = private constant [$n x ptr] [${shown.joinToString(", ") { "ptr ${cstr(it)}" }}]")
            val descs = c.fields.map { f ->
                val h = f.ty.zonk().head()
                val hidden = if (h is TParam) c.fields.indexOfFirst { it.name == "$" + h.name } else -1
                if (hidden >= 0) {
                    val d = "@${q(c.llvmName + ".tp." + f.name)}"
                    globals.appendLine("$d = private constant { i64, ptr, i64 } { i64 9, ptr null, i64 $hidden }")
                    d
                } else if (f.name.startsWith("$")) "@nv_desc_unit" else staticDesc(f.ty)
            }
            globals.appendLine("$fdescs = private constant [$n x ptr] [${descs.joinToString(", ") { "ptr $it" }}]")
        }
        val table = mutableListOf<Pair<String, FnInfo>>()
        c.methods.forEach { (name, list) -> list.firstOrNull()?.takeIf { !it.isAbstract }?.let { table += name to it } }
        c.properties.forEach { (name, f) -> if (!f.isAbstract) table += "get:$name" to f }
        c.setters.forEach { (name, f) -> if (!f.isAbstract) table += "set:$name" to f }
        for (i in c.allInterfaces()) {
            i.methods.forEach { (name, list) -> val m = list.firstOrNull(); if (m != null && !m.isAbstract && c.findMethods(name).firstOrNull() === m && table.none { it.first == name }) table += name to m }
            i.properties.forEach { (name, f) -> if (!f.isAbstract && c.findProperty(name) === f && table.none { it.first == "get:$name" }) table += "get:$name" to f }
        }
        // A library class that the program never creates has methods without bodies; they stay out of the table.
        table.removeAll { fnByInfo[it.second] == null && it.second.cSymbol == null && !it.second.external }
        var methods = "null"
        if (table.isNotEmpty()) {
            methods = "@${q(c.llvmName + ".m")}"
            globals.appendLine("$methods = private constant [${table.size} x { ptr, ptr }] [${table.joinToString(", ") { "{ ptr, ptr } { ptr ${cstr(it.first)}, ptr ${thunkOf(it.second)} }" }}]")
        }
        val ifs = c.allInterfaces()
        var ifaces = "null"
        if (ifs.isNotEmpty()) {
            ifaces = "@${q(c.llvmName + ".i")}"
            globals.appendLine("$ifaces = private constant [${ifs.size + 1} x ptr] [${ifs.joinToString(", ") { "ptr @${q(it.llvmName)}" }}, ptr null]")
        }
        val kind = when (c.kind) { ClassKind.STRUCT -> 1; ClassKind.RECORD -> 2; ClassKind.VARIANT -> 3; else -> if ("Eq" in c.derives) 2 else 0 }
        val parent = c.parent?.let { "@${q(it.llvmName)}" } ?: "null"
        globals.appendLine("$base = ${linkage(c.shared, c.hidden)}constant { ptr, ptr, i64, i64, ptr, ptr, ptr, i64, ptr } { ptr ${cstr(c.name)}, ptr $parent, i64 $kind, i64 $n, ptr $fnames, ptr $fdescs, ptr $methods, i64 ${table.size}, ptr $ifaces }")
    }

    // ── statements ────────────────────────────────────────────────────────

    private fun runDefers(downTo: Int) {
        for (i in deferScopes.size - 1 downTo downTo) {
            val scope = deferScopes[i]
            for (j in scope.size - 1 downTo 0) {
                // A defer body must not see itself as pending while it runs.
                val saved = deferScopes.toList()
                while (deferScopes.size > i) deferScopes.removeLast()
                deferScopes.addLast(scope.subList(0, j).toMutableList())
                scope[j].forEach { emitStmt(it) }
                deferScopes.clear(); deferScopes.addAll(saved)
            }
        }
    }

    private fun emitScoped(stmts: List<S>) {
        deferScopes.addLast(mutableListOf())
        stmts.forEach { emitStmt(it) }
        if (!terminated) runDefers(deferScopes.size - 1)
        deferScopes.removeLast()
    }

    private fun storeVar(v: Var, value: String, init: Boolean) {
        val r = v.ty.repr()
        if (v.boxed) {
            val w = toWord(value, r)
            if (init) {
                val c = call("nv_cell_new", "ptr", listOf("i64" to w))
                ins("store ptr $c, ptr ${slotOf(v)}")
            } else {
                val c = t(); ins("$c = load ptr, ptr ${slotOf(v)}")
                ins("store i64 $w, ptr ${wordPtr(c, 2)}${word(2)}")
            }
        } else if (r != "void") ins("store $r $value, ptr ${slotOf(v)}")
    }

    private fun emitStmt(s: S) {
        if (terminated) return
        when (s) {
            is SLet -> {
                val r = s.v.ty.zonk().repr()
                val value = if (s.init != null) emitX(s.init) else zero(r)
                if (r != "void" || s.v.boxed) storeVar(s.v, if (r == "void") "0" else value, true)
            }
            is SBindCell -> ins("store ptr ${emitX(s.cell)}, ptr ${slotOf(s.v)}")
            is SAssign -> { val v = emitX(s.x); storeVar(s.v, v, false) }
            is SAssignGlobal -> { val v = emitX(s.x); val r = s.g.ty.repr(); if (r != "void") ins("store $r $v, ptr @${q(s.g.llvmName)}") }
            is SStore -> {
                val o = emitX(s.obj); val v = emitX(s.x)
                val w = toWord(v, s.x.ty.repr())
                ins("store i64 $w, ptr ${wordPtr(o, s.index)}${word(s.index)}")
            }
            is SExpr -> emitX(s.x)
            is SIf -> {
                val c = emitX(s.c)
                val a = label("then"); val b = label("else"); val e = label("endif")
                condBr(c, a, if (s.els.isEmpty()) e else b)
                startBlock(a); emitScoped(s.then); br(e)
                if (s.els.isNotEmpty()) { startBlock(b); emitScoped(s.els); br(e) }
                startBlock(e)
            }
            is SWhile -> {
                val plan = if (hoisted.isEmpty() && !program.debugInfo) hoistPlan(s) else null
                if (plan == null) emitLoop(s, null) else emitHoisted(s, plan)
            }
            is SBreak, is SContinue -> {
                val want = if (s is SBreak) s.label else (s as SContinue).label
                val loop = (if (want == null) loops.lastOrNull { it.label?.startsWith("$") != true } else loops.lastOrNull { it.label == want })
                    ?: error("break or continue outside a loop")
                runDefers(loop.depth)
                br(if (s is SBreak) loop.endLabel else loop.contLabel)
                startBlock(label("dead"))
            }
            is SReturn -> {
                val post = exit
                if (post != null && (post.value == null || s.x != null)) {
                    exit = null
                    try {
                        if (post.value != null) emitStmt(SLet(post.value, s.x))
                        else s.x?.let { emitX(it) }
                        post.checks.forEach { emitStmt(it) }
                        emitStmt(SReturn(post.value?.let { XLocal(it) }))
                    } finally { exit = post }
                    return
                }
                val v = if (intoForm) emitInto(s.x) else s.x?.let { emitX(it) }
                runDefers(0)
                endTrace()
                if (coroutine) br("coro.final")
                else if (retRepr == "void" || v == null || v == "") ins(if (retRepr == "void") "ret void" else "ret $retRepr ${zero(retRepr)}")
                else ins("ret $retRepr $v")
                terminated = true
                startBlock(label("dead"))
            }
            is SDefer -> deferScopes.last().add(s.body)
            is SBlock -> emitScoped(s.body)
            is SLine -> {
                setLine(s.line)
                // Nothing in the copy of a loop without bounds checks can panic: it needs no line.
                if (traced && hoisted.isEmpty()) ins("store i32 ${s.line}, ptr %trace.line" + tbaa("trace"))
            }
            is SCBlock -> {
                declare(s.symbol, "void", s.vars.map { "ptr" })
                ins("call void @${q(s.symbol)}(${s.vars.joinToString(", ") { "ptr ${slotOf(it)}" }})")
            }
            SUnreachable -> { ins("unreachable"); terminated = true; startBlock(label("dead")) }
        }
    }

    // ── expressions ───────────────────────────────────────────────────────

    private fun emitX(x: X): String = when (x) {
        is XInt -> x.v.toString()
        is XFloat -> floatLit(x.v)
        is XBool -> if (x.v) "true" else "false"
        is XStr -> strConst(x.v)
        is XNull -> zero(x.ty.repr())
        XUnit -> ""
        is XLocal -> {
            val v = x.v; val r = v.ty.zonk().repr()
            if (v.boxed) {
                val c = t(); ins("$c = load ptr, ptr ${slotOf(v)}")
                val w = t(); ins("$w = load i64, ptr ${wordPtr(c, 2)}${word(2)}")
                fromWord(w, r)
            } else if (r == "void") "" else t().also { ins("$it = load $r, ptr ${slotOf(v)}") }
        }
        is XAddr -> slotOf(x.v)
        is XGlobal -> { val r = x.g.ty.repr(); if (r == "void") "" else t().also { ins("$it = load $r, ptr @${q(x.g.llvmName)}") } }
        is XCall -> {
            val args = x.args.map { it.ty.zonk().repr() to emitX(it) }.filter { it.first != "void" }
            val name = x.fn.cSymbol ?: x.fn.llvmName
            val slot = x.slot
            if (slot != null) {
                val out = emitX(slot)
                val a = (args.map { "${pz(it.first)} ${it.second}" } + "ptr $out").joinToString(", ")
                return if (fnByInfo[x.fn] != null) t().also { ins("$it = call i1 @${q(name + "\$into")}($a)") }
                else {
                    // Its body is not in this module: the ordinary call, and the box taken apart here.
                    declare(name, "ptr", args.map { it.first })
                    val p = t(); ins("$p = call ptr @${q(name)}(${args.joinToString(", ") { "${pz(it.first)} ${it.second}" }})")
                    unboxInto(p, out)
                }
            }
            val ret = x.ty.zonk().repr()
            if (fnByInfo[x.fn] == null) declare(name, ret, args.map { it.first })
            val a = args.joinToString(", ") { "${pz(it.first)} ${it.second}" }
            if (ret == "void") { ins("call void @${q(name)}($a)"); "" } else t().also { ins("$it = call ${rz(ret)} @${q(name)}($a)") }
        }
        is XRt -> {
            val args = x.args.map { it.ty.zonk().repr() to emitX(it) }.filter { it.first != "void" }
            // Array indexing is emitted in place, so that Clang can optimise the loop around it.
            when (x.name) {
                "nv_yield" -> {
                    if (!coroutine) error("yield outside the body of a generator function")
                    ins("store i64 ${args[0].second}, ptr %coro.promise")
                    suspend(); ""
                }
                "nv_array_get" -> t().also { ins("$it = load i64, ptr ${elementOf(x, args[0].second, args[1].second)}${tbaa("elem")}") }
                "nv_array_set" -> { ins("store i64 ${args[2].second}, ptr ${elementOf(x, args[0].second, args[1].second)}${tbaa("elem")}"); "" }
                "nv_array_len" -> arrayLength(args[0].second)
                "nv_array_check_span" -> {
                    // The runtime function is called only to report a span that is out of range.
                    val (a, from, n) = args.map { it.second }
                    val len = t(); ins("$len = load i64, ptr ${wordPtr(a, 2)}${word(2)}")
                    val end = t(); ins("$end = add i64 $from, $n")
                    val low = t(); ins("$low = icmp sge i64 $from, 0")
                    val high = t(); ins("$high = icmp sle i64 $end, $len")
                    val ok = t(); ins("$ok = and i1 $low, $high")
                    val inside = label("inb"); val outside = label("oob")
                    condBr(ok, inside, outside)
                    startBlock(outside)
                    call(x.name, "void", args)
                    br(inside)
                    startBlock(inside)
                    ""
                }
                else -> call(x.name, x.ty.repr(), args, x.noreturn)
            }
        }
        is XCallClosure -> {
            val f = emitX(x.f)
            val args = x.args.map { toWord(emitX(it), it.ty.zonk().repr()) }
            val fp = t(); ins("$fp = load ptr, ptr ${wordPtr(f, 2)}${word(2)}")
            t().also { ins("$it = call i64 $fp(${(listOf("ptr $f") + args.map { a -> "i64 $a" }).joinToString(", ")})") }
        }
        is XCallDyn -> {
            val o = emitX(x.recv)
            val args = x.args.map { toWord(emitX(it), it.ty.zonk().repr()) }
            val fp = call("nv_method", "ptr", listOf("ptr" to o, "ptr" to cstr(x.sel)))
            t().also { ins("$it = call i64 $fp(${(listOf("ptr $o") + args.map { a -> "i64 $a" }).joinToString(", ")})") }
        }
        is XLoad -> { val o = emitX(x.obj); t().also { ins("$it = load i64, ptr ${wordPtr(o, x.index)}${word(x.index)}") } }
        is XConv -> emitConv(x)
        is XBin -> emitBin(x)
        is XNeg -> { val v = emitX(x.x); if (x.x.ty.zonk().repr() == "double") t().also { ins("$it = fneg double $v") } else if (checksInt(x.x.ty.zonk().head())) overflowing("ssub", "0", v).first else t().also { ins("$it = sub i64 0, $v") } }
        is XNot -> { val v = emitX(x.x); t().also { ins("$it = xor i1 $v, true") } }
        is XBitNot -> { val v = emitX(x.x); t().also { ins("$it = xor i64 $v, -1") } }
        is XIf -> {
            val r = x.ty.zonk().repr()
            val slot = if (r == "void") null else "%if.${uid++}".also { allocas.appendLine("  $it = alloca $r") }
            val c = emitX(x.c)
            val a = label("ift"); val b = label("iff"); val e = label("ifend")
            condBr(c, a, b)
            // A branch that leaves (a `→` on the right of `??`) has no value to store.
            startBlock(a); val va = emitX(x.a); if (slot != null && !terminated && va != "") ins("store $r $va, ptr $slot"); br(e)
            startBlock(b); val vb = emitX(x.b); if (slot != null && !terminated && vb != "") ins("store $r $vb, ptr $slot"); br(e)
            startBlock(e)
            if (slot == null) "" else t().also { ins("$it = load $r, ptr $slot") }
        }
        is XBlock -> { x.stmts.forEach { emitStmt(it) }; emitX(x.result) }
        is XIsNull -> { val v = emitX(x.x); t().also { ins("$it = icmp eq ptr $v, null") } }
        is XClosure -> {
            val c = call("nv_closure_new", "ptr", listOf("ptr" to thunkOf(x.fn), "i64" to x.captures.size.toString()))
            x.captures.forEachIndexed { i, v ->
                val cell = t(); ins("$cell = load ptr, ptr ${slotOf(v)}")
                val w = t(); ins("$w = ptrtoint ptr $cell to i64")
                ins("store i64 $w, ptr ${wordPtr(c, 4 + i)}${word(4 + i)}")
            }
            c
        }
        is XFnRef -> call("nv_closure_new", "ptr", listOf("ptr" to thunkOf(x.fn), "i64" to "0"))
        is XTypeInfo -> "@${q(x.cls.llvmName)}"
        is XEnumDesc -> "@${q(x.e.llvmName)}"
        is XSym -> "@${x.name}"
        is XSel -> cstr(x.name)
        is XDescArray -> {
            val name = "@.da.${descArrays.size}"
            val items = x.items.map { emitX(it) }
            descArrays += name
            globals.appendLine("$name = private constant [${items.size} x ptr] [${items.joinToString(", ") { "ptr $it" }}]")
            name
        }
        is XAsm -> emitAsm(x)
        is XPrim -> emitPrim(x)
        is XLazy -> emitX(x.force())
    }

    private fun floatLit(v: Double): String = when {
        v.isNaN() -> "0x7FF8000000000000"
        v == Double.POSITIVE_INFINITY -> "0x7FF0000000000000"
        v == Double.NEGATIVE_INFINITY -> "0xFFF0000000000000"
        else -> "0x%016X".format(java.lang.Double.doubleToRawLongBits(v))
    }

    private fun emitConv(x: XConv): String {
        val v = emitX(x.x)
        val from = x.x.ty.zonk().repr(); val to = x.ty.zonk().repr()
        return when (x.kind) {
            Conv.TO_WORD -> toWord(v, from)
            Conv.FROM_WORD -> fromWord(v, to)
            Conv.INT_TO_FLOAT -> if (from == "double") v else t().also { ins("$it = sitofp i64 $v to double") }
            Conv.FLOAT_TO_INT -> if (from == "i64") v else t().also { ins("$it = fptosi double $v to i64") }
            Conv.RETYPE -> if (from == to) v else fromWord(toWord(v, from), to)
        }
    }

    private fun emitBin(x: XBin): String {
        val lt = x.l.ty.zonk().head()
        val r = x.l.ty.zonk().repr()
        val a = emitX(x.l); val b = emitX(x.r)
        fun cmp(pred: String, ty: String = r) = t().also { ins("$it = ${if (ty == "double") "fcmp" else "icmp"} $pred $ty $a, $b") }
        fun arith(op: String) = t().also { ins("$it = $op $r $a, $b") }
        if (lt is TVec) return when (x.op) {
            BinaryOp.PLUS -> arith(if (lt.float) "fadd" else "add"); BinaryOp.MINUS -> arith(if (lt.float) "fsub" else "sub")
            BinaryOp.STAR -> arith(if (lt.float) "fmul" else "mul"); BinaryOp.SLASH -> arith("fdiv")
            else -> error("operator ${x.op} is not defined on ${lt.name}")
        }
        if (lt == TStr) return when (x.op) {
            BinaryOp.PLUS -> call("nv_str_concat", "ptr", listOf("ptr" to a, "ptr" to b))
            BinaryOp.EQ -> call("nv_str_eq", "i1", listOf("ptr" to a, "ptr" to b))
            BinaryOp.NEQ -> { val e = call("nv_str_eq", "i1", listOf("ptr" to a, "ptr" to b)); t().also { ins("$it = xor i1 $e, true") } }
            BinaryOp.LT, BinaryOp.GT, BinaryOp.LEQ, BinaryOp.GEQ -> {
                val c = call("nv_str_cmp", "i64", listOf("ptr" to a, "ptr" to b))
                val p = when (x.op) { BinaryOp.LT -> "slt"; BinaryOp.GT -> "sgt"; BinaryOp.LEQ -> "sle"; else -> "sge" }
                t().also { ins("$it = icmp $p i64 $c, 0") }
            }
            else -> error("operator ${x.op} is not defined on str")
        }
        return when (r) {
            "double" -> when (x.op) {
                BinaryOp.PLUS -> arith("fadd"); BinaryOp.MINUS -> arith("fsub"); BinaryOp.STAR -> arith("fmul")
                BinaryOp.SLASH -> arith("fdiv"); BinaryOp.MOD -> arith("frem")
                BinaryOp.INT_DIV -> { val d = arith("fdiv"); declare("llvm.floor.f64", "double", listOf("double")); t().also { ins("$it = call double @llvm.floor.f64(double $d)") } }
                BinaryOp.POWER -> { declare("llvm.pow.f64", "double", listOf("double", "double")); t().also { ins("$it = call double @llvm.pow.f64(double $a, double $b)") } }
                BinaryOp.EQ -> cmp("oeq"); BinaryOp.NEQ -> cmp("une"); BinaryOp.LT -> cmp("olt")
                BinaryOp.GT -> cmp("ogt"); BinaryOp.LEQ -> cmp("ole"); BinaryOp.GEQ -> cmp("oge")
                else -> error("operator ${x.op} is not defined on float")
            }
            "i1" -> when (x.op) {
                BinaryOp.EQ -> cmp("eq"); BinaryOp.NEQ -> cmp("ne")
                BinaryOp.AND, BinaryOp.BIT_AND -> arith("and"); BinaryOp.OR, BinaryOp.BIT_OR -> arith("or"); BinaryOp.BIT_XOR -> arith("xor")
                else -> error("operator ${x.op} is not defined on bool")
            }
            "ptr" -> when (x.op) {
                BinaryOp.EQ -> cmp("eq"); BinaryOp.NEQ -> cmp("ne")
                else -> error("operator ${x.op} is not defined on ${lt.show()}")
            }
            else -> when (x.op) {
                BinaryOp.PLUS -> if (checksInt(lt)) overflowing("sadd", a, b).first else arith("add")
                BinaryOp.MINUS -> if (checksInt(lt)) overflowing("ssub", a, b).first else arith("sub")
                BinaryOp.STAR -> if (checksInt(lt)) overflowing("smul", a, b).first else arith("mul")
                BinaryOp.INT_DIV, BinaryOp.SLASH -> call("nv_idiv", "i64", listOf("i64" to a, "i64" to b))
                BinaryOp.MOD -> call("nv_imod", "i64", listOf("i64" to a, "i64" to b))
                BinaryOp.POWER -> call(if (checksInt(lt)) "nv_ipow_checked" else "nv_ipow", "i64", listOf("i64" to a, "i64" to b))
                BinaryOp.BIT_AND -> arith("and"); BinaryOp.BIT_OR -> arith("or"); BinaryOp.BIT_XOR -> arith("xor")
                BinaryOp.LSHIFT -> arith("shl"); BinaryOp.RSHIFT -> arith("ashr")
                BinaryOp.EQ -> cmp("eq"); BinaryOp.NEQ -> cmp("ne"); BinaryOp.LT -> cmp("slt")
                BinaryOp.GT -> cmp("sgt"); BinaryOp.LEQ -> cmp("sle"); BinaryOp.GEQ -> cmp("sge")
                else -> error("operator ${x.op} is not defined on int")
            }
        }
    }

    /** Pointer and SIMD operations, emitted inline. */
    /** True where `--checked` applies: arithmetic on `int`, not on a `char` or an enum, which share its representation. */
    private fun checksInt(t: Ty) = program.checked && t == TInt

    /**
     * `a op b` by one of LLVM's `with.overflow` intrinsics ([op] is `sadd`, `ssub` or `smul`). Gives
     * the result and the flag; with [panic], which is what `--checked` wants, a set flag ends the program.
     */
    private fun overflowing(op: String, a: String, b: String, panic: Boolean = true): Pair<String, String> {
        val fn = "llvm.$op.with.overflow.i64"
        declare(fn, "{ i64, i1 }", listOf("i64", "i64"))
        val pair = t(); ins("$pair = call { i64, i1 } @$fn(i64 $a, i64 $b)")
        val v = t(); ins("$v = extractvalue { i64, i1 } $pair, 0")
        val o = t(); ins("$o = extractvalue { i64, i1 } $pair, 1")
        if (panic) {
            val bad = label("ovf"); val ok = label("fits")
            condBr(o, bad, ok)
            startBlock(bad); ins("call void @nv_overflow()"); ins("unreachable"); terminated = true
            declare("nv_overflow", "void", emptyList())
            startBlock(ok)
        }
        return v to o
    }

    private fun emitPrim(x: XPrim): String {
        val a = x.args.map { emitX(it) }
        fun elemLl(code: String) = TPtr(code).llvm
        /** Pointer to the first element of an array object: the `data` field. */
        fun arrayData(arr: String) = t().also { ins("$it = load ptr, ptr ${wordPtr(arr, 4)}${word(4)}") }
        return when (x.op) {
            // The wrapping and the overflow-testing forms: what they do does not depend on `--checked`.
            "int.wadd" -> t().also { ins("$it = add i64 ${a[0]}, ${a[1]}") }
            "int.wsub" -> t().also { ins("$it = sub i64 ${a[0]}, ${a[1]}") }
            "int.wmul" -> t().also { ins("$it = mul i64 ${a[0]}, ${a[1]}") }
            "int.oadd" -> overflowing("sadd", a[0], a[1], panic = false).second
            "int.osub" -> overflowing("ssub", a[0], a[1], panic = false).second
            "int.omul" -> overflowing("smul", a[0], a[1], panic = false).second
            "int.ctpop", "int.bswap" -> {
                val fn = "llvm.${x.op.removePrefix("int.")}.i64"
                declare(fn, "i64", listOf("i64"))
                t().also { ins("$it = call i64 @$fn(i64 ${a[0]})") }
            }
            "int.ctlz", "int.cttz" -> {
                // The second argument says that zero is an ordinary input: the answer is then 64.
                val fn = "llvm.${x.op.removePrefix("int.")}.i64"
                declare(fn, "i64", listOf("i64", "i1"))
                t().also { ins("$it = call i64 @$fn(i64 ${a[0]}, i1 false)") }
            }
            "int.mulhigh" -> {
                // The upper half of the signed 128-bit product.
                val l = t(); ins("$l = sext i64 ${a[0]} to i128")
                val r = t(); ins("$r = sext i64 ${a[1]} to i128")
                val p = t(); ins("$p = mul i128 $l, $r")
                val h = t(); ins("$h = ashr i128 $p, 64")
                t().also { ins("$it = trunc i128 $h to i64") }
            }
            "ptr.load" -> {
                val ll = elemLl(x.extra)
                val g = t(); ins("$g = getelementptr $ll, ptr ${a[0]}, i64 ${a[1]}")
                val v = t(); ins("$v = load $ll, ptr $g, align 1")
                when (x.extra) {
                    "i64", "f64" -> v
                    "f32" -> t().also { ins("$it = fpext float $v to double") }
                    "u8", "u32" -> t().also { ins("$it = zext $ll $v to i64") }
                    else -> t().also { ins("$it = sext $ll $v to i64") }
                }
            }
            "ptr.store" -> {
                val ll = elemLl(x.extra)
                val g = t(); ins("$g = getelementptr $ll, ptr ${a[0]}, i64 ${a[1]}")
                val v = when (x.extra) {
                    "i64", "f64" -> a[2]
                    "f32" -> t().also { ins("$it = fptrunc double ${a[2]} to float") }
                    else -> t().also { ins("$it = trunc i64 ${a[2]} to $ll") }
                }
                ins("store $ll $v, ptr $g, align 1"); ""
            }
            "ptr.offset" -> t().also { ins("$it = getelementptr ${elemLl(x.extra)}, ptr ${a[0]}, i64 ${a[1]}") }
            "array.data" -> arrayData(a[0])
            "str.data" -> wordPtr(a[0], 3)
            "vec.make" -> {
                val v = x.ty as TVec
                var acc = "poison"
                a.forEachIndexed { i, e -> val n = t(); ins("$n = insertelement ${v.llvm} $acc, ${v.lane} $e, i32 $i"); acc = n }
                acc
            }
            "vec.splat" -> {
                val v = x.ty as TVec
                val one = t(); ins("$one = insertelement ${v.llvm} poison, ${v.lane} ${a[0]}, i32 0")
                t().also { ins("$it = shufflevector ${v.llvm} $one, ${v.llvm} poison, <${v.lanes} x i32> zeroinitializer") }
            }
            "vec.load" -> {
                val v = x.ty as TVec
                val g = t(); ins("$g = getelementptr i64, ptr ${arrayData(a[0])}, i64 ${a[1]}")
                t().also { ins("$it = load ${v.llvm}, ptr $g, align 8") }
            }
            "vec.store" -> {
                val v = x.args[0].ty.zonk().head() as TVec
                val g = t(); ins("$g = getelementptr i64, ptr ${arrayData(a[1])}, i64 ${a[2]}")
                ins("store ${v.llvm} ${a[0]}, ptr $g, align 8"); ""
            }
            "vec.get" -> { val v = x.args[0].ty.zonk().head() as TVec; t().also { ins("$it = extractelement ${v.llvm} ${a[0]}, i64 ${a[1]}") } }
            // An element of a Buffer<f32x4>, lane by lane: the runtime checks the index.
            "buf.get4" -> {
                var acc = "poison"
                for (k in 0 until 4) {
                    val lane = call("nv_buffer_get_lane", "double", listOf("ptr" to a[0], "i64" to a[1], "i64" to "$k"))
                    val n = t(); ins("$n = insertelement <4 x double> $acc, double $lane, i32 $k"); acc = n
                }
                acc
            }
            "buf.set4" -> {
                for (k in 0 until 4) {
                    val lane = t(); ins("$lane = extractelement <4 x double> ${a[2]}, i32 $k")
                    call("nv_buffer_set_lane", "void", listOf("ptr" to a[0], "i64" to a[1], "i64" to "$k", "double" to lane))
                }
                ""
            }
            "vec.reduce" -> {
                val v = x.args[0].ty.zonk().head() as TVec
                val (name, start) = when (x.extra) {
                    "add" -> (if (v.float) "fadd" else "add") to "0.0"
                    "mul" -> (if (v.float) "fmul" else "mul") to "1.0"
                    "min" -> (if (v.float) "fmin" else "smin") to null
                    else -> (if (v.float) "fmax" else "smax") to null
                }
                val fn = "llvm.vector.reduce.$name.${v.mangled}"
                // The float sum and product take a start value and may be reassociated across lanes.
                if (v.float && start != null) {
                    declare(fn, v.lane, listOf(v.lane, v.llvm))
                    t().also { ins("$it = call reassoc ${v.lane} @$fn(${v.lane} $start, ${v.llvm} ${a[0]})") }
                } else {
                    declare(fn, v.lane, listOf(v.llvm))
                    t().also { ins("$it = call ${v.lane} @$fn(${v.llvm} ${a[0]})") }
                }
            }
            else -> error("unknown primitive ${x.op}")
        }
    }

    /**
     * Inline assembly. `$name` in the template refers to an input operand and
     * `$out` to the result; each is bound to a register chosen by LLVM.
     */
    private fun emitAsm(x: XAsm): String {
        val ins = x.inputs.map { (_, e) -> e.ty.zonk().repr() to emitX(e) }
        var template = x.template
        val hasOut = x.output != null && x.ty.repr() != "void"
        var n = 0
        // `$name` and `${name:m}` become LLVM's positional `$0` and `${0:m}`.
        fun bind(name: String) {
            val k = n++
            template = template.replace("\${$name:", "\${$k:").replace(Regex("\\$" + name + "(?![A-Za-z0-9_])"), Regex.escapeReplacement("\$$k"))
        }
        if (hasOut) bind("out")
        for ((name, _) in x.inputs) bind(name)
        // Integers go in general registers; floats in vector registers, whose class letter depends on the target.
        val fpReg = if (program.targetArch.contains("arm") || program.targetArch.contains("aarch")) "w" else "x"
        fun reg(r: String) = if (r == "double") fpReg else "r"
        val constraints = mutableListOf<String>()
        if (hasOut) constraints += "=&" + reg(x.ty.repr())
        ins.forEach { constraints += reg(it.first) }
        x.clobbers.forEach { constraints += "~{$it}" }
        val (enc, _) = bytes(template)
        val retTy = if (hasOut) x.ty.repr() else "void"
        val args = ins.joinToString(", ") { "${it.first} ${it.second}" }
        val callee = "$retTy asm sideeffect \"$enc\", \"${constraints.joinToString(",")}\""
        return if (hasOut) t().also { ins("$it = call $callee($args)") } else { ins("call $callee($args)"); "" }
    }

    companion object {
        private const val DI_UNIT = 0
        private const val DI_FN_TYPE = 3
        val RUNTIME_GLOBALS = listOf(
            "nv_type_str", "nv_type_array", "nv_type_map", "nv_type_box", "nv_type_result", "nv_type_tuple",
            "nv_type_closure", "nv_type_cell",
            "nv_desc_int", "nv_desc_float", "nv_desc_bool", "nv_desc_unit", "nv_desc_ref", "nv_desc_char",
            "nv_desc_struct", "nv_desc_fn", "nv_desc_opt",
        )
    }
}
