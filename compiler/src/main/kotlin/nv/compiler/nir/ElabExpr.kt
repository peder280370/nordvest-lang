package nv.compiler.nir

import nv.compiler.lexer.SourceSpan
import nv.compiler.parser.*

internal fun parseIntLit(text: String, span: SourceSpan?): Long {
    val t = text.replace("_", "")
    return try {
        when {
            t.startsWith("0x") || t.startsWith("0X") -> java.lang.Long.parseUnsignedLong(t.substring(2), 16)
            t.startsWith("0b") || t.startsWith("0B") -> java.lang.Long.parseUnsignedLong(t.substring(2), 2)
            t.startsWith("0o") || t.startsWith("0O") -> java.lang.Long.parseUnsignedLong(t.substring(2), 8)
            else -> t.toLong()
        }
    } catch (_: NumberFormatException) { throw ElabError("integer literal '$text' is out of range", span) }
}

internal fun unescape(s: String): String {
    if ('\\' !in s) return s
    val sb = StringBuilder(); var i = 0
    while (i < s.length) {
        val c = s[i]
        if (c != '\\' || i + 1 >= s.length) { sb.append(c); i++; continue }
        when (val n = s[i + 1]) {
            'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r'); '0' -> sb.append('\u0000')
            '\\' -> sb.append('\\'); '"' -> sb.append('"'); '\'' -> sb.append('\''); '{' -> sb.append('{'); '}' -> sb.append('}')
            'u' -> {
                val close = s.indexOf('}', i)
                if (i + 2 < s.length && s[i + 2] == '{' && close > 0) { sb.appendCodePoint(s.substring(i + 3, close).toInt(16)); i = close + 1; continue }
                val four = s.substring(i + 2, minOf(i + 6, s.length))
                if (four.length == 4 && four.all { it.digitToIntOrNull(16) != null }) { sb.appendCodePoint(four.toInt(16)); i += 6; continue }
                sb.append("\\u")
            }
            else -> { sb.append('\\'); sb.append(n) }
        }
        i += 2
    }
    return sb.toString()
}

internal fun Elaborator.readVar(v: Var): X {
    val nt = narrowedType(v) ?: return XLocal(v)
    return if (v.ty.head() is TNullable) unbox(XLocal(v), nt) else retype(XLocal(v), nt)
}

internal fun Elaborator.expr(e: Expr, expected: Ty?): X {
    val x = exprCore(e, expected)
    analysis?.let {
        if (e.span.start.line > 0) {
            if (currentFile == mainFile) it.types += e.span to x.ty
            else if (it.everyFile) it.otherTypes[currentFile to e.span] = x.ty
        }
    }
    return x
}

private fun Elaborator.exprCore(e: Expr, expected: Ty?): X = when (e) {
    is IntLitExpr -> { val v = parseIntLit(e.text, e.span); if (expected?.head() == TFloat) XFloat(v.toDouble()) else XInt(v) }
    is FloatLitExpr -> XFloat(e.text.replace("_", "").toDouble())
    is BoolLitExpr -> XBool(e.value)
    is NilExpr -> XNull(expected?.takeIf { it.head() is TNullable } ?: TNullable(meta()))
    is CharLitExpr -> {
        val t = unescape(e.text.removeSurrounding("'"))
        if (t.codePointCount(0, t.length) != 1) err("a char literal holds exactly one character", e.span)
        XInt(t.codePointAt(0).toLong(), TChar)
    }
    is RawStringExpr -> if (literalClass(expected) != null) literalOf(InterpolatedStringExpr(e.span, listOf(StringTextPart(e.span, rawText(e)))), literalClass(expected)!!, raw = true) else XStr(e.text.removePrefix("r").let { t -> if (t.startsWith("\"\"\"")) t.removeSurrounding("\"\"\"") else t.removeSurrounding("\"") })
    is ConstPiExpr -> XFloat(Math.PI)
    is ConstInfExpr -> XFloat(Double.POSITIVE_INFINITY)
    // A local, parameter or pattern binding named `e` shadows Euler's number.
    // Anything the program itself calls `e` hides the constant: a variable, a field or property of the
    // type whose method this is, or a global. (A field once lost to the constant, without an error.)
    is ConstEExpr -> XFloat(Math.E)
    is InterpolatedStringExpr -> literalClass(expected)?.let { literalOf(e, it, raw = false) } ?: interpolate(e)
    is IdentExpr -> ident(e, expected)
    is WildcardExpr -> err("'_' is only meaningful in a pattern or on the right of |>", e.span)
    is ParenExpr -> expr(e.inner, expected)
    is JumpExpr -> { val o = mutableListOf<S>(); stmt(e.stmt, o); XBlock(o, panicX(XStr("unreachable"))) }
    is NamedErrorExpr -> throw ElabError("`${e.name} →` after `??` names the error of a Result, and the left side here has none: nil says nothing of why. " +
        "For a function as the other value, put the lambda in brackets", e.nameSpan, code = "no-error-to-name")
    is LambdaExpr -> lambda(e, expected)
    is BinaryExpr -> binaryExpr(e, expected)
    is ChainedCompareExpr -> chain(e)
    is UnaryExpr -> unary(e, expected)
    is MemberAccessExpr -> chained(e) ?: memberAccess(e, expected)
    is SafeNavExpr -> safeNav(e.receiver) { obj -> member(obj, e.member, e.span) }
    is CallExpr -> chained(e) ?: call(e, expected)
    is IndexExpr -> chained(e) ?: index(e)
    is ResultPropagateExpr -> propagate(expr(e.operand, null), e.span)
    is ForceUnwrapExpr -> forceUnwrap(expr(e.operand, null), e.span)
    is TypeTestExpr -> typeTest(expr(e.operand, null), resolveType(e.type, allTypeParams()), e.span)
    is SafeCastExpr -> {
        val x = expr(e.operand, null); val ty = resolveType(e.type, allTypeParams())
        val (let, t) = temp(x, "cast")
        XBlock(listOf(let), XIf(typeTest(t, ty, e.span), retype(box(castTo(t, ty, e.span, checked = false)), TNullable(ty)), XNull(TNullable(ty)), TNullable(ty)))
    }
    is ForceCastExpr -> castTo(expr(e.operand, null), resolveType(e.type, allTypeParams()), e.span, checked = true)
    is InlineIfExpr -> inlineIf(e, expected)
    is ArrayLiteralExpr -> arrayLiteral(e, expected)
    is MapLiteralExpr -> mapLiteral(e.entries, expected)
    is EmptyMapExpr -> mapLiteral(emptyList(), expected)
    is TupleLiteralExpr -> tupleLiteral(e, expected)
    is RangeExpr -> {
        val a = bound(e.start, e); val b = bound(e.end, e)
        val from = if (e.kind == RangeKind.OPEN || e.kind == RangeKind.HALF_OPEN_LEFT) XBin(BinaryOp.PLUS, a, XInt(1), TInt, null) else a
        val to = if (e.kind == RangeKind.CLOSED || e.kind == RangeKind.HALF_OPEN_LEFT) XBin(BinaryOp.PLUS, b, XInt(1), TInt, null) else b
        rt("nv_range", TArray(TInt), from, to)
    }
    is ListComprehensionExpr -> comprehension(e, expected)
    is QuantifierExpr -> quantifier(e, expected)
    is MatchExpr -> matchExpr(e, expected)
    is SpawnExpr -> spawn(e)
    is ParExpr -> if (e.gpu) err("gpu belongs after the collection of a comprehension or a quantifier", e.span) else err("par belongs after the collection of a for loop, comprehension or quantifier", e.span)
    is BuilderCallExpr -> {
        val ci = classes[e.typeName] ?: err("unknown type '${e.typeName}'" + didYouMean(e.typeName, types = true), e.span)
        construct(ci, e.assignments.map { CallArg(it.first, it.second, it.second.span) }, expected, e.span, emptyList())
    }
}

/**
 * [x] where its text is wanted, in an interpolation or a `print`. A function has none: `"{s.size}"` is nearly
 * always a method written without its brackets, and would print `<fn>`.
 */
/**
 * A call of a function that returns nothing has no value to go on with. The writer usually took the function to
 * give back the object it changed (`q.set(k, v).toString()`), and what would follow is the text "()".
 */
internal fun noValue(e: Expr?, use: String, span: SourceSpan? = e?.span): Nothing {
    val callee = ((e as? CallExpr)?.callee as? MemberAccessExpr)?.member ?: ((e as? CallExpr)?.callee as? IdentExpr)?.name
    val what = if (callee != null) "`$callee` returns nothing" else "this has no value"
    throw ElabError("$what, so there is nothing here to be $use: a function with no `→ T` gives no value. " +
        "If it changes an object, call it on a line of its own and use the object after it", span, code = "no-value")
}

internal fun Elaborator.shown(x: X, e: Expr): X {
    if (x.ty.head() == TUnit) noValue(e, "shown as text")
    if (x.ty.head() !is TFn) return x
    val at = e.span
    if (e is MemberAccessExpr) throw ElabError("'${e.member}' is a method: write `${e.member}()` to call it and show what it gives", at, code = "method-not-called",
        fix = nv.compiler.Suggestion("call it: `${e.member}()`", SourceSpan(at.end, at.end), "()"))
    throw ElabError("this is a function, which has no text to show: call it, or show what it is given", at, code = "method-not-called")
}

private fun rawText(e: RawStringExpr): String = e.text.removePrefix("r").let { t -> if (t.startsWith("\"\"\"")) t.removeSurrounding("\"\"\"") else t.removeSurrounding("\"") }

/**
 * A class marked `@literal`, where that is the type a place asks for: `Sql` of std.sql is one, and a
 * program or a package may mark its own (a piece of HTML, a shell command, a line of a log with its fields).
 */
