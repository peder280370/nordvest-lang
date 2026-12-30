package nv.compiler.nir

import nv.compiler.lexer.SourceSpan
import nv.compiler.parser.*

// Conditions a program states about itself: requires, ensures, old, assert, loop invariants and
// measures, examples and laws. All are checked while the program runs and left out of a release
// build, where their types are still checked.

/** An `example` clause or a law, as a function that `nv test` runs. [of] is the function an example belongs to. */
internal class Checked(val span: SourceSpan, val of: String, val example: Example?, val law: Expr?)

private fun text(e: Expr) = nv.compiler.format.Formatter().expression(e)

/** True when [name] is written in [e] as a name on its own (not as a member of something). */
internal fun mentions(e: Expr, name: String): Boolean = anyNode(e) { it is IdentExpr && it.name == name }

/** The function a clause is written in, for the message: a lambda's clauses belong to the function around it. */
private fun Elaborator.written(): FnInfo { var c = cur; while (c.parent != null) c = c.parent; return c.info }

/** `name requires n ≥ 0 (line 3)`: what a broken contract panics with. */
internal fun contractText(f: FnInfo, word: String, c: Contract): String {
    val where = (f.decl as? Elaborator.Ctor)?.cls?.name ?: f.toString()      // a constructor goes by the name of its class
    return "$where $word ${text(c.condition)} (line ${c.span.start.line})"
}

internal fun Elaborator.contractCheck(c: Contract, message: X): S {
    val holds = coerce(expr(c.condition, TBool), TBool, c.condition.span)
    return SIf(XNot(holds), listOf(SExpr(panicX(message))), emptyList())
}

private fun concat(a: X, b: X): X = XBin(BinaryOp.PLUS, a, b, TStr, null)

/** Each check stands at the line of its clause, which is where a panic from it is reported. */
internal fun Elaborator.checks(word: String, clauses: List<Contract>): List<S> {
    val f = written()
    val out = clauses.flatMap { inClause(word) { listOf(SLine(it.span.start.line), contractCheck(it, XStr(contractText(f, word, it)))) } }
    return if (checksOn(word)) out else emptyList()
}

/** A file that is not the program's own: the library, or a file of another package than the program's. */
internal fun Elaborator.dependency(): Boolean = currentFile.startsWith("<std>") || "/.nv-packages/" in currentFile.replace('\\', '/') ||
    (ownPackage != null && dependencyFiles.getOrPut(currentFile) { nv.compiler.Packages.rootOf(currentFile).let { it != null && it != ownPackage } })

/**
 * Whether clauses of the kind [word] are run here. In the program's own files all are. In a
 * dependency only `requires` is, unless the build says `--contracts all`: a broken precondition is
 * the caller's mistake, a broken postcondition or invariant is the dependency's own, and a program
 * that uses a library should not pay for the library checking itself.
 */
internal fun Elaborator.checksOn(word: String): Boolean = when {
    release || contracts == "none" -> false
    contracts == "all" || !dependency() -> true
    else -> word == "requires"
}

/** The checks a function makes on entry. */
internal fun Elaborator.requiresChecks(clauses: List<Contract>): List<S> = checks("requires", clauses)

internal fun Elaborator.assertion(s: AssertStmt): List<S> = checks("assert", listOf(Contract(s.span, s.condition)))

/**
 * The clauses a method takes over from the methods it implements or overrides: a contract
 * stated on an interface method holds for every implementation.
 */
internal fun Elaborator.inherited(f: FnInfo): Pair<List<Contract>, List<Contract>> {
    val owner = f.owner ?: return emptyList<Contract>() to emptyList()
    val requires = mutableListOf<Contract>()
    val ensures = mutableListOf<Contract>()
    val visited = HashSet<ClassInfo>()
    fun visit(c: ClassInfo) {
        if (!visited.add(c)) return
        for (m in c.methods[f.name].orEmpty()) {
            if (m === f || m.params.size != f.params.size) continue
            val (r, e) = when (val d = m.decl) {
                is FunctionDecl -> d.requires to d.ensures
                is FunctionSignatureDecl -> d.requires to d.ensures
                else -> continue
            }
            if (r.isEmpty() && e.isEmpty()) continue
            if (m.params.map { it.name } != f.params.map { it.name })
                err("'$f' takes over the contract of '$m', so its parameters must have the same names: " +
                    m.params.joinToString(", ") { it.name }, (f.decl as? Node)?.span)
            requires += r; ensures += e
        }
        c.parent?.let { visit(it) }
        c.interfaces.forEach { visit(it) }
    }
    owner.parent?.let { visit(it) }
    owner.interfaces.forEach { visit(it) }
    return requires to ensures
}

