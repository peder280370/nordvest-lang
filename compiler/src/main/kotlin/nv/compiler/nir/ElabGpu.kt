package nv.compiler.nir

import nv.compiler.lexer.SourceSpan
import nv.compiler.parser.*

// ── Buffer<T> ─────────────────────────────────────────────────────────────

/** `Buffer<f32>`, `Buffer<i32>` or `Buffer<f32x4>`, given what was written between the brackets. */
internal fun Elaborator.bufferType(elem: Ty, span: SourceSpan?): TBuffer = when (val h = elem.head()) {
    TFloat, TInt -> TBuffer(h)
    is TVec -> if (h.float && h.lanes == 4) TBuffer(h) else err("a Buffer holds f32, i32 or f32x4, not ${h.name}", span)
    else -> err("a Buffer holds f32, i32 or f32x4, not ${elem.zonk().show()}", span)
}

/** `b[i]`: a float, an int or an f64x4, whichever the buffer packs. */
internal fun Elaborator.bufferGet(b: X, t: TBuffer, i: X): X = when (t.elem) {
    TFloat -> rt("nv_buffer_get_f", TFloat, b, i)
    TInt -> rt("nv_buffer_get_i", TInt, b, i)
    else -> XPrim("buf.get4", listOf(b, i), t.elem)
}

internal fun Elaborator.bufferSet(b: X, t: TBuffer, i: X, v: X): X = when (t.elem) {
    TFloat -> rt("nv_buffer_set_f", TUnit, b, i, v)
    TInt -> rt("nv_buffer_set_i", TUnit, b, i, v)
    else -> XPrim("buf.set4", listOf(b, i, v), TUnit)
}

/** `Buffer.from(xs)`: the numbers of an array, packed. */
internal fun Elaborator.bufferStatic(member: String, args: List<CallArg>, span: SourceSpan?): X {
    if (member != "from" || args.size != 1) err("Buffer has from(array); a new one is Buffer<f32>(n), Buffer<i32>(n) or Buffer<f32x4>(n)", span)
    val xs = expr(args[0].expr, null)
    val elem = (xs.ty.head() as? TArray)?.elem?.head()
    if (elem is TMeta) unify(elem, TFloat)
    return when ((xs.ty.head() as? TArray)?.elem?.head()) {
        TFloat -> rt("nv_buffer_from", TBuffer(TFloat), xs, XInt(0))
        TInt -> rt("nv_buffer_from", TBuffer(TInt), xs, XInt(1))
        else -> err("Buffer.from takes [float] or [int], not ${xs.ty.zonk().show()}", span)
    }
}

// ── gpu ───────────────────────────────────────────────────────────────────

private const val GPU_RANGE = "gpu ranges over whole numbers: write the collection as an interval, such as [0, n["

/** The first index and the number of indices of the interval a `gpu` expression ranges over, as temporaries in [pre]. */
private fun Elaborator.gpuRange(collection: Expr, pre: MutableList<S>): Pair<X, X> {
    var it0 = if (collection is ParenExpr) collection.inner else collection
    it0 = iterated(it0)
    if (it0 !is RangeExpr) err(GPU_RANGE, collection.span)
    val openLeft = it0.kind == RangeKind.OPEN || it0.kind == RangeKind.HALF_OPEN_LEFT
    val openRight = it0.kind == RangeKind.OPEN || it0.kind == RangeKind.HALF_OPEN_RIGHT
    val start = bound(it0.start, it0)
    val (letLo, lo) = temp(if (openLeft) XBin(BinaryOp.PLUS, start, XInt(1), TInt, null) else start, "lo"); pre += letLo
    val end = bound(it0.end, it0)
    val past = if (openRight) end else XBin(BinaryOp.PLUS, end, XInt(1), TInt, null)
    val (letN, n) = temp(XBin(BinaryOp.MINUS, past, lo, TInt, null), "n"); pre += letN
    return lo to n
}

private fun Elaborator.gpuName(b: Binding): String =
    (b as? IdentBinding)?.name ?: err("a gpu expression binds one name for each interval", b.span)

private fun Elaborator.kernel(op: Int, indices: List<Var>, body: X, span: SourceSpan?): Kernel {
    // The symbol is the same in every program the file is compiled into, and no two files share one.
    val tag = Integer.toHexString((currentFile + ":" + (span?.start?.line ?: 0) + ":" + (span?.start?.col ?: 0)).hashCode())
    return Kernel("nv_k_${tag}_${program.kernels.size}", op, indices, body, currentFile, span).also { program.kernels += it }
}