internal fun Elaborator.literalClass(expected: Ty?): ClassInfo? =
    (expected?.head()?.let { (it as? TNullable)?.inner?.head() ?: it } as? TClass)?.info?.takeIf { c -> c.annotations.any { it.name == "literal" } }

/** What a `@literal` class says of itself, for the one who gave it a `str`: the argument of its annotation. */
internal fun Elaborator.literalAdvice(c: ClassInfo): String = c.annotations.first { it.name == "literal" }.let { annStr(it, null) }?.let { ". " + it } ?: ""

/** The name of a type in the methods a literal calls: `literalInt`, `literalStr`, and a class by its own name. */
private fun literalName(t: Ty): List<String> = when (t) {
    TInt -> listOf("Int"); TFloat -> listOf("Float"); TBool -> listOf("Bool"); TStr -> listOf("Str"); TChar -> listOf("Char")
    is TClass -> generateSequence(t.info) { it.parent }.map { it.name }.toList()      // a variant is given as its sealed class where it has no method of its own
    else -> emptyList()
}

/**
 * A string literal where a value of a `@literal` class is wanted is that value: the class is given the text
 * between the places and each `{value}` apart, as a value and never as text. So what a stranger typed cannot
 * become SQL, or markup, or a command. The class says how: `static fn literal()` makes the empty one, and its
 * methods `literalText(str)` and `literalInt`, `literalStr`, … (`literal` and the name of the value's type)
 * are called for the parts in order, each on what the one before gave. A bare `nil` is `literalNil()`.
 */
private fun Elaborator.literalOf(e: InterpolatedStringExpr, cls: ClassInfo, raw: Boolean): X {
    val made = cls.name
    val start = cls.statics["literal"]?.firstOrNull() ?: throw ElabError("'" + made + "' is marked @literal and has no `static fn literal()`, which makes the one a literal begins as", e.span, code = "literal-value")
    var acc: X = invoke(start, null, emptyList(), emptyMap(), start.ret, false)
    fun add(f: FnInfo, x: X?, span: SourceSpan) {
        acc = invoke(f, acc, listOfNotNull(x?.let { coerce(it, f.params.last().ty, span) }), emptyMap(), f.ret, false)
    }
    fun takes() = cls.methods.keys.filter { it.startsWith("literal") && it != "literalText" && it != "literalNil" }.mapNotNull { cls.methods[it]?.firstOrNull()?.params?.lastOrNull()?.ty }
        .map { (it.head() as? TNullable)?.inner ?: it }.joinToString(", ") { it.zonk().show() }
    for (p in e.parts) when (p) {
        is StringTextPart -> if (p.text.isNotEmpty()) add(cls.methods["literalText"]?.firstOrNull() ?: throw ElabError("'" + made + "' is marked @literal and has no `fn literalText(text: str)`", e.span, code = "literal-value"),
            XStr(if (raw) p.text else unescape(p.text)), p.span)
        is StringInterpolationPart -> {
            if (!p.formatSpec.isNullOrEmpty()) throw ElabError("a value in a literal of `" + made + "` is given to it as it is, so it takes no format (`:" + p.formatSpec + "`): format it into a variable first", p.span, code = "literal-value")
            // A bare `nil` has no type of its own to choose by.
            if (p.expr is NilExpr) {
                add(cls.methods["literalNil"]?.firstOrNull() ?: throw ElabError("a " + made + " literal has no place for a bare nil: it takes " + takes(), p.expr.span, code = "literal-value"), null, p.expr.span)
                continue
            }
            val x = expr(p.expr, null)
            val t = (x.ty.head() as? TNullable)?.inner?.head() ?: x.ty.head()
            val f = literalName(t).firstNotNullOfOrNull { cls.methods["literal" + it]?.firstOrNull() }
                ?: throw ElabError("a value of type " + x.ty.zonk().show() + " has no place in a literal of `" + made + "`, which takes " + takes() + ", or nil. " +
                    "Give it a field of the value, or its text (`x.toString()` in a variable)", p.expr.span, code = "literal-value")
            add(f, x, p.expr.span)
        }
    }
    return acc
}

private fun Elaborator.interpolate(e: InterpolatedStringExpr): X {
    var acc: X? = null
    fun add(x: X) { acc = acc?.let { XBin(BinaryOp.PLUS, it, x, TStr, null) } ?: x }
    for (p in e.parts) when (p) {
        is StringTextPart -> if (p.text.isNotEmpty()) add(XStr(unescape(p.text)))
        is StringInterpolationPart -> {
            val x = shown(expr(p.expr, null), p.expr)
            // `"{row.text("name")}"` would say `Ok("Ada")`: the text of a Result is for the one who looks for a fault.
            if (x.ty.head() is TResult) throw ElabError("this is a ${x.ty.zonk().show()}, and its text is `Ok(…)` or `Err(…)`, never the value: write `?` after it to pass an error on, " +
                "`!` to stop on one, or `?? other` for a value in its place. To show the Result itself, give it to `print` alone or write `.toString()`", p.expr.span, code = "result-in-text")
            val spec = p.formatSpec
            if (spec.isNullOrEmpty()) add(toStr(x))
            else add(whenKnown(x.ty, TStr) { env -> rt("nv_format", TStr, word(x), descOf(x.ty, env), XStr(spec)) })
        }
    }
    return acc ?: XStr("")
}

// ── names ─────────────────────────────────────────────────────────────────


internal fun Elaborator.fnRef(f: FnInfo, span: SourceSpan?): X {
    if (f.typeParams.isNotEmpty()) err("the generic function '${f.name}' cannot be used as a value; wrap it in a lambda", span)
    if (unresolved(f.ret) && !f.elaborated) force(f)
    need(f)
    return XFnRef(f, TFn(f.params.map { it.ty }, f.ret))
}

private fun Elaborator.ident(e: IdentExpr, expected: Ty?): X {
    val name = e.name
    lookupVar(name)?.let { recordUse(e.span, name, it); return readVar(it) }
    val sc = cur.selfClass
    if (sc != null && (sc.fieldIndex(name) >= 0 || sc.findProperty(name) != null)) {
        val self = lookupVar("self")
        if (self != null) return member(XLocal(self), name, e.span)
    }
    (expected?.head() as? TEnum)?.let { en -> val i = en.info.cases.indexOf(name); if (i >= 0) return XInt(i.toLong(), en) }
    globals[name]?.let { return XGlobal(read(it)) }
    fns[name]?.let { recordUse(e.span, name, it); return fnRef(it, e.span) }
    enumCases[name]?.let { list ->
        if (list.size > 1) throw ElabError("'$name' is a case of ${list.joinToString(" and ") { it.name }}; write the enum name in front", e.span, code = "ambiguous-name")
        return XInt(list[0].cases.indexOf(name).toLong(), TEnum(list[0]))
    }
    classes[name]?.let { ci ->
        if (ci.kind == ClassKind.VARIANT && ci.ctorParamCount == 0) return construct(ci, emptyList(), expected, e.span, emptyList())
        if (ctors[ci]?.params?.isEmpty() == true && ci.kind == ClassKind.VARIANT) return construct(ci, emptyList(), expected, e.span, emptyList())
        err("'$name' is a type, not a value", e.span)
    }
    if (name == "None" && expected?.head() is TNullable) return XNull(expected)
    if (autoload(name)) return ident(e, expected)
    if (name in poisoned) err(FOLLOWS_FROM_AN_ERROR, e.span)
    if (ctorClause && cur.selfClass?.let { c -> c.fields.any { it.name == name } || name in c.properties || name in c.methods } == true)
        err("a class's `requires` is checked before the object exists, so it can name the constructor's parameters and not '$name'; " +
            "what must hold of the fields is an `invariant`", e.span)
    undefined("name", name, e.span)
}

/** "undefined name 'x'", with what the name is called here or the nearest name in scope, and the edit that puts it there. */
internal fun Elaborator.undefined(what: String, name: String, span: SourceSpan?): Nothing {
    // The base of the natural logarithm has a symbol of its own, so that the letter is free to be a name.
    if (name == "e" && what != "type") throw ElabError("undefined name 'e': the constant 2.718… is `ℯ`, which is also written `math.e`", span,
        code = "undefined-name", fix = span?.takeIf { it.end.offset - it.start.offset == 1 }?.let { nv.compiler.Suggestion("write `ℯ`", it, "ℯ") })
    val known = elsewhereName(name)
    val near = didYouMean(name)
    val replacement = known ?: Regex("'(.+)'").find(near)?.groupValues?.get(1)
    val fix = if (replacement != null && span != null && span.start.line > 0 && span.end.offset - span.start.offset == name.length)
        nv.compiler.Suggestion("write `$replacement`", span, replacement) else null
    // Declared in a file of the program that this one does not import: the name is right and the import is missing.
    val home = (fns.anywhere(name) ?: classes.anywhere(name) ?: globals.anywhere(name) ?: enums.anywhere(name))?.let { fileOf[it] }?.takeIf { !it.startsWith("<") && it != currentFile }
    if (home != null) throw ElabError("undefined $what '$name': it is declared in ${java.io.File(home).name}, which this file does not import; add `import ${scopeOf(home).let { m -> if (nv.compiler.Packages.rootOf(home) == nv.compiler.Packages.rootOf(currentFile)) m.substringAfter('.') else m }}`", span)
    throw ElabError("undefined $what '$name'" + (elsewhere(name) ?: near), span, fix = fix)
}

private fun elsewhereName(name: String): String? = when (name) {
    "null", "None", "undefined", "nullptr", "NULL" -> "nil"
    "True" -> "true"
    "False" -> "false"
    "this" -> "self"
    else -> null
}