/** The `invariant` lines of a class and of the classes it extends. */
internal fun classInvariants(ci: ClassInfo): List<Contract> = generateSequence(ci) { it.parent }.toList().reversed().flatMap { c ->
    val members = when (val d = c.decl) { is ClassDecl -> d.members; is StructDecl -> d.members; is RecordDecl -> d.members; else -> emptyList() }
    members.filterIsInstance<InvariantDecl>().map { Contract(it.span, it.condition) }
}

/** The `requires` lines in the body of [ci] itself: the precondition of its constructor. */
internal fun classRequires(ci: ClassInfo): List<Contract> {
    val members = when (val d = ci.decl) { is ClassDecl -> d.members; is StructDecl -> d.members; is RecordDecl -> d.members; else -> emptyList() }
    return members.filterIsInstance<RequiresDecl>().map { Contract(it.span, it.condition) }
}

/** What a constructor checks before it hands the object over. */
internal fun Elaborator.invariantChecks(ci: ClassInfo): List<S> = checks("invariant", classInvariants(ci))

/**
 * `old(e)` in an `ensures` clause: e is evaluated when the function is entered, and what it gave
 * is read here. An array is copied, so that later changes to it do not show.
 */
internal fun Elaborator.oldValue(arg: Expr, span: SourceSpan): X {
    val sink = oldSink!!
    if (cur !== oldCtx) err("old(…) cannot be used inside a lambda; bind it outside: the clause can be split in two", span)
    if (mentions(arg, "result")) err("old(…) is evaluated on entry, where there is no result yet", span)
    val x = expr(arg, null)
    val kept: X = when (val h = x.ty.head()) {
        is TArray -> rt("nv_array_copy", x.ty, x)
        is TMap -> err("old(…) of a map is not supported yet; take old of what the clause needs, such as old(m.length)", span)
        is TClass -> when (h.info.kind) {
            ClassKind.STRUCT, ClassKind.RECORD -> copyIfStruct(x)
            else -> err("old(…) of a '${x.ty.zonk().show()}' would be the same object and show its later changes; " +
                "take old of the values the clause needs, such as old(x.count)", span)
        }
        else -> x
    }
    val name = fresh("\$old")
    val v = Var(name, x.ty, false)
    sink += SLet(v, kept)
    cur.scopes.first()[name] = v
    return expr(IdentExpr(span, name), null)
}

/**
 * `while` with `invariant` and `decreases` lines. The invariants are checked each time the
 * condition is about to be tested. The measure is read at the top of the body: it may not be
 * negative there, and must be smaller than the time before.
 */
internal fun Elaborator.whileLoop(s: WhileStmt, out: MutableList<S>) {
    val (thenFacts, _) = condFacts(s.condition)
    out += checks("invariant", s.invariants)
    val c = cond(s.condition)
    val pre = mutableListOf<S>()
    s.decreases?.let { d ->
        val measure = coerce(expr(d.condition, TInt), TInt, d.condition.span)
        if (!checksOn("decreases")) return@let
        val prev = Var(fresh("\$prev"), TInt, true)
        val started = Var(fresh("\$started"), TBool, true)
        out += SLet(prev, XInt(0)); out += SLet(started, XBool(false))
        val (letM, m) = temp(measure, "measure")
        val said = contractText(written(), "decreases", d)
        pre += SLine(d.span.start.line); pre += letM
        pre += SIf(XBin(BinaryOp.LT, m, XInt(0), TBool, null),
            listOf(SExpr(panicX(concat(XStr("$said: it is negative: "), toStr(m))))), emptyList())
        pre += SIf(XIf(XLocal(started), XBin(BinaryOp.GEQ, m, XLocal(prev), TBool, null), XBool(false), TBool),
            listOf(SExpr(panicX(concat(concat(concat(XStr("$said: it was "), toStr(XLocal(prev))), XStr(" and is now ")), toStr(m))))), emptyList())
        pre += SAssign(prev, m); pre += SAssign(started, XBool(true))
    }
    val body = block(s.body, facts = thenFacts.filter { (v, _) -> !assignedIn(s.body, v.name) })
    out += SWhile(c, pre + body, s.label, checks("invariant", s.invariants))
}

