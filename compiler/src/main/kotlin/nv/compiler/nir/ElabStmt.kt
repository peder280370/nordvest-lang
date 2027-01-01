package nv.compiler.nir

import nv.compiler.lexer.SourceSpan
import nv.compiler.parser.*

// ── functions ─────────────────────────────────────────────────────────────

internal fun Elaborator.elabFn(f: FnInfo) {
    val ctx = FnCtx(f, null)
    cur = ctx
    ctx.file = currentFile
    ctx.selfClass = f.owner
    ctx.typeParams = (f.typeParams + (f.owner?.typeParams ?: emptyList())).toSet()
    ctx.retTy = f.ret
    ctx.throwsTy = f.throws
    val params = mutableListOf<Var>()
    val d = f.decl
    val owner = f.owner
    if (owner != null && !f.isStatic) params += declare("self", TClass(owner, owner.typeParams.map { TParam(it) }), false)
    if (d is Elaborator.ExtFn) params += declare("self", selfTypeOfKey(d.key), false)
    for (tp in f.typeParams) params += declare("\$d.$tp", TRaw, false)
    val inner = if (d is Elaborator.ExtFn) d.decl else d
    val paramSpans = when (inner) {
        is FunctionDecl -> inner.params.associate { it.name to it.span }
        is SubscriptDecl -> inner.params.associate { it.name to it.span }
        else -> emptyMap()
    }
    if (inner !is Elaborator.Ctor) for (p in f.params) { declSite = paramSpans[p.name]; params += declare(p.name, p.ty, true) }
    declSite = null
    var entry = 0                       // how many statements at the top of the body are the checks made on entry
    // What `old(…)` names is evaluated after the entry checks and before the body. A loop invariant or
    // an `assert` in the body may name it as an `ensures` clause does.
    val olds = mutableListOf<S>()
    val outerSink = oldSink; val outerCtx = oldCtx
    // The clauses that open the body of a computed property, a setter or a subscript, as a function's do.
    val ownRequires: List<Contract> = when (inner) {
        is ComputedPropertyDecl -> inner.requires; is SetterBlock -> inner.requires; is SubscriptDecl -> inner.requires; else -> emptyList()
    }
    val ownEnsures: List<Contract> = when (inner) {
        is ComputedPropertyDecl -> inner.ensures; is SetterBlock -> inner.ensures; is SubscriptDecl -> inner.ensures; else -> emptyList()
    }
    fun entryChecks(): List<S> = requiresChecks(ownRequires).also { entry = it.size }
    if (inner is FunctionDecl || inner is ComputedPropertyDecl || inner is SetterBlock || inner is SubscriptDecl) { oldSink = olds; oldCtx = ctx }
    var body: List<S> = try { when (inner) {
        is Elaborator.Ctor -> if (f.unchecked != null && compiledFile(fileOf[f])) {
            // Of a compiled package built without checks: what the class requires of the arguments, then its constructor.
            val vars = f.params.map { p -> declare(p.name, p.ty, true).also { params += it } }
            val before = inCtorClause { checks("requires", classRequires(inner.cls)) }
            before.also { entry = it.size } + SReturn(invoke(f.unchecked!!, null, vars.map { XLocal(it) }, f.typeParams.associateWith { TParam(it) }, f.ret, false))
        } else ctorBody(inner.cls, f, params)
        is Elaborator.LazyGetter -> lazyGetterBody(owner!!, inner)
        is Elaborator.Forwarder -> forwarderBody(owner!!, inner, f, params)
        is FunctionDecl -> if (f.unchecked != null && compiledFile(fileOf[f])) {
            // Of a compiled package built without checks: what it requires, then the function itself.
            val theirs = f.unchecked!!
            val self = if (f.hasSelf) lookupVar("self")?.let { XLocal(it) } else null
            val call = invoke(theirs, self, f.params.map { p -> XLocal(lookupVar(p.name)!!) }, f.typeParams.associateWith { TParam(it) }, f.ret, false)
            requiresChecks(inner.requires).also { entry = it.size } + if (f.ret.head() == TUnit) listOf(SExpr(call)) else listOf(SReturn(call))
        } else if (f.isSequence && containsYield(inner.body)) {
            // What it requires is checked at the call, before the first element is asked for; its elements are
            // made later, one at a time, so there is no result to state an `ensures` of.
            val late = "a generator cannot have ensures clauses: its elements are made later, one at a time, as they are asked for. " +
                "State what it needs with `requires`, which is checked when it is called"
            inner.ensures.firstOrNull()?.let { throw ElabError(late, it.span, code = "generator-contract") }
            requiresChecks(inherited(f).first + inner.requires).also { entry = it.size } + generatorBody(f, inner.body)
        } else requiresChecks(inherited(f).first + inner.requires).also { entry = it.size } + fnBody(inner.body, inner.span)
        is FunctionSignatureDecl -> checkedExternBody(f, inner, params).also { entry = it.size - 1 }
        is Checked -> checkedBody(inner)
        is ComputedPropertyDecl -> if (isModel(f)) {
            (inner.requires + inner.ensures).firstOrNull()?.let { err("a model says what the object is and has no clauses of its own; state them on the methods", it.span) }
            inClause("model") { fnBody(inner.getter, inner.span) }
        } else entryChecks() + fnBody(inner.getter, inner.span)
        is SetterBlock -> entryChecks() + block(inner.body)
        is SubscriptDecl -> entryChecks() + fnBody(inner.body, inner.span)
        else -> err("internal: cannot elaborate '${f.name}'", null)
    } } finally { oldSink = outerSink; oldCtx = outerCtx }
    if (unresolved(f.ret)) unify(f.ret, TUnit)
    val ensures = when (inner) {
        is FunctionDecl -> if (f.isSequence) emptyList() else inherited(f).second + inner.ensures
        is FunctionSignatureDecl -> inner.ensures
        else -> ownEnsures
    }.map { "ensures" to it } +
        // A class invariant holds again when a method that other code can call returns, and when a
        // `pub` setter or `[]=` does. A getter and `[]` only read, and an invariant may call them.
        (if (owner != null && !f.isStatic && ((inner is FunctionDecl && !f.isSequence && inner.visibility == Visibility.PUBLIC) ||
                (inner is SubscriptDecl && inner.isSetter && inner.visibility == Visibility.PUBLIC) || (inner is SetterBlock && inner in publicSetters)))
            classInvariants(owner).map { "invariant" to it } else emptyList())
    oldSink = olds; oldCtx = ctx
    val exit = try { ensures.takeIf { it.isNotEmpty() }?.let { ensuresChecks(f, it) } } finally { oldSink = outerSink; oldCtx = outerCtx }
    if (olds.isNotEmpty() && checksOn("ensures")) body = body.take(entry) + olds + body.drop(entry)
    // A body that ends without a return still has to pass through the checks.
    if (exit != null && !diverges(body)) body = body + SReturn(null)
    program.fns += Fn(f, params, body).also { fn ->
        f.body = fn
        fn.exit = exit
        fn.file = fileOf[f]
        fn.line = (f.decl as? Node)?.span?.start?.line ?: (f.decl as? Checked)?.span?.start?.line ?: 0
    }
}

// ── claims and arbitrary values ───────────────────────────────────────────

/**
 * `∀ x ∈ xs: p` as a statement: panics with the first `x` for which `p` is false. Over
 * `arbitrary<T>()` the runtime draws the values itself and shrinks a counterexample before
 * reporting it, which needs the condition as a closure.
 */