/** What a name from another language is called here. */
internal fun elsewhere(name: String): String? = when (name) {
    "null", "None", "undefined", "nullptr", "NULL" -> "; the absent value is `nil`"
    "True", "False" -> "; the booleans are `true` and `false`"
    "this" -> "; the object a method is called on is `self`"
    "println", "printf", "puts", "echo", "console" -> "; printing is `print(x)`, and `print(\"x = {x}\")` formats"
    else -> null
}

/** Load the library module that defines the function or type [name], if there is one that is not loaded yet. */
internal fun Elaborator.autoload(name: String): Boolean {
    val mod = Elaborator.LIBRARY_NAMES[name] ?: Elaborator.LIBRARY_TYPES[name] ?: return false
    if (mod in loadedModules) return false
    return loadLibrary(mod)
}

// ── lambdas ───────────────────────────────────────────────────────────────

internal fun Elaborator.withCopies(list: List<CaptureItem>, build: () -> X): X {
    if (list.isEmpty()) return build()
    return scoped {
        val lets = list.map { c ->
            val v = lookupVar(c.name) ?: err("undefined name '${c.name}' in capture list", c.span)
            val x = readVar(v)
            SLet(declare(c.name, x.ty, true), copyIfStruct(x))
        }
        XBlock(lets, build())
    }
}

private fun Elaborator.lambda(e: LambdaExpr, expected: Ty?): X {
    // Where a function or nil is wanted (`var chosen: Handler? = nil`), the lambda is the function.
    val exp = expected?.head().let { (it as? TNullable)?.inner?.head() ?: it } as? TFn
    val tps = allTypeParams()
    // `(a, b) → …` where one tuple is passed takes the tuple apart.
    val apart = exp != null && exp.params.size == 1 && e.params.size > 1 && e.params.all { it.type == null } &&
        (exp.params[0].head() as? TTuple)?.items?.size == e.params.size
    if (exp != null && exp.params.size != e.params.size && !(e.params.isEmpty() && exp.params.size == 1) && !apart)
        err("this lambda takes ${e.params.size} parameter(s), but ${exp.params.size} are expected", e.span)
    val implicitIt = exp != null && e.params.isEmpty() && exp.params.size == 1
    val params = if (implicitIt) listOf("it" to exp!!.params[0])
    else if (apart) listOf("\$tuple" to exp!!.params[0])
    else e.params.mapIndexed { i, p -> p.name to (p.type?.let { resolveType(it, tps) } ?: exp?.params?.getOrNull(i) ?: meta()) }
    val ret: Ty = exp?.ret ?: meta()
    return withCopies(e.captureList) {
        makeClosure(params, ret) {
            val parts = mutableListOf<S>()
            if (apart) destructure(TupleBinding(e.span, e.params.map { it.name }), readVar(lookupVar("\$tuple")!!), false, parts)
            parts + when (val b = e.body) {
                is ExprLambdaBody -> {
                    val x = expr(b.expr, if (unresolved(ret) || ret.head() == TUnit) null else ret)
                    when {
                        ret.head() == TUnit -> listOf(SExpr(x), SReturn(null))
                        x.ty.head() == TUnit -> { if (!unify(ret, TUnit)) mismatch(ret, TUnit, b.span); listOf(SExpr(x), SReturn(null)) }
                        x.ty.head() == TNever -> listOf(SExpr(x))
                        else -> listOf(SReturn(copyIfStruct(coerce(x, ret, b.span))))
                    }
                }
                is BlockLambdaBody -> fnBody(b.stmts, b.span)
            }
        }
    }
}

/**
 * A lambda written where a method of an array takes one, as its body built in place: given the
 * values of its parameters and the type its result must have (null: whatever it has), the
 * expression. So `xs.map(x → x * 2)` is a loop the optimiser sees whole, where a closure is a call
 * through the runtime for each element. Null for anything else, which is then a closure as before:
 * a function passed by name, a block body, a capture list, parameter types or a tuple taken apart,
 * and a body that leaves (`?? → v`, `e?`), since in place that would leave the function around it.
 */
internal fun Elaborator.inPlace(arg: Expr?, takes: Int): ((List<X>, Ty?) -> X)? {
    val e = (if (arg is ParenExpr) arg.inner else arg) as? LambdaExpr ?: return null
    val b = e.body as? ExprLambdaBody ?: return null
    if (e.captureList.isNotEmpty() || e.params.any { it.type != null }) return null
    val names = when {
        e.params.size == takes -> e.params.map { it.name }
        e.params.isEmpty() && takes == 1 -> listOf("it")
        else -> return null
    }
    if (anyNode(b.expr) { it is JumpExpr || it is ResultPropagateExpr || it is YieldStmt || it is LambdaExpr || it is SpawnExpr }) return null
    return { values, want ->
        scoped {
            val lets = names.zip(values).map { (n, v) -> SLet(declare(n, v.ty, false), v) }
            val x = expr(b.expr, want?.takeUnless { unresolved(it) || it.head() == TUnit })
            XBlock(lets, if (want == null || want.head() == TUnit || x.ty.head() == TNever) x else copyIfStruct(coerce(x, want, b.span)))
        }
    }
}

/** The statements that run [body] with each element of the array [a], a local, in order; an array that grows meanwhile is followed to its end, as the runtime's loops do. */
internal fun Elaborator.eachOf(a: X, elem: Ty, label: String? = null, body: (X) -> List<S>): List<S> {
    val i = Var(fresh("\$i"), TInt, true)
    val inner = body(unword(rt("nv_array_get", TWord, a, XLocal(i)), elem))
    return listOf(SLet(i, XInt(0)), SWhile(XBin(BinaryOp.LT, XLocal(i), rt("nv_array_len", TInt, a), TBool, null), inner, label,
        listOf(SAssign(i, XBin(BinaryOp.PLUS, XLocal(i), XInt(1), TInt, null)))))
}

private fun Elaborator.spawn(e: SpawnExpr): X {
    val body = e.expr
    val ret = meta()
    val build = {
        makeClosure(emptyList(), ret, { it.isTask = true }) {
            if (body is LambdaExpr && body.params.isEmpty()) when (val b = body.body) {
                is BlockLambdaBody -> fnBody(b.stmts, b.span)
                is ExprLambdaBody -> spawnValue(expr(b.expr, null), ret)
            } else spawnValue(expr(body, null), ret)
        }
    }
    // `spawn f(x)` passes the values its arguments have now: every `var` it mentions is snapshotted.
    // A block has to say so itself, with `spawn [copy x]`.
    val copies = if (body is LambdaExpr) body.captureList
        else namesIn(body).filter { n -> lookupVar(n)?.let { it in userVars } == true }.map { CaptureItem(true, it, e.span) }
    val closure = withCopies(copies, build)
    return rt("nv_spawn", TTask(ret), closure, descOf(ret))
}

/** Every identifier mentioned anywhere inside [node]. */
private fun namesIn(node: Any?, out: MutableSet<String> = LinkedHashSet()): Set<String> {
    when (node) {
        is IdentExpr -> out += node.name
        is Node -> for (f in node.javaClass.declaredFields) {
            if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
            f.isAccessible = true
            namesIn(f.get(node), out)
        }
        is Collection<*> -> node.forEach { namesIn(it, out) }
        is Pair<*, *> -> { namesIn(node.first, out); namesIn(node.second, out) }
        is CallArg -> namesIn(node.expr, out)
        is IndexArg -> namesIn(node.expr, out)
    }
    return out
}

private fun Elaborator.spawnValue(x: X, ret: Ty): List<S> =
    if (x.ty.head() == TUnit) { unify(ret, TUnit); listOf(SExpr(x), SReturn(null)) } else listOf(SReturn(coerce(x, ret, null)))

// ── operators ─────────────────────────────────────────────────────────────

internal fun opSymbol(op: BinaryOp): String = when (op) {
    BinaryOp.PLUS -> "+"; BinaryOp.MINUS -> "-"; BinaryOp.STAR -> "*"; BinaryOp.SLASH -> "/"; BinaryOp.INT_DIV -> "÷"
    BinaryOp.MOD -> "%"; BinaryOp.POWER -> "^"; BinaryOp.BIT_AND -> "&"; BinaryOp.BIT_OR -> "|"; BinaryOp.BIT_XOR -> "⊕"
    BinaryOp.LSHIFT -> "<<"; BinaryOp.RSHIFT -> ">>"; BinaryOp.AND -> "and"; BinaryOp.OR -> "or"
    BinaryOp.EQ -> "=="; BinaryOp.NEQ -> "!="; BinaryOp.LT -> "<"; BinaryOp.GT -> ">"; BinaryOp.LEQ -> "<="; BinaryOp.GEQ -> ">="
    BinaryOp.PIPELINE -> "▷"; BinaryOp.NIL_PIPELINE -> "?▷"; BinaryOp.NULL_COALESCE -> "??"
    BinaryOp.IMPLIES -> "⇒"; BinaryOp.ELEM_OF -> "∈"; BinaryOp.NOT_ELEM_OF -> "∉"
}

private fun hasWildcard(e: Expr): Boolean = when (e) {
    is WildcardExpr -> true
    is CallExpr -> e.args.any { hasWildcard(it.expr) } || hasWildcard(e.callee)
    is MemberAccessExpr -> hasWildcard(e.receiver)
    is BinaryExpr -> hasWildcard(e.left) || hasWildcard(e.right)
    is UnaryExpr -> hasWildcard(e.operand)
    is ParenExpr -> hasWildcard(e.inner)
    is ResultPropagateExpr -> hasWildcard(e.operand)
    is ForceUnwrapExpr -> hasWildcard(e.operand)
    is ChainedCompareExpr -> e.operands.any { hasWildcard(it) }
    is SafeCastExpr -> hasWildcard(e.operand)
    is ForceCastExpr -> hasWildcard(e.operand)
    is TypeTestExpr -> hasWildcard(e.operand)
    is IndexExpr -> hasWildcard(e.receiver) || e.indices.any { it.expr?.let(::hasWildcard) ?: false }
    is ArrayLiteralExpr -> e.elements.any(::hasWildcard)
    is InterpolatedStringExpr -> e.parts.any { it is StringInterpolationPart && hasWildcard(it.expr) }
    else -> false
}

