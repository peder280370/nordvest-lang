package nv.compiler.nir

/**
 * What is directly inside a node of NIR: each expression goes to [x] and each list of statements
 * to [block], in the order they run. The one place that knows the shape of every node: neither
 * `when` has an `else`, so a new node does not compile until it is named here, and no pass that
 * walks a program through [scan] can miss what the node holds.
 *
 * A closure's body is not inside it: it belongs to the closure's own function.
 */
internal fun parts(e: X, x: (X) -> Unit, block: (List<S>) -> Unit) {
    when (e) {
        is XInt, is XFloat, is XBool, is XStr, is XNull, XUnit, is XLocal, is XAddr, is XGlobal,
        is XClosure, is XFnRef, is XTypeInfo, is XEnumDesc, is XSym, is XSel -> {}
        is XCall -> { e.args.forEach(x); e.slot?.let(x) }
        is XRt -> e.args.forEach(x)
        is XCallClosure -> { x(e.f); e.args.forEach(x) }
        is XCallDyn -> { x(e.recv); e.args.forEach(x) }
        is XLoad -> x(e.obj)
        is XConv -> x(e.x)
        is XBin -> { x(e.l); x(e.r) }
        is XNeg -> x(e.x)
        is XNot -> x(e.x)
        is XBitNot -> x(e.x)
        is XIf -> { x(e.c); x(e.a); x(e.b) }
        is XBlock -> { block(e.stmts); x(e.result) }
        is XIsNull -> x(e.x)
        is XDescArray -> e.items.forEach(x)
        is XAsm -> e.inputs.forEach { x(it.second) }
        is XPrim -> e.args.forEach(x)
        is XLazy -> x(e.force())
    }
}

internal fun parts(s: S, x: (X) -> Unit, block: (List<S>) -> Unit) {
    when (s) {
        is SBreak, is SContinue, is SLine, is SCBlock, SUnreachable -> {}
        is SLet -> s.init?.let(x)
        is SBindCell -> x(s.cell)
        is SAssign -> x(s.x)
        is SAssignGlobal -> x(s.x)
        is SStore -> { x(s.obj); x(s.x) }
        is SExpr -> x(s.x)
        is SIf -> { x(s.c); block(s.then); block(s.els) }
        is SWhile -> { s.cond?.let(x); block(s.body); block(s.step) }
        is SReturn -> s.x?.let(x)
        is SDefer -> block(s.body)
        is SBlock -> block(s.body)
    }
}

/** Calls [visit] on every statement and expression in [stmts], each before what is inside it. */
internal fun scan(stmts: List<S>, visit: (Any) -> Unit) {
    fun x(e: X) { visit(e); parts(e, ::x) { scan(it, visit) } }
    for (s in stmts) { visit(s); parts(s, ::x) { scan(it, visit) } }
}
