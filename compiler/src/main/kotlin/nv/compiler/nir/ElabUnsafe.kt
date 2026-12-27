package nv.compiler.nir

import nv.compiler.lexer.SourceSpan
import nv.compiler.parser.BinaryOp
import nv.compiler.parser.CallArg

// Below the object model: raw pointers (`ptr<T>`, inside `unsafe`) and SIMD vectors.

// ── ptr<T> ────────────────────────────────────────────────────────────────

private fun TPtr.valueTy(): Ty = if (isFloat) TFloat else TInt

/** `p[i]`: the i-th element after the address, widened to int or float. */
internal fun Elaborator.ptrLoad(p: X, t: TPtr, i: X, span: SourceSpan?): X {
    requireUnsafe("reading through a pointer", span)
    return XPrim("ptr.load", listOf(p, i), t.valueTy(), t.elem)
}

/** `p[i] = v`. */
internal fun Elaborator.ptrStore(p: X, t: TPtr, i: X, v: X, span: SourceSpan?): S {
    requireUnsafe("writing through a pointer", span)
    return SExpr(XPrim("ptr.store", listOf(p, i, coerce(v, t.valueTy(), span)), TUnit, t.elem))
}

/** `p + n` and `p - n` move by whole elements. */
internal fun Elaborator.ptrArith(op: BinaryOp, l: X, r: X, span: SourceSpan?): X? {
    val t = l.ty.head() as? TPtr ?: return null
    if (r.ty.head() != TInt || (op != BinaryOp.PLUS && op != BinaryOp.MINUS)) return null
    requireUnsafe("pointer arithmetic", span)
    val n = if (op == BinaryOp.MINUS) XBin(BinaryOp.MINUS, XInt(0), r, TInt, span) else r
    return XPrim("ptr.offset", listOf(l, n), l.ty, t.elem)
}

/** Members of pointers, and `.ptr` of arrays and strings. */
internal fun Elaborator.ptrMember(recv: X, name: String, args: List<CallArg>, span: SourceSpan?): X? {
    if (args.isNotEmpty()) return null
    val t = recv.ty.head()
    return when {
        t is TPtr && name == "isNull" -> XIsNull(recv)
        t is TPtr && name == "address" -> { requireUnsafe("taking an address", span); XConv(Conv.RETYPE, recv, TInt) }
        name == "ptr" && t is TArray -> {
            requireUnsafe("taking the address of an array's elements", span)
            val elem = when (t.elem.head()) { TFloat -> "f64"; TInt, TChar -> "i64"; else -> err("only [int] and [float] have a .ptr", span) }
            XPrim("array.data", listOf(recv), TPtr(elem))
        }
        name == "ptr" && t == TStr -> { requireUnsafe("taking the address of a string's bytes", span); XPrim("str.data", listOf(recv), TPtr("u8")) }
        else -> null
    }
}

// ── SIMD vectors ──────────────────────────────────────────────────────────

/** `f64x4(a, b, c, d)`, or `f64x4(x)` with the same value in every lane. */
internal fun Elaborator.vecConstruct(t: TVec, args: List<CallArg>, span: SourceSpan?): X {
    val xs = args.map { coerce(expr(it.expr, t.elem), t.elem, it.expr.span) }
    return when (xs.size) {
        1 -> XPrim("vec.splat", xs, t)
        t.lanes -> XPrim("vec.make", xs, t)
        else -> err("${t.name} takes 1 or ${t.lanes} values, not ${xs.size}", span)
    }
}

/** An array and a start index as temporaries, checked so that [TVec.lanes] elements from there exist. */
private fun Elaborator.vecWindow(t: TVec, arrArg: CallArg, idxArg: CallArg, pre: MutableList<S>): Pair<X, X> {
    val want = TArray(t.elem)
    val (la, a) = temp(coerce(expr(arrArg.expr, want), want, arrArg.expr.span), "arr"); pre += la
    val (li, i) = temp(coerce(expr(idxArg.expr, TInt), TInt, idxArg.expr.span), "at"); pre += li
    pre += SExpr(rt("nv_array_check_span", TUnit, a, i, XInt(t.lanes.toLong())))
    return a to i
}