private fun fillWildcard(e: Expr, with: Expr): Expr = when (e) {
    is WildcardExpr -> with
    is CallExpr -> e.copy(callee = fillWildcard(e.callee, with), args = e.args.map { it.copy(expr = fillWildcard(it.expr, with)) })
    is MemberAccessExpr -> e.copy(receiver = fillWildcard(e.receiver, with))
    is BinaryExpr -> e.copy(left = fillWildcard(e.left, with), right = fillWildcard(e.right, with))
    is UnaryExpr -> e.copy(operand = fillWildcard(e.operand, with))
    is ParenExpr -> e.copy(inner = fillWildcard(e.inner, with))
    is ResultPropagateExpr -> e.copy(operand = fillWildcard(e.operand, with))
    is ForceUnwrapExpr -> e.copy(operand = fillWildcard(e.operand, with))
    is ChainedCompareExpr -> e.copy(operands = e.operands.map { fillWildcard(it, with) })
    is SafeCastExpr -> e.copy(operand = fillWildcard(e.operand, with))
    is ForceCastExpr -> e.copy(operand = fillWildcard(e.operand, with))
    is TypeTestExpr -> e.copy(operand = fillWildcard(e.operand, with))
    is IndexExpr -> e.copy(receiver = fillWildcard(e.receiver, with), indices = e.indices.map { it.copy(expr = it.expr?.let { x -> fillWildcard(x, with) }) })
    is ArrayLiteralExpr -> e.copy(elements = e.elements.map { fillWildcard(it, with) })
    is InterpolatedStringExpr -> e.copy(parts = e.parts.map { if (it is StringInterpolationPart) it.copy(expr = fillWildcard(it.expr, with)) else it })
    else -> e
}

/**
 * In a step of `?▷`, an `e?` or an `e ?? → …` whose `e` does not hold the value that comes through, or
 * null: whether the function is left would then turn on a value the test does not read. The step
 * itself, where it has no `_` and the value is its first argument, holds it.
 */
private fun Elaborator.passedBy(step: Expr): Expr? {
    val bare = !hasWildcard(step)
    fun reads(x: Expr) = hasWildcard(x) || (bare && (x === step || (step as? ResultPropagateExpr)?.operand === x))
    var found: Expr? = null
    walk(step) { n ->
        if (found == null && n is ResultPropagateExpr && !reads(n.operand) && !reads(n)) found = n
        if (found == null && n is BinaryExpr && n.op == BinaryOp.NULL_COALESCE && (n.right is JumpExpr || (n.right as? NamedErrorExpr)?.body is JumpExpr) && !reads(n.left)) found = n
        found == null && n !is LambdaExpr
    }
    return found
}

private fun Elaborator.binaryExpr(e: BinaryExpr, expected: Ty?): X {
    when (e.op) {
        BinaryOp.PIPELINE, BinaryOp.NIL_PIPELINE -> {
            val l = expr(e.left, null)
            fun into(value: X, want: Ty?): X = scoped {
                val name = fresh("\$pipe")
                val v = declare(name, value.ty, false)
                val hole = IdentExpr(e.left.span, name)
                val rhs = if (hasWildcard(e.right)) fillWildcard(e.right, hole)
                else if (e.right is CallExpr) e.right.let { c -> c.copy(args = listOf(CallArg(null, hole, hole.span)) + c.args) }
                else CallExpr(e.span, e.right, listOf(CallArg(null, hole, hole.span)), null)
                XBlock(listOf(SLet(v, value)), expr(rhs, want))
            }
            if (e.op == BinaryOp.PIPELINE) return into(l, expected)
            passedBy(e.right)?.let { n ->
                throw ElabError("this is in a step of `?▷` and does not read the value that comes through (`_`), so it would leave the function only when the left side has a value: " +
                    "a step is passed by whole when there is none, and nothing in it is run. Take it before the pipe: `let v = …?`, and use `v` in the step", n.span, code = "step-passed-by")
            }
            // `a ?▷ f(_)`: nil passes by; a value goes into f, and what f gives is the result (a `T?` either way).
            // On a Result an `Err` passes by as it is, and a value goes into f: what f gives is the new value,
            // or, where f gives a Result itself, the result (its error being of the same type).
            (l.ty.head() as? TResult)?.let { lt ->
                val (let, t) = temp(l, "res")
                val (let2, v) = temp(unword(XLoad(t, Layout.RESULT_VALUE), lt.ok), "ok")
                val res = into(v, null)
                val given = res.ty.head()
                if (given is TResult) {
                    if (!unify(given.err, lt.err)) throw ElabError("the right side of `?▷` fails with ${given.err.zonk().show()}, and the left side with ${lt.err.zonk().show()}: " +
                        "one Result cannot hold both; take the value first with `?` or `?? → …`", e.right.span, code = "type-mismatch")
                    val ty = TResult(given.ok, lt.err)
                    return XBlock(listOf(let), XIf(isErr(t), retype(t, ty), XBlock(listOf(let2), res), ty))
                }
                val ty = TResult(res.ty, lt.err)
                return XBlock(listOf(let), XIf(isErr(t), retype(t, ty), XBlock(listOf(let2), okOf(res, ty)), ty))
            }
            if (l.ty.head() !is TNullable) throw ElabError("the left side of `?▷` is ${l.ty.zonk().show()}, which is never nil: write `▷`", e.left.span,
                code = "may-be-nil".takeIf { false })
            return safeNavOf(l) { into(it, null) }
        }
        BinaryOp.NULL_COALESCE -> return coalesce(e, expected)
        BinaryOp.AND -> {
            val l = cond(e.left)
            val r = scoped { condFacts(e.left).first.forEach { (v, t) -> cur.narrowed.last()[v] = t }; cond(e.right) }
            return XIf(l, r, XBool(false), TBool)
        }
        BinaryOp.OR -> {
            val l = cond(e.left)
            val r = scoped { condFacts(e.left).second.forEach { (v, t) -> cur.narrowed.last()[v] = t }; cond(e.right) }
            return XIf(l, XBool(true), r, TBool)
        }
        BinaryOp.IMPLIES -> {
            val l = cond(e.left)
            val r = scoped { condFacts(e.left).first.forEach { (v, t) -> cur.narrowed.last()[v] = t }; cond(e.right) }
            return XIf(l, r, XBool(true), TBool)
        }
        BinaryOp.ELEM_OF -> return membership(e.left, e.right, e.span)
        BinaryOp.NOT_ELEM_OF -> return XNot(membership(e.left, e.right, e.span))
        BinaryOp.EQ, BinaryOp.NEQ, BinaryOp.LT, BinaryOp.GT, BinaryOp.LEQ, BinaryOp.GEQ -> {
            if (e.left is NilExpr) { val r = expr(e.right, null); return binary(e.op, XNull(r.ty), r, e.span) }
            val l = expr(e.left, null)
            val hint = l.ty.head().let { if (it is TMeta) null else if (it is TNullable && e.right !is NilExpr) it.inner else it }
            val r = expr(e.right, hint)
            return binary(e.op, l, r, e.span)
        }
        else -> {
            // A float is wanted of the whole, not of the operands of `& | ⊕ << >>`, which are whole numbers:
            // `(seed >> 40) / 2.0` must not make a float of the 40.
            val bits = e.op in setOf(BinaryOp.BIT_AND, BinaryOp.BIT_OR, BinaryOp.BIT_XOR, BinaryOp.LSHIFT, BinaryOp.RSHIFT)
            val hint = expected?.head()?.takeIf { it == TFloat && !bits }
            // Of two arrays joined, one says the type for a literal on the other side: `steps + ["create index …"]`
            // where `steps` is a `[Sql]`. So does a value of a `@literal` class for the text beside it.
            val joined = expected?.takeIf { e.op == BinaryOp.PLUS && it.head() is TArray && !unresolved(it) }
            val l = expr(e.left, hint ?: joined)
            val lh = l.ty.head()
            val r = expr(e.right, when {
                lh == TFloat || lh == TInt && hint == TFloat -> TFloat
                lh is TEnum -> lh
                e.op == BinaryOp.PLUS && lh is TArray && !unresolved(lh) -> lh
                e.op == BinaryOp.PLUS && literalClass(lh) != null -> lh
                else -> null
            })
            return binary(e.op, l, r, e.span)
        }
    }
}

internal fun Elaborator.binary(op: BinaryOp, l: X, r: X, span: SourceSpan?): X = when (op) {
    BinaryOp.EQ -> equality(l, r, span)
    // A class that defines `!=` itself is asked directly; otherwise a != b is the negation of a == b.
    BinaryOp.NEQ -> (l.ty.head() as? TClass)?.takeIf { r !is XNull && it.info.findMethods("!=").isNotEmpty() }
        ?.let { callMethodX(l, "!=", listOf(r), span) } ?: XNot(equality(l, r, span))
    BinaryOp.LT, BinaryOp.GT, BinaryOp.LEQ, BinaryOp.GEQ -> comparison(op, l, r, span)
    BinaryOp.AND -> XIf(coerce(l, TBool, span), coerce(r, TBool, span), XBool(false), TBool)
    BinaryOp.OR -> XIf(coerce(l, TBool, span), XBool(true), coerce(r, TBool, span), TBool)
    else -> arith(op, l, r, span)
}