internal fun Elaborator.claim(written: QuantifierExpr): List<S> {
    val fmt = nv.compiler.format.Formatter()
    val text = fmt.expression(written)
    val e = written.plain()
    val binding = e.binding!!
    val shown = fmt.binding(binding)
    val condition = (e.body as InlineQuantifierBody).expr
    val source = e.iterable!!
    // `∃ x ∈ xs: p` on a line of its own claims that there is one, and panics when none of them is.
    if (e.op == QuantifierOp.EXISTS) {
        if (source is CallExpr && (source.callee as? IdentExpr)?.name == "arbitrary")
            throw ElabError("`∃` over arbitrary values claims nothing that a run can settle: that none of the values drawn has the property does not say that none has. " +
                "Claim it of the values themselves (`∃ x ∈ [1, 100]: …`), or state what every value satisfies with `∀`", source.span, code = "claim-not-testable")
        val found = Var(fresh("\$found"), TBool, true)
        val label = fresh("\$q")
        val search = forLoop(binding, source, label, e.span) {
            scoped { listOf(SIf(coerce(expr(condition, TBool), TBool, condition.span), listOf(SAssign(found, XBool(true)), SBreak(label)), emptyList())) }
        }
        return listOf<S>(SLet(found, XBool(false))) + search + SIf(XNot(XLocal(found)), listOf(SExpr(panicX(XStr("$text holds for no $shown")))), emptyList())
    }
    if (source is CallExpr && (source.callee as? IdentExpr)?.name == "arbitrary") {
        val values = expr(source, null)
        if (values is XRt && values.name == "nv_arbitrary") {
            val elem = (values.ty as TArray).elem
            val param = (binding as? IdentBinding)?.name ?: "\$case"
            val body = if (binding is IdentBinding) ExprLambdaBody(condition.span, condition)
                else BlockLambdaBody(e.span, listOf(
                    LetStmt(e.span, false, binding, null, IdentExpr(e.span, param)), ReturnStmt(condition.span, condition)))
            val holds = expr(LambdaExpr(e.span, emptyList(), listOf(LambdaParam(param, null, e.span)), body), TFn(listOf(elem), TBool))
            return listOf(SExpr(rt("nv_claim", TUnit, values.args[0], values.args[1], holds, XStr(text), XStr(shown))))
        }
    }
    return forLoop(binding, source, fresh("\$q"), e.span) {
        scoped {
            val holds = coerce(expr(condition, TBool), TBool, condition.span)
            fun plus(a: X, b: X): X = XBin(BinaryOp.PLUS, a, b, TStr, null)
            fun value(name: String): X = lookupVar(name)?.let { toStr(XLocal(it)) } ?: XStr("_")
            val found = when (binding) {
                is IdentBinding -> value(binding.name)
                is TupleBinding -> plus(binding.names.map { value(it) }.reduce { a, b -> plus(plus(a, XStr(", ")), b) }.let { plus(XStr("("), it) }, XStr(")"))
            }
            listOf(SIf(XNot(holds), listOf(SExpr(panicX(plus(XStr("$text fails for $shown = "), found)))), emptyList()))
        }
    }
}

/** How the runtime makes and shrinks values of [ty]: a tree of `NvGen`. */
internal fun Elaborator.generatorOf(ty: Ty, span: SourceSpan?, edges: Boolean = false): X {
    fun simple(kind: Long, desc: X) = rt("nv_gen", TRaw, XInt(kind), desc)
    fun compound(kind: Long, parts: List<Ty>): X =
        parts.foldIndexed(rt("nv_gen_of", TRaw, XInt(kind), XInt(parts.size.toLong())) as X) { i, g, p ->
            rt("nv_gen_part", TRaw, g, XInt(i.toLong()), generatorOf(p, span, edges))
        }
    return when (val h = ty.head()) {
        TInt -> simple(if (edges) 9 else 0, XSym("nv_desc_int"))
        TFloat -> simple(if (edges) 10 else 1, XSym("nv_desc_float"))
        TBool -> simple(2, XSym("nv_desc_bool"))
        TChar -> simple(3, XSym("nv_desc_char"))
        TStr -> simple(4, XSym("nv_desc_ref"))
        is TEnum -> simple(5, XEnumDesc(h.info))
        is TArray -> compound(6, listOf(h.elem))
        is TNullable -> compound(7, listOf(h.inner))
        is TTuple -> compound(8, h.items)
        // An object is made by its constructor, which may ask things of its arguments, and a map from its pairs:
        // the claim says how, so that what is tried and what a counterexample is shrunk to are values the program could make.
        is TClass -> err("there are no arbitrary values of type '${ty.zonk().show()}': draw what it is made of and make it in the claim, " +
            "`∀ (x, y) ∈ arbitrary<(float, float)>(): p(${h.info.name}(x, y))`. arbitrary knows int, float, bool, char, str, enums, and arrays, tuples and nullables of those", span)
        is TMap -> err("there are no arbitrary values of type '${ty.zonk().show()}': draw its pairs and make it in the claim, " +
            "`∀ pairs ∈ arbitrary<[(${h.key.zonk().show()}, ${h.value.zonk().show()})]>(): p([k: v for (k, v) in pairs])`", span)
        else -> err("there are no arbitrary values of type '${ty.zonk().show()}': arbitrary knows int, float, bool, char, str, enums, " +
            "and arrays, tuples and nullables of those", span)
    }
}

// ── contracts ─────────────────────────────────────────────────────────────

/**
 * The checks a function makes on every return, with `result` bound to the value returned. In a
 * `throws` function they apply to a successful return only, and `result` is the value inside it.
 */
private fun Elaborator.ensuresChecks(f: FnInfo, clauses: List<Pair<String, Contract>>): FnExit? = scoped {
    val ret = f.ret.zonk()
    val wrapped = (ret.head() as? TResult)?.takeIf { f.throws != null }
    val valueTy = wrapped?.ok?.zonk() ?: ret
    val returned = if (ret.head() == TUnit) null else Var(fresh("\$ret"), ret, false)
    val value: Var? = when {
        wrapped != null -> if (valueTy.head() == TUnit) null else declare("result", valueTy, false)
        returned != null && ret.head() != TNever -> returned.also { cur.scopes.last()["result"] = it }
        else -> null
    }
    val checks = clauses.map { (word, c) -> inClause(word) {
        var message: X = XStr(contractText(f, word, c))
        if (value != null && word == "ensures") message = XBin(BinaryOp.PLUS, XBin(BinaryOp.PLUS, message, XStr(": result = "), TStr, null), toStr(XLocal(value)), TStr, null)
        contractCheck(c, message)
    } }
    when {
        !checksOn("ensures") -> null
        wrapped != null && returned != null -> {
            val unwrap = if (value != null) listOf<S>(SLet(value, unword(XLoad(XLocal(returned), Layout.RESULT_VALUE), valueTy))) else emptyList()
            FnExit(returned, listOf(SIf(XNot(isErr(XLocal(returned))), unwrap + checks, emptyList())))
        }
        else -> FnExit(returned, checks)
    }
}

/**
 * A `break` or `continue` that has no loop around it in its own function, or null. A lambda, a spawned
 * block and a `defer` are functions of their own, and the condition of a loop is not inside the loop.
 */
internal fun strayJump(stmts: List<Stmt>, inLoop: Boolean = false): Stmt? {
    var found: Stmt? = null
    fun inside(b: List<Stmt>, loop: Boolean) { if (found == null) found = strayJump(b, loop) }
    fun x(e: Expr, loop: Boolean) {
        if (found != null) return
        when (e) {
            is JumpExpr -> inside(listOf(e.stmt), loop)
            is LambdaExpr -> parts(e, { x(it, false) }) { inside(it, false) }
            else -> parts(e, { x(it, loop) }) { inside(it, loop) }
        }
    }
    for (s in stmts) when (s) {
        is BreakStmt, is ContinueStmt -> if (!inLoop && found == null) found = s
        is ForStmt, is WhileStmt -> parts(s, { x(it, inLoop) }) { inside(it, true) }
        is SpawnBlockStmt, is DeferStmt -> parts(s, { x(it, false) }) { inside(it, false) }
        else -> parts(s, { x(it, inLoop) }) { inside(it, inLoop) }
    }
    return found
}

internal fun Elaborator.fnBody(stmts: List<Stmt>, span: SourceSpan?): List<S> {
    strayJump(stmts)?.let { s ->
        val word = if (s is BreakStmt) "break" else "continue"
        throw ElabError("`$word` has no loop around it: it leaves or repeats a `for` or a `while` of the function it is in, and a lambda is a function of its own. " +
            "To leave the function, `return` or `→ value`", s.span, code = "jump-outside-loop")
    }
    val troubles = errors.size + skipped
    val out = block(stmts, tail = true).toMutableList()
    val rt = cur.retTy.head()
    if (cur.throwsTy != null && !diverges(out) && (rt as? TResult)?.ok?.head() == TUnit) out += SReturn(okOf(XUnit, rt))
    // A statement that failed may have been the return: say nothing about the paths through the body.
    if (!diverges(out) && returnsValue(rt) && errors.size + skipped == troubles) {
        val name = if (cur.parent == null) "'${cur.info.name}'" else "this function"
        err("$name returns '${rt.zonk().show()}', but its body can end without returning a value", stmts.lastOrNull()?.span ?: span)
    }
    return out
}