/**
 * `for` with `invariant` lines: they hold before each iteration and, unless they mention the
 * loop variable, once more after the loop. When an invariant mentions `seen` or `rest`, the
 * collection is put in an array first and the loop runs over that.
 */
internal fun Elaborator.forWithInvariants(s: ForStmt, out: MutableList<S>) {
    val sp = s.span
    val usesSeen = s.invariants.any { mentions(it.condition, "seen") }
    val usesRest = s.invariants.any { mentions(it.condition, "rest") }
    val names = when (val b = s.binding) { is IdentBinding -> listOf(b.name); is TupleBinding -> b.names }
    val after = s.invariants.filter { c -> names.none { mentions(c.condition, it) } }
    if (!usesSeen && !usesRest) {
        out += forLoop(s.binding, s.iterable, s.label, sp) { checks("invariant", s.invariants) + block(s.body) }
        out += scoped { checks("invariant", after) }
        return
    }
    if (s.iterable is ParExpr) err("`seen` and `rest` have no meaning in a `par` loop, which has no order", sp)
    /** The loop over an array of the elements, counting them, with `seen` and `rest` bound for each check. */
    fun counted(body: List<Stmt>): List<S> = scoped {
        val o = mutableListOf<S>()
        val all = fresh("\$all")
        val item = fresh("\$e")
        stmt(LetStmt(sp, false, IdentBinding(sp, all), null,
            ListComprehensionExpr(sp, IdentExpr(sp, item), listOf(ComprehensionGenerator(IdentBinding(sp, item), s.iterable, sp)), null)), o)
        val n = Var(fresh("\$n"), TInt, true)
        cur.scopes.last()[n.name] = n
        o += SLet(n, XInt(0))
        fun part(name: String, method: String) = LetStmt(sp, false, IdentBinding(sp, name), null,
            CallExpr(sp, MemberAccessExpr(sp, IdentExpr(sp, all), method), listOf(CallArg(null, IdentExpr(sp, n.name), sp)), null))
        fun checked(clauses: List<Contract>): List<S> = scoped {
            val c = mutableListOf<S>()
            if (clauses.any { mentions(it.condition, "seen") }) stmt(part("seen", "take"), c)
            if (clauses.any { mentions(it.condition, "rest") }) stmt(part("rest", "drop"), c)
            c += checks("invariant", clauses)
            c
        }
        o += forLoop(s.binding, IdentExpr(sp, all), s.label, sp) {
            checked(s.invariants) + SAssign(n, XBin(BinaryOp.PLUS, XLocal(n), XInt(1), TInt, null)) + block(body)
        }
        o += checked(after)
        o
    }
    if (!checksOn("invariant")) {
        counted(emptyList())            // for the types of the invariants; nothing of it runs
        out += forLoop(s.binding, s.iterable, s.label, sp) { block(s.body) }
    } else out += counted(s.body)
}

/** The body of the function made from an `example` clause or a law. */
internal fun Elaborator.checkedBody(c: Checked): List<S> = inClause("example") { checkedBodyOf(c) }