private fun settle(l: X, r: X): Boolean {
    val a = l.ty.head(); val b = r.ty.head()
    if (a is TMeta && b !is TMeta) unify(a, b)
    else if (b is TMeta && a !is TMeta) unify(b, a)
    else if (a is TMeta) { unify(a, b); return false }
    return true
}

private fun Elaborator.arith(op: BinaryOp, l: X, r: X, span: SourceSpan?): X {
    if (!settle(l, r)) return XLazy(l.ty) { if (unresolved(l.ty)) unify(l.ty, TInt); arith(op, l, r, span) }
    val a = l.ty.head(); val b = r.ty.head()
    fun bad(): Nothing = err("operator '${opSymbol(op)}' is not defined for ${l.ty.zonk().show()} and ${r.ty.zonk().show()}" +
        // `[0] * n`, as Python repeats a list: there the elements of `[[0] * 3] * 2` are one array twice.
        (if (op == BinaryOp.STAR && (l.ty.head() is TArray && r.ty.head() == TInt || l.ty.head() == TInt && r.ty.head() is TArray))
            ". An array of one value n times is a comprehension, which makes the value anew each time: `[0 for i in [0, n[]`" else ""), span)
    if (a is TVec || b is TVec) return vecArith(op, l, r, span) ?: bad()
    if (a is TPtr) return ptrArith(op, l, r, span) ?: bad()
    if (a is TClass) {
        val sym = opSymbol(op)
        val alt = when (op) { BinaryOp.BIT_XOR -> "xor"; BinaryOp.INT_DIV -> "div"; else -> sym }
        val name = listOf(sym, alt).firstOrNull { a.info.findMethods(it).isNotEmpty() } ?: bad()
        return callMethodX(l, name, listOf(r), span)
    }
    if (a == TStr || b == TStr) return when {
        op == BinaryOp.PLUS -> XBin(op, toStr(l), toStr(r), TStr, span)
        op == BinaryOp.STAR && a == TStr && b == TInt -> rt("nv_str_repeat", TStr, l, r)
        else -> bad()
    }
    if (a is TArray && op == BinaryOp.PLUS) return rt("nv_array_concat", l.ty, l, coerce(r, l.ty, span))
    if (a == TBool && b == TBool && op in setOf(BinaryOp.BIT_AND, BinaryOp.BIT_OR, BinaryOp.BIT_XOR)) return XBin(op, l, r, TBool, span)
    fun num(t: Ty) = t == TInt || t == TFloat || t == TChar
    if (!num(a) || !num(b)) bad()
    val bitwise = op in setOf(BinaryOp.BIT_AND, BinaryOp.BIT_OR, BinaryOp.BIT_XOR, BinaryOp.LSHIFT, BinaryOp.RSHIFT)
    if (a == TFloat || b == TFloat || op == BinaryOp.SLASH) {
        if (bitwise) bad()
        return XBin(op, coerce(asInt(l), TFloat, span), coerce(asInt(r), TFloat, span), TFloat, span)
    }
    return XBin(op, asInt(l), asInt(r), TInt, span)
}

private fun Elaborator.asInt(x: X): X = if (x.ty.head() == TChar) retype(x, TInt) else x

/** Bring both operands to one type for a comparison. */
private fun Elaborator.balance(l: X, r: X, span: SourceSpan?): Pair<X, X> {
    val a = l.ty.head(); val b = r.ty.head()
    if (a is TMeta || b is TMeta) { settle(l, r); return l to r }
    if (a == TFloat && b == TInt) return l to coerce(r, TFloat, span)
    if (a == TInt && b == TFloat) return coerce(l, TFloat, span) to r
    if (a is TNullable && b !is TNullable) return l to coerce(r, l.ty, span)
    if (b is TNullable && a !is TNullable) return coerce(l, r.ty, span) to r
    if (a is TClass && b is TClass) {
        if (a.info.isSubclassOf(b.info)) return coerce(l, r.ty, span) to r
        if (b.info.isSubclassOf(a.info)) return l to coerce(r, l.ty, span)
    }
    return l to coerce(r, l.ty, span)
}

internal fun Elaborator.equality(l0: X, r0: X, span: SourceSpan?): X {
    if (l0 is XNull && r0 is XNull) return XBool(true)
    if (r0 is XNull) { if (l0.ty.head() !is TNullable && l0.ty.head() !is TMeta && l0.ty.repr() != "ptr") err("a value of type ${l0.ty.zonk().show()} is never nil", span); return XIsNull(l0) }
    if (l0 is XNull) return equality(r0, l0, span)
    val (l, r) = balance(l0, r0, span)
    return whenKnown(l.ty, TBool) { env ->
        when (val t = l.ty.head()) {
            TInt, TFloat, TBool, TChar, TStr, is TEnum, TWord -> XBin(BinaryOp.EQ, l, r, TBool, span)
            is TClass -> if (t.info.findMethods("==").isNotEmpty()) callMethodX(l, "==", listOf(r), span)
                else if (t.info.findMethods("equals").isNotEmpty()) callMethodX(l, "equals", listOf(r), span)
                else rt("nv_eq", TBool, word(l), word(r), descOf(t, env))
            else -> rt("nv_eq", TBool, word(l), word(r), descOf(l.ty, env))
        }
    }
}

private fun Elaborator.comparison(op: BinaryOp, l0: X, r0: X, span: SourceSpan?): X {
    val (l, r) = balance(l0, r0, span)
    return whenKnown(l.ty, TBool) { env ->
        when (val t = l.ty.head()) {
            TInt, TFloat, TChar, TStr, is TEnum, is TMeta -> XBin(op, l, r, TBool, span)
            else -> {
                if (t is TClass) {
                    val sym = opSymbol(op)
                    if (t.info.findMethods(sym).isNotEmpty()) return@whenKnown callMethodX(l, sym, listOf(r), span)
                    val flipped = when (op) { BinaryOp.GT -> "<"; BinaryOp.LT -> ">"; BinaryOp.GEQ -> "<="; else -> ">=" }
                    if (t.info.findMethods(flipped).isNotEmpty()) return@whenKnown callMethodX(r, flipped, listOf(l), span)
                    val cmpName = listOf("compare", "compareTo").firstOrNull { t.info.findMethods(it).isNotEmpty() }
                    if (cmpName != null) return@whenKnown XBin(op, coerce(callMethodX(l, cmpName, listOf(r), span), TInt, span), XInt(0), TBool, span)
                }
                XBin(op, rt("nv_cmp", TInt, word(l), word(r), descOf(l.ty, env)), XInt(0), TBool, span)
            }
        }
    }
}

private fun Elaborator.unary(e: UnaryExpr, expected: Ty?): X = when (e.op) {
    UnaryOp.NEGATE -> {
        val x = expr(e.operand, expected?.takeIf { it.head() == TFloat })
        when (val t = x.ty.head()) {
            TInt -> if (x is XInt) XInt(-x.v) else XNeg(x)
            TFloat -> if (x is XFloat) XFloat(-x.v) else XNeg(x)
            is TClass -> callMethodX(x, listOf("unary-", "neg", "negate").firstOrNull { t.info.findMethods(it).isNotEmpty() }
                ?: err("'${t.info.name}' does not define negation", e.span), emptyList(), e.span)
            is TMeta -> XNeg(x)
            else -> err("cannot negate a value of type ${x.ty.zonk().show()}", e.span)
        }
    }
    UnaryOp.NOT -> XNot(cond(e.operand))
    UnaryOp.BIT_NOT -> XBitNot(coerce(expr(e.operand, TInt), TInt, e.span))
}

private fun Elaborator.coalesce(e: BinaryExpr, expected: Ty?): X {
    val l = expr(e.left, expected?.let { if (it.head() is TNullable) it else TNullable(it) })
    taken(l)?.let { some ->
        val inner = (l.ty.head() as TNullable).inner
        val r = expr(e.right, inner)
        if (r.ty.head() == TNever) return XBlock(some.pre + SIf(XNot(some.present), listOf(SExpr(r)), emptyList()), some.value)
        if (r.ty.head() !is TNullable && r !is XNull)
            return XBlock(some.pre, XIf(some.present, some.value, coerce(r, inner, e.right.span), inner))
    }
    val (let, t) = temp(l, "opt")
    return when (val lt = l.ty.head()) {
        is TNullable -> {
            val r = expr(e.right, lt.inner)
            when {
                r.ty.head() == TNever -> XBlock(listOf(let, SIf(XIsNull(t), listOf(SExpr(r)), emptyList())), unbox(t, lt.inner))
                r.ty.head() is TNullable || r is XNull -> XBlock(listOf(let), XIf(XIsNull(t), coerce(r, l.ty, e.span), t, l.ty))
                else -> {
                    // Two variants of one sealed class meet at the class, as they do in an `if`.
                    val value = unbox(t, lt.inner)
                    val (ta, tb) = lt.inner.head() to r.ty.head()
                    val ty = if (ta is TClass && tb is TClass && ta.info !== tb.info && !tb.info.isSubclassOf(ta.info)) join(value, r, e.right.span) else lt.inner
                    XBlock(listOf(let), XIf(XIsNull(t), coerce(r, ty, e.right.span), coerce(value, ty, e.left.span), ty))
                }
            }
        }
        is TResult -> {
            // `r ?? e → …`: what stands in place of the value may read the error, by the name written.
            val named = e.right as? NamedErrorExpr
            val r = if (named == null) expr(e.right, lt.ok) else scoped {
                val v = declare(named.name, lt.err, false)
                XBlock(listOf(SLet(v, unword(XLoad(t, Layout.RESULT_VALUE), lt.err))), expr(named.body, lt.ok))
            }
            if (r.ty.head() == TNever) XBlock(listOf(let, SIf(isErr(t), listOf(SExpr(r)), emptyList())), unword(XLoad(t, Layout.RESULT_VALUE), lt.ok))
            else XBlock(listOf(let), XIf(isErr(t), coerce(r, lt.ok, e.right.span), unword(XLoad(t, Layout.RESULT_VALUE), lt.ok), lt.ok))
        }
        else -> err("the left side of ?? must be nullable, found ${l.ty.zonk().show()}", e.left.span)
    }
}

