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

    private class Loop(val label: String?, val contLabel: String, val endLabel: String, val depth: Int)

    /**
     * What is known of the function being emitted and of nothing else. A function starts with a new
     * one (`emitFn`, `emitThunk`), so what one function left behind is never what the next one
     * finds, and a field added here needs no line anywhere to be reset.
     */
    private class PerFn {
        var body = StringBuilder()
        var allocas = StringBuilder()
        var tmp = 0
        var lbl = 0
        var terminated = false
        val slots = HashMap<Var, String>()
        var retRepr = "void"
        val loops = ArrayDeque<Loop>()
        val deferScopes = ArrayDeque<MutableList<List<S>>>()
        /** The DISubprogram of the function, or -1. */
        var diScope = -1
        /** `, !dbg !n` for the line being emitted, or nothing. */
        var dbg = ""
        var curLine = 0
        var curFile: String? = null
        /** While the unchecked copy of a loop is emitted: the indexing nodes checked in front of it, and their storage. */
        var hoisted: Map<XRt, String> = emptyMap()
        /** The postconditions of the function; cleared while they are themselves emitted. */
        var exit: FnExit? = null
        /**
         * True while the function has a frame in the record of calls in progress.
         * The frame is { the caller's frame, the function's name and file, the line reached }: it is
         * linked in on entry, unlinked before every `ret`, and read by `nv_panic` in the runtime.
         */
        var traced = false
        /**
         * True while the body of a generator function is being emitted. It is an LLVM coroutine: Clang
         * turns it into a function that allocates a frame for its variables (on the collected heap) and
         * returns it, and one that the runtime calls to run the body up to its next `yield`
         * (`gen_pull` in nv_conc.c). The value yielded is left in `%coro.promise`.
         */
        var coroutine = false
        var traceWhere = ""
        /**
         * True while a function that returns a boxed `T?` is emitted in its second form, `<name>$into`: it
         * returns whether there is a value and writes the value through its last parameter, `%into.out`.
         */
        var intoForm = false
    }
    private var now = PerFn()
    private var body: StringBuilder get() = now.body; set(v) { now.body = v }
    private var allocas: StringBuilder get() = now.allocas; set(v) { now.allocas = v }
    private var tmp: Int get() = now.tmp; set(v) { now.tmp = v }
    private var lbl: Int get() = now.lbl; set(v) { now.lbl = v }
    private var terminated: Boolean get() = now.terminated; set(v) { now.terminated = v }
    private var retRepr: String get() = now.retRepr; set(v) { now.retRepr = v }
    private var diScope: Int get() = now.diScope; set(v) { now.diScope = v }
    private var dbg: String get() = now.dbg; set(v) { now.dbg = v }
    private var curLine: Int get() = now.curLine; set(v) { now.curLine = v }
    private var curFile: String? get() = now.curFile; set(v) { now.curFile = v }
    private var hoisted: Map<XRt, String> get() = now.hoisted; set(v) { now.hoisted = v }
    private var exit: FnExit? get() = now.exit; set(v) { now.exit = v }
    private var traced: Boolean get() = now.traced; set(v) { now.traced = v }
    private var coroutine: Boolean get() = now.coroutine; set(v) { now.coroutine = v }
    private var traceWhere: String get() = now.traceWhere; set(v) { now.traceWhere = v }
    private var intoForm: Boolean get() = now.intoForm; set(v) { now.intoForm = v }
    private val slots get() = now.slots
    private val loops get() = now.loops
    private val deferScopes get() = now.deferScopes

    private val defined = HashSet<String>()
    /** Small functions the emitter writes for itself, once in a module, by name. */
    private val helpers = LinkedHashMap<String, String>()

    fun emit(): String {
        program.fns.forEach { fnByInfo[it.info] = it; defined += it.info.llvmName }
        if (program.debugInfo) debugPrelude(
            program.fns.firstOrNull { it.info === program.main }?.file ?: program.fns.firstNotNullOfOrNull { it.file } ?: "program.nv")
        program.fns.forEach { emitFn(it); if (it.info.into && !it.coroutine) emitFn(it, into = true) }
        emitGlobalInit()
        if (program.packageInit == null) emitMain()
        program.enums.forEach { if (it.external) globals.appendLine("@${q(it.llvmName)} = external constant { i64, ptr, i64 }") else emitEnumDesc(it) }
        program.classes.forEach { if (it.external) globals.appendLine("@${q(it.llvmName)} = external constant ${Layout.TYPE}") else emitTypeInfo(it) }
        // Method tables, closures and function references have asked for word-ABI entry points by now.
        while (true) {
            val next = thunksNeeded.firstOrNull { it !in thunksDone } ?: break
            emitThunk(next)
        }
        for (g in program.globals) {
            val r = g.ty.repr()      // a struct in a global is in its box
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
        structTypes.values.forEach { sb.appendLine(it) }
        sb.append(globals).appendLine()
        declares.values.forEach { sb.appendLine(it) }
        sb.appendLine().append(out)
        helpers.values.forEach { sb.appendLine(it) }
        if (program.debugInfo && metadata.isNotEmpty()) sb.appendLine("!llvm.dbg.cu = !{!$DI_UNIT}").appendLine("!llvm.module.flags = !{!1, !2}")
        metadata.forEachIndexed { i, m -> sb.appendLine("!$i = $m") }
        return sb.toString()
    }

    // ── names and constants ───────────────────────────────────────────────

    private fun q(name: String) = if (name.all { it.isLetterOrDigit() || it == '_' || it == '.' || it == '$' }) name else "\"${name.replace("\\", "\\5C").replace("\"", "\\22")}\""
    private fun zero(r: String) = when { r == "ptr" -> "null"; r == "double" -> "0.0"; r == "i1" -> "false"; r.startsWith("<") || r.startsWith("%") -> "zeroinitializer"; else -> "0" }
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
        TInt -> "@nv_desc_int"
        TWord, is TParam, is TMeta -> "@nv_desc_word"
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

    private fun md(text: String): Int { metadata += text; return metadata.size - 1 }
    private val diTypes = DebugTypes(::md, { id, text -> metadata[id] = text }, ::isValue)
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
        val type = (if (descriptor) diTypes.rawPointer else if (!v.boxed && structOf(v.ty) != null) diTypes.value(v.ty) else diTypes.of(v.ty)) ?: return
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
        else -> if (r.startsWith("<")) simdEscape() else if (r.startsWith("%")) { val b = box(v, structByRep.getValue(r)); t().also { ins("$it = ptrtoint ptr $b to i64") } } else "0"
    }

    private fun simdEscape(): Nothing = throw ElabError(
        "a SIMD vector lives in registers: it cannot be stored in an array, a field or a captured variable, or passed where a generic value is expected; use .store or .toArray",
        if (curLine > 0) nv.compiler.lexer.SourceLocation(0, curLine, 1).let { nv.compiler.lexer.SourceSpan(it, it) } else null, curFile)

    private fun fromWord(v: String, r: String): String = when (r) {
        "i64" -> v
        "double" -> t().also { ins("$it = bitcast i64 $v to double") }
        "i1" -> t().also { ins("$it = trunc i64 $v to i1") }
        "ptr" -> t().also { ins("$it = inttoptr i64 $v to ptr") }
        else -> if (r.startsWith("<")) simdEscape() else if (r.startsWith("%")) { val p = t(); ins("$p = inttoptr i64 $v to ptr"); unbox(p, structByRep.getValue(r)) } else ""
    }

    // ── structs as values ─────────────────────────────────────────────────

    /**
     * A struct is a value (ADR-008): in a local, a parameter and a result it is an LLVM aggregate of
     * its fields, which the optimiser takes apart into registers. Where a word is wanted (an array
     * element, a field of an object, a map, a captured variable, a global, a generic or `any`
     * value, a `T?`) it is a *box*: the heap object a struct always was, made by [toWord] and read
     * by [fromWord]. A box is never changed once made, so two places may hold the same one; to
     * change a field of a struct that is in a box, the struct is taken out, changed and put back
     * ([Place]). A struct that contains itself, or has a struct above or below it, stays a reference.
     */
    private val valueStructs = HashMap<ClassInfo, Boolean>()
    private fun isValue(c: ClassInfo): Boolean = valueStructs.getOrPut(c) {
        fun inside(of: ClassInfo, seen: HashSet<ClassInfo>): Boolean = of.fields.any { f ->
            val s = (f.ty.zonk().head() as? TClass)?.info
            s != null && s.isValueType && (s === c || (seen.add(s) && inside(s, seen)))
        }
        c.isValueType && c.parent == null && c.subclasses.isEmpty() && !inside(c, HashSet())
    }
    private fun structOf(ty: Ty): ClassInfo? = (ty.zonk().head() as? TClass)?.info?.takeIf { isValue(it) }
    /** The struct a `T?` of one holds, in its box. */
    private fun heldStruct(ty: Ty): ClassInfo? = (ty.zonk().head() as? TNullable)?.inner?.let { structOf(it) }

    private val structTypes = LinkedHashMap<String, String>()
    private val structByRep = HashMap<String, ClassInfo>()
    private fun structRep(c: ClassInfo): String {
        val name = "%" + q("nv.S.${c.sym}")
        if (structByRep.put(name, c) == null) {
            structTypes[name] = ""
            structTypes[name] = "$name = type { ${c.fields.joinToString(", ") { fieldRep(it) }} }"
        }
        return name
    }
    private fun fieldRep(f: FieldInfo): String = f.ty.rep().let { if (it == "void") "i64" else it }
    /** The LLVM type of a value of this type as the emitter holds it: [repr], but a struct is its aggregate. */
    private fun Ty.rep(): String = structOf(this)?.let { structRep(it) } ?: repr()
    private fun fieldAt(addr: String, c: ClassInfo, k: Int) = t().also { ins("$it = getelementptr ${structRep(c)}, ptr $addr, i32 0, i32 $k") }

    /**
     * [v], which has the representation [from], where [to] is wanted. The two differ only for a
     * struct, where the elaborator sees one type and here there are two forms: a struct given
     * where a reference is taken (an interface, `any`, a `T?`) goes into its box, and back.
     */
    private fun fit(v: String, from: String, to: String): String = when {
        from == to || v == "" -> v
        from.startsWith("%") && to == "ptr" -> box(v, structByRep.getValue(from))
        from == "ptr" && to.startsWith("%") -> unbox(v, structByRep.getValue(to))
        else -> v
    }

    /** A function of the module's own, written once: [write] emits its body with the instruction helpers. */
    private fun helper(name: String, signature: String, write: () -> Unit) {
        if (name in helpers) return
        helpers[name] = ""
        val saved = now
        now = PerFn()
        write()
        val text = "define internal $signature {\nentry:\n$allocas$body}\n"
        now = saved
        helpers[name] = text
    }

    /** The struct [v] as an object on the heap. */
    private fun box(v: String, c: ClassInfo): String {
        val r = structRep(c); val f = "nv.box.${c.sym}"
        helper(f, "ptr @${q(f)}($r %v)") {
            val p = call("nv_new", "ptr", listOf("ptr" to "@${q(c.llvmName)}"))
            c.fields.forEachIndexed { k, field ->
                if (field.ty.rep() == "void") return@forEachIndexed
                val x = t(); ins("$x = extractvalue $r %v, $k")
                ins("store i64 ${toWord(x, fieldRep(field))}, ptr ${wordPtr(p, Layout.FIELDS + k)}${word(Layout.FIELDS + k)}")
            }
            ins("ret ptr $p")
        }
        return t().also { ins("$it = call ptr @${q(f)}($r $v)") }
    }

    /** The struct that the object [p] holds. */
    private fun unbox(p: String, c: ClassInfo): String {
        val r = structRep(c); val f = "nv.unbox.${c.sym}"
        helper(f, "$r @${q(f)}(ptr %p)") {
            var v = "zeroinitializer"
            c.fields.forEachIndexed { k, field ->
                if (field.ty.rep() == "void") return@forEachIndexed
                val w = t(); ins("$w = load i64, ptr ${wordPtr("%p", Layout.FIELDS + k)}${word(Layout.FIELDS + k)}")
                val x = fromWord(w, fieldRep(field))
                v = t().also { ins("$it = insertvalue $r $v, ${fieldRep(field)} $x, $k") }
            }
            ins("ret $r $v")
        }
        return t().also { ins("$it = call $r @${q(f)}(ptr $p)") }
    }

    /** Where a struct is, for code that reads or changes it there. */
    private sealed class Place
    /** In memory as itself: a local, or a field of one. */
    private class Slot(val addr: String) : Place()
    /** In a box that the word (or pointer) at [addr] holds: a field of an object, an array element, a captured variable, a global, a `T?`. */
    private class Held(val addr: String, val word: Boolean, val tag: String) : Place() { var temp = "" }
    /** Field [index] of the struct at [of], which is itself in a box. */
    private class Part(val of: Place, val owner: ClassInfo, val index: Int) : Place()
    /** Nowhere: a value that was computed. A change to it is seen by nobody. */
    private class Copy(val value: String) : Place()

    private fun held(addr: String, word: Boolean, tag: String = ""): Held = Held(addr, word, tag)
    private fun cellOf(v: Var): Held {
        val c = t(); ins("$c = load ptr, ptr ${slotOf(v)}")
        return held(wordPtr(c, Layout.CELL_VALUE), true, word(Layout.CELL_VALUE))
    }

    /** Where the struct [x] is. What the place is made of (an object, an index) is computed here, once. */
    private fun placeOf(x: X, c: ClassInfo): Place {
        val value = structOf(x.ty) != null
        when (x) {
            is XLazy -> return placeOf(x.force(), c)
            is XLocal -> return if (x.v.boxed) cellOf(x.v) else if (value) Slot(slotOf(x.v)) else held(slotOf(x.v), false)
            is XGlobal -> return held("@${q(x.g.llvmName)}", false)
            is XBlock -> { x.stmts.forEach { emitStmt(it) }; return placeOf(x.result, c) }
            is XConv -> if (x.kind == Conv.RETYPE && (structOf(x.x.ty) != null || heldStruct(x.x.ty) != null)) return placeOf(x.x, c)
            else if (x.kind == Conv.FROM_WORD && value) {
                var w = x.x
                while (w is XLazy) w = w.force()
                if (w is XLoad) {
                    val owner = structOf(w.obj.ty) ?: heldStruct(w.obj.ty)
                    val k = w.index - Layout.FIELDS
                    if (owner == null) return held(wordPtr(emitX(w.obj), w.index), true, word(w.index))
                    // A field that is a struct by its declaration is part of its owner; one of a type parameter is a word that holds a box.
                    val inline = fieldRep(owner.fields[k]).startsWith("%")
                    val p = placeOf(w.obj, owner)
                    when (p) {
                        is Slot -> return if (inline) Slot(fieldAt(p.addr, owner, k)) else held(fieldAt(p.addr, owner, k), fieldRep(owner.fields[k]) == "i64")
                        is Copy -> if (inline) return Copy(t().also { ins("$it = extractvalue ${structRep(owner)} ${p.value}, $k") })
                        else -> if (inline) return Part(p, owner, k)
                    }
                    return Copy(fieldFrom(p, owner, k, structRep(c)))
                }
                if (w is XRt && w.name == "nv_array_get") {
                    val a = emitX(w.args[0]); val i = emitX(w.args[1])
                    return held(elementOf(w, a, i), true, tbaa("elem"))
                }
            }
            else -> {}
        }
        val v = emitX(x)
        return Copy(if (value) v else unbox(v, c))
    }

    private fun boxAt(p: Held): String {
        if (!p.word) return t().also { ins("$it = load ptr, ptr ${p.addr}") }
        val w = t(); ins("$w = load i64, ptr ${p.addr}${p.tag}")
        return t().also { ins("$it = inttoptr i64 $w to ptr") }
    }
    private fun scratch(c: ClassInfo): String = "%s.${uid++}".also { allocas.appendLine("  $it = alloca ${structRep(c)}") }

    /** The address of the struct at [p], to read or change: itself, or a copy taken out of its box that [leave] puts back. */
    private fun enter(p: Place, c: ClassInfo): String = when (p) {
        is Slot -> p.addr
        is Copy -> scratch(c).also { ins("store ${structRep(c)} ${p.value}, ptr $it") }
        is Held -> scratch(c).also { p.temp = it; ins("store ${structRep(c)} ${unbox(boxAt(p), c)}, ptr $it") }
        is Part -> fieldAt(enter(p.of, p.owner), p.owner, p.index)
    }

    /** After a change made at [enter]'s address: a struct that was in a box is put back, in a new box. */
    private fun leave(p: Place, c: ClassInfo) {
        when (p) {
            is Held -> {
                val v = t(); ins("$v = load ${structRep(c)}, ptr ${p.temp}")
                val b = box(v, c)
                if (p.word) { val w = t(); ins("$w = ptrtoint ptr $b to i64"); ins("store i64 $w, ptr ${p.addr}${p.tag}") }
                else ins("store ptr $b, ptr ${p.addr}")
            }
            is Part -> leave(p.of, p.owner)
            is Slot, is Copy -> {}
        }
    }

    /** Field [k] of the struct [obj], as a value of the representation [want]. */
    private fun structField(obj: X, c: ClassInfo, k: Int, want: String): String = fieldFrom(placeOf(obj, c), c, k, want)
    private fun fieldFrom(p: Place, c: ClassInfo, k: Int, want: String): String {
        val fr = fieldRep(c.fields[k])
        val v = when (p) {
            is Slot -> t().also { ins("$it = load $fr, ptr ${fieldAt(p.addr, c, k)}") }
            is Copy -> t().also { ins("$it = extractvalue ${structRep(c)} ${p.value}, $k") }
            is Held -> {
                // One word of the box: the rest of the struct is not needed.
                val w = t(); ins("$w = load i64, ptr ${wordPtr(boxAt(p), Layout.FIELDS + k)}${word(Layout.FIELDS + k)}")
                fromWord(w, fr)
            }
            is Part -> t().also { ins("$it = load $fr, ptr ${fieldAt(enter(p, c), c, k)}") }
        }
        return if (fr == want) v else fromWord(toWord(v, fr), want)
    }

    /** True for a method of a struct: it is given the address of the struct it is called on, so that what it changes is changed there. */
    private fun byAddress(f: FnInfo): Boolean = f.hasSelf && f.cSymbol == null && f.owner?.let { isValue(it) } == true

    /** Whether a method of a struct changes the struct it is called on; one whose body is elsewhere may. */
    private val selfChanged = HashMap<FnInfo, Boolean>()
    private fun changesSelf(f: FnInfo): Boolean {
        selfChanged[f]?.let { return it }
        val fn = fnByInfo[f] ?: return true
        val self = fn.params.firstOrNull() ?: return false
        selfChanged[f] = true       // while its body is read: a method that calls itself
        fun rooted(x: X): Boolean = when (x) {
            is XLocal -> x.v === self
            is XLazy -> rooted(x.force())
            is XConv -> (x.kind == Conv.FROM_WORD || x.kind == Conv.RETYPE) && rooted(x.x)
            is XLoad -> rooted(x.obj)
            else -> false
        }
        var changed = false
        scan(fn.body + (fn.exit?.checks ?: emptyList())) { n ->
            when (n) {
                is SStore -> if (rooted(n.obj)) changed = true
                is SAssign -> if (n.v === self) changed = true
                is XAddr -> if (n.v === self) changed = true
                is SCBlock -> if (self in n.vars) changed = true
                is XCall -> if (byAddress(n.fn) && n.args.isNotEmpty() && rooted(n.args[0]) && changesSelf(n.fn)) changed = true
                else -> {}
            }
        }
        selfChanged[f] = changed
        return changed
    }

    private fun lostChange(): Nothing = throw ElabError(
        "this changes a field of a struct that is a copy: a struct taken out of a map, or returned by a call, is a value of its own. Put it in a variable, change that, and store it back",
        if (curLine > 0) nv.compiler.lexer.SourceLocation(0, curLine, 1).let { nv.compiler.lexer.SourceSpan(it, it) } else null, curFile, code = "struct-copy")

    /**
     * The address of element [i] of the NvArray [a], after the bounds check.
     * An NvArray is { header (2 words), len, cap, data, elem }.
     */
    private fun arrayElement(a: String, i: String): String {
        val len = t(); ins("$len = load i64, ptr ${wordPtr(a, Layout.ARRAY_LEN)}${word(Layout.ARRAY_LEN)}")
        val ok = t(); ins("$ok = icmp ult i64 $i, $len")
        val inside = label("inb"); val outside = label("oob")
        condBr(ok, inside, outside)
        startBlock(outside)
        call("nv_array_bounds", "void", listOf("i64" to i, "i64" to len), noreturn = true)
        br(inside)
        startBlock(inside)
        val data = t(); ins("$data = load ptr, ptr ${wordPtr(a, Layout.ARRAY_DATA)}${word(Layout.ARRAY_DATA)}")
        return t().also { ins("$it = getelementptr i64, ptr $data, i64 $i") }
    }

    /**
     * `a.push(v)` where there is room: the store and the new length, in place. The runtime is called
     * only to grow the array (and for nil, which it answers as it always did).
     */
    private fun arrayPush(a: String, v: String) {
        declare("nv_array_push", "void", listOf("ptr", "i64"))
        val len = word(Layout.ARRAY_LEN); val cap = word(Layout.ARRAY_CAP); val data = word(Layout.ARRAY_DATA); val elem = tbaa("elem")
        helpers.getOrPut("nv.push") { """define internal void @nv.push(ptr %a, i64 %v) alwaysinline {
entry:
  %nil = icmp eq ptr %a, null
  br i1 %nil, label %grow, label %some
some:
  %lp = getelementptr i64, ptr %a, i64 ${Layout.ARRAY_LEN}
  %len = load i64, ptr %lp$len
  %cp = getelementptr i64, ptr %a, i64 ${Layout.ARRAY_CAP}
  %cap = load i64, ptr %cp$cap
  %room = icmp slt i64 %len, %cap
  br i1 %room, label %put, label %grow
put:
  %dp = getelementptr i64, ptr %a, i64 ${Layout.ARRAY_DATA}
  %data = load ptr, ptr %dp$data
  %e = getelementptr i64, ptr %data, i64 %len
  store i64 %v, ptr %e$elem
  %len1 = add i64 %len, 1
  store i64 %len1, ptr %lp$len
  ret void
grow:
  call void @nv_array_push(ptr %a, i64 %v)
  ret void
}
""" }
        ins("call void @nv.push(ptr $a, i64 $v)")
    }

    /** `a.pop()` of an array that has an element: the new length and the load, in place. The runtime is called for an empty one, to panic. */
    private fun arrayPop(a: String): String {
        declare("nv_array_pop", "i64", listOf("ptr"))
        val len = word(Layout.ARRAY_LEN); val data = word(Layout.ARRAY_DATA); val elem = tbaa("elem")
        helpers.getOrPut("nv.pop") { """define internal i64 @nv.pop(ptr %a) alwaysinline {
entry:
  %lp = getelementptr i64, ptr %a, i64 ${Layout.ARRAY_LEN}
  %len = load i64, ptr %lp$len
  %some = icmp sgt i64 %len, 0
  br i1 %some, label %take, label %none
take:
  %len1 = add i64 %len, -1
  store i64 %len1, ptr %lp$len
  %dp = getelementptr i64, ptr %a, i64 ${Layout.ARRAY_DATA}
  %data = load ptr, ptr %dp$data
  %e = getelementptr i64, ptr %data, i64 %len1
  %v = load i64, ptr %e$elem
  ret i64 %v
none:
  %p = call i64 @nv_array_pop(ptr %a)
  ret i64 %p
}
""" }
        return t().also { ins("$it = call i64 @nv.pop(ptr $a)") }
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

    // ── bounds checks moved in front of a loop: Hoist.kt says which loops ──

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
            val lenAt = t(); ins("$lenAt = select i1 $absent, ptr @nv.zero, ptr ${wordPtr(a, Layout.ARRAY_LEN)}")
            val len = t(); ins("$len = load i64, ptr $lenAt${word(2)}")
            val dataAt = t(); ins("$dataAt = select i1 $absent, ptr @nv.zero, ptr ${wordPtr(a, Layout.ARRAY_DATA)}")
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
        val at = t(); ins("$at = select i1 $absent, ptr @nv.zero, ptr ${wordPtr(a, Layout.ARRAY_LEN)}")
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

    private fun sig(fn: Fn) = fn.params.filter { it.ty.rep() != "void" }


    private fun beginTrace(fn: Fn) {
        traced = program.trace
        if (!traced) return
        val shown = fn.shownAs ?: ((fn.info.owner?.let { it.name + "." } ?: "") + fn.info.name)
        val where = "@.t.${traceInfos++}"
        val line = if (fn.line > 0) fn.line else fn.writtenAt
        globals.appendLine("$where = private unnamed_addr constant { ptr, ptr } { ptr ${cstr(shown)}, ptr ${cstr(fn.file ?: fn.writtenIn ?: "")} }")
        allocas.appendLine("  %trace = alloca ${Layout.FRAME}")
        if (coroutine) {
            // The frame is in the coroutine and is linked in only while the body runs: see suspend().
            traceWhere = where; return
        }
        allocas.appendLine("  %trace.up = load ptr, ptr @nv_trace_top")
        allocas.appendLine("  store ptr %trace.up, ptr %trace")
        allocas.appendLine("  %trace.where = getelementptr ${Layout.FRAME}, ptr %trace, i32 0, i32 1")
        allocas.appendLine("  store ptr $where, ptr %trace.where")
        allocas.appendLine("  %trace.line = getelementptr ${Layout.FRAME}, ptr %trace, i32 0, i32 2")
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


    /** What `return x` is in that form: the value stored, and whether there was one. */
    private fun emitInto(x: X?): String = when {
        x == null || x is XNull -> "false"
        x is XRt && (x.name == "nv_box" || x.name == "nv_some") -> { val v = emitX(x.args[0]); ins("store i64 $v, ptr %into.out"); "true" }
        x is XLazy -> emitInto(x.force())
        x is XConv && x.kind == Conv.RETYPE && x.x.ty.zonk().rep() == "ptr" -> emitInto(x.x)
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
        val v = t(); ins("$v = load i64, ptr ${wordPtr(p, Layout.BOX_VALUE)}${word(Layout.BOX_VALUE)}")
        ins("store i64 $v, ptr $out")
        br(done)
        startBlock(done)
        return t().also { ins("$it = xor i1 $isNil, true") }
    }

    private fun emitFn(fn: Fn, into: Boolean = false) {
        now = PerFn()
        curLine = fn.line; curFile = fn.file
        intoForm = into
        val dbgDefine = if (into) "".also { diScope = -1; dbg = "" } else beginDebug(fn)
        coroutine = fn.coroutine
        beginTrace(fn)
        retRepr = fn.info.ret.zonk().rep()
        exit = fn.exit
        val ps = sig(fn)
        // A method of a struct has the address of the struct it was called on.
        val self = if (fn.env == null && byAddress(fn.info)) ps.firstOrNull() else null
        val header = (ps.map { "${if (it === self) "ptr" else pz(it.ty.rep())} %a.${it.id}" } + (if (into) listOf("ptr %into.out") else emptyList())).joinToString(", ")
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
            var given = "%a.${p.id}"
            if (p === self) {
                // It is the variable itself, unless something outlives the call: a closure, or a sequence that is asked for more later.
                if (!p.boxed && !coroutine) { slots[p] = given; debugVar(p, given, i + 1); continue }
                given = t().also { ins("$it = load ${p.ty.rep()}, ptr %a.${p.id}") }
            }
            val slot = slotOf(p, i + 1)
            if (p.boxed) {
                val w = toWord(given, p.ty.rep())
                val c = call("nv_cell_new", "ptr", listOf("i64" to w))
                ins("store ptr $c, ptr $slot")
            } else ins("store ${p.ty.rep()} $given, ptr $slot")
        }
        deferScopes.addLast(mutableListOf())
        if (coroutine) {
            // Nothing of the body runs until the first value is asked for.
            val wasTraced = traced; traced = false
            suspend()
            traced = wasTraced
            if (traced) {
                ins("%trace.where = getelementptr ${Layout.FRAME}, ptr %trace, i32 0, i32 1")
                ins("store ptr $traceWhere, ptr %trace.where")
                ins("%trace.line = getelementptr ${Layout.FRAME}, ptr %trace, i32 0, i32 2")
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
        out.appendLine("define ${if (fn.info.hidden) "internal " else ""}${rz(retRepr)} @${q(fn.info.llvmName + if (into) "\$into" else "")}($header)$attrs$dbgDefine {")
        out.appendLine("entry:").append(allocas).append(body).appendLine("}").appendLine()
        now = PerFn()
    }

    private fun slotOf(v: Var, arg: Int = 0): String = slots.getOrPut(v) {
        val name = "%v.${v.id}"
        val r = if (v.boxed) "ptr" else v.ty.rep()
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
            real = sig(fn).map { it.ty.rep() }
            firstIsCtx = fn.env != null || info.hasSelf
        } else if (info.external) {
            // In another module, with the arguments a function of the language takes: the object, a descriptor for each type parameter, the rest.
            if (info.decl is nv.compiler.nir.Elaborator.ExtFn) error("a function that a compiled package adds to a type cannot be passed as a value yet: wrap it, `x → x.${info.name}()`")
            real = listOfNotNull(if (info.hasSelf) "ptr" else null) + info.typeParams.map { TRaw.rep() } + info.params.map { it.ty.rep() }.filter { it != "void" }
            firstIsCtx = info.hasSelf
            declare(info.llvmName, info.ret.rep(), real)
        } else {
            real = info.params.map { it.ty.rep() }.filter { it != "void" }
            firstIsCtx = false
            declare(info.cSymbol ?: info.llvmName, info.ret.rep(), real)
        }
        val rest = if (firstIsCtx) real.drop(1) else real
        now = PerFn()
        val args = mutableListOf<String>()
        if (firstIsCtx && byAddress(info) && fn?.env == null) {
            // The object is the struct's box: the method is given a copy to work on.
            val c = info.owner!!
            ins("%self = alloca ${structRep(c)}")
            ins("store ${structRep(c)} ${unbox("%ctx", c)}, ptr %self")
            args += "ptr %self"
        }
        else if (firstIsCtx) args += "ptr %ctx"
        rest.forEachIndexed { i, r -> args += "${pz(r)} ${fromWord("%w$i", r)}" }
        val ret = if (fn?.coroutine == true) "ptr" else info.ret.zonk().rep()
        val target = "@${q(if (fn != null) info.llvmName else (info.cSymbol ?: info.llvmName))}"
        if (ret == "void") { ins("call void $target(${args.joinToString(", ")})"); ins("ret i64 0") }
        else { val r = t(); ins("$r = call ${rz(ret)} $target(${args.joinToString(", ")})"); ins("ret i64 ${toWord(r, ret)}") }
        val ps = (listOf("ptr %ctx") + rest.indices.map { "i64 %w$it" }).joinToString(", ")
        out.appendLine("define internal i64 @${q(info.llvmName + "\$w")}($ps) {").appendLine("entry:").append(body).appendLine("}").appendLine()
    }

    /**
     * The types of this module that the receiver of a dynamic call can be, each with the function
     * the runtime's lookup would find for it (`nv_method`: the type's own table, then its parents');
     * empty when they are many, or the receiver's type says nothing (`any`, a type parameter).
     */
    private fun implementers(x: XCallDyn): List<Pair<ClassInfo, FnInfo>> {
        val of = (x.recv.ty.zonk().head() as? TClass)?.info ?: return emptyList()
        val found = implementersOf.getOrPut(of to x.sel) {
            val out = ArrayList<Pair<ClassInfo, FnInfo>>()
            for (c in program.classes) {
                if (c.external || c.kind == ClassKind.INTERFACE || !c.isSubclassOf(of)) continue
                val f = when {
                    x.sel.startsWith("get:") -> c.findProperty(x.sel.drop(4))
                    x.sel.startsWith("set:") -> c.findSetter(x.sel.drop(4))
                    else -> c.findMethods(x.sel).firstOrNull()
                } ?: continue
                if (f.isAbstract || (fnByInfo[f] == null && f.cSymbol == null)) continue
                out += c to f
            }
            if (out.size > DIRECT) emptyList() else out
        }
        return found
    }
    private val implementersOf = HashMap<Pair<ClassInfo, String>, List<Pair<ClassInfo, FnInfo>>>()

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
                val r = m.ret.zonk().rep()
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
            // A name that begins with `$` is no part of the value for the runtime (`hidden_field`): a `weak` field is a way back.
            val shown = c.fields.mapIndexed { i, f -> if (f.weak) "\$weak.${f.name}" else if (closed && f.visibility != nv.compiler.parser.Visibility.PUBLIC && !f.name.startsWith("$")) "_p$i" else f.name }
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
        globals.appendLine("$base = ${linkage(c.shared, c.hidden)}constant ${Layout.TYPE} { ptr ${cstr(c.name)}, ptr $parent, i64 $kind, i64 $n, ptr $fnames, ptr $fdescs, ptr $methods, i64 ${table.size}, ptr $ifaces }")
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
        val r = v.ty.rep()
        if (v.boxed) {
            val w = toWord(value, r)
            if (init) {
                val c = call("nv_cell_new", "ptr", listOf("i64" to w))
                ins("store ptr $c, ptr ${slotOf(v)}")
            } else {
                val c = t(); ins("$c = load ptr, ptr ${slotOf(v)}")
                ins("store i64 $w, ptr ${wordPtr(c, Layout.CELL_VALUE)}${word(Layout.CELL_VALUE)}")
            }
        } else if (r != "void") ins("store $r $value, ptr ${slotOf(v)}")
    }

    private fun emitStmt(s: S) {
        if (terminated) return
        when (s) {
            is SLet -> {
                val r = s.v.ty.zonk().rep()
                val value = if (s.init != null) emitX(s.init) else zero(r)
                if (r != "void" || s.v.boxed) storeVar(s.v, if (r == "void") "0" else value, true)
            }
            is SBindCell -> ins("store ptr ${emitX(s.cell)}, ptr ${slotOf(s.v)}")
            is SAssign -> { val v = emitX(s.x); storeVar(s.v, v, false) }
            is SAssignGlobal -> {
                val v = emitX(s.x); val r = s.g.ty.repr()
                if (r != "void") ins("store $r ${structOf(s.g.ty)?.let { box(v, it) } ?: v}, ptr @${q(s.g.llvmName)}")
            }
            is SStore -> {
                val c = structOf(s.obj.ty) ?: heldStruct(s.obj.ty)
                if (c != null) {
                    // The struct is changed where it is; one in a box is taken out, changed and put back.
                    val k = s.index - Layout.FIELDS
                    val fr = fieldRep(c.fields[k])
                    val p = placeOf(s.obj, c)
                    if (p is Copy) lostChange()
                    val inner = (s.x as? XConv)?.takeIf { it.kind == Conv.TO_WORD && it.x.ty.zonk().rep() == fr }?.x
                    val v = if (inner != null) emitX(inner) else fromWord(toWord(emitX(s.x), s.x.ty.zonk().rep()), fr)
                    ins("store $fr ${if (v == "") "0" else v}, ptr ${fieldAt(enter(p, c), c, k)}")
                    leave(p, c)
                    return
                }
                val o = emitX(s.obj); val v = emitX(s.x)
                val w = toWord(v, s.x.ty.rep())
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
                val plan = if (hoisted.isEmpty() && !program.debugInfo) Hoist.plan(s) else null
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
                val v = if (intoForm) emitInto(s.x) else s.x?.let { fit(emitX(it), it.ty.zonk().rep(), retRepr) }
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
        is XNull -> zero(x.ty.rep())
        XUnit -> ""
        is XLocal -> {
            val v = x.v; val r = v.ty.zonk().rep()
            if (v.boxed) {
                val c = t(); ins("$c = load ptr, ptr ${slotOf(v)}")
                val w = t(); ins("$w = load i64, ptr ${wordPtr(c, Layout.CELL_VALUE)}${word(Layout.CELL_VALUE)}")
                fromWord(w, r)
            } else if (r == "void") "" else t().also { ins("$it = load $r, ptr ${slotOf(v)}") }
        }
        is XAddr -> slotOf(x.v)
        is XGlobal -> {
            val r = x.g.ty.repr()
            if (r == "void") "" else { val v = t(); ins("$v = load $r, ptr @${q(x.g.llvmName)}"); structOf(x.g.ty)?.let { unbox(v, it) } ?: v }
        }
        is XCall -> {
            val foreign = x.fn.cSymbol != null
            val there = byAddress(x.fn)
            var after: (() -> Unit)? = null
            val args = x.args.mapIndexed { i, a ->
                val c = structOf(a.ty)
                if (i == 0 && there) {
                    // The method works on the struct where it is; one in a box is put back if the method changes it.
                    val owner = x.fn.owner!!
                    val p = placeOf(a, owner)
                    val at = enter(p, owner)
                    if ((p is Held || p is Part) && changesSelf(x.fn)) after = { leave(p, owner) }
                    "ptr" to at
                }
                // A C function is given the box, and so is a method that an interface gives the struct: its `self` is any object of the interface.
                else if (c != null && (foreign || (i == 0 && x.fn.hasSelf))) "ptr" to box(emitX(a), c)
                else a.ty.zonk().rep() to emitX(a)
            }.filter { it.first != "void" }.let { given ->
                // Each argument in the form the function's parameter has.
                val takes = fnByInfo[x.fn]?.let { sig(it) }?.takeIf { it.size == given.size } ?: return@let given
                given.mapIndexed { i, (r, v) -> val want = if (i == 0 && there) "ptr" else takes[i].ty.zonk().rep(); (if (want == "void") r else want) to fit(v, r, want) }
            }
            val name = x.fn.cSymbol ?: x.fn.llvmName
            val slot = x.slot
            if (slot != null) {
                val out = emitX(slot)
                val a = (args.map { "${pz(it.first)} ${it.second}" } + "ptr $out").joinToString(", ")
                val has = if (fnByInfo[x.fn] != null) t().also { ins("$it = call i1 @${q(name + "\$into")}($a)") }
                else {
                    // Its body is not in this module: the ordinary call, and the box taken apart here.
                    declare(name, "ptr", args.map { it.first })
                    val p = t(); ins("$p = call ptr @${q(name)}(${args.joinToString(", ") { "${pz(it.first)} ${it.second}" }})")
                    unboxInto(p, out)
                }
                after?.invoke()
                return has
            }
            val back = if (foreign) structOf(x.ty) else null
            val ret = if (back != null) "ptr" else x.ty.zonk().rep()
            if (fnByInfo[x.fn] == null) declare(name, ret, args.map { it.first })
            val a = args.joinToString(", ") { "${pz(it.first)} ${it.second}" }
            val r = if (ret == "void") { ins("call void @${q(name)}($a)"); "" } else t().also { ins("$it = call ${rz(ret)} @${q(name)}($a)") }
            after?.invoke()
            if (back != null) unbox(r, back) else r
        }
        is XRt -> {
            val made = structOf(x.ty)
            // A struct is made of zeros and is its own copy; the runtime is given a struct in its box.
            if (made != null && x.name == "nv_new") return "zeroinitializer"
            if (made != null && x.name == "nv_clone") return emitX(x.args[0])
            val args = x.args.map { a -> val c = structOf(a.ty); if (c != null) "ptr" to box(emitX(a), c) else a.ty.zonk().rep() to emitX(a) }.filter { it.first != "void" }
            if (made != null) return unbox(call(x.name, "ptr", args, x.noreturn), made)
            // Array indexing is emitted in place, so that Clang can optimise the loop around it.
            when (x.name) {
                "nv_yield" -> {
                    if (!coroutine) error("yield outside the body of a generator function")
                    ins("store i64 ${args[0].second}, ptr %coro.promise")
                    suspend(); ""
                }
                "nv_array_push" -> { arrayPush(args[0].second, args[1].second); "" }
                "nv_array_pop" -> arrayPop(args[0].second)
                "nv_array_get" -> t().also { ins("$it = load i64, ptr ${elementOf(x, args[0].second, args[1].second)}${tbaa("elem")}") }
                "nv_array_set" -> { ins("store i64 ${args[2].second}, ptr ${elementOf(x, args[0].second, args[1].second)}${tbaa("elem")}"); "" }
                "nv_array_len" -> arrayLength(args[0].second)
                "nv_array_check_span" -> {
                    // The runtime function is called only to report a span that is out of range.
                    val (a, from, n) = args.map { it.second }
                    val len = t(); ins("$len = load i64, ptr ${wordPtr(a, Layout.ARRAY_LEN)}${word(Layout.ARRAY_LEN)}")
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
                else -> call(x.name, x.ty.rep(), args, x.noreturn)
            }
        }
        is XCallClosure -> {
            val f = emitX(x.f)
            val args = x.args.map { toWord(emitX(it), it.ty.zonk().rep()) }
            val fp = t(); ins("$fp = load ptr, ptr ${wordPtr(f, Layout.CLOSURE_FN)}${word(Layout.CLOSURE_FN)}")
            t().also { ins("$it = call i64 $fp(${(listOf("ptr $f") + args.map { a -> "i64 $a" }).joinToString(", ")})") }
        }
        is XCallDyn -> {
            val o = emitX(x.recv)
            val args = x.args.map { toWord(emitX(it), it.ty.zonk().rep()) }
            val passed = (listOf("ptr $o") + args.map { a -> "i64 $a" }).joinToString(", ")
            fun looked(): String {
                val fp = call("nv_method", "ptr", listOf("ptr" to o, "ptr" to cstr(x.sel)))
                return t().also { ins("$it = call i64 $fp($passed)") }
            }
            val known = implementers(x)
            if (known.isEmpty()) looked()
            else {
                // The few types the receiver can be are asked for by name, each with a call that
                // can be inlined; anything else (nil, a type of another module) is looked up.
                val slot = "%dyn.${uid++}".also { allocas.appendLine("  $it = alloca i64") }
                val end = label("dyn.end"); val slow = label("dyn.any"); val some = label("dyn.some")
                val nil = t(); ins("$nil = icmp eq ptr $o, null")
                condBr(nil, slow, some)
                startBlock(some)
                val type = t(); ins("$type = load ptr, ptr ${wordPtr(o, 1)}")
                for ((c, f) in known) {
                    val hit = label("dyn.is"); val next = label("dyn.not")
                    val same = t(); ins("$same = icmp eq ptr $type, @${q(c.llvmName)}")
                    condBr(same, hit, next)
                    startBlock(hit)
                    val r = t(); ins("$r = call i64 ${thunkOf(f)}($passed)")
                    ins("store i64 $r, ptr $slot"); br(end)
                    startBlock(next)
                }
                br(slow)
                startBlock(slow)
                val r = looked(); ins("store i64 $r, ptr $slot"); br(end)
                startBlock(end)
                t().also { ins("$it = load i64, ptr $slot") }
            }
        }
        is XLoad -> {
            val c = structOf(x.obj.ty)
            if (c != null) structField(x.obj, c, x.index - Layout.FIELDS, "i64")
            else { val o = emitX(x.obj); t().also { ins("$it = load i64, ptr ${wordPtr(o, x.index)}${word(x.index)}") } }
        }
        is XConv -> emitConv(x)
        is XBin -> emitBin(x)
        is XNeg -> { val v = emitX(x.x); if (x.x.ty.zonk().rep() == "double") t().also { ins("$it = fneg double $v") } else if (checksInt(x.x.ty.zonk().head())) overflowing("ssub", "0", v).first else t().also { ins("$it = sub i64 0, $v") } }
        is XNot -> { val v = emitX(x.x); t().also { ins("$it = xor i1 $v, true") } }
        is XBitNot -> { val v = emitX(x.x); t().also { ins("$it = xor i64 $v, -1") } }
        is XIf -> {
            val r = x.ty.zonk().rep()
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
                ins("store i64 $w, ptr ${wordPtr(c, Layout.CLOSURE_CAPTURES + i)}${word(Layout.CLOSURE_CAPTURES + i)}")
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
        val to = x.ty.zonk().rep()
        // A field of a struct, read as what it is: no word in between.
        if (x.kind == Conv.FROM_WORD) {
            var w = x.x
            while (w is XLazy) w = w.force()
            if (w is XLoad) structOf(w.obj.ty)?.let { c -> return structField(w.obj, c, w.index - Layout.FIELDS, to) }
        }
        val v = emitX(x.x)
        val from = x.x.ty.zonk().rep()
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
        val r = x.l.ty.zonk().rep()
        // `a % b == 0` asks whether b divides a, which the remainder of either division answers: the one
        // that truncates is a single instruction, which Clang turns into a multiplication for a known b
        // and can vectorise.
        val divides = (x.l as? XBin)?.takeIf {
            (x.op == BinaryOp.EQ || x.op == BinaryOp.NEQ) && it.op == BinaryOp.MOD && it.l.ty.zonk().head() == TInt && (x.r as? XInt)?.v == 0L
        }
        if (divides != null) {
            val left = inlineDivision("irem", emitX(divides.l), emitX(divides.r))
            return t().also { ins("$it = icmp ${if (x.op == BinaryOp.EQ) "eq" else "ne"} i64 $left, 0") }
        }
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
                BinaryOp.SLASH -> arith("fdiv")
                // What is left of the division that rounds down, as `÷` does: it has the sign of the divisor.
                BinaryOp.MOD -> {
                    val r = arith("frem")
                    val nz = t().also { ins("$it = fcmp one double $r, 0.0") }
                    val rn = t().also { ins("$it = fcmp olt double $r, 0.0") }
                    val bn = t().also { ins("$it = fcmp olt double $b, 0.0") }
                    val differ = t().also { ins("$it = xor i1 $rn, $bn") }
                    val adj = t().also { ins("$it = and i1 $nz, $differ") }
                    val moved = t().also { ins("$it = fadd double $r, $b") }
                    val chosen = t().also { ins("$it = select i1 $adj, double $moved, double $r") }
                    t().also { ins("$it = fadd double $chosen, 0.0") }       // nothing left is 0.0, never -0.0
                }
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
                BinaryOp.INT_DIV, BinaryOp.SLASH -> inlineDivision("idiv", a, b)
                BinaryOp.MOD -> inlineDivision("imod", a, b)
                BinaryOp.POWER -> call(if (checksInt(lt)) "nv_ipow_checked" else "nv_ipow", "i64", listOf("i64" to a, "i64" to b))
                BinaryOp.BIT_AND -> arith("and"); BinaryOp.BIT_OR -> arith("or"); BinaryOp.BIT_XOR -> arith("xor")
                BinaryOp.LSHIFT -> arith("shl"); BinaryOp.RSHIFT -> arith("ashr")
                BinaryOp.EQ -> cmp("eq"); BinaryOp.NEQ -> cmp("ne"); BinaryOp.LT -> cmp("slt")
                BinaryOp.GT -> cmp("sgt"); BinaryOp.LEQ -> cmp("sle"); BinaryOp.GEQ -> cmp("sge")
                else -> error("operator ${x.op} is not defined on int")
            }
        }
    }

    /**
     * `÷` and `%` on `int`, as a function of the module that is always inlined: a divisor that is
     * known becomes a shift or a multiplication, where a call into the runtime (a separate object)
     * cost more than the division. Zero goes to the runtime function, which panics; -1 is taken
     * apart because the least int divided by it has no answer in LLVM. `÷` rounds down, `%` truncates.
     */
    private fun inlineDivision(which: String, a: String, b: String): String {
        // "irem" is the remainder that truncates, for the test against zero; by zero it panics as `%` does.
        val runtime = if (which == "irem") "nv_imod" else "nv_$which"
        declare(runtime, "i64", listOf("i64", "i64"))
        // Operands of one sign are the common case, and there the remainder is the instruction's: the
        // other case is a branch that is not taken, which costs the common one nothing.
        if (which == "imod") declare("llvm.expect.i1", "i1", listOf("i1", "i1"))
        helpers.getOrPut("nv.$which") {
            val body = if (which == "irem") """
neg:
  ret i64 0
div:
  %r = srem i64 %a, %b
  ret i64 %r""" else if (which == "idiv") """
neg:
  %n = sub i64 0, %a
  ret i64 %n
div:
  %q = sdiv i64 %a, %b
  %r = srem i64 %a, %b
  %nz = icmp ne i64 %r, 0
  %x = xor i64 %r, %b
  %sd = icmp slt i64 %x, 0
  %adj = and i1 %nz, %sd
  %q1 = add i64 %q, -1
  %res = select i1 %adj, i64 %q1, i64 %q
  ret i64 %res""" else """
neg:
  ret i64 0
div:
  %r = srem i64 %a, %b
  %x = xor i64 %r, %b
  %sd = icmp slt i64 %x, 0
  %rare = call i1 @llvm.expect.i1(i1 %sd, i1 false)
  br i1 %rare, label %signs, label %same
same:
  ret i64 %r
signs:
  %nz = icmp ne i64 %r, 0
  %r1 = add i64 %r, %b
  %res = select i1 %nz, i64 %r1, i64 %r
  ret i64 %res"""
            """define internal i64 @nv.$which(i64 %a, i64 %b) alwaysinline {
entry:
  %z = icmp eq i64 %b, 0
  br i1 %z, label %zero, label %ok
zero:
  %p = call i64 @$runtime(i64 %a, i64 %b)
  unreachable
ok:
  %m = icmp eq i64 %b, -1
  br i1 %m, label %neg, label %div$body
}
"""
        }
        return t().also { ins("$it = call i64 @nv.$which(i64 $a, i64 $b)") }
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
        fun arrayData(arr: String) = t().also { ins("$it = load ptr, ptr ${wordPtr(arr, Layout.ARRAY_DATA)}${word(Layout.ARRAY_DATA)}") }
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
            "str.data" -> wordPtr(a[0], Layout.STR_DATA)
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
        val ins = x.inputs.map { (_, e) -> e.ty.zonk().rep() to emitX(e) }
        var template = x.template
        val hasOut = x.output != null && x.ty.rep() != "void"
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
        if (hasOut) constraints += "=&" + reg(x.ty.rep())
        ins.forEach { constraints += reg(it.first) }
        x.clobbers.forEach { constraints += "~{$it}" }
        val (enc, _) = bytes(template)
        val retTy = if (hasOut) x.ty.rep() else "void"
        val args = ins.joinToString(", ") { "${it.first} ${it.second}" }
        val callee = "$retTy asm sideeffect \"$enc\", \"${constraints.joinToString(",")}\""
        return if (hasOut) t().also { ins("$it = call $callee($args)") } else { ins("call $callee($args)"); "" }
    }

    companion object {
        private const val DI_UNIT = 0
        private const val DI_FN_TYPE = 3
        /** How many types a dynamic call asks for by name before it looks the method up. */
        const val DIRECT = 4
        val RUNTIME_GLOBALS = listOf(
            "nv_type_str", "nv_type_array", "nv_type_map", "nv_type_box", "nv_type_result", "nv_type_tuple",
            "nv_type_closure", "nv_type_cell",
            "nv_desc_int", "nv_desc_word", "nv_desc_float", "nv_desc_bool", "nv_desc_unit", "nv_desc_ref", "nv_desc_char",
            "nv_desc_struct", "nv_desc_fn", "nv_desc_opt",
        )
    }
}