/** True for a return type that a body must produce with an explicit `→`: anything but unit, never and a type still unknown. */
private fun returnsValue(rt: Ty): Boolean = when (rt) {
    TUnit, TNever, is TMeta -> false
    is TResult -> returnsValue(rt.ok.head())
    else -> true
}

/**
 * True when the function's own statements yield. A lambda, a spawned block, a `defer` and the body of
 * a quantifier are other functions or run at another time: a `yield` there is an error where it stands.
 */
private fun containsYield(stmts: List<Stmt>): Boolean {
    var found = false
    walk(stmts) { n ->
        if (n is YieldStmt) found = true
        !found && n !is LambdaExpr && n !is SpawnBlockStmt && n !is DeferStmt && n !is QuantifierExpr
    }
    return found
}

/** A generator's body is a coroutine: it runs up to its next `yield` each time a value is asked for. */
private fun Elaborator.generatorBody(f: FnInfo, stmts: List<Stmt>): List<S> {
    val elem = (f.ret.head() as TSeq).elem
    val closure = makeClosure(emptyList(), TUnit, { it.seqElem = elem }) { block(stmts) }
    program.fns.last { it.info === (closure as XClosure).fn }.let { it.coroutine = true; it.shownAs = (f.owner?.let { o -> o.name + "." } ?: "") + f.name }
    return listOf(SReturn(rt("nv_gen_new", f.ret, closure, descOf(elem))))
}

internal fun Elaborator.makeClosure(
    params: List<Pair<String, Ty>>, ret: Ty, configure: (FnCtx) -> Unit = {}, body: () -> List<S>,
): X {
    val info = FnInfo("lambda", fresh("nv.lambda."), emptyList(), params.map { ParamInfo(it.first, it.second, null) }, ret, null, null)
    info.elaborated = true
    val outer = cur
    val ctx = FnCtx(info, outer)
    ctx.selfClass = outer.selfClass; ctx.retTy = ret; ctx.file = outer.file
    configure(ctx)
    cur = ctx
    val env = Var("\$env", TRaw, false)
    val stmts: List<S>
    val vars: List<Var>
    try {
        vars = params.map { declare(it.first, it.second, true) }
        stmts = body()
    } finally { cur = outer }
    val pre = ctx.captures.values.mapIndexed { i, inner -> SBindCell(inner, unword(XLoad(XLocal(env), Layout.CLOSURE_CAPTURES + i), TRaw)) }
    val fn = Fn(info, listOf(env) + vars, pre + stmts)
    fn.env = env
    info.body = fn
    fn.writtenIn = outer.file; fn.writtenAt = declSite?.start?.line ?: 0
    program.fns += fn
    return XClosure(info, ctx.captures.keys.toList(), TFn(params.map { it.second }, ret))
}

private fun Elaborator.ctorBody(ci: ClassInfo, f: FnInfo, params: MutableList<Var>): List<S> {
    val out = mutableListOf<S>()
    val selfTy = TClass(ci, ci.typeParams.map { TParam(it) })
    cur.selfClass = ci
    cur.retTy = selfTy
    // Parameters are declared in an outer scope so that field initialisers can see them.
    val pvars = f.params.map { p -> declare(p.name, p.ty, true).also { params += it } }
    // `requires` in the class body: what the constructor needs of its arguments, checked before the
    // object exists, so that the field initialisers may rely on it.
    // A superclass states its own over its parameters. Where this class takes parameters of the same
    // names they are checked here as well, before the superclass's fields are first set; a clause that
    // names a parameter this constructor does not take is checked once the fields are.
    val mine = f.params.map { it.name }.toSet()
    val late = mutableListOf<Contract>()
    inCtorClause {
        for (c in generateSequence(ci.parent) { it.parent }.toList().reversed()) {
            val theirs = ctors[c]?.params?.map { it.name }.orEmpty()
            val (now, later) = classRequires(c).partition { r -> theirs.none { it !in mine && mentions(r.condition, it) } }
            out += checks("requires", now); late += later
        }
        out += checks("requires", classRequires(ci))
    }
    val self = declare("self", selfTy, false)
    out += SLet(self, rt("nv_new", selfTy, XTypeInfo(ci)))
    val me = XLocal(self)
    for (tp in ci.typeParams) {
        val idx = ci.fields.indexOfFirst { it.name == "$$tp" }
        if (idx >= 0) out += SStore(me, Layout.FIELDS + idx, XLocal(lookupVar("\$d.$tp")!!))
    }
    val supplied = HashSet<String>()
    for ((p, v) in f.params.zip(pvars)) {
        val idx = ci.fields.indexOfFirst { it.name == p.name }
        if (idx >= 0) { out += SStore(me, Layout.FIELDS + idx, copyIfStruct(coerce(XLocal(v), ci.fields[idx].ty, null))); supplied += p.name }
    }
    val chain = generateSequence(ci) { it.parent }.toList().reversed()
    for (c in chain) {
        val own = c.fields.drop(c.parent?.fields?.size ?: 0)
        for (fi in own) {
            if (fi.hidden || fi.name in supplied) continue
            val init = fi.default ?: continue
            val idx = ci.fields.indexOf(fi)
            val x = coerce(expr(init, fi.ty), fi.ty, init.span)
            out += SStore(me, Layout.FIELDS + idx, copyIfStruct(x))
        }
        delegations[c]?.forEachIndexed { i, (_, e) ->
            val name = "\$by.$i"
            val idx = ci.fields.indexOfFirst { it.name == name }
            val x = expr(e, null)
            if (idx < 0) err("internal: delegate slot missing", e.span)
            ci.fields[idx].ty = x.ty
            out += SStore(me, Layout.FIELDS + idx, x)
        }
        initBlocks[c]?.forEach { ib -> out += SBlock(block(ib.body)) }
    }
    // What a superclass requires is stated over its own parameters, which are fields here.
    out += checks("requires", late)
    out += invariantChecks(ci)
    out += SReturn(me)
    return out
}

private fun Elaborator.lazyGetterBody(ci: ClassInfo, g: Elaborator.LazyGetter): List<S> {
    val self = XLocal(lookupVar("self")!!)
    val slot = ci.fields.indexOf(g.slot) + 2
    val flag = ci.fields.indexOf(g.flag) + 2
    val init = g.slot.lazyInit ?: err("@lazy field needs an initialiser", null)
    val x = coerce(expr(init, g.slot.ty), g.slot.ty, init.span)
    return listOf(
        SIf(XBin(BinaryOp.EQ, XLoad(self, flag), XInt(0, TWord), TBool, null), listOf(SStore(self, slot, x), SStore(self, flag, XInt(1, TWord))), emptyList()),
        SReturn(unword(XLoad(self, slot), g.slot.ty)),
    )
}

private fun Elaborator.forwarderBody(ci: ClassInfo, fw: Elaborator.Forwarder, f: FnInfo, params: List<Var>): List<S> {
    val self = XLocal(params[0])
    val target = unword(XLoad(self, Layout.FIELDS + ci.fields.indexOf(fw.field)), fw.field.ty)
    val call = XCallDyn(target, fw.selector, params.drop(1).map { word(XLocal(it)) })
    return if (f.ret.head() == TUnit) listOf(SExpr(call), SReturn(null)) else listOf(SReturn(unword(call, f.ret)))
}

internal fun Elaborator.elabGlobals() {
    val info = FnInfo("\$init", "nv.init", emptyList(), emptyList(), TUnit, null, null)
    initCtx = FnCtx(info, null)
    cur = initCtx!!
    for (entry in globalDecls) unsettled[entry.first] = entry
    for ((g, _, _) in globalDecls) settle(g)
    program.globalInit = globalDecls.mapNotNull { settledAs[it.first] }
}

/**
 * Elaborates the initialiser of a global, once. One whose type is not written is settled when it is
 * first read, which may be from the initialiser of a global declared above it.
 */
internal fun Elaborator.settle(g: Global) {
    val (_, d, file) = unsettled.remove(g) ?: return
    val saved = cur
    cur = initCtx!!
    inFile(file) {
        guard(d.span) {
            val init = when (d) { is LetDecl -> d.initializer; is VarDecl -> d.initializer; else -> null }
            if (init == null) { if (unresolved(g.ty)) err("a global without an initialiser needs a type", d.span) }
            else {
                val x = expr(init, if (unresolved(g.ty)) null else g.ty)
                if (x is XNull && unresolved(g.ty)) err("cannot infer the type of nil; add a type annotation", d.span)
                settledAs[g] = SAssignGlobal(g, copyIfStruct(coerce(x, g.ty, init.span)))
            }
        }
    }
    cur = saved
}