/** `f64x4.splat(x)`, `f64x4.zero()`, `f64x4.load(xs, i)`. */
internal fun Elaborator.vecStatic(t: TVec, member: String, args: List<CallArg>, span: SourceSpan?): X = when {
    member == "splat" && args.size == 1 -> XPrim("vec.splat", listOf(coerce(expr(args[0].expr, t.elem), t.elem, span)), t)
    member == "zero" && args.isEmpty() -> XPrim("vec.splat", listOf(if (t.float) XFloat(0.0) else XInt(0)), t)
    member == "load" && args.size == 2 -> {
        val pre = mutableListOf<S>()
        val (a, i) = vecWindow(t, args[0], args[1], pre)
        XBlock(pre, XPrim("vec.load", listOf(a, i), t))
    }
    else -> err("${t.name} has splat(x), zero() and load(array, index)", span)
}

internal fun Elaborator.vecMethod(recv: X, t: TVec, name: String, args: List<CallArg>): X? = when {
    name == "sum" && args.isEmpty() -> XPrim("vec.reduce", listOf(recv), t.elem, "add")
    name == "product" && args.isEmpty() -> XPrim("vec.reduce", listOf(recv), t.elem, "mul")
    name == "min" && args.isEmpty() -> XPrim("vec.reduce", listOf(recv), t.elem, "min")
    name == "max" && args.isEmpty() -> XPrim("vec.reduce", listOf(recv), t.elem, "max")
    name == "lanes" && args.isEmpty() -> XInt(t.lanes.toLong())
    name == "store" && args.size == 2 -> {
        val pre = mutableListOf<S>()
        val (lv, v) = temp(recv, "vec"); pre += lv
        val (a, i) = vecWindow(t, args[0], args[1], pre)
        XBlock(pre + SExpr(XPrim("vec.store", listOf(v, a, i), TUnit)), XUnit)
    }
    name == "toArray" && args.isEmpty() -> {
        val pre = mutableListOf<S>()
        val (lv, v) = temp(recv, "vec"); pre += lv
        val ty = TArray(t.elem)
        val (la, a) = temp(rt("nv_array_new", ty, XInt(t.lanes.toLong()), descOf(t.elem)), "arr"); pre += la
        for (k in 0 until t.lanes) pre += SExpr(rt("nv_array_push", TUnit, a, word(XPrim("vec.get", listOf(v, XInt(k.toLong())), t.elem))))
        XBlock(pre, a)
    }
    else -> null
}

/** `v[i]`. */
internal fun Elaborator.vecLane(v: X, t: TVec, i: X): X {
    val pre = mutableListOf<S>()
    val (li, idx) = temp(i, "lane"); pre += li
    pre += SExpr(rt("nv_check_index", TUnit, idx, XInt(t.lanes.toLong())))
    return XBlock(pre, XPrim("vec.get", listOf(v, idx), t.elem))
}

/** Lane-wise + - * /. A scalar operand is repeated in every lane. */
internal fun Elaborator.vecArith(op: BinaryOp, l: X, r: X, span: SourceSpan?): X? {
    val t = (l.ty.head() as? TVec) ?: (r.ty.head() as? TVec) ?: return null
    if (op !in setOf(BinaryOp.PLUS, BinaryOp.MINUS, BinaryOp.STAR, BinaryOp.SLASH)) return null
    if (op == BinaryOp.SLASH && !t.float) err("'/' is not defined for ${t.name}: integer lanes have no SIMD division", span)
    fun lift(x: X): X = when {
        x.ty.head() == t -> x
        x.ty.head() is TVec -> err("cannot mix ${x.ty.zonk().show()} and ${t.name}", span)
        else -> XPrim("vec.splat", listOf(coerce(x, t.elem, span)), t)
    }
    return XBin(op, lift(l), lift(r), t, span)
}

// ── @c and @cpp blocks ────────────────────────────────────────────────────