private fun Elaborator.checkedBodyOf(c: Checked): List<S> {
    c.law?.let { e ->
        if (!(e is QuantifierExpr && (e.op == QuantifierOp.FORALL || e.op == QuantifierOp.EXISTS) && e.body is InlineQuantifierBody && e.binding != null && e.iterable != null && e.iterable !is ParExpr))
            err("a law is a claim of the form `∀ x ∈ xs: p` or `∃ x ∈ xs: p`", c.span)
        return listOf<S>(SLine(c.span.start.line)) + claim(e)
    }
    val x = c.example!!
    return scoped {
        val o = mutableListOf<S>()
        for (st in x.setup) stmt(st, o)
        o += SLine(x.condition.span.start.line)
        val said = "example of ${c.of} failed: ${text(x.condition)} (line ${x.condition.span.start.line})"
        val e = x.condition
        if (e is BinaryExpr && e.op == BinaryOp.EQ && e.left !is NilExpr && e.right !is NilExpr) {
            // Say what the left side was: it is what a reader needs to correct the example or the function.
            val (letL, l) = temp(expr(e.left, null), "got")
            o += letL
            val r = expr(e.right, l.ty.head().takeIf { it !is TMeta })
            o += SIf(XNot(binary(BinaryOp.EQ, l, r, e.span)), listOf(SExpr(panicX(concat(XStr("$said: the left side is "), toStr(l))))), emptyList())
        } else o += contractCheck(Contract(x.span, e), XStr(said))
        o
    }
}

/** A function without a body that states a contract: the checks, around the call of the C function. */
internal fun Elaborator.checkedExternBody(f: FnInfo, d: FunctionSignatureDecl, params: List<Var>): List<S> {
    val twin = f.unchecked ?: err("internal: '${f.name}' has no body", d.span)
    val call = invoke(twin, null, params.map { XLocal(it) }, emptyMap(), f.ret, false)
    return requiresChecks(d.requires) + if (f.ret.head() == TUnit) listOf(SExpr(call)) else listOf(SReturn(call))
}

/** `x ∈ xs`: inside an interval for a number or a char, and `xs.contains(x)` for everything else. */
internal fun Elaborator.membership(left: Expr, right: Expr, span: SourceSpan): X {
    val r = if (right is ParenExpr) right.inner else right
    val l = expr(left, null)
    val (letL, x) = temp(l, "x")
    val lh = l.ty.head()
    // As where something is iterated, `[a, b]` after ∈ is the closed interval (ADR-012).
    val interval = when {
        r is RangeExpr -> r
        r is ArrayLiteralExpr && !r.these && r.elements.size == 2 && (lh == TInt || lh == TFloat || lh == TChar) -> RangeExpr(r.span, RangeKind.CLOSED, r.elements[0], r.elements[1])
        else -> null
    }
    if (interval != null) {
        val openLeft = interval.kind == RangeKind.OPEN || interval.kind == RangeKind.HALF_OPEN_LEFT
        val openRight = interval.kind == RangeKind.OPEN || interval.kind == RangeKind.HALF_OPEN_RIGHT
        val hint = lh.takeIf { it !is TMeta }
        val above = binary(if (openLeft) BinaryOp.GT else BinaryOp.GEQ, x, expr(interval.start, hint), span)
        val below = binary(if (openRight) BinaryOp.LT else BinaryOp.LEQ, x, expr(interval.end, hint), span)
        return XBlock(listOf(letL), XIf(above, below, XBool(false), TBool))
    }
    return scoped {
        val name = fresh("\$x")
        cur.scopes.last()[name] = x.v
        coerce(expr(CallExpr(span, MemberAccessExpr(span, right, "contains"), listOf(CallArg(null, IdentExpr(left.span, name), left.span)), null), TBool), TBool, span)
            .let { XBlock(listOf(letL), it) }
    }
}

/** True for the getter of a `model → T` line. */
internal fun isModel(f: FnInfo): Boolean = (f.decl as? ComputedPropertyDecl)?.annotations?.any { it.name == "model" } == true

/**
 * A model says what an object is, for its contracts, and nothing a program runs may depend on it:
 * that is what lets a library state one without any cost to the programs that use the library.
 * So it may be read in a clause, but not in `requires`, which is checked in every program.
 */
internal fun Elaborator.modelUse(span: SourceSpan?) {
    when (clause) {
        null -> err("'model' says what the object is, for its contracts: it can be read in ensures, invariant, assert, example and laws, not in the code that runs", span)
        "requires" -> err("'model' cannot be read in requires, which is checked in every program that calls this; state the condition with a method, such as size()", span)
        else -> {}
    }
}