/** A global that is about to be read: its type is known afterwards, unless its own initialiser is what reads it. */
internal fun Elaborator.read(g: Global): Global { if (unresolved(g.ty)) settle(g); return g }

// ── blocks and statements ─────────────────────────────────────────────────

internal fun Elaborator.block(stmts: List<Stmt>, tail: Boolean = false, facts: List<Pair<Var, Ty>> = emptyList()): List<S> = scoped {
    facts.forEach { (v, t) -> cur.narrowed.last()[v] = t }
    val out = mutableListOf<S>()
    stmts.forEachIndexed { i, s ->
        if (damaged[currentFile]?.contains(s.span.start.line) == true) { skipped++; poison(s); return@forEachIndexed }
        try { stmt(s, out, tail && i == stmts.lastIndex) }
        catch (e: ElabError) { poison(s); errors += Diagnostic(e.message ?: "error", e.span ?: s.span, currentFile, e) }
    }
    out
}

/** A declaration that failed leaves its names declared as far as later errors are concerned. */
private fun Elaborator.poison(s: Stmt) {
    val binding = when (s) { is LetStmt -> s.binding; is VarStmt -> s.binding; else -> return }
    when (binding) { is IdentBinding -> poisoned += binding.name; is TupleBinding -> poisoned += binding.names }
}

internal fun diverges(stmts: List<S>): Boolean = when (val last = stmts.lastOrNull()) {
    is SReturn, is SBreak, is SContinue, SUnreachable -> true
    is SExpr -> last.x.ty.head() == TNever || (last.x as? XRt)?.noreturn == true
    is SIf -> last.els.isNotEmpty() && diverges(last.then) && diverges(last.els)
    is SBlock -> diverges(last.body)
    // `while true` that nothing breaks out of.
    is SWhile -> (last.cond == null || (last.cond as? XBool)?.v == true) && !breaksOut(last.body)
    else -> false
}

/** True if a `break` in [body] leaves the loop that [body] belongs to. Inside a nested loop only a labelled one can. */
private fun breaksOut(body: List<S>, nested: Boolean = false): Boolean = body.any { s ->
    when (s) {
        is SBreak -> !nested || s.label != null
        is SIf -> breaksOut(s.then, nested) || breaksOut(s.els, nested)
        is SBlock -> breaksOut(s.body, nested)
        is SWhile -> breaksOut(s.body, true)
        else -> false
    }
}

internal fun Elaborator.okOf(x: X, rt: TResult): X = rt("nv_ok", rt, word(coerce(x, rt.ok, null)), descOf(rt.ok))
internal fun Elaborator.errOf(x: X, rt: Ty): X = rt("nv_err", rt, word(toAny(x)), XSym("nv_desc_ref"))
internal fun isErr(r: X): X = XBin(BinaryOp.NEQ, XLoad(r, Layout.RESULT_IS_ERR), XInt(0, TWord), TBool, null)

/** Statements that raise the error object [e] (of type Error) from the current position. */
internal fun Elaborator.raise(e: X): List<S> {
    val rt = cur.retTy.head()
    return when {
        rt is TResult -> listOf(SReturn(errOf(e, rt)))
        rt is TMeta && cur.parent != null -> { val r = TResult(meta(), TAny); unify(rt, r); listOf(SReturn(errOf(e, r))) }
        else -> listOf(SExpr(XRt("nv_panic", listOf(rt("nv_error_message", TStr, e)), TNever, noreturn = true)))
    }
}

internal fun Elaborator.returnStmts(value: Expr?, span: SourceSpan?): List<S> {
    val rt = cur.retTy
    val h = rt.head()
    if (value == null) return if (h is TResult && h.ok.head() == TUnit) listOf(SReturn(okOf(XUnit, h))) else listOf(SReturn(null))
    val want = if (h is TResult && cur.throwsTy != null) h.ok else rt
    var x = expr(value, if (unresolved(want)) null else want)
    if (h is TResult && x.ty.head() !is TResult && x.ty.head() != TNever && (cur.throwsTy != null)) x = okOf(x, h)
    if (h == TUnit) return listOf(SExpr(x), SReturn(null))
    if (x.ty.head() == TNever) return listOf(SExpr(x))
    if (x is XNull && unresolved(rt)) err("cannot infer the type of nil here", span)
    return listOf(SReturn(copyIfStruct(coerce(x, rt, value.span))))
}

internal fun Elaborator.stmt(s: Stmt, out: MutableList<S>, tail: Boolean = false) {
    // A variable declared now is declared at this statement; when it is done, at the one around it again.
    val around = declSite
    declSite = s.span
    try { statement(s, out, tail) } finally { declSite = around }
}

private fun Elaborator.statement(s: Stmt, out: MutableList<S>, tail: Boolean) {
    if (s.span.start.line > 0) out += SLine(s.span.start.line)
    when (s) {
        is LetStmt -> bind(s.binding, s.typeAnnotation, s.initializer, false, out, s.span)
        is VarStmt -> bind(s.binding, s.typeAnnotation, s.initializer, true, out, s.span)
        is ReturnStmt -> out += returnStmts(s.value, s.span)
        is ExprStmt -> {
            val e = s.expr
            val wantsValue = tail && cur.retTy.head() != TUnit
            // ∀ on a line of its own is a claim, except as the last line of a function declared to return bool.
            if (e is QuantifierExpr && (e.op == QuantifierOp.FORALL || e.op == QuantifierOp.EXISTS) && e.body is InlineQuantifierBody && e.binding != null &&
                e.iterable != null && e.iterable !is ParExpr && !(tail && cur.retTy.head() == TBool)) { out += claim(e); return }
            if (wantsValue && e is MatchExpr) { out += returnValue(matchExpr(e, expectedRet()), e.span); return }
            if (wantsValue && e is InlineIfExpr) { out += returnValue(expr(e, expectedRet()), e.span); return }
            // `todo()` as the last line stands for the value the function returns.
            val hole = tail && e is CallExpr && (e.callee as? IdentExpr)?.name == "todo"
            val x = expr(e, if (hole) expectedRet() else null)
            // The last line of a function with no declared result is its value, but nothing reads the value of `main`.
            val returned = wantsValue && x.ty.head() != TUnit && x.ty.head() != TNever &&
                !(cur.info.name == "main" && cur.parent == null && cur.retTy.head() is TMeta)
            if (returned) out += returnValue(x, e.span)
            else {
                // A failure that nothing looks at is lost.
                if (x.ty.zonk().head() is TResult)
                    throw ElabError("this gives a ${x.ty.zonk().show()} that nothing uses, so a failure would go unseen: " +
                        "pass it on with `?`, look at it with `match`, or write `_ = …` to say it does not matter", e.span, code = "unused-result")
                out += SExpr(x)
            }
        }
        is MatchStmt -> {
            if (tail && cur.retTy.head() != TUnit && s.expr.arms.all { it.body is ExprMatchArmBody }) out += returnValue(matchExpr(s.expr, expectedRet()), s.span)
            else matchStmt(s.expr, out, tail)
        }
        is IfStmt -> ifStmt(s.letBinding, s.condition, s.thenBody, s.elseIfClauses, s.elseBody, out, tail)
        is GuardLetStmt -> {
            val v = expr(s.value, null)
            val some = taken(v)
            val (let, tmp) = if (some == null) temp(v, "guard") else SBlock(emptyList()) to XLocal(Var("_", v.ty))
            out += let
            val els = block(s.elseBody)
            if (!diverges(els)) err("the else branch of guard must leave the scope (return, break, continue or throw)", s.span)
            when (val t = v.ty.head()) {
                is TNullable -> if (some != null) {
                    out += some.pre
                    out += SIf(XNot(some.present), els, emptyList())
                    out += SLet(declare(s.name, t.inner, false), some.value)
                } else {
                    out += SIf(XIsNull(tmp), els, emptyList())
                    out += SLet(declare(s.name, t.inner, false), unbox(tmp, t.inner))
                }
                is TResult -> {
                    out += SIf(isErr(tmp), els, emptyList())
                    out += SLet(declare(s.name, t.ok, false), unword(XLoad(tmp, Layout.RESULT_VALUE), t.ok))
                }
                else -> err("guard let needs a nullable value or a Result, found ${v.ty.zonk().show()}", s.span)
            }
        }
        is AssertStmt -> out += assertion(s)
        is ForStmt -> if (s.guard != null) stmt(s.plain(), out) else if (s.invariants.isNotEmpty()) forWithInvariants(s, out) else if ((s.iterable as? ParExpr)?.gpu == true) err("a gpu loop would have nothing to give: `gpu` computes the elements of a comprehension or the terms of ∑, ∏, ∀ and ∃. For a loop on every core, write `par`", s.iterable.span) else if (s.iterable is ParExpr) out += parFor(s) else out += forLoop(s.binding, s.iterable, s.label, s.span) { block(s.body) }
        is WhileStmt -> if (s.invariants.isNotEmpty() || s.decreases != null) whileLoop(s, out) else {
            val (thenFacts, _) = condFacts(s.condition)
            val c = cond(s.condition)
            out += SWhile(c, block(s.body, facts = thenFacts.filter { (v, _) -> !assignedIn(s.body, v.name) }), s.label)
        }
        is DeferStmt -> out += SDefer(when (val b = s.body) { is SingleStmtDefer -> block(listOf(b.stmt)); is BlockDefer -> block(b.stmts) })
        is ThrowStmt -> {
            if (cur.retTy.head().let { it !is TResult && !(it is TMeta && cur.parent != null) })
                throw ElabError("`throw` needs a function declared `throws E` or one that returns a `Result`; to stop the program call `panic(\"…\")`", s.span, code = "throw-outside-throws")
            val v = expr(s.expr, cur.throwsTy)
            out += raise(toAny(v))
        }
        is SpawnBlockStmt -> {
            val closure = withCopies(s.captureList) { makeClosure(emptyList(), TUnit, { it.isTask = true }) { block(s.body) } }
            out += SExpr(rt("nv_spawn", TTask(TUnit), closure, XSym("nv_desc_unit")))
        }
        is SpawnStmt -> out += SExpr(expr(SpawnExpr(s.span, s.expr), null))
        is ParallelStmt -> {
            // The statements stay in the enclosing scope, so tasks bound inside are usable afterwards.
            val scope = Var(fresh("\$scope"), TRaw, false)
            out += SLet(scope, rt("nv_scope_enter", TRaw))
            for (st in s.body) stmt(st, out)
            out += SExpr(rt("nv_scope_exit", TUnit, XLocal(scope)))
        }
        is SelectStmt -> selectStmt(s, out)
        is BreakStmt -> out += SBreak(s.label)
        is ContinueStmt -> out += SContinue(s.label)
        is YieldStmt -> {
            val elem = cur.seqElem ?: err(
                if (generateSequence(cur.parent) { it.parent }.any { it.seqElem != null })
                    "yield must stand in the generator function itself, not in a lambda or a spawned block inside it: use a `for` loop"
                else "yield is only allowed in a function that returns Sequence<T>", s.span)
            out += SExpr(rt("nv_yield", TUnit, word(coerce(expr(s.expr, elem), elem, s.expr.span))))
        }
        is UnsafeBlock -> {
            cur.unsafeDepth++
            try { out += SBlock(block(s.stmts, tail)) } finally { cur.unsafeDepth-- }
        }
        is AsmStmt -> asmStmt(s, out)
        is BytesStmt -> if (normArch(s.arch) == normArch(targetArch) && s.bytes.isNotEmpty())
            out += SExpr(XAsm(".byte " + s.bytes.joinToString(", ") { "0x%02x".format(it) }, emptyList(), null, emptyList(), TUnit))
        is CBlockStmt -> out += cBlock(s.lines, cpp = false, s.span)
        is CppBlockStmt -> out += cBlock(s.lines, cpp = true, s.span)
        is AssignStmt -> assign(s, out)
    }
}