private fun TPtr.cType(): String = when (elem) {
    "u8" -> "uint8_t"; "i8" -> "int8_t"; "i16" -> "int16_t"; "i32" -> "int32_t"; "u32" -> "uint32_t"
    "f32" -> "float"; "f64" -> "double"; else -> "int64_t"
}

/**
 * An `@c` or `@cpp` block becomes a C function in the program's companion C file, called here.
 * The block sees the Nordvest variables it names: an `int`, `float`, `bool`, `char` or `ptr<T>`
 * as a C variable it can also assign to, a `str` as a `const char *`, and an `[int]` or `[float]`
 * as a view with `.ptr` and `.length` over the array's own elements.
 */
internal fun Elaborator.cBlock(lines: List<String>, cpp: Boolean, span: SourceSpan): List<S> {
    val text = lines.joinToString("\n")
    // Names the C code mentions, outside comments and literals, and not as a member after `.` or `->`.
    val code = Regex("//[^\\n]*|/\\*[\\s\\S]*?\\*/|\"(\\\\.|[^\"\\\\])*\"|'(\\\\.|[^'\\\\])*'").replace(text, " ")
    val names = LinkedHashSet<String>()
    for (m in Regex("(\\.|->)?\\s*\\b([A-Za-z_][A-Za-z0-9_]*)\\b").findAll(code)) if (m.groupValues[1].isEmpty()) names += m.groupValues[2]

    val out = mutableListOf<S>()
    val params = mutableListOf<String>()
    val prologue = StringBuilder()
    val epilogue = StringBuilder()
    val copies = mutableListOf<Var>()
    val writeBack = mutableListOf<Pair<Var, Var>>()
    for (name in names) {
        val v = lookupVar(name) ?: continue
        val ty = v.ty.zonk().head()
        val scalar: String? = when (ty) {
            TInt, TChar -> "int64_t"
            TFloat -> "double"
            TBool -> "bool"
            is TPtr -> ty.cType() + " *"
            else -> null
        }
        val elem = (ty as? TArray)?.elem?.zonk()?.head()
        when {
            scalar != null -> {
                params += "$scalar *nv_p_$name"
                prologue.append("#define $name (*nv_p_$name)\n")
                epilogue.append("#undef $name\n")
            }
            ty == TStr -> {
                params += "void **nv_p_$name"
                prologue.append("    const char *$name = nv_str_cstr(*nv_p_$name); (void)$name;\n")
            }
            elem == TInt || elem == TFloat -> {
                val c = if (elem == TInt) "int64_t" else "double"
                params += "void **nv_p_$name"
                prologue.append("    struct { $c *ptr; int64_t length; } $name = { ($c *)nv_array_raw(*nv_p_$name), nv_array_len(*nv_p_$name) }; (void)$name;\n")
            }
            else -> throw ElabError("'$name' is a '${v.ty.zonk().show()}', which a ${if (cpp) "@cpp" else "@c"} block cannot use: " +
                "it takes int, float, bool, char, str, ptr<T>, [int] and [float]", span, code = "c-block")
        }
        val copy = Var(fresh("\$c.$name"), v.ty, true)
        out += SLet(copy, readVar(v))
        copies += copy
        if (scalar != null && v.mutable) writeBack += v to copy
    }
    val index = program.cFunctions.size + program.cppFunctions.size
    // A package compiled by itself is linked with other modules, which count their blocks from nought too.
    val symbol = "nv_cblock_" + (program.packageTag?.let { it + "_" } ?: "") + index
    val file = currentFile.replace("\\", "\\\\").replace("\"", "\\\"")
    val fn = buildString {
        append(if (cpp) "extern \"C\" " else "").append("void $symbol(").append(if (params.isEmpty()) "void" else params.joinToString(", ")).append(") {\n")
        append(prologue)
        append("#line ${span.start.line + 1} \"$file\"\n")
        append(text).append("\n")
        append(epilogue)
        append("}\n")
    }
    (if (cpp) program.cppFunctions else program.cFunctions) += fn
    out += SCBlock(symbol, copies)
    for ((v, copy) in writeBack) out += SAssign(v, XLocal(copy))
    return out
}