/**
 * `a ≤ b < c`: the first two are taken, and if they compare as written the rest is asked of the second and
 * what follows, so each operand is evaluated once, in order, and none after a comparison that failed.
 */
private fun Elaborator.chain(e: ChainedCompareExpr): X {
    if (e.ops.size == 1) return expr(BinaryExpr(e.span, e.ops[0], e.operands[0], e.operands[1]), TBool)
    val first = expr(e.operands[0], null)
    val second = expr(e.operands[1], null)
    return scoped {
        val (a, b) = fresh("\$cmp") to fresh("\$cmp")
        val lets = listOf(SLet(declare(a, first.ty, false), first), SLet(declare(b, second.ty, false), second))
        val held = BinaryExpr(e.span, e.ops[0], IdentExpr(e.operands[0].span, a), IdentExpr(e.operands[1].span, b))
        val rest = ChainedCompareExpr(e.span, listOf<Expr>(IdentExpr(e.operands[1].span, b)) + e.operands.drop(2), e.ops.drop(1))
        XBlock(lets, expr(BinaryExpr(e.span, BinaryOp.AND, held, rest), TBool))
    }
}

/** The `?.` nearest under [e] among its members, calls and indices, and [e] written over [hole] in place of what stands before that `?.`. */
private fun overHole(e: Expr, hole: Expr): Pair<SafeNavExpr, Expr>? = when (e) {
    is SafeNavExpr -> e to MemberAccessExpr(e.span, hole, e.member)
    is MemberAccessExpr -> overHole(e.receiver, hole)?.let { (s, r) -> s to e.copy(receiver = r) }
    is CallExpr -> overHole(e.callee, hole)?.let { (s, r) -> s to e.copy(callee = r) }
    is IndexExpr -> overHole(e.receiver, hole)?.let { (s, r) -> s to e.copy(receiver = r) }
    else -> null
}

/**
 * `a?.b().c()`: what follows a `?.` is passed by with it when `a` is nil, as in Swift, C# and JavaScript, so
 * the members and calls after it are written with `.` and are those of the value, not of a `T?`. Null where
 * [e] has no `?.` under it, or is the call of one (`a?.b()`), which `call` reads itself.
 */
private fun Elaborator.chained(e: Expr): X? {
    if (e is CallExpr && e.callee is SafeNavExpr) return null
    val name = fresh("\$chain")
    val (nav, rest) = overHole(e, IdentExpr(e.span, name)) ?: return null
    val given = expr(nav.receiver, null)
    val from = if (given.ty.head() is TResult) propagate(given, nav.receiver.span) else given
    return safeNavOf(from) { obj -> scoped { val v = declare(name, obj.ty, false); XBlock(listOf(SLet(v, obj)), expr(rest, null)) } }
}

internal fun Elaborator.safeNav(recv: Expr, access: (X) -> X): X {
    val r = expr(recv, null)
    // `f()?.name` on a Result is `?` and then the member: the error goes to the caller, as it does in `(f()?).name`.
    if (r.ty.head() is TResult) return access(propagate(r, recv.span))
    return safeNavOf(r, access)
}

internal fun Elaborator.safeNavOf(r: X, access: (X) -> X): X {
    val inner = (r.ty.head() as? TNullable)?.inner ?: return access(r)
    val (let, t) = temp(r, "opt")
    val (let2, v) = temp(unbox(t, inner), "some")
    val res = access(v)
    return when (res.ty.head()) {
        TUnit -> XBlock(listOf(let, SIf(XNot(XIsNull(t)), listOf(let2, SExpr(res)), emptyList())), XUnit)
        is TNullable -> XBlock(listOf(let), XIf(XIsNull(t), XNull(res.ty), XBlock(listOf(let2), res), res.ty))
        else -> { val ty = TNullable(res.ty); XBlock(listOf(let), XIf(XIsNull(t), XNull(ty), XBlock(listOf(let2), box(res)), ty)) }
    }
}

internal fun panicX(msg: X): X = XRt("nv_panic", listOf(msg), TNever, noreturn = true)

private fun Elaborator.forceUnwrap(x: X, span: SourceSpan?): X {
    val (let, t) = temp(x, "opt")
    return when (val ty = x.ty.head()) {
        is TNullable -> XBlock(listOf(let, SIf(XIsNull(t), listOf(SExpr(panicX(XStr("unwrapped a nil value")))), emptyList())), unbox(t, ty.inner))
        is TResult -> XBlock(listOf(let, SIf(isErr(t), listOf(SExpr(panicX(rt("nv_error_message", TStr, unword(XLoad(t, Layout.RESULT_VALUE), TAny))))), emptyList())), unword(XLoad(t, Layout.RESULT_VALUE), ty.ok))
        is TInt, is TFloat, is TBool, is TStr, is TChar, is TArray, is TMap, is TClass, is TEnum, is TTuple, is TUnit ->
            err("'!' unwraps a nullable or a Result, but this is '${x.ty.zonk().show()}', which is never nil", span)
        else -> x
    }
}

internal fun Elaborator.propagate(x: X, span: SourceSpan?): X {
    val (let, t) = temp(x, "res")
    return when (val ty = x.ty.head()) {
        is TResult -> {
            val rt = cur.retTy.head()
            // Only the program's `main` and a test have no caller to pass an error to: there it ends the run.
            if (rt !is TResult && !(rt is TMeta && cur.parent != null) && !(cur.parent == null && (cur.info.name == "main" || cur.info.isTest)))
                throw ElabError("`?` passes an error on to the caller, and this function returns no Result: declare it `throws` (or `→ Result<…>`), " +
                    "or write `!` to stop the program with the error's message, or `?? value` to carry on with another value", span, code = "nowhere-to-pass")
            val fail: List<S> = if (rt is TResult) listOf(SReturn(retype(t, cur.retTy)))
            else raise(unword(XLoad(t, Layout.RESULT_VALUE), TAny))
            XBlock(listOf(let, SIf(isErr(t), fail, emptyList())), unword(XLoad(t, Layout.RESULT_VALUE), ty.ok))
        }
        is TNullable -> {
            val rt = cur.retTy.head()
            if (rt !is TNullable) err("'?' on a nullable value needs a function that returns a nullable type", span)
            XBlock(listOf(let, SIf(XIsNull(t), listOf(SReturn(XNull(cur.retTy))), emptyList())), unbox(t, ty.inner))
        }
        else -> err("'?' needs a Result or a nullable value, found ${x.ty.zonk().show()}", span)
    }
}

private fun Elaborator.typeTest(x: X, ty: Ty, span: SourceSpan?): X {
    val from = x.ty.head()
    return when (val t = ty.head()) {
        is TClass -> when {
            from is TClass && from.info.isSubclassOf(t.info) -> XBool(true)
            from is TNullable -> { val (let, tmp) = temp(x, "opt"); XBlock(listOf(let), XIf(XIsNull(tmp), XBool(false), typeTest(unbox(tmp, from.inner), ty, span), TBool)) }
            from.repr() == "ptr" -> rt("nv_is_a", TBool, x, XTypeInfo(t.info))
            else -> XBool(false)
        }
        TStr -> if (from == TAny) rt("nv_is_a", TBool, x, XSym("nv_type_str")) else XBool(from == TStr)
        is TNullable -> XBool(true)
        is TArray, is TMap -> {
            // An array as it runs does not say what its elements are, so the answer could only be a guess.
            if (from == TAny) throw ElabError("a value of type any cannot be asked whether it is ${t.show()}: an array or a map does not say, as the program runs, what it holds. " +
                "`Fields.items(x)` of std.value gives an array of objects or strings as an [any]?, and each element can then be asked", span, code = "untestable-type")
            XBool(from == t)
        }
        else -> if (from == TAny) rt("nv_any_is", TBool, x, descOf(t)) else XBool(from == t)
    }
}

private fun Elaborator.castTo(x: X, ty: Ty, span: SourceSpan?, checked: Boolean): X {
    val from = x.ty.head()
    val t = ty.head()
    return when {
        from == t -> x
        t is TPtr && from is TPtr -> { requireUnsafe("casting a pointer", span); retype(x, ty) }
        t is TPtr && from == TInt -> { requireUnsafe("making a pointer from an int", span); retype(x, ty) }
        t == TInt && from is TPtr -> { requireUnsafe("taking an address", span); retype(x, TInt) }
        t == TFloat && (from == TInt || from == TChar) -> XConv(Conv.INT_TO_FLOAT, x, TFloat)
        t == TInt && from == TFloat -> XConv(Conv.FLOAT_TO_INT, x, TInt)
        t == TInt && (from == TChar || from is TEnum) -> retype(x, TInt)
        t == TInt && from == TBool -> XIf(x, XInt(1), XInt(0), TInt)
        t == TChar && from == TInt -> retype(x, TChar)
        t == TStr && from != TAny -> toStr(x)
        t is TEnum && from == TInt -> retype(x, ty)
        from is TNullable -> castTo(if (checked) forceUnwrap(x, span) else unbox(x, from.inner), ty, span, checked)
        t is TClass && from.repr() == "ptr" -> {
            if (!checked || (from is TClass && from.info.isSubclassOf(t.info))) retype(x, ty)
            else {
                val (let, tmp) = temp(x, "cast")
                val msg = XBin(BinaryOp.PLUS, XStr("cast to ${t.info.name} failed: the value is a "), rt("nv_type_name", TStr, tmp), TStr, null)
                XBlock(listOf(let, SIf(XNot(rt("nv_is_a", TBool, tmp, XTypeInfo(t.info))), listOf(SExpr(panicX(msg))), emptyList())), retype(tmp, ty))
            }
        }
        from == TAny -> fromAny(x, ty)
        else -> coerce(x, ty, span)
    }
}