private fun Elaborator.expectedRet(): Ty? {
    val rt = cur.retTy
    val h = rt.head()
    if (h is TResult && cur.throwsTy != null) return h.ok
    return if (unresolved(rt)) null else rt
}

private fun Elaborator.returnValue(x0: X, span: SourceSpan?): List<S> {
    var x = x0
    val h = cur.retTy.head()
    if (x.ty.head() == TNever) return listOf(SExpr(x))
    if (h is TResult && x.ty.head() !is TResult && cur.throwsTy != null) x = okOf(x, h)
    return listOf(SReturn(copyIfStruct(coerce(x, cur.retTy, span))))
}

/** True when [name] is assigned somewhere in [stmts], a lambda or a spawned block there included: what was known of it no longer holds. */
internal fun assignedIn(stmts: List<Stmt>, name: String): Boolean =
    anyNode(stmts) { s -> s is AssignStmt && (s.target as? IdentExpr)?.name == name }

private fun Elaborator.bind(b: Binding, ann: TypeNode?, init: Expr?, mutable: Boolean, out: MutableList<S>, span: SourceSpan) {
    val ty = ann?.let { resolveType(it, cur.typeParams + allTypeParams()) }
    if (init == null) {
        val name = (b as? IdentBinding)?.name ?: err("a destructuring binding needs a value", span)
        declaringVar(mutable) { out += SLet(declare(name, ty ?: err("'$name' needs a type or an initial value", span), mutable), null) }
        return
    }
    var x = expr(init, ty)
    if (ty != null) x = coerce(x, ty, init.span)
    else if (x is XNull) err("cannot infer the type of nil; add a type annotation", init.span)
    val value = copyIfStruct(x)
    declaringVar(mutable) { destructure(b, value, mutable, out) }
}

internal fun Elaborator.allTypeParams(): Set<String> {
    val s = HashSet<String>()
    var c: FnCtx? = cur
    while (c != null) { s += c.typeParams; c = c.parent }
    return s
}

internal fun Elaborator.destructure(b: Binding, x: X, mutable: Boolean, out: MutableList<S>) {
    when (b) {
        is IdentBinding -> {
            if (x.ty.head() == TUnit) { out += SExpr(x); out += SLet(declare(b.name, TUnit, mutable), null) }
            else out += SLet(declare(b.name, x.ty, mutable), x)
        }
        is TupleBinding -> {
            val (let, tmp) = temp(x, "tup")
            out += let
            when (val t = x.ty.head()) {
                is TTuple -> {
                    if (t.items.size != b.names.size) err("the tuple has ${t.items.size} elements, but ${b.names.size} names are bound", b.span)
                    b.names.forEachIndexed { i, n -> if (n != "_") out += SLet(declare(n, t.items[i], mutable), unword(XLoad(tmp, Layout.TUPLE_ITEMS + i), t.items[i])) }
                }
                is TClass -> {
                    val fs = t.info.fields.filter { !it.hidden }
                    if (fs.size < b.names.size) err("'${t.info.name}' has ${fs.size} fields, but ${b.names.size} names are bound", b.span)
                    val m = classSubst(t)
                    b.names.forEachIndexed { i, n -> if (n != "_") { val ft = fs[i].ty.subst(m); out += SLet(declare(n, ft, mutable), unword(XLoad(tmp, Layout.FIELDS + t.info.fields.indexOf(fs[i])), ft)) } }
                }
                is TArray -> b.names.forEachIndexed { i, n -> if (n != "_") out += SLet(declare(n, t.elem, mutable), unword(rt("nv_array_get", TWord, tmp, XInt(i.toLong())), t.elem)) }
                else -> err("cannot destructure a value of type ${x.ty.zonk().show()}", b.span)
            }
        }
    }
}

// ── conditions and narrowing ──────────────────────────────────────────────

internal fun Elaborator.cond(e: Expr): X = coerce(expr(e, TBool), TBool, e.span)

