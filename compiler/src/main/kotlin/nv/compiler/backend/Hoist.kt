package nv.compiler.backend

import nv.compiler.nir.*
import nv.compiler.parser.BinaryOp

// ── bounds checks moved in front of a loop ────────────────────────────
//
// `for j in [lo, hi[` over `xs[base + j]` checks the index on every pass, and a loop with a way out to
// a panic in its body is one Clang does not vectorise. Where a counted loop calls nothing, it is emitted
// twice. In front goes one test per array: are the first and the last index it will use inside the
// array? If so the copy without checks runs, reading each array's storage through an address loaded
// once. If not the original runs and panics where it always did.
//
// What is here decides and emits nothing: `Hoist.plan` reads a loop and says whether it is such a
// loop and which arrays it indexes; `emitHoisted` in the emitter writes the two copies.

/** An array indexed by the loop counter plus or minus something the loop does not change. */
class Span(val array: X, val base: X?, val minus: Boolean)
class HoistPlan(val counter: Var, val bound: X, val closed: Boolean, val spans: List<Span>, val sites: List<Pair<XRt, Int>>)

object Hoist {
    /** Every loop in [body], outermost first, with its plan or null. */
    fun plans(body: List<S>): List<HoistPlan?> {
        val out = ArrayList<HoistPlan?>()
        scan(body) { if (it is SWhile) out += plan(it) }
        return out
    }

    /**
     * The plan for a loop that can be emitted without bounds checks, or null. Whatever is not known
     * to leave every array as long as it is rules the loop out: a node this does not name is such a thing.
     */
    fun plan(s: SWhile): HoistPlan? {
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
                    // A struct made or copied: a value, and no array is the shorter for it.
                    "nv_new", "nv_clone" -> if (e.ty.isStruct()) e.args.forEach { walk(it) } else plain = false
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
}
