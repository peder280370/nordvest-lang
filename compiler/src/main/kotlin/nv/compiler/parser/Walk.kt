package nv.compiler.parser

/**
 * What is directly inside a node of the syntax tree: each expression goes to [x] and each list of
 * statements to [block], in the order they are written. The one place that knows the shape of
 * every statement and expression: neither `when` has an `else`, so a new node does not compile
 * until it is named here, and a question asked through [walk] ("is this name assigned in the
 * loop?") cannot miss what the node holds.
 */
fun parts(e: Expr, x: (Expr) -> Unit, block: (List<Stmt>) -> Unit) {
    when (e) {
        is IntLitExpr, is FloatLitExpr, is BoolLitExpr, is NilExpr, is CharLitExpr, is RawStringExpr,
        is ConstPiExpr, is ConstInfExpr, is ConstEExpr, is IdentExpr, is WildcardExpr, is EmptyMapExpr -> {}
        is InterpolatedStringExpr -> e.parts.forEach { if (it is StringInterpolationPart) x(it.expr) }
        is ParenExpr -> x(e.inner)
        is JumpExpr -> block(listOf(e.stmt))
        is NamedErrorExpr -> x(e.body)
        is LambdaExpr -> when (val b = e.body) { is ExprLambdaBody -> x(b.expr); is BlockLambdaBody -> block(b.stmts) }
        is BinaryExpr -> { x(e.left); x(e.right) }
        is ChainedCompareExpr -> e.operands.forEach(x)
        is UnaryExpr -> x(e.operand)
        is MemberAccessExpr -> x(e.receiver)
        is SafeNavExpr -> x(e.receiver)
        is CallExpr -> { x(e.callee); e.args.forEach { x(it.expr) }; e.trailingLambda?.let(x) }
        is IndexExpr -> { x(e.receiver); e.indices.forEach { it.expr?.let(x) } }
        is ResultPropagateExpr -> x(e.operand)
        is ForceUnwrapExpr -> x(e.operand)
        is TypeTestExpr -> x(e.operand)
        is SafeCastExpr -> x(e.operand)
        is ForceCastExpr -> x(e.operand)
        is InlineIfExpr -> { x(e.condition); x(e.thenExpr); e.elseIfClauses.forEach { x(it.condition); x(it.thenExpr) }; x(e.elseExpr) }
        is ArrayLiteralExpr -> e.elements.forEach(x)
        is MapLiteralExpr -> e.entries.forEach { x(it.key); x(it.value) }
        is TupleLiteralExpr -> e.elements.forEach(x)
        is RangeExpr -> { x(e.start); x(e.end) }
        is ListComprehensionExpr -> {
            e.generators.forEach { g -> x(g.iterable); g.guard?.let(x) }
            e.guard?.let(x); e.key?.let(x); x(e.body)
        }
        is QuantifierExpr -> {
            e.iterable?.let(x)
            e.guard?.let(x)
            when (val b = e.body) { is InlineQuantifierBody -> x(b.expr); is BlockQuantifierBody -> block(b.stmts); is BareIterableBody -> x(b.iterable) }
        }
        is MatchExpr -> {
            x(e.subject)
            for (arm in e.arms) {
                inPattern(arm.pattern, x)
                arm.guard?.let(x)
                when (val b = arm.body) { is ExprMatchArmBody -> x(b.expr); is BlockMatchArmBody -> block(b.stmts) }
            }
        }
        is SpawnExpr -> x(e.expr)
        is ParExpr -> x(e.iterable)
        is BuilderCallExpr -> e.assignments.forEach { x(it.second) }
    }
}

fun parts(s: Stmt, x: (Expr) -> Unit, block: (List<Stmt>) -> Unit) {
    when (s) {
        is BreakStmt, is ContinueStmt, is AsmStmt, is BytesStmt, is CBlockStmt, is CppBlockStmt -> {}
        is LetStmt -> s.initializer?.let(x)
        is VarStmt -> s.initializer?.let(x)
        is ReturnStmt -> s.value?.let(x)
        is IfStmt -> {
            x(s.condition); block(s.thenBody)
            s.elseIfClauses.forEach { x(it.condition); block(it.body) }
            s.elseBody?.let(block)
        }
        is GuardLetStmt -> { x(s.value); block(s.elseBody) }
        is ForStmt -> { x(s.iterable); s.guard?.let(x); s.invariants.forEach { x(it.condition) }; block(s.body) }
        is WhileStmt -> { x(s.condition); s.invariants.forEach { x(it.condition) }; s.decreases?.let { x(it.condition) }; block(s.body) }
        is AssertStmt -> x(s.condition)
        is MatchStmt -> x(s.expr)
        is DeferStmt -> when (val b = s.body) { is SingleStmtDefer -> block(listOf(b.stmt)); is BlockDefer -> block(b.stmts) }
        is ThrowStmt -> x(s.expr)
        is SpawnBlockStmt -> block(s.body)
        is SpawnStmt -> x(s.expr)
        is ParallelStmt -> block(s.body)
        is SelectStmt -> for (arm in s.arms) when (arm) {
            is ReceiveSelectArm -> { x(arm.channel); block(arm.body) }
            is AfterSelectArm -> block(arm.body)
            is DefaultSelectArm -> block(arm.body)
        }
        is YieldStmt -> x(s.expr)
        is UnsafeBlock -> block(s.stmts)
        is AssignStmt -> { x(s.target); x(s.value) }
        is ExprStmt -> x(s.expr)
    }
}

private fun inPattern(p: Pattern, x: (Expr) -> Unit) {
    when (p) {
        is NilPattern, is WildcardPattern, is BindingPattern -> {}
        is OrPattern -> p.alternatives.forEach { inPattern(it, x) }
        is LiteralPattern -> x(p.expr)
        is RangePattern -> x(p.range)
        is TuplePattern -> p.elements.forEach { inPattern(it, x) }
        is TypePattern -> when (val a = p.args) {
            is PositionalTypePatternArgs -> a.patterns.forEach { inPattern(it, x) }
            is NamedTypePatternArgs -> a.fields.forEach { inPattern(it.pattern, x) }
            is NoTypePatternArgs -> {}
        }
    }
}

/**
 * Calls [visit] on every statement and expression in [stmts], each before what is inside it.
 * Where [visit] answers false the walk stays out of that node: that is how a question about one
 * function's own statements leaves a lambda's body alone.
 */
fun walk(stmts: List<Stmt>, visit: (Node) -> Boolean) {
    fun x(e: Expr) { if (visit(e)) parts(e, ::x) { walk(it, visit) } }
    for (s in stmts) if (visit(s)) parts(s, ::x) { walk(it, visit) }
}

fun walk(e: Expr, visit: (Node) -> Boolean) = walk(listOf(ExprStmt(e.span, e)), visit)

/** True when [test] holds for some statement or expression in [stmts]. */
fun anyNode(stmts: List<Stmt>, test: (Node) -> Boolean): Boolean {
    var found = false
    walk(stmts) { n -> if (!found && test(n)) found = true; !found }
    return found
}

fun anyNode(e: Expr, test: (Node) -> Boolean): Boolean = anyNode(listOf(ExprStmt(e.span, e)), test)