/** What a condition tells us about local variables when it is true, and when it is false. */
internal fun Elaborator.condFacts(e: Expr): Pair<List<Pair<Var, Ty>>, List<Pair<Var, Ty>>> {
    fun local(x: Expr): Var? = (x as? IdentExpr)?.let { id -> lookupVar(id.name) }
    when (e) {
        is ParenExpr -> return condFacts(e.inner)
        is UnaryExpr -> if (e.op == UnaryOp.NOT) return condFacts(e.operand).let { it.second to it.first }
        is BinaryExpr -> when (e.op) {
            BinaryOp.AND -> return (condFacts(e.left).first + condFacts(e.right).first) to emptyList()
            BinaryOp.OR -> return emptyList<Pair<Var, Ty>>() to (condFacts(e.left).second + condFacts(e.right).second)
            BinaryOp.NEQ, BinaryOp.EQ -> {
                val v = when { e.right is NilExpr -> local(e.left); e.left is NilExpr -> local(e.right); else -> null } ?: return emptyList<Pair<Var, Ty>>() to emptyList()
                val t = (narrowedType(v) ?: v.ty).head() as? TNullable ?: return emptyList<Pair<Var, Ty>>() to emptyList()
                val fact = listOf(v to t.inner)
                return if (e.op == BinaryOp.NEQ) fact to emptyList() else emptyList<Pair<Var, Ty>>() to fact
            }
            else -> {}
        }
        is TypeTestExpr -> {
            val v = local(e.operand) ?: return emptyList<Pair<Var, Ty>>() to emptyList()
            val t = runCatching { resolveType(e.type, allTypeParams()) }.getOrNull() ?: return emptyList<Pair<Var, Ty>>() to emptyList()
            val vt = (narrowedType(v) ?: v.ty).head()
            if (t.head() is TClass && (vt is TClass || vt == TAny)) {
                val tc = t.head() as TClass
                // A variant of a generic sealed class takes its type arguments from the value it is tested against.
                val nt = if (vt is TClass && tc.info.parent === vt.info) TClass(tc.info, vt.args) else t
                return listOf(v to nt) to emptyList()
            }
        }
        else -> {}
    }
    return emptyList<Pair<Var, Ty>>() to emptyList()
}

private fun Elaborator.ifStmt(
    let: IfLetBinding?, condition: Expr, thenBody: List<Stmt>, elseIfs: List<ElseIfClause>, elseBody: List<Stmt>?,
    out: MutableList<S>, tail: Boolean,
) {
    fun elsePart(): List<S> = when {
        elseIfs.isNotEmpty() -> scoped {
            val o = mutableListOf<S>()
            val c = elseIfs.first()
            ifStmt(c.letBinding, c.condition, c.body, elseIfs.drop(1), elseBody, o, tail)
            o
        }
        elseBody != null -> block(elseBody, tail)
        else -> emptyList()
    }
    if (let != null) {
        val v = expr(condition, null)
        val some = taken(v)
        val (bindTmp, tmp) = if (some == null) temp(v, "iflet") else SBlock(emptyList()) to XLocal(Var("_", v.ty))
        out += bindTmp
        when (val t = v.ty.head()) {
            is TNullable -> if (some != null) {
                out += some.pre
                val then = scoped {
                    val o = mutableListOf<S>()
                    o += SLet(declare(let.name, t.inner, false), some.value)
                    o += block(thenBody, tail)
                    o
                }
                out += SIf(some.present, then, elsePart())
            } else {
                val then = scoped {
                    val o = mutableListOf<S>()
                    o += SLet(declare(let.name, t.inner, false), unbox(tmp, t.inner))
                    o += block(thenBody, tail)
                    o
                }
                out += SIf(XNot(XIsNull(tmp)), then, elsePart())
            }
            is TResult -> {
                val then = scoped {
                    val o = mutableListOf<S>()
                    o += SLet(declare(let.name, t.ok, false), unword(XLoad(tmp, Layout.RESULT_VALUE), t.ok))
                    o += block(thenBody, tail)
                    o
                }
                out += SIf(XNot(isErr(tmp)), then, elsePart())
            }
            else -> err("if let needs a nullable value or a Result, found ${v.ty.zonk().show()}", condition.span)
        }
        return
    }
    val (thenFacts, elseFacts) = condFacts(condition)
    val c = cond(condition)
    val then = block(thenBody, tail, thenFacts)
    val els = scoped { elseFacts.forEach { (v, t) -> cur.narrowed.last()[v] = t }; elsePart() }
    out += SIf(c, then, els)
    if (diverges(then)) elseFacts.forEach { (v, t) -> cur.narrowed.last()[v] = t }
    if (els.isNotEmpty() && diverges(els)) thenFacts.forEach { (v, t) -> cur.narrowed.last()[v] = t }
}

// ── assignment ────────────────────────────────────────────────────────────

private fun binOpOf(op: AssignOp): BinaryOp? = when (op) {
    AssignOp.ASSIGN -> null
    AssignOp.PLUS_ASSIGN -> BinaryOp.PLUS; AssignOp.MINUS_ASSIGN -> BinaryOp.MINUS; AssignOp.STAR_ASSIGN -> BinaryOp.STAR
    AssignOp.SLASH_ASSIGN -> BinaryOp.SLASH; AssignOp.INT_DIV_ASSIGN -> BinaryOp.INT_DIV; AssignOp.MOD_ASSIGN -> BinaryOp.MOD
    AssignOp.AMP_ASSIGN -> BinaryOp.BIT_AND; AssignOp.PIPE_ASSIGN -> BinaryOp.BIT_OR; AssignOp.XOR_ASSIGN -> BinaryOp.BIT_XOR
    AssignOp.LSHIFT_ASSIGN -> BinaryOp.LSHIFT; AssignOp.RSHIFT_ASSIGN -> BinaryOp.RSHIFT
}

private fun Elaborator.assign(s: AssignStmt, out: MutableList<S>) {
    val op = binOpOf(s.op)
    // `_ = e` evaluates e and says that its value, a Result above all, is not wanted.
    if (s.target is WildcardExpr) {
        if (op != null) err("`_` takes only `=`", s.span)
        out += SExpr(expr(s.value, null))
        return
    }
    /** New value for a place whose current value is [current] and whose type is [ty]. */
    fun newValue(current: () -> X, ty: Ty): X {
        val v = if (op == null) expr(s.value, ty) else binary(op, current(), expr(s.value, null), s.span)
        return copyIfStruct(coerce(v, ty, s.value.span))
    }
    // `e` parses as Euler's number; as a target it can only be a variable of that name.
    when (val t = s.target) {
        is IdentExpr -> {
            val v = lookupVar(t.name)
            if (v != null) {
                if (!v.mutable) err("cannot assign to '${t.name}': it is declared with let", s.span)
                // The target is not elaborated as an expression, so its type is recorded here for the tools that ask.
                analysis?.let {
                    if (t.span.start.line > 0) {
                        if (currentFile == mainFile) it.types += t.span to v.ty
                        else if (it.everyFile) it.otherTypes[currentFile to t.span] = v.ty
                    }
                }
                val x = newValue({ readVar(v) }, v.ty)
                killNarrowing(v)
                out += SAssign(v, x)
                return
            }
            val sc = cur.selfClass
            if (sc != null && lookupVar("self") != null && (sc.fieldIndex(t.name) >= 0 || sc.findSetter(t.name) != null)) {
                assignMember(XLocal(lookupVar("self")!!), t.name, ::newValue, out, s.span); return
            }
            val g = globals[t.name] ?: if (t.name in poisoned) err(FOLLOWS_FROM_AN_ERROR, t.span) else undefined("name", t.name, t.span)
            out += SAssignGlobal(g, newValue({ XGlobal(g) }, g.ty))
        }
        is MemberAccessExpr -> {
            val r = expr(t.receiver, null)
            if (r.ty.isStruct()) { assignMember(placed(r, out, t.receiver.span), t.member, ::newValue, out, s.span); return }
            val (let, tmp) = temp(r, "recv")
            out += let
            assignMember(tmp, t.member, ::newValue, out, s.span)
        }
        is IndexExpr -> {
            val r0 = expr(t.receiver, null)
            val (let, r) = if (r0.ty.isStruct()) SBlock(emptyList()) to placed(r0, out, t.receiver.span) else temp(r0, "recv")
            out += let
            val idx = t.indices.map { it.expr ?: err("'*' cannot be assigned through", it.span) }
            when (val rtp = r.ty.head()) {
                is TPtr -> {
                    val one = idx.singleOrNull() ?: err("a pointer takes one index", s.span)
                    val (letI, i) = temp(coerce(expr(one, TInt), TInt, one.span), "idx"); out += letI
                    val valueTy = if (rtp.isFloat) TFloat else TInt
                    out += ptrStore(r, rtp, i, newValue({ ptrLoad(r, rtp, i, s.span) }, valueTy), s.span)
                }
                is TBuffer -> {
                    val one = idx.singleOrNull() ?: err("a Buffer takes one index", s.span)
                    val (letI, i) = temp(coerce(expr(one, TInt), TInt, one.span), "idx"); out += letI
                    out += SExpr(bufferSet(r, rtp, i, newValue({ bufferGet(r, rtp, i) }, rtp.elem)))
                }
                is TArray -> {
                    var arr: X = r; var elem = rtp.elem
                    for (i in 0 until idx.size - 1) {
                        val inner = elem.head() as? TArray ?: err("too many indices for ${r.ty.zonk().show()}", s.span)
                        arr = unword(rt("nv_array_get", TWord, arr, coerce(expr(idx[i], TInt), TInt, idx[i].span)), elem)
                        elem = inner.elem
                    }
                    val (letA, a) = temp(arr, "arr"); out += letA
                    val (letI, i) = temp(coerce(expr(idx.last(), TInt), TInt, idx.last().span), "idx"); out += letI
                    val x = newValue({ unword(rt("nv_array_get", TWord, a, i), elem) }, elem)
                    out += SExpr(rt("nv_array_set", TUnit, a, i, word(x)))
                }
                is TMap -> {
                    val (letK, k) = temp(coerce(expr(idx[0], rtp.key), rtp.key, idx[0].span), "key"); out += letK
                    val x = newValue({ unword(rt("nv_map_get", TWord, r, word(k)), rtp.value) }, rtp.value)
                    out += SExpr(rt("nv_map_set", TUnit, r, word(k), word(x)))
                }
                is TClass -> {
                    val args = idx.map { CallArg(null, it, it.span) }
                    val value = if (op == null) s.value else BinaryExpr(s.span, op, s.target, s.value)
                    out += SExpr(callMethod(r, "[]=", args + CallArg(null, value, s.value.span), null, s.span, null))
                }
                else -> err("cannot assign through an index on ${r.ty.zonk().show()}", s.span)
            }
        }
        is ParenExpr -> assign(s.copy(target = t.inner), out)
        is TupleLiteralExpr -> {
            // `(a, b) = (b, a + b)`: the whole right-hand side is worked out before anything is assigned.
            if (op != null) err("a tuple of places takes `=` only", s.span)
            val names = t.elements.map { fresh("\$part") }
            destructure(TupleBinding(s.value.span, names), expr(s.value, null), false, out)
            t.elements.forEachIndexed { i, place -> assign(AssignStmt(s.span, place, AssignOp.ASSIGN, IdentExpr(s.value.span, names[i])), out) }
        }
        else -> err("this expression cannot be assigned to", s.target.span)
    }
}