private fun Elaborator.inlineIf(e: InlineIfExpr, expected: Ty?): X {
    val (thenFacts, elseFacts) = condFacts(e.condition)
    val c = cond(e.condition)
    val a = scoped { thenFacts.forEach { (v, t) -> cur.narrowed.last()[v] = t }; expr(e.thenExpr, expected) }
    val b = scoped {
        elseFacts.forEach { (v, t) -> cur.narrowed.last()[v] = t }
        if (e.elseIfClauses.isEmpty()) expr(e.elseExpr, expected ?: a.ty.takeIf { !unresolved(it) && a !is XNull })
        else { val f = e.elseIfClauses.first(); inlineIf(InlineIfExpr(f.span, f.condition, f.thenExpr, e.elseIfClauses.drop(1), e.elseExpr), expected) }
    }
    val ty = expected ?: join(a, b, e.span)
    if (ty.head() == TUnit) return XIf(c, XBlock(listOf(SExpr(a)), XUnit), XBlock(listOf(SExpr(b)), XUnit), TUnit)
    return XIf(c, coerce(a, ty, e.thenExpr.span), coerce(b, ty, e.elseExpr.span), ty)
}

// ── collections ───────────────────────────────────────────────────────────

private fun Elaborator.arrayLiteral(e: ArrayLiteralExpr, expected: Ty?): X {
    val elem: Ty = (expected?.head() as? TArray)?.elem ?: meta()
    val ty = TArray(elem)
    val a = Var(fresh("\$arr"), ty, false)
    val stmts = mutableListOf<S>()
    val items: List<X>
    if (unresolved(elem)) {
        // No element type from context: the elements decide it together, so that variants of one
        // sealed class, or a value next to a nil, meet at their common type.
        val raw = e.elements.map { expr(it, null) }
        var common: X? = null
        raw.forEachIndexed { i, x ->
            val c = common
            common = if (c == null) x else XLocal(Var("\$join", join(c, x, e.elements[i].span), false))
        }
        common?.let { if (it !is XNull) unify(elem, it.ty) }
        items = raw.mapIndexed { i, x -> coerce(x, elem, e.elements[i].span) }
    } else items = e.elements.map { coerce(expr(it, elem), elem, it.span) }
    stmts += SLet(a, rt("nv_array_new", ty, XInt(items.size.toLong()), descOf(elem)))
    for (x in items) stmts += SExpr(rt("nv_array_push", TUnit, XLocal(a), word(copyIfStruct(coerce(x, elem, e.span)))))
    return XBlock(stmts, XLocal(a))
}

private fun Elaborator.mapLiteral(entries: List<MapEntry>, expected: Ty?): X {
    val exp = expected?.head() as? TMap
    val k: Ty = exp?.key ?: meta(); val v: Ty = exp?.value ?: meta()
    val ty = TMap(k, v)
    val m = Var(fresh("\$map"), ty, false)
    val stmts = mutableListOf<S>()
    // With no type for the values from the place, they decide it together, as the elements of an array do.
    val together = unresolved(v)
    val raw = entries.map { en ->
        val kx = expr(en.key, if (unresolved(k)) null else k).let { if (unresolved(k)) { unify(k, it.ty); it } else coerce(it, k, en.key.span) }
        kx to expr(en.value, if (together) null else v)
    }
    if (together) {
        var common: X? = null
        raw.forEachIndexed { i, (_, x) -> val c = common; common = if (c == null) x else XLocal(Var("\$join", join(c, x, entries[i].value.span), false)) }
        common?.let { if (it !is XNull) unify(v, it.ty) }
    }
    val pairs = raw.mapIndexed { i, (kx, vx) -> kx to coerce(vx, v, entries[i].value.span) }
    stmts += SLet(m, rt("nv_map_make", ty, descOf(k), descOf(v)))
    for ((kx, vx) in pairs) stmts += SExpr(rt("nv_map_set", TUnit, XLocal(m), word(kx), word(copyIfStruct(vx))))
    return XBlock(stmts, XLocal(m))
}

internal fun Elaborator.tupleOf(items: List<X>, names: List<String?>? = null): X {
    val ty = TTuple(items.map { it.ty }, names ?: items.map { null })
    val descs = items.map { descOf(it.ty) }
    val t = Var(fresh("\$tup"), ty, false)
    val stmts = mutableListOf<S>()
    if (descs.all { it is XSym || it is XEnumDesc }) stmts += SLet(t, rt("nv_tuple_new", ty, XInt(items.size.toLong()), XDescArray(descs)))
    else {
        val d = Var(fresh("\$descs"), TRaw, false)
        stmts += SLet(d, rt("nv_alloc", TRaw, XInt(items.size * 8L)))
        descs.forEachIndexed { i, x -> stmts += SStore(XLocal(d), i, x) }
        stmts += SLet(t, rt("nv_tuple_new", ty, XInt(items.size.toLong()), XLocal(d)))
    }
    items.forEachIndexed { i, x -> stmts += SStore(XLocal(t), Layout.TUPLE_ITEMS + i, copyIfStruct(x)) }
    return XBlock(stmts, XLocal(t))
}

private fun Elaborator.tupleLiteral(e: TupleLiteralExpr, expected: Ty?): X {
    val exp = (expected?.head() as? TTuple)?.takeIf { it.items.size == e.elements.size }
    if (e.elements.isEmpty()) return XUnit
    val items = e.elements.mapIndexed { i, el ->
        val want = exp?.items?.get(i)
        val x = expr(el, want)
        if (want != null) coerce(x, want, el.span) else if (x is XNull) err("cannot infer the type of nil in a tuple", el.span) else x
    }
    return tupleOf(items, exp?.names)
}

private fun Elaborator.index(e: IndexExpr): X {
    val r = expr(e.receiver, null)
    val idx = e.indices.map { it.expr ?: err("'*' slices are not supported yet", it.span) }
    fun int(x: Expr) = coerce(expr(x, TInt), TInt, x.span)
    fun bounds(range: RangeExpr): Pair<X, X> {
        val a = int(range.start); val b = int(range.end)
        val from = if (range.kind == RangeKind.OPEN || range.kind == RangeKind.HALF_OPEN_LEFT) XBin(BinaryOp.PLUS, a, XInt(1), TInt, null) else a
        val to = if (range.kind == RangeKind.CLOSED || range.kind == RangeKind.HALF_OPEN_LEFT) XBin(BinaryOp.PLUS, b, XInt(1), TInt, null) else b
        return from to to
    }
    val only = idx.singleOrNull()
    return when (val t = r.ty.head()) {
        is TPtr -> ptrLoad(r, t, int(only ?: err("a pointer takes one index", e.span)), e.span)
        is TVec -> vecLane(r, t, int(only ?: err("a vector takes one index", e.span)))
        is TBuffer -> bufferGet(r, t, int(only ?: err("a Buffer takes one index", e.span)))
        is TArray -> {
            if (only is RangeExpr) { val (a, b) = bounds(only); return rt("nv_array_slice", r.ty, r, a, b) }
            if (idx.size == 2 && t.elem.head() !is TArray && t.elem.head() !is TMeta) {
                // Two indices on a one-dimensional array: the closed slice a[i, j].
                return rt("nv_array_slice", r.ty, r, int(idx[0]), XBin(BinaryOp.PLUS, int(idx[1]), XInt(1), TInt, null))
            }
            var cur: X = r; var ty: Ty = r.ty
            for (i in idx) {
                val at = ty.head() as? TArray ?: err("too many indices for ${r.ty.zonk().show()}", e.span)
                cur = unword(rt("nv_array_get", TWord, cur, int(i)), at.elem); ty = at.elem
            }
            cur
        }
        TStr -> {
            if (only is RangeExpr) { val (a, b) = bounds(only); return rt("nv_str_slice", TStr, r, a, b) }
            // Two indices are the closed slice s[i, j], as for an array.
            if (idx.size == 2) return rt("nv_str_slice", TStr, r, int(idx[0]), XBin(BinaryOp.PLUS, int(idx[1]), XInt(1), TInt, null))
            if (only == null) err("a string takes one index, or two for a slice", e.span)
            XConv(Conv.RETYPE, rt("nv_str_char_at", TInt, r, int(only)), TChar)
        }
        is TMap -> {
            if (only == null) err("a map takes one key", e.span)
            rt("nv_map_lookup", TNullable(t.value), r, word(coerce(expr(only, t.key), t.key, only.span)))
        }
        is TTuple -> {
            val i = (only as? IntLitExpr)?.text?.toIntOrNull() ?: err("a tuple index must be an integer literal", e.span)
            if (i !in t.items.indices) err("tuple index $i is out of range", e.span)
            unword(XLoad(r, Layout.TUPLE_ITEMS + i), t.items[i])
        }
        is TClass -> callMethod(r, "[]", idx.map { CallArg(null, it, it.span) }, null, e.span, null)
        else -> err("a value of type ${r.ty.zonk().show()} cannot be indexed", e.span)
    }
}

/** One value per element, computed on all cores: the array `[body for name ∈ source par]`. */
private fun Elaborator.parMap(source: ParExpr, binding: Binding, want: Ty?, value: () -> X): X {
    val (arr, elem) = parSource(source)
    val ret: Ty = want ?: meta()
    val f = makeClosure(listOf(parName(binding) to elem), ret) {
        val x = value()
        if (unresolved(ret)) unify(ret, x.ty)
        listOf(SReturn(copyIfStruct(coerce(x, ret, source.span))))
    }
    return rt("nv_par_map", TArray(ret), arr, f, descOf(ret))
}