/** The values a kernel takes, in an array of words, and the call that runs it. Built when the emitter asks, since only then is the body settled. */
private fun Elaborator.gpuCall(k: Kernel, ty: Ty, fn: String, ranges: List<X>): X = XLazy(ty) {
    val arr = Var(fresh("\$gpu"), TArray(TInt), false)
    val stmts = mutableListOf<S>(SLet(arr, rt("nv_array_new", TArray(TInt), XInt(k.captures.size.toLong()), XSym("nv_desc_int"))))
    for (c in k.captures) stmts += SExpr(rt("nv_array_push", TUnit, XLocal(arr), word(if (c is Var) XLocal(c) else XGlobal(c as Global))))
    XBlock(stmts, XRt(fn, listOf<X>(XSym(k.symbol)) + ranges + XLocal(arr), ty))
}

/** `[body for i ∈ [a, b[ gpu]`, or over two intervals: a Buffer with one element for each index, row after row. */
internal fun Elaborator.gpuMap(e: ListComprehensionExpr): X {
    val gens = e.generators
    val last = gens.last()
    if ((last.iterable as? ParExpr)?.gpu != true || gens.dropLast(1).any { it.iterable is ParExpr })
        err("`gpu` stands once, after the last interval of the comprehension", gens.first { it.iterable is ParExpr }.span)
    if (gens.size > 2) err("a gpu comprehension ranges over one interval or two", gens[2].span)
    if (e.guard != null || gens.any { it.guard != null } || e.key != null)
        err("a gpu comprehension has no filter and no key: it gives one element for each index", e.span)
    val pre = mutableListOf<S>()
    val ranges = gens.map { g -> gpuRange((g.iterable as? ParExpr)?.iterable ?: g.iterable, pre) }
    lateinit var indices: List<Var>
    val body = scoped {
        indices = gens.map { g -> declare(gpuName(g.binding), TInt, false) }
        expr(e.body, null)
    }
    if (body.ty.head() is TMeta) unify(body.ty, TInt)
    val elem = body.ty.zonk().head()
    if (!(elem == TFloat || elem == TInt || (elem is TVec && elem.float && elem.lanes == 4)))
        err("a gpu comprehension gives float, int or f64x4 elements, and this gives ${body.ty.zonk().show()}", e.body.span)
    val k = kernel(Kernel.MAP, indices, body, e.span)
    val ty = TBuffer(elem)
    k.out = ty.kind
    val (i, j) = ranges[0] to (ranges.getOrNull(1) ?: (XInt(0) to XInt(1)))
    return XBlock(pre, gpuCall(k, ty, "nv_gpu_map", listOf(i.first, i.second, j.first, j.second)))
}

/** `∑ i ∈ [a, b[ gpu: term`, and ∏, ∀, ∃: the terms are computed on the graphics processor and combined. */
internal fun Elaborator.gpuReduce(e: QuantifierExpr, source: ParExpr, value: () -> X): X {
    val pre = mutableListOf<S>()
    val (lo, n) = gpuRange(source.iterable, pre)
    lateinit var index: Var
    val term = scoped {
        index = declare(gpuName(e.binding ?: err("this quantifier needs a name to range with", e.span)), TInt, false)
        value()
    }
    val logical = e.op == QuantifierOp.FORALL || e.op == QuantifierOp.EXISTS
    if (term.ty.head() is TMeta) unify(term.ty, if (logical) TBool else TInt)
    val t = term.ty.zonk().head()
    val op = when (e.op) { QuantifierOp.SUM -> Kernel.SUM; QuantifierOp.PRODUCT -> Kernel.PRODUCT; QuantifierOp.FORALL -> Kernel.ALL; QuantifierOp.EXISTS -> Kernel.ANY }
    if (logical && t != TBool) mismatch(TBool, term.ty, e.span)
    if (!logical && t != TFloat && t != TInt) err("∑ and ∏ on the gpu add up float or int terms, and this term is ${term.ty.zonk().show()}", e.span)
    val k = kernel(op, listOf(index), term, e.span)
    k.out = if (t == TFloat) "f32" else "i64"
    val call = when (t) {
        TFloat -> gpuCall(k, TFloat, "nv_gpu_reduce_f", listOf(lo, n))
        TInt -> gpuCall(k, TInt, "nv_gpu_reduce_i", listOf(lo, n))
        else -> XBin(BinaryOp.NEQ, gpuCall(k, TInt, "nv_gpu_reduce_i", listOf(lo, n)), XInt(0), TBool, null)
    }
    return XBlock(pre, call)
}