/**
 * The struct [x] as the place it is in, for an assignment to one of its fields: a struct is a
 * value, so a temporary that held it would be a copy, and the change would be made to that. What
 * the place is made of (the object a field belongs to, an array and an index) is put in
 * temporaries, so that it is worked out once though the place is read and written. A struct that
 * is in no place (the result of a call, what a map gave) cannot be assigned through.
 */
internal fun Elaborator.placed(x: X, out: MutableList<S>, span: SourceSpan?): X {
    fun kept(part: X, name: String): X { val (let, v) = temp(part, name); out += let; return v }
    return when (x) {
        is XLocal, is XGlobal -> x
        is XLazy -> placed(x.force(), out, span)
        is XConv -> XConv(x.kind, placed(x.x, out, span), x.ty)
        is XLoad -> XLoad(if (x.obj.ty.isStruct()) placed(x.obj, out, span) else kept(x.obj, "recv"), x.index)
        is XRt -> if (x.name == "nv_array_get") XRt(x.name, listOf(kept(x.args[0], "arr"), kept(x.args[1], "idx")), x.ty)
            else notPlaced(span)
        else -> notPlaced(span)
    }
}

private fun Elaborator.notPlaced(span: SourceSpan?): Nothing = throw ElabError(
    "this struct is a copy, and a change to its field would be made to the copy: a struct is a value, and what a call or a map gives is one of its own. " +
        "Put it in a `var`, change that, and store it back", span, currentFile, code = "struct-copy")

private fun Elaborator.assignMember(obj: X, name: String, newValue: (() -> X, Ty) -> X, out: MutableList<S>, span: SourceSpan) {
    val t = obj.ty.head() as? TClass ?: err("cannot assign to member '$name' of ${obj.ty.zonk().show()}", span)
    val m = classSubst(t)
    val idx = t.info.fieldIndex(name)
    if (idx >= 0) checkVisible(name, fileOf[t.info], t.info.fields[idx].visibility, span)
    val setter = t.info.findSetter(name)
    if (setter != null) {
        val ty = setter.params[0].ty.subst(m)
        val x = newValue({ member(obj, name, span) }, ty)
        out += SExpr(invoke(setter, obj, listOf(x), m, TUnit, t.info.isOpen))
        return
    }
    if (idx < 0) err("'${t.info.name}' has no field '$name'", span)
    val ft = t.info.fields[idx].ty.subst(m)
    out += SStore(obj, Layout.FIELDS + idx, newValue({ unword(XLoad(obj, Layout.FIELDS + idx), ft) }, ft))
}

// ── loops ─────────────────────────────────────────────────────────────────

/**
 * What is iterated when [e] stands after `in`: a literal of two elements is the closed interval between them
 * (ADR-012), unless an element is written as something that cannot be a bound, and then it is the array.
 */
internal fun Elaborator.iterated(e: Expr): Expr {
    if (e !is ArrayLiteralExpr || e.these || e.elements.size != 2) return e
    fun notABound(x: Expr): Boolean = when (x) {
        is ParenExpr -> notABound(x.inner)
        is InterpolatedStringExpr, is RawStringExpr, is FloatLitExpr, is BoolLitExpr, is NilExpr,
        is TupleLiteralExpr, is ArrayLiteralExpr, is MapLiteralExpr, is EmptyMapExpr, is LambdaExpr -> true
        else -> false
    }
    if (e.elements.any(::notABound)) return e
    return RangeExpr(e.span, RangeKind.CLOSED, e.elements[0], e.elements[1]).also { literalIntervals[it] = true }
}

/** A bound of [range] as an int. When the range was written `[a, b]`, a wrong type is told as what that means here. */
internal fun Elaborator.bound(e: Expr, range: RangeExpr): X =
    try { coerce(expr(e, TInt), TInt, e.span) } catch (err: ElabError) {
        if (range !in literalIntervals || err.found == null) throw err
        notAnInterval(err.found, e.span)
    }

private fun notAnInterval(found: String, span: SourceSpan): Nothing = throw ElabError(
    "after `in`, `[a, b]` is the interval from a to b, whose ends are int, not $found; " +
        "for these two and nothing between them, write braces: `{a, b}`", span, code = "pair-is-interval", expected = "int", found = found)