private fun Elaborator.comprehension(e: ListComprehensionExpr, expected: Ty?): X {
    if (e.generators.any { (it.iterable as? ParExpr)?.gpu == true }) return gpuMap(e)
    e.generators.firstOrNull { it.iterable is ParExpr }?.let { g ->
        if (e.generators.size > 1 || e.guard != null) err("a par comprehension has one generator and no filter", g.span)
        return parMap(g.iterable as ParExpr, g.binding, (expected?.head() as? TArray)?.elem) { expr(e.body, null) }
    }
    val asMap = expected?.head() as? TMap
    val elem: Ty = if (e.key != null) asMap?.value ?: meta() else (expected?.head() as? TArray)?.elem ?: meta()
    val keyTy: Ty = asMap?.key ?: meta()
    val ty = if (e.key != null) TMap(keyTy, elem) else TArray(elem)
    val acc = Var(fresh("\$acc"), ty, false)
    fun typed(x: Expr, want: Ty): X {
        val v = expr(x, if (unresolved(want)) null else want)
        if (unresolved(want)) unify(want, v.ty)
        return copyIfStruct(coerce(v, want, x.span))
    }
    fun put(): List<S> {
        // A key that comes again takes the later value, as it does in a map literal.
        if (e.key != null) { val k = typed(e.key, keyTy); return listOf(SExpr(rt("nv_map_set", TUnit, XLocal(acc), word(k), word(typed(e.body, elem))))) }
        return listOf(SExpr(rt("nv_array_push", TUnit, XLocal(acc), word(typed(e.body, elem)))))
    }
    // Each filter is evaluated inside the loop it follows; the last one inside the innermost, before the body.
    fun gen(i: Int): List<S> {
        if (i == e.generators.size) return e.guard?.let { g -> val c = cond(g); listOf(SIf(c, put(), emptyList())) } ?: put()
        val g = e.generators[i]
        return forLoop(g.binding, g.iterable, null, g.span) { g.guard?.let { f -> val c = cond(f); listOf(SIf(c, gen(i + 1), emptyList())) } ?: gen(i + 1) }
    }
    val loops = gen(0)
    val made = if (e.key != null) rt("nv_map_make", ty, descOf(keyTy), descOf(elem)) else rt("nv_array_new", ty, comprehensionSize(e), descOf(elem))
    return XBlock(listOf<S>(SLet(acc, made)) + loops, XLocal(acc))
}

/**
 * How many elements a comprehension will produce, when that is cheap to say: one generator over
 * an interval whose bounds are constants, names and arithmetic on them, and no filter. The array
 * is then allocated once instead of growing. 0 otherwise.
 */
private fun Elaborator.comprehensionSize(e: ListComprehensionExpr): X {
    fun simple(x: Expr): Boolean = when (x) {
        is IntLitExpr, is IdentExpr -> true
        is ParenExpr -> simple(x.inner)
        is BinaryExpr -> x.op in setOf(BinaryOp.PLUS, BinaryOp.MINUS, BinaryOp.STAR) && simple(x.left) && simple(x.right)
        else -> false
    }
    if (e.generators.size != 1 || e.guard != null || e.key != null) return XInt(0)
    val it = e.generators[0].iterable.let { if (it is ArrayLiteralExpr && !it.these && it.elements.size == 2) RangeExpr(it.span, RangeKind.CLOSED, it.elements[0], it.elements[1]) else it }
    if (it !is RangeExpr || !simple(it.start) || !simple(it.end)) return XInt(0)
    val open = (if (it.kind == RangeKind.OPEN || it.kind == RangeKind.HALF_OPEN_LEFT) 1 else 0) + (if (it.kind == RangeKind.OPEN || it.kind == RangeKind.HALF_OPEN_RIGHT) 1 else 0)
    val lo = expr(it.start, null); val hi = expr(it.end, null)
    if (lo.ty.head() != TInt || hi.ty.head() != TInt) return XInt(0)
    return XBin(BinaryOp.PLUS, XBin(BinaryOp.MINUS, hi, lo, TInt, null), XInt((1 - open).toLong()), TInt, null)
}

/**
 * A term of a quantifier that has a filter: the term where the condition holds, and else what leaves the
 * result as it was (0 in a sum, 1 in a product, true in ∀, false in ∃). The term is not computed where
 * the condition fails.
 */
private fun Elaborator.counted(e: QuantifierExpr, guard: Expr, term: () -> X): X {
    val c = coerce(expr(guard, TBool), TBool, guard.span)
    val v = term()
    val one = e.op == QuantifierOp.PRODUCT
    val without: X = when (e.op) {
        QuantifierOp.FORALL -> XBool(true)
        QuantifierOp.EXISTS -> XBool(false)
        else -> when (v.ty.head()) {
            TFloat -> XFloat(if (one) 1.0 else 0.0)
            TInt -> XInt(if (one) 1 else 0, TInt)
            else -> throw ElabError("a filter on ${if (one) "∏" else "∑"} needs terms that are int or float, and these are ${v.ty.zonk().show()}: there is no term to count in place of one that is left out", guard.span, code = "operator-not-defined")
        }
    }
    return XIf(c, v, without, v.ty)
}

private fun Elaborator.quantifier(filtered: QuantifierExpr, expected: Ty?): X {
    val e = filtered.plain()
    val body = e.body
    if (body is BareIterableBody || e.binding == null || e.iterable == null) {
        val src = expr((body as? BareIterableBody)?.iterable ?: e.iterable ?: err("this quantifier needs something to range over", e.span), null)
        val elem = (src.ty.head() as? TArray)?.elem ?: err("${src.ty.zonk().show()} cannot be summed over", e.span)
        return when (e.op) {
            QuantifierOp.SUM -> unword(rt("nv_array_sum", TWord, src), elem)
            QuantifierOp.PRODUCT -> unword(rt("nv_array_product", TWord, src), elem)
            QuantifierOp.FORALL -> rt("nv_array_all_true", TBool, src)
            QuantifierOp.EXISTS -> rt("nv_array_any_true", TBool, src)
        }
    }
    fun term(): X = when (body) {
        is InlineQuantifierBody -> expr(body.expr, null)
        is BlockQuantifierBody -> {
            val last = body.stmts.lastOrNull() ?: err("empty quantifier body", body.span)
            val pre = mutableListOf<S>()
            body.stmts.dropLast(1).forEach { stmt(it, pre) }
            val v = when (last) { is ExprStmt -> expr(last.expr, null); is ReturnStmt -> expr(last.value ?: err("the body needs a value", last.span), null); else -> err("the last line of a quantifier body must be an expression", last.span) }
            XBlock(pre, v)
        }
        is BareIterableBody -> err("internal: a quantifier's body was reached without what it ranges over", e.span)
    }
    fun value(): X = e.guard?.let { counted(e, it) { term() } } ?: term()
    (e.iterable as? ParExpr)?.takeIf { it.gpu }?.let { return gpuReduce(e, it) { value() } }
    (e.iterable as? ParExpr)?.let { par ->
        // The terms are computed in parallel, then combined in order.
        val terms = parMap(par, e.binding, null) { value() }
        val elem = (terms.ty.head() as TArray).elem
        return when (e.op) {
            QuantifierOp.SUM -> unword(rt("nv_array_sum", TWord, terms), elem)
            QuantifierOp.PRODUCT -> unword(rt("nv_array_product", TWord, terms), elem)
            QuantifierOp.FORALL -> { if (!unify(elem, TBool)) mismatch(TBool, elem, e.span); rt("nv_array_all_true", TBool, terms) }
            QuantifierOp.EXISTS -> { if (!unify(elem, TBool)) mismatch(TBool, elem, e.span); rt("nv_array_any_true", TBool, terms) }
        }
    }
    val label = fresh("\$q")
    return when (e.op) {
        QuantifierOp.SUM, QuantifierOp.PRODUCT -> {
            val ty: Ty = expected?.takeIf { it.head() == TFloat || it.head() == TInt } ?: meta()
            val acc = Var(fresh("\$acc"), ty, true)
            val one = e.op == QuantifierOp.PRODUCT
            val init = XLazy(ty) {
                when (val h = ty.head()) {
                    TFloat -> XFloat(if (one) 1.0 else 0.0)
                    is TClass -> err("∑ over '${h.info.name}' needs an explicit loop: there is no zero value", e.span)
                    else -> XInt(if (one) 1 else 0, ty)
                }
            }
            val loop = forLoop(e.binding, e.iterable, label, e.span) {
                scoped {
                    val x = value()
                    if (unresolved(ty)) unify(ty, x.ty)
                    listOf(SAssign(acc, coerce(binary(if (one) BinaryOp.STAR else BinaryOp.PLUS, XLocal(acc), x, e.span), ty, e.span)))
                }
            }
            XBlock(listOf<S>(SLet(acc, init)) + loop, XLocal(acc))
        }
        QuantifierOp.FORALL, QuantifierOp.EXISTS -> {
            val all = e.op == QuantifierOp.FORALL
            val acc = Var(fresh("\$acc"), TBool, true)
            val loop = forLoop(e.binding, e.iterable, label, e.span) {
                scoped {
                    val c = coerce(value(), TBool, e.span)
                    listOf(SIf(if (all) XNot(c) else c, listOf(SAssign(acc, XBool(!all)), SBreak(label)), emptyList()))
                }
            }
            XBlock(listOf<S>(SLet(acc, XBool(all))) + loop, XLocal(acc))
        }
    }
}