/** Loop over [iterable], binding [binding] afresh in each iteration. */
internal fun Elaborator.forLoop(binding: Binding, iterable: Expr, label: String?, span: SourceSpan?, body: () -> List<S>): List<S> = scoped {
    val out = mutableListOf<S>()
    var it0 = if (iterable is ParenExpr) iterable.inner else iterable
    // Where something is iterated, `[a, b]` is the closed interval (ADR-012); elsewhere it is a two-element array.
    it0 = iterated(it0)
    if (it0 is RangeExpr) {
        val start = bound(it0.start, it0)
        val end = bound(it0.end, it0)
        val i = Var(fresh("\$i"), TInt, true)
        val (letEnd, e) = temp(end, "end")
        val openLeft = it0.kind == RangeKind.OPEN || it0.kind == RangeKind.HALF_OPEN_LEFT
        val openRight = it0.kind == RangeKind.OPEN || it0.kind == RangeKind.HALF_OPEN_RIGHT
        out += SLet(i, if (openLeft) XBin(BinaryOp.PLUS, start, XInt(1), TInt, null) else start)
        out += letEnd
        val inner = scoped {
            val o = mutableListOf<S>()
            destructure(binding, XLocal(i), false, o)
            o += body(); o
        }
        out += SWhile(XBin(if (openRight) BinaryOp.LT else BinaryOp.LEQ, XLocal(i), e, TBool, null), inner, label,
            listOf(SAssign(i, XBin(BinaryOp.PLUS, XLocal(i), XInt(1), TInt, null))))
        return@scoped out
    }
    val src = expr(iterable, null)
    fun indexed(arr: X, elem: Ty) {
        val (letA, a) = temp(arr, "arr"); out += letA
        val i = Var(fresh("\$i"), TInt, true)
        out += SLet(i, XInt(0))
        val inner = scoped {
            val o = mutableListOf<S>()
            destructure(binding, unword(rt("nv_array_get", TWord, a, XLocal(i)), elem), false, o)
            o += body(); o
        }
        out += SWhile(XBin(BinaryOp.LT, XLocal(i), rt("nv_array_len", TInt, a), TBool, null), inner, label,
            listOf(SAssign(i, XBin(BinaryOp.PLUS, XLocal(i), XInt(1), TInt, null))))
    }
    /** Pull protocol: [next] yields T? until it yields nil. */
    fun pulled(next: () -> X, elem: Ty) {
        val item = Var(fresh("\$item"), TNullable(elem), true)
        val lb = label ?: fresh("for")
        val inner = scoped {
            val o = mutableListOf<S>()
            val call = next()
            val some = taken(call)
            if (some != null) {
                o += some.pre
                o += SIf(XNot(some.present), listOf(SBreak(lb)), emptyList())
                destructure(binding, some.value, false, o)
            } else {
                o += SLet(item, call)
                o += SIf(XIsNull(XLocal(item)), listOf(SBreak(lb)), emptyList())
                destructure(binding, unbox(XLocal(item), elem), false, o)
            }
            o += body(); o
        }
        out += SWhile(null, inner, lb)
    }
    // `for (i, x) in xs.enumerate()` over an array is the index and the element, with no array of tuples made
    // for it. It goes through a copy, as what `enumerate()` gave was one: the body may change the array.
    val numbered = (src as? XRt)?.takeIf { it.name == "nv_array_enumerate" && binding is TupleBinding && binding.names.size == 2 }?.args?.get(0)
    val whole = numbered?.ty?.head() as? TArray
    if (numbered != null && whole != null) {
        val names = (binding as TupleBinding).names
        val (letA, a) = temp(rt("nv_array_copy", numbered.ty, numbered), "arr"); out += letA
        val i = Var(fresh("\$i"), TInt, true)
        out += SLet(i, XInt(0))
        val inner = scoped {
            val o = mutableListOf<S>()
            if (names[0] != "_") o += SLet(declare(names[0], TInt, false), XLocal(i))
            if (names[1] != "_") o += SLet(declare(names[1], whole.elem, false), unword(rt("nv_array_get", TWord, a, XLocal(i)), whole.elem))
            o += body(); o
        }
        out += SWhile(XBin(BinaryOp.LT, XLocal(i), rt("nv_array_len", TInt, a), TBool, null), inner, label,
            listOf(SAssign(i, XBin(BinaryOp.PLUS, XLocal(i), XInt(1), TInt, null))))
        return@scoped out
    }
    when (val t = src.ty.head()) {
        is TArray -> indexed(src, t.elem)
        TStr -> indexed(rt("nv_str_chars", TArray(TChar), src), TChar)
        is TMap -> {
            val (letM, m) = temp(src, "map"); out += letM
            if (binding is TupleBinding) {
                if (binding.names.size != 2) err("a map is iterated as (key, value)", binding.span)
                val (letK, keys) = temp(rt("nv_map_keys", TArray(t.key), m), "keys"); out += letK
                val i = Var(fresh("\$i"), TInt, true)
                out += SLet(i, XInt(0))
                val inner = scoped {
                    val o = mutableListOf<S>()
                    val k = declare(binding.names[0], t.key, false)
                    o += SLet(k, unword(rt("nv_array_get", TWord, keys, XLocal(i)), t.key))
                    o += SLet(declare(binding.names[1], t.value, false), unword(rt("nv_map_get", TWord, m, word(XLocal(k))), t.value))
                    o += body(); o
                }
                out += SWhile(XBin(BinaryOp.LT, XLocal(i), rt("nv_array_len", TInt, keys), TBool, null), inner, label,
                    listOf(SAssign(i, XBin(BinaryOp.PLUS, XLocal(i), XInt(1), TInt, null))))
            } else indexed(rt("nv_map_keys", TArray(t.key), m), t.key)
        }
        is TSeq -> { val (l, g) = temp(src, "gen"); out += l; pulled({ rt("nv_gen_next", TNullable(t.elem), g) }, t.elem) }
        is TChan -> { val (l, c) = temp(src, "chan"); out += l; pulled({ rt("nv_chan_recv", TNullable(t.elem), c) }, t.elem) }
        is TClass -> {
            // Iterator protocol: iterator() returns an object whose next() returns T?; or the object has next() itself.
            var itX: X = src
            if (t.info.findMethods("iterator").isNotEmpty() || t.info.findMethods("iter").isNotEmpty())
                itX = callMethod(src, if (t.info.findMethods("iterator").isNotEmpty()) "iterator" else "iter", emptyList(), null, span, null)
            val (l, itv) = temp(itX, "iter"); out += l
            when (val itT = itv.ty.head()) {
                is TSeq -> pulled({ rt("nv_gen_next", TNullable(itT.elem), itv) }, itT.elem)
                is TArray -> indexed(itv, itT.elem)
                is TClass -> {
                    if (itT.info.findMethods("next").isEmpty()) err("'${itT.info.name}' cannot be iterated: it has no next() method", span)
                    val probe = callMethod(itv, "next", emptyList(), null, span, null)
                    val elem = (probe.ty.head() as? TNullable)?.inner ?: err("next() must return T? to be used in a for loop", span)
                    pulled({ callMethod(itv, "next", emptyList(), null, span, null) }, elem)
                }
                else -> err("cannot iterate over ${itv.ty.zonk().show()}", span)
            }
        }
        else -> err("cannot iterate over ${src.ty.zonk().show()}", iterable.span)
    }
    out
}

// ── inline assembly ───────────────────────────────────────────────────────

/**
 * `{name}` in an instruction names a local variable, bound to a register.
 * `{ret}` names the result register: when a block for the target architecture
 * uses it, the function returns that value and the Nordvest fallback below the
 * block is not run.
 */
private fun Elaborator.asmStmt(s: AsmStmt, out: MutableList<S>) {
    if (normArch(s.arch) != normArch(targetArch)) return
    val text = s.instructions.joinToString("\n").replace("$", "$$")
    val names = Regex("\\{([A-Za-z_][A-Za-z0-9_]*)(?::([a-z]))?}").findAll(text).map { it.groupValues[1] }.toList().distinct()
    val inputs = mutableListOf<Pair<String, X>>()
    var template = text
    var hasRet = false
    for (n in names) {
        if (n == "ret") { hasRet = true; continue }
        val v = lookupVar(n) ?: err("@asm refers to '{$n}', which is not a local variable", s.span)
        val x = readVar(v)
        if (x.ty.head() != TInt && x.ty.head() != TFloat && x.ty.head() != TBool) err("@asm operand '$n' must be an int, float or bool", s.span)
        inputs += n to (if (x.ty.head() == TBool) XIf(x, XInt(1), XInt(0), TInt) else x)
    }
    template = Regex("\\{([A-Za-z_][A-Za-z0-9_]*)(?::([a-z]))?}").replace(template) { m ->
        val n = if (m.groupValues[1] == "ret") "out" else m.groupValues[1]
        if (m.groupValues[2].isNotEmpty()) "\${$n:${m.groupValues[2]}}" else "\$$n"
    }
    val rt = cur.retTy.head()
    if (hasRet) {
        if (rt != TInt && rt != TFloat) err("@asm with {ret} needs a function that returns int or float", s.span)
        out += SReturn(XAsm(template, inputs, "out", s.clobbers, rt))
    } else out += SExpr(XAsm(template, inputs, null, s.clobbers, TUnit))
}

// ── par ───────────────────────────────────────────────────────────────────

/** The collection of a `par` construct as an array, with its element type. */
internal fun Elaborator.parSource(p: ParExpr): Pair<X, Ty> {
    // In iteration position a two-element literal is the closed interval [a, b], as in a plain for loop.
    val it = iterated(p.iterable)
    // A range or any other iterable is first gathered into an array.
    val x = if (it is RangeExpr) expr(ListComprehensionExpr(it.span, IdentExpr(it.span, "\$i"), listOf(ComprehensionGenerator(IdentBinding(it.span, "\$i"), it, it.span)), null), null)
            else expr(it, null)
    val elem = (x.ty.head() as? TArray)?.elem ?: err("par needs an array or a range, not ${x.ty.zonk().show()}", p.span)
    return x to elem
}

internal fun Elaborator.parName(b: Binding): String =
    (b as? IdentBinding)?.name ?: err("a par loop binds one name; destructure inside the body", b.span)

/** `for x ∈ xs par`: the body becomes a function run once per element on a pool of threads. */
private fun Elaborator.parFor(s: ForStmt): List<S> {
    if (s.label != null) err("a par loop cannot have a label: its iterations do not run in order", s.span)
    val (arr, elem) = parSource(s.iterable as ParExpr)
    val body = makeClosure(listOf(parName(s.binding) to elem), TUnit) { block(s.body) }
    return listOf(SExpr(rt("nv_par_each", TUnit, arr, body)))
}
