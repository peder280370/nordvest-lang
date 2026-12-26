package nv.compiler.nir

import nv.compiler.lexer.SourceSpan
import nv.compiler.parser.*

// ── argument binding ──────────────────────────────────────────────────────

private fun Elaborator.bindArgs(params: List<ParamInfo>, args: List<CallArg>, span: SourceSpan?, what: String): List<Expr?> {
    val out = arrayOfNulls<Expr>(params.size)
    val variadic = params.lastOrNull()?.takeIf { it.variadic }
    val rest = mutableListOf<Expr>()
    var pos = 0
    for (a in args) {
        if (a.name != null) {
            val i = params.indexOfFirst { it.name == a.name }
            if (i < 0) err("$what has no parameter named '${a.name}'", a.span)
            if (out[i] != null) err("argument '${a.name}' is given twice", a.span)
            out[i] = a.expr
        } else {
            while (pos < params.size && out[pos] != null) pos++
            if (variadic != null && pos >= params.size - 1) { rest += a.expr; continue }
            if (pos >= params.size) err("too many arguments: $what takes ${params.size}", a.span)
            out[pos++] = a.expr
        }
    }
    if (variadic != null && out[params.size - 1] == null) out[params.size - 1] = ArrayLiteralExpr(span ?: SourceSpan.SYNTHETIC, rest)
    params.forEachIndexed { i, p -> if (out[i] == null && p.default == null) err("missing argument '${p.name}' in call to $what", span) }
    return out.toList()
}

internal fun needsDyn(ci: ClassInfo, f: FnInfo): Boolean {
    if (f.isStatic || f.owner == null) return false
    if (ci.kind == ClassKind.INTERFACE || f.isAbstract) return true
    val prop = f.name.startsWith("get:") || f.name.startsWith("set:")
    val key = f.name.substringAfter(':')
    fun overrides(c: ClassInfo): Boolean = c.subclasses.any { s ->
        (if (prop) (if (f.name.startsWith("get:")) s.properties else s.setters).containsKey(key) else s.methods.containsKey(f.name)) || overrides(s)
    }
    return overrides(ci)
}

/** Call [f] with elaborated arguments that already have their declared representations. */
internal fun Elaborator.invoke(f: FnInfo, self: X?, xs: List<X>, map: Map<String, Ty>, retTy: Ty, dyn: Boolean): X {
    need(f)
    val descs = f.typeParams.map { descOf(map[it] ?: TInt) }
    if (f.cSymbol != null) return invokeExtern(f, xs, descs, map, retTy)
    val raw: X = if (dyn && self != null) unword(XCallDyn(self, f.name, (descs + xs).map { word(it) }), f.ret)
    else XCall(f, listOfNotNull(self) + descs + xs, f.ret)
    return if (map.isEmpty()) raw else retype(raw, retTy)
}

/**
 * Calls a C function. A `T?` of a reference type is a pointer that may be NULL on both sides, and a generic
 * function receives one descriptor per type parameter after its arguments. A symbol that does not start with
 * `nv_` is a foreign C function: strings cross as NUL-terminated `char*`.
 */
private fun Elaborator.invokeExtern(f: FnInfo, xs: List<X>, descs: List<X>, map: Map<String, Ty>, retTy: Ty): X {
    fun optStr(t: Ty): Boolean { val h = t.head(); return f.foreignAbi && h is TNullable && h.inner.head() == TStr }
    val args = xs.mapIndexed { i, x ->
        val t = f.params.getOrNull(i)?.ty ?: x.ty
        when {
            optStr(t) -> rt("nv_opt_cstr", TRaw, x)
            f.foreignAbi && t.head() == TStr -> rt("nv_str_cstr", TRaw, x)
            else -> x
        }
    }
    val r = f.ret
    val call: X = when {
        optStr(r) -> rt("nv_opt_str", r, XCall(f, args + descs, TRaw))
        f.foreignAbi && r.head() == TStr -> rt("nv_str_from_c", TStr, XCall(f, args + descs, TRaw))
        else -> XCall(f, args + descs, r)
    }
    return if (map.isEmpty()) call else retype(call, retTy)
}

private fun adapt(x: X, declared: Ty): X = if (declared.head() is TParam) XConv(Conv.RETYPE, x, declared) else x

internal fun Elaborator.callFn(
    f: FnInfo, self: X?, args: List<CallArg>, expected: Ty?, span: SourceSpan?,
    classMap: Map<String, Ty> = emptyMap(), typeArgs: List<Ty>? = null, dyn: Boolean = false,
): X {
    // A function without `pub` belongs to its file. (The library's own files are not checked:
    // their helpers are reached only through the public functions that use them.)
    (f.decl as? FunctionDecl)?.let { d -> checkVisible(f.name, fileOf[f] ?: f.owner?.let { fileOf[it] }, d.visibility, span) }
    if (unresolved(f.ret) && !f.elaborated) force(f)
    val map = HashMap(classMap)
    if (!typeArgs.isNullOrEmpty() && typeArgs.size != f.typeParams.size)
        err("'${f.name}' takes ${f.typeParams.size} type argument(s), not ${typeArgs.size}", span)
    f.typeParams.forEachIndexed { i, tp -> map[tp] = typeArgs?.getOrNull(i) ?: meta() }
    val retTy = f.ret.subst(map)
    if (expected != null && f.typeParams.isNotEmpty()) {
        // Let the expected type settle type parameters that the arguments cannot, as in `let xs: Stack<int> = Stack()`.
        val r = retTy.head(); val e = expected.head()
        if (r is TClass && e is TClass && r.info === e.info) unify(r, e)
        else if (r is TArray && e is TArray || r is TMap && e is TMap || r is TResult && e is TResult) unify(r, e)
    }
    val bound = bindArgs(f.params, args, span, signature(f))
    val xs = f.params.mapIndexed { i, p ->
        val pt = p.ty.subst(map)
        val a = bound[i] ?: p.default!!
        val x = expr(a, pt)
        val fitted = try { coerce(x, pt, a.span) } catch (e: ElabError) {
            if (e.message?.startsWith("type mismatch") != true || bound[i] == null) throw e
            throw ElabError("${e.message} for parameter '${p.name}' of ${signature(f)}", e.span, e.file, e.code, e.expected, e.found)
        }
        adapt(copyIfStruct(fitted), p.ty)
    }
    return invoke(f, self, xs, map, retTy, dyn)
}

/** A function as its caller writes it: `File(path: str)`, `parse(s: str, base: int = …) → int`. */
internal fun Elaborator.signature(f: FnInfo): String {
    val ctor = f.decl as? Elaborator.Ctor
    val name = ctor?.cls?.name ?: f.name
    val ps = f.params.joinToString(", ") { (if (it.variadic) "..." else "") + it.name + ": " + it.ty.zonk().show() + (if (it.default != null) " = …" else "") }
    val ret = if (ctor != null || f.ret.head() == TUnit || unresolved(f.ret)) "" else " → " + f.ret.zonk().show()
    return "`$name($ps)$ret`"
}

/** Method call whose arguments are already elaborated (operators). */
internal fun Elaborator.callMethodX(recv: X, name: String, args: List<X>, span: SourceSpan?): X {
    val t = recv.ty.head() as? TClass ?: err("'${recv.ty.zonk().show()}' has no method '$name'", span)
    val f = t.info.findMethods(name).firstOrNull() ?: err("'${t.info.name}' has no method '$name'" + memberHint(name, t.info), span)
    if (f.params.size != args.size) err("'$name' takes ${f.params.size} argument(s)", span)
    if (unresolved(f.ret) && !f.elaborated) force(f)
    val map = HashMap(classSubst(t))
    f.typeParams.forEach { map[it] = meta() }
    val xs = f.params.zip(args).map { (p, a) -> adapt(coerce(a, p.ty.subst(map), span), p.ty) }
    return invoke(f, recv, xs, map, f.ret.subst(map), needsDyn(t.info, f))
}

internal fun Elaborator.construct(ci: ClassInfo, args: List<CallArg>, expected: Ty?, span: SourceSpan?, typeArgs: List<Ty>): X {
    checkVisible(ci.name, fileOf[ci], visibilityOf(ci), span)
    val ctor = ctors[ci] ?: err("'${ci.name}' cannot be constructed: it is ${if (ci.kind == ClassKind.INTERFACE) "an interface" else "a sealed class; construct one of its variants"}", span)
    var exp = expected
    // A variant built where its sealed parent is expected takes the parent's type arguments.
    val e = expected?.head()
    if (e is TClass && ci.parent === e.info && e.args.size == ci.typeParams.size) exp = TClass(ci, e.args)
    return callFn(ctor, null, args, exp, span, emptyMap(), typeArgs.ifEmpty { null })
}

private fun Elaborator.callClosure(f: X, args: List<CallArg>, span: SourceSpan?): X {
    val t = when (val h = f.ty.head()) {
        is TFn -> h
        is TMeta -> TFn(args.map { meta() }, meta()).also { unify(h, it) }
        is TClass -> return callMethod(f, listOf("call", "()", "invoke").firstOrNull { h.info.findMethods(it).isNotEmpty() }
            ?: err("a value of type ${h.info.name} cannot be called", span), args, null, span, null)
        else -> err("a value of type ${f.ty.zonk().show()} cannot be called", span)
    }
    if (t.params.size != args.size) err("this function takes ${t.params.size} argument(s), but ${args.size} were given", span)
    val xs = t.params.zip(args).map { (p, a) -> word(copyIfStruct(coerce(expr(a.expr, p), p, a.span))) }
    return unword(XCallClosure(f, xs), t.ret)
}

// ── calls ─────────────────────────────────────────────────────────────────

private fun qualName(e: Expr): String? = when (e) {
    is IdentExpr -> e.name
    is MemberAccessExpr -> qualName(e.receiver)?.let { "$it.${e.member}" }
    else -> null
}

/** What a dotted name refers to when it is not a value: a module table, a class or an enum. */
private fun Elaborator.staticTarget(e: Expr): Any? {
    val q = qualName(e) ?: return null
    val head = q.substringBefore('.')
    if (lookupVar(head) != null || globals[head] != null) return null
    val sc = cur.selfClass
    if (sc != null && (sc.fieldIndex(head) >= 0 || sc.findProperty(head) != null)) return null
    if ('.' !in q) return enums[q] ?: classes[q] ?: modules[q] ?: (if (q in Elaborator.STD_MODULES && loadLibrary(q)) modules[q] else null)
        ?: (if (Elaborator.LIBRARY_TYPES.containsKey(q) && autoload(q)) enums[q] ?: classes[q] else null)
    return modules[q] ?: modules[q.removePrefix("std.")]
}

internal fun Elaborator.call(e: CallExpr, expected: Ty?): X {
    val args = e.args + listOfNotNull(e.trailingLambda?.let { CallArg(null, it, it.span) })
    val typeArgs = e.typeArgs.map { resolveType(it, allTypeParams()) }
    when (val c = e.callee) {
        is IdentExpr -> {
            val name = c.name
            if (name == "old" && oldSink != null && (clause == "ensures" || clause == "invariant" || clause == "assert") && args.size == 1 && lookupVar(name) == null && fns[name]?.takeIf { it in userFns } == null)
                return oldValue(args[0].expr, e.span)
            lookupVar(name)?.let { recordUse(c.span, name, it); return callClosure(readVar(it), args, e.span) }
            fns[name]?.takeIf { it in userFns }?.let { recordUse(c.span, name, it); return callFn(it, null, args, expected, e.span, emptyMap(), typeArgs) }
            val sc = cur.selfClass
            if (sc != null) {
                val self = lookupVar("self")
                if (self != null && (sc.findMethods(name).isNotEmpty() || sc.fieldIndex(name) >= 0 || sc.findProperty(name) != null))
                    return callMethod(XLocal(self), name, args, expected, e.span, typeArgs)
                sc.statics[name]?.firstOrNull()?.let { return callFn(it, null, args, expected, e.span, emptyMap(), typeArgs) }
            }
            classes[name]?.let { recordUse(c.span, name, it); return construct(it, args, expected, e.span, typeArgs) }
            vecType(name)?.let { return vecConstruct(it, args, e.span) }
            builtinCall(name, args, typeArgs, expected, e.span)?.let { return it }
            fns[name]?.let { recordUse(c.span, name, it); return callFn(it, null, args, expected, e.span, emptyMap(), typeArgs) }
            globals[name]?.let { return callClosure(XGlobal(it), args, e.span) }
            if (autoload(name)) return call(e, expected)
            if (name in poisoned) err(FOLLOWS_FROM_AN_ERROR, c.span)
            undefined("function", name, c.span)
        }
        is MemberAccessExpr -> {
            (c.receiver as? IdentExpr)?.takeIf { lookupVar(it.name) == null }?.let { r -> vecType(r.name)?.let { return vecStatic(it, c.member, args, e.span) } }
            (c.receiver as? IdentExpr)?.takeIf { it.name == "Buffer" && lookupVar("Buffer") == null && classes["Buffer"] == null }?.let { return bufferStatic(c.member, args, e.span) }
            when (val target = staticTarget(c.receiver)) {
                is ClassInfo -> {
                    target.statics[c.member]?.firstOrNull()?.let { return callFn(it, null, args, expected, e.span, emptyMap(), typeArgs) }
                    classes[c.member]?.takeIf { it.parent === target }?.let { return construct(it, args, expected, e.span, typeArgs) }
                    if (c.member == "new" || c.member == "init") return construct(target, args, expected, e.span, typeArgs)
                    err("'${target.name}' has no static member '${c.member}'" + staticHint(c.member, target), c.span)
                }
                is EnumInfo -> err("'${target.name}.${c.member}' cannot be called", c.span)
                is HashMap<*, *> -> {
                    when (val m = target[c.member]) {
                        is FnInfo -> return callFn(m, null, args, expected, e.span, emptyMap(), typeArgs)
                        is ClassInfo -> return construct(m, args, expected, e.span, typeArgs)
                        is Global -> return callClosure(XGlobal(m), args, e.span)
                        else -> {
                            builtinCall(c.member, args, typeArgs, expected, e.span)?.let { return it }
                            err("module '${qualName(c.receiver)}' has no function '${c.member}'", c.span)
                        }
                    }
                }
                else -> {}
            }
            val recv = expr(c.receiver, null)
            (recv.ty.head() as? TClass)?.info?.findMethods(c.member)?.firstOrNull()?.let { recordUse(memberSpan(c.span, c.member), c.member, it) }
            return callMethod(recv, c.member, args, expected, e.span, typeArgs)
        }
        is SafeNavExpr -> return safeNav(c.receiver) { obj -> callMethod(obj, c.member, args, null, e.span, typeArgs) }
        else -> return callClosure(expr(c, null), args, e.span)
    }
}

internal fun Elaborator.callMethod(recv: X, name: String, args: List<CallArg>, expected: Ty?, span: SourceSpan?, typeArgs: List<Ty>?): X {
    when (val t = recv.ty.head()) {
        is TClass -> {
            t.info.findMethods(name).firstOrNull()?.let { m ->
                return callFn(m, recv, args, expected, span, classSubst(t), typeArgs, needsDyn(t.info, m))
            }
            if (t.info.fieldIndex(name) >= 0 || t.info.findProperty(name) != null) return callClosure(member(recv, name, span), args, span)
            when (name) {
                "toString", "str", "description" -> if (args.isEmpty()) return toStr(recv)
                "hash", "hashCode" -> if (args.isEmpty()) return rt("nv_hash", TInt, word(recv), descOf(t))
                "copy" -> {
                    val (let, c) = temp(rt("nv_clone", recv.ty, recv), "copy")
                    val stmts = mutableListOf(let)
                    val m = classSubst(t)
                    for (a in args) {
                        val idx = t.info.fieldIndex(a.name ?: err("copy takes named arguments, as in copy(x: 1)", a.span))
                        if (idx < 0) err("'${t.info.name}' has no field '${a.name}'", a.span)
                        val ft = t.info.fields[idx].ty.subst(m)
                        stmts += SStore(c, idx + 2, copyIfStruct(coerce(expr(a.expr, ft), ft, a.span)))
                    }
                    return XBlock(stmts, c)
                }
                "equals" -> if (args.size == 1) return equality(recv, expr(args[0].expr, recv.ty), span)
                "compare", "compareTo" -> if (args.size == 1) return rt("nv_cmp", TInt, word(recv), word(coerce(expr(args[0].expr, recv.ty), recv.ty, span)), descOf(t))
            }
            extMethods[t.info.name]?.get(name)?.let { return callFn(it, recv, args, expected, span, emptyMap(), typeArgs) }
            err("'${t.info.name}' has no method '$name'" + memberHint(name, t.info), span)
        }
        is TNullable -> err("the receiver may be nil; use ?. or unwrap it before calling '$name'", span)
        is TMeta -> err("cannot infer the type of the receiver of '$name'; add a type annotation", span)
        else -> {
            val key = when (t) { TInt -> "int"; TFloat -> "float"; TStr -> "str"; TBool -> "bool"; TChar -> "char"; is TArray -> "array"; is TMap -> "map"; is TEnum -> t.info.name; else -> "" }
            extMethods[key]?.get(name)?.let { f ->
                val m = HashMap<String, Ty>()
                return callFn(f, recv, args, expected, span, m, typeArgs)
            }
            builtinMethod(recv, name, args, span)?.let { return it }
            err("'${recv.ty.zonk().show()}' has no method '$name'" + nearest(name, builtinMemberNames(recv.ty)), span)
        }
    }
}

// ── member access ─────────────────────────────────────────────────────────

internal fun Elaborator.member(obj: X, name: String, span: SourceSpan?): X {
    when (val t = obj.ty.head()) {
        is TClass -> {
            val m = classSubst(t)
            val idx = t.info.fieldIndex(name)
            if (idx >= 0) {
                checkVisible(name, fileOf[t.info], t.info.fields[idx].visibility, span)
                return unword(XLoad(obj, idx + 2), t.info.fields[idx].ty.subst(m))
            }
            t.info.findProperty(name)?.let { p ->
                if (isModel(p)) modelUse(span)
                if (unresolved(p.ret) && !p.elaborated) force(p)
                return invoke(p, obj, emptyList(), m, p.ret.subst(m), needsDyn(t.info, p))
            }
            extProps[t.info.name]?.get(name)?.let { return callFn(it, obj, emptyList(), null, span) }
            val method = t.info.findMethods(name).firstOrNull()
            if (method != null) {
                if (method.typeParams.isNotEmpty()) err("the generic method '$name' cannot be used as a value", span)
                // A bound method: a closure over the receiver.
                val (let, r) = temp(obj, "recv")
                return scoped {
                    val rv = r.v; cur.scopes.last()[rv.name] = rv
                    val params = method.params.mapIndexed { i, p -> "\$p$i" to p.ty.subst(m) }
                    val ret = method.ret.subst(m)
                    val closure = makeClosure(params, ret) {
                        val self = readVar(lookupVar(rv.name)!!)
                        val call = callMethodX(self, name, params.map { XLocal(lookupVar(it.first)!!) }, span)
                        if (ret.head() == TUnit) listOf(SExpr(call), SReturn(null)) else listOf(SReturn(call))
                    }
                    XBlock(listOf(let), closure)
                }
            }
            when (name) {
                "hash" -> return rt("nv_hash", TInt, word(obj), descOf(t))
                "typeName" -> return rt("nv_type_name", TStr, obj)
            }
            err("'${t.info.name}' has no member '$name'" + memberHint(name, t.info), span)
        }
        is TTuple -> {
            val i = t.names.indexOf(name).takeIf { it >= 0 } ?: name.toIntOrNull()?.takeIf { it in t.items.indices }
                ?: when (name) { "first" -> 0; "second" -> 1; "third" -> 2; "key" -> 0; "value" -> 1; else -> null }?.takeIf { it in t.items.indices }
                ?: err("the tuple ${t.show()} has no element '$name'", span)
            return unword(XLoad(obj, 4 + i), t.items[i])
        }
        is TEnum -> return when (name) {
            "name" -> rt("nv_to_str", TStr, word(obj), XEnumDesc(t.info))
            "ordinal", "index" -> retype(obj, TInt)
            "rawValue", "value" -> {
                if (t.info.rawValues.all { it == null }) retype(obj, TInt)
                else {
                    var acc: X? = null
                    var auto = 0L
                    val raws = t.info.rawValues.map { r -> val x = if (r != null) expr(r, null) else XInt(auto); if (x is XInt) auto = x.v + 1; x }
                    for (i in raws.indices.reversed()) acc = if (acc == null) raws[i] else XIf(XBin(BinaryOp.EQ, retype(obj, TInt), XInt(i.toLong()), TBool, null), raws[i], acc, raws[i].ty)
                    acc!!
                }
            }
            else -> extProps[t.info.name]?.get(name)?.let { callFn(it, obj, emptyList(), null, span) } ?: err("enum '${t.info.name}' has no member '$name'", span)
        }
        is TNullable -> err("the value may be nil; use ?.$name or unwrap it first", span)
        is TMeta -> err("cannot infer the type of the receiver of '.$name'; add a type annotation", span)
        else -> {
            val key = when (t) { TInt -> "int"; TFloat -> "float"; TStr -> "str"; TBool -> "bool"; TChar -> "char"; is TArray -> "array"; is TMap -> "map"; else -> "" }
            extProps[key]?.get(name)?.let { return callFn(it, obj, emptyList(), null, span) }
            extMethods[key]?.get(name)?.takeIf { it.params.isEmpty() }?.let { return callFn(it, obj, emptyList(), null, span) }
            return builtinMethod(obj, name, emptyList(), span) ?: err("'${obj.ty.zonk().show()}' has no member '$name'" + nearest(name, builtinMemberNames(obj.ty)), span)
        }
    }
}

internal fun Elaborator.memberAccess(e: MemberAccessExpr, expected: Ty?): X {
    when (val target = staticTarget(e.receiver)) {
        is EnumInfo -> {
            val i = target.cases.indexOf(e.member)
            if (i >= 0) return XInt(i.toLong(), TEnum(target))
            if (e.member == "allCases" || e.member == "cases" || e.member == "values") {
                val ty = TArray(TEnum(target)); val a = Var(fresh("\$cases"), ty, false)
                return XBlock(listOf<S>(SLet(a, rt("nv_array_new", ty, XInt(target.cases.size.toLong()), XEnumDesc(target)))) +
                    target.cases.indices.map { SExpr(rt("nv_array_push", TUnit, XLocal(a), XInt(it.toLong(), TWord))) }, XLocal(a))
            }
            err("enum '${target.name}' has no case '${e.member}'", e.span)
        }
        is ClassInfo -> {
            classes[e.member]?.takeIf { it.parent === target }?.let { return construct(it, emptyList(), expected, e.span, emptyList()) }
            target.statics[e.member]?.firstOrNull()?.takeIf { it.params.isEmpty() }?.let { return callFn(it, null, emptyList(), expected, e.span) }
            err("'${target.name}' has no static member '${e.member}'" + staticHint(e.member, target), e.span)
        }
        is HashMap<*, *> -> when (val m = target[e.member]) {
            is Global -> return XGlobal(m)
            is FnInfo -> return fnRef(m, e.span)
            is EnumInfo, is ClassInfo -> err("'${e.member}' is a type, not a value", e.span)
            else -> {
                builtinConst(e.member)?.let { return it }
                err("module '${qualName(e.receiver)}' has no member '${e.member}'", e.span)
            }
        }
        else -> {}
    }
    return member(expr(e.receiver, null), e.member, e.span)
}

private fun builtinConst(name: String): X? = when (name) {
    "PI", "pi" -> XFloat(Math.PI); "E" -> XFloat(Math.E); "TAU", "tau" -> XFloat(2 * Math.PI)
    "INF", "inf", "infinity" -> XFloat(Double.POSITIVE_INFINITY); "NAN", "nan" -> XFloat(Double.NaN)
    "MAX_INT", "maxInt" -> XInt(Long.MAX_VALUE); "MIN_INT", "minInt" -> XInt(Long.MIN_VALUE)
    else -> null
}

// ── built-in functions ────────────────────────────────────────────────────

private val LIBM_1 = setOf("sqrt", "sin", "cos", "tan", "asin", "acos", "atan", "sinh", "cosh", "tanh", "exp", "log", "log2", "log10", "floor", "ceil", "round", "trunc", "cbrt")

private fun Elaborator.builtinCall(name: String, args: List<CallArg>, typeArgs: List<Ty>, expected: Ty?, span: SourceSpan?): X? {
    fun arg(i: Int, ty: Ty? = null): X {
        val a = args.getOrNull(i) ?: err("'$name' needs ${i + 1} argument(s)", span)
        val x = expr(a.expr, ty)
        return if (ty != null) coerce(x, ty, a.expr.span) else x
    }
    fun named(n: String, i: Int): Expr? = args.firstOrNull { it.name == n }?.expr ?: args.getOrNull(i)?.takeIf { it.name == null }?.expr
    fun line(): X {
        var acc: X? = null
        for (i in args.indices) { val s = toStr(shown(arg(i), args[i].expr)); acc = if (acc == null) s else XBin(BinaryOp.PLUS, XBin(BinaryOp.PLUS, acc, XStr(" "), TStr, null), s, TStr, null) }
        return acc ?: XStr("")
    }
    return when (name) {
        "print", "println" -> rt("nv_println", TUnit, line())
        "write" -> rt("nv_print", TUnit, line())
        "eprintln", "eprint" -> rt("nv_eprintln", TUnit, line())
        "panic", "fatal" -> panicX(if (args.isEmpty()) XStr("panic") else toStr(arg(0)))
        "todo" -> {
            // A hole: whatever type the place needs. `nv check` lists them (Analysis.holes).
            analysis?.let { a -> if (span != null && currentFile == mainFile) a.holes += Analysis.Hole(span, expected, cur.info.name) }
            panicX(if (args.isEmpty()) XStr("not implemented") else XBin(BinaryOp.PLUS, XStr("not implemented: "), toStr(arg(0)), TStr, null))
        }
        "unreachable" -> panicX(XStr("entered unreachable code"))
        "assert" -> {
            val c = arg(0, TBool)
            val msg = if (args.size > 1) XBin(BinaryOp.PLUS, XStr("assertion failed: "), toStr(arg(1)), TStr, null) else XStr("assertion failed")
            XBlock(listOf(SIf(XNot(c), listOf(SExpr(panicX(msg))), emptyList())), XUnit)
        }
        "arbitrary" -> {
            val elem = typeArgs.firstOrNull() ?: (expected?.head() as? TArray)?.elem?.takeIf { !unresolved(it) }
                ?: err("arbitrary needs to know what to make, as in arbitrary<int>()", span)
            val count = named("count", 0)?.let { coerce(expr(it, TInt), TInt, it.span) } ?: XInt(100)
            rt("nv_arbitrary", TArray(elem), generatorOf(elem, span), count)
        }
        "str", "toString" -> if (args.size == 1) toStr(arg(0)) else null
        "len" -> if (args.size == 1) member(arg(0), "length", span) else null
        "Ok" -> {
            val exp = expected?.head() as? TResult
            val x = if (args.isEmpty()) XUnit else arg(0, exp?.ok)
            val r = exp ?: TResult(x.ty, TAny)
            okOf(x, r)
        }
        "Err" -> {
            val exp = expected?.head() as? TResult
            val x = arg(0, exp?.err?.takeIf { it.head() != TAny })
            errOf(x, exp ?: TResult(meta(), TAny))
        }
        "Some" -> { val x = arg(0, (expected?.head() as? TNullable)?.inner); retype(box(x), TNullable(x.ty)) }
        "Error" -> retype(toStr(arg(0)), TAny)
        "Buffer" -> {
            val t = typeArgs.firstOrNull()?.let { bufferType(it, span) } ?: (expected?.head() as? TBuffer)
                ?: err("Buffer needs to know what it holds, as in Buffer<f32>(n); the kinds are f32, i32 and f32x4", span)
            rt("nv_buffer_new", t, XInt(t.code), arg(0, TInt))
        }
        "Channel" -> {
            val elem = typeArgs.firstOrNull() ?: (expected?.head() as? TChan)?.elem ?: meta()
            val cap = named("capacity", 0)?.let { coerce(expr(it, TInt), TInt, it.span) } ?: XInt(0)
            rt("nv_chan_new", TChan(elem), cap, descOf(elem))
        }
        "int" -> if (args.size == 1) arg(0).let { x -> when (x.ty.head()) {
            TStr -> forceUnwrapInt(x)
            TFloat -> XConv(Conv.FLOAT_TO_INT, x, TInt)
            TBool -> XIf(x, XInt(1), XInt(0), TInt)
            else -> retype(x, TInt) } } else null
        "float" -> if (args.size == 1) arg(0).let { x -> when (x.ty.head()) {
            TStr -> { val (l, t) = temp(rt("nv_str_to_float", TNullable(TFloat), x), "f"); XBlock(listOf(l, SIf(XIsNull(t), listOf(SExpr(panicX(XStr("not a number")))), emptyList())), unbox(t, TFloat)) }
            else -> coerce(x, TFloat, span) } } else null
        "min", "max" -> when (args.size) {
            1 -> builtinMethod(arg(0), name, emptyList(), span)
            2 -> {
                val a0 = arg(0); val b0 = arg(1, a0.ty.takeIf { it.head() == TFloat })
                val ty = if (a0.ty.head() == TFloat || b0.ty.head() == TFloat) TFloat else a0.ty
                val (la, a) = temp(coerce(a0, ty, span), "a"); val (lb, b) = temp(coerce(b0, ty, span), "b")
                XBlock(listOf(la, lb), XIf(binary(if (name == "min") BinaryOp.LEQ else BinaryOp.GEQ, a, b, span), a, b, ty))
            }
            else -> null
        }
        "abs" -> if (args.size == 1) {
            val (l, a) = temp(arg(0), "a")
            when (a.ty.head()) {
                TFloat -> XBlock(listOf(l), rt("fabs", TFloat, a))
                TInt -> XBlock(listOf(l), XIf(XBin(BinaryOp.LT, a, XInt(0), TBool, null), XNeg(a), a, TInt))
                else -> err("abs needs a number", span)
            }
        } else null
        in LIBM_1 -> if (args.size == 1) rt(name, TFloat, arg(0, TFloat)) else null
        "ln" -> if (args.size == 1) rt("log", TFloat, arg(0, TFloat)) else null
        "pow" -> if (args.size == 2) rt("pow", TFloat, arg(0, TFloat), arg(1, TFloat)) else null
        "atan2", "hypot", "fmod" -> if (args.size == 2) rt(name, TFloat, arg(0, TFloat), arg(1, TFloat)) else null
        "exit" -> XRt("nv_exit", listOf(if (args.isEmpty()) XInt(0) else arg(0, TInt)), TNever, noreturn = true)
        "sleep" -> rt("nv_sleep_ms", TUnit, arg(0, TInt))
        "readLine", "input" -> {
            if (args.isNotEmpty()) XBlock(listOf(SExpr(rt("nv_print", TUnit, toStr(arg(0))))), rt("nv_read_line", TNullable(TStr)))
            else rt("nv_read_line", TNullable(TStr))
        }
        "readAll" -> rt("nv_read_all", TStr)
        "range" -> when (args.size) {
            1 -> rt("nv_range", TArray(TInt), XInt(0), arg(0, TInt))
            2 -> rt("nv_range", TArray(TInt), arg(0, TInt), arg(1, TInt))
            else -> null
        }
        "hash" -> if (args.size == 1) arg(0).let { x -> whenKnown(x.ty, TInt) { env -> rt("nv_hash", TInt, word(x), descOf(x.ty, env)) } } else null
        "typeName" -> if (args.size == 1) arg(0).let { x -> if (x.ty.repr() == "ptr") rt("nv_type_name", TStr, x) else XStr(x.ty.zonk().show()) } else null
        else -> null
    }
}

private fun Elaborator.forceUnwrapInt(s: X): X {
    val (l, t) = temp(rt("nv_str_to_int", TNullable(TInt), s), "n")
    return XBlock(listOf(l, SIf(XIsNull(t), listOf(SExpr(panicX(XStr("not an integer")))), emptyList())), unbox(t, TInt))
}

// ── built-in methods ──────────────────────────────────────────────────────

private class StrM(val sym: String, val params: List<Pair<Ty, X?>>, val ret: Ty)

/**
 * Names to suggest for a misspelt member of a built-in type. Only for "did you mean": the
 * methods themselves are in [builtinMethod], and a name missing here is merely never suggested.
 */
private val ARRAY_MEMBERS = listOf("length", "isEmpty", "first", "last", "push", "pop", "insert", "removeAt", "remove", "clear",
    "contains", "indexOf", "map", "flatMap", "filter", "forEach", "reduce", "any", "all", "find", "findIndex", "sum", "product",
    "min", "max", "average", "sorted", "sortedBy", "reversed", "join", "slice", "take", "drop", "copy", "concat", "distinct", "zip", "enumerate",
    "pushAll", "chunked", "groupBy", "minBy", "maxBy", "lazy")
// The names `builtinMethod` answers to, for "did you mean". Keep them in step with it.
private val INT_MEMBERS = listOf("toFloat", "toChar", "toString", "abs", "pow", "isEven", "isOdd", "countOnes", "leadingZeros", "trailingZeros",
    "byteSwap", "mulHigh", "wrappingAdd", "wrappingSub", "wrappingMul", "checkedAdd", "checkedSub", "checkedMul", "toHex", "toBinary")
private val FLOAT_MEMBERS = listOf("toInt", "toString", "abs", "sqrt", "floor", "ceil", "round", "trunc", "sin", "cos", "tan", "exp", "log", "pow",
    "isNaN", "isInfinite", "format")
private val CHAR_MEMBERS = listOf("toInt", "toString", "isDigit", "isLetter", "isWhitespace", "isUpper", "isLower", "toUpper", "toLower")
private val MAP_MEMBERS = listOf("length", "isEmpty", "keys", "values", "entries", "contains", "get", "getOrDefault", "set", "remove", "forEach",
    "setAll", "copy", "mapValues")

internal fun builtinMemberNames(t: Ty): Collection<String> = when (t.head()) {
    TStr -> STR_METHODS.keys + listOf("charAt", "first", "last", "isNotEmpty", "format")
    is TArray -> ARRAY_MEMBERS
    is TMap -> MAP_MEMBERS
    TInt -> INT_MEMBERS
    TFloat -> FLOAT_MEMBERS
    TChar -> CHAR_MEMBERS
    is TResult -> listOf("isOk", "isErr", "unwrap", "expect", "unwrapOr", "value", "error")
    is TSeq -> listOf("next", "first", "map", "flatMap", "filter", "take", "drop", "takeWhile", "dropWhile", "zip", "enumerate", "chunked",
        "toArray", "forEach", "reduce", "find", "any", "all", "count", "sum", "min", "max", "join", "sorted")
    is TChan -> listOf("send", "receive", "tryReceive", "close", "isClosed", "length")
    is TTask -> listOf("wait", "isDone")
    is TBuffer -> listOf("length", "toArray")
    else -> emptyList()
}

private val STR_METHODS: Map<String, StrM> = HashMap<String, StrM>().apply {
    fun m(names: String, sym: String, ret: Ty, vararg ps: Pair<Ty, X?>) { for (n in names.split(",")) put(n, StrM(sym, ps.toList(), ret)) }
    val s = TStr to null; val i = TInt to null
    m("length,len,count,size", "nv_str_len", TInt)
    m("byteLength", "nv_str_byte_len", TInt)
    m("isEmpty", "nv_str_is_empty", TBool)
    m("upper,toUpper,toUpperCase,uppercase,uppercased", "nv_str_to_upper", TStr)
    m("lower,toLower,toLowerCase,lowercase,lowercased", "nv_str_to_lower", TStr)
    m("trim,strip", "nv_str_trim", TStr)
    m("trimStart,trimLeft", "nv_str_trim_start", TStr)
    m("trimEnd,trimRight", "nv_str_trim_end", TStr)
    m("contains,includes", "nv_str_contains", TBool, s)
    m("startsWith,hasPrefix", "nv_str_starts_with", TBool, s)
    m("endsWith,hasSuffix", "nv_str_ends_with", TBool, s)
    m("indexOf", "nv_str_index_of", TInt, s)
    m("lastIndexOf", "nv_str_last_index_of", TInt, s)
    m("split", "nv_str_split", TArray(TStr), s)
    m("lines", "nv_str_lines", TArray(TStr))
    m("chars", "nv_str_chars", TArray(TChar))
    m("bytes", "nv_str_bytes", TArray(TInt))
    m("replace,replaceAll", "nv_str_replace", TStr, s, s)
    m("repeat", "nv_str_repeat", TStr, i)
    m("reversed,reverse", "nv_str_reverse", TStr)
    m("slice,substring,substr", "nv_str_slice", TStr, i, TInt to XInt(Long.MAX_VALUE))
    m("toInt,parseInt", "nv_str_to_int", TNullable(TInt))
    m("toFloat,parseFloat", "nv_str_to_float", TNullable(TFloat))
    m("padLeft,padStart", "nv_str_pad_left", TStr, i, TStr to XStr(" "))
    m("padRight,padEnd", "nv_str_pad_right", TStr, i, TStr to XStr(" "))
    m("capitalize,capitalized", "nv_str_capitalize", TStr)
    m("count_of,occurrences", "nv_str_count", TInt, s)
}

/**
 * A method of a built-in type. On a number an argument that the method does not take is an error:
 * `x.round(2)` once compiled and rounded to a whole number, with the 2 never looked at.
 */
private fun Elaborator.builtinMethod(recv: X, name: String, args: List<CallArg>, span: SourceSpan?): X? {
    val taken = IntArray(1)
    val x = builtinMethodOf(recv, name, args, span, taken) ?: return null
    val head = recv.ty.head()
    if ((head == TInt || head == TFloat) && args.size > taken[0]) {
        val takes = if (taken[0] == 0) "no argument" else "${taken[0]} argument${if (taken[0] == 1) "" else "s"}"
        val hint = if (name in setOf("round", "floor", "ceil", "trunc")) "; it gives a whole number as a float. For a number of decimals, `x.toFixed(2)` or `\"{x:.2f}\"` gives the text" else ""
        err("'$name' takes $takes, but ${args.size} ${if (args.size == 1) "was" else "were"} given$hint", span)
    }
    return x
}

private fun Elaborator.builtinMethodOf(recv: X, name: String, args: List<CallArg>, span: SourceSpan?, taken: IntArray): X? {
    fun arg(i: Int, ty: Ty? = null): X {
        val a = args.getOrNull(i) ?: err("'$name' needs ${i + 1} argument(s)", span)
        taken[0] = maxOf(taken[0], i + 1)
        val x = expr(a.expr, ty)
        return if (ty != null) coerce(x, ty, a.expr.span) else x
    }
    fun none() = args.isEmpty()
    (recv.ty.head() as? TVec)?.let { v -> return vecMethod(recv, v, name, args) }
    ptrMember(recv, name, args, span)?.let { return it }
    if (none() && (name == "toString" || name == "str" || name == "description")) return toStr(recv)
    if (none() && (name == "hash" || name == "hashCode")) return whenKnown(recv.ty, TInt) { env -> rt("nv_hash", TInt, word(recv), descOf(recv.ty, env)) }
    when (val t = recv.ty.head()) {
        TStr -> {
            if (name == "charAt" && args.size == 1) return retype(rt("nv_str_char_at", TInt, recv, arg(0, TInt)), TChar)
            if (name == "join" && args.size == 1) return rt("nv_array_join", TStr, arg(0), recv)
            if ((name == "first" || name == "last") && none()) return rt(if (name == "first") "nv_str_first" else "nv_str_last", TNullable(TChar), recv)
            if (name == "isNotEmpty" && none()) return XNot(rt("nv_str_is_empty", TBool, recv))
            if (name == "format") return null
            val m = STR_METHODS[name] ?: return null
            val need = m.params.count { it.second == null }
            if (args.size < need || args.size > m.params.size) err("'$name' takes ${if (need == m.params.size) "$need" else "$need to ${m.params.size}"} argument(s)", span)
            val xs = m.params.mapIndexed { i, (ty, dflt) -> if (i < args.size) arg(i, ty) else dflt!! }
            return XRt(m.sym, listOf(recv) + xs, m.ret)
        }
        is TArray -> {
            val el = t.elem
            fun fn(i: Int, ps: List<Ty>, ret: Ty) = arg(i, TFn(ps, ret))
            return when (name) {
                "length", "len", "count", "size" -> if (none()) rt("nv_array_len", TInt, recv)
                    else if (name == "count") rt("nv_array_count_where", TInt, recv, fn(0, listOf(el), TBool)) else null
                "isEmpty" -> XBin(BinaryOp.EQ, rt("nv_array_len", TInt, recv), XInt(0), TBool, null)
                "isNotEmpty" -> XBin(BinaryOp.NEQ, rt("nv_array_len", TInt, recv), XInt(0), TBool, null)
                "first" -> if (none()) rt("nv_array_first", TNullable(el), recv) else rt("nv_array_find", TNullable(el), recv, fn(0, listOf(el), TBool))
                "last" -> rt("nv_array_last", TNullable(el), recv)
                "get" -> rt("nv_array_at", TNullable(el), recv, arg(0, TInt))
                "push", "append", "add" -> rt("nv_array_push", TUnit, recv, word(copyIfStruct(arg(0, el))))
                "pop", "removeLast" -> unword(rt("nv_array_pop", TWord, recv), el)
                "insert" -> rt("nv_array_insert", TUnit, recv, arg(0, TInt), word(arg(1, el)))
                "removeAt" -> unword(rt("nv_array_remove_at", TWord, recv, arg(0, TInt)), el)
                "remove" -> rt("nv_array_remove", TBool, recv, word(arg(0, el)))
                "clear" -> rt("nv_array_clear", TUnit, recv)
                "set" -> rt("nv_array_set", TUnit, recv, arg(0, TInt), word(arg(1, el)))
                "contains", "includes" -> rt("nv_array_contains", TBool, recv, word(arg(0, el)))
                "indexOf" -> rt("nv_array_index_of", TInt, recv, word(arg(0, el)))
                "map" -> { val u = meta(); val f = fn(0, listOf(el), u); rt("nv_array_map", TArray(u), recv, f, descOf(u)) }
                "flatMap" -> { val u = meta(); val f = fn(0, listOf(el), TArray(u)); rt("nv_array_flat_map", TArray(u), recv, f, descOf(u)) }
                "filter", "where" -> rt("nv_array_filter", recv.ty, recv, fn(0, listOf(el), TBool))
                "forEach", "each" -> rt("nv_array_each", TUnit, recv, fn(0, listOf(el), TUnit))
                "reduce", "fold" -> {
                    val init = arg(0)
                    val acc: Ty = if (init.ty.head() == TInt && el.head() == TFloat) TFloat else init.ty
                    unword(rt("nv_array_reduce", TWord, recv, word(coerce(init, acc, span)), fn(1, listOf(acc, el), acc)), acc)
                }
                "any" -> if (none()) rt("nv_array_any_true", TBool, recv) else rt("nv_array_any", TBool, recv, fn(0, listOf(el), TBool))
                "all" -> if (none()) rt("nv_array_all_true", TBool, recv) else rt("nv_array_all", TBool, recv, fn(0, listOf(el), TBool))
                "find" -> rt("nv_array_find", TNullable(el), recv, fn(0, listOf(el), TBool))
                "findIndex", "indexWhere" -> rt("nv_array_find_index", TInt, recv, fn(0, listOf(el), TBool))
                "sum" -> unword(rt("nv_array_sum", TWord, recv), el)
                "product" -> unword(rt("nv_array_product", TWord, recv), el)
                "min" -> unword(rt("nv_array_min", TWord, recv), el)
                "max" -> unword(rt("nv_array_max", TWord, recv), el)
                "average", "mean" -> rt("nv_array_mean", TFloat, recv)
                "sorted", "sort" -> if (none()) (if (name == "sort") rt("nv_array_sort_in_place", TUnit, recv) else rt("nv_array_sorted", recv.ty, recv))
                    else rt("nv_array_sorted_with", recv.ty, recv, fn(0, listOf(el, el), TBool))
                "sortedBy", "sortBy" -> { val k = meta(); val f = fn(0, listOf(el), k); rt("nv_array_sorted_by", recv.ty, recv, f, descOf(k)) }
                "reversed", "reverse" -> rt("nv_array_reversed", recv.ty, recv)
                "join" -> rt("nv_array_join", TStr, recv, if (none()) XStr("") else arg(0, TStr))
                "slice" -> rt("nv_array_slice", recv.ty, recv, arg(0, TInt), if (args.size > 1) arg(1, TInt) else XInt(Long.MAX_VALUE))
                "take" -> rt("nv_array_slice", recv.ty, recv, XInt(0), arg(0, TInt))
                "drop", "skip" -> rt("nv_array_slice", recv.ty, recv, arg(0, TInt), XInt(Long.MAX_VALUE))
                "copy", "clone", "toArray" -> rt("nv_array_copy", recv.ty, recv)
                "concat" -> rt("nv_array_concat", recv.ty, recv, arg(0, recv.ty))
                "distinct", "unique" -> rt("nv_array_distinct", recv.ty, recv)
                "zip" -> {
                    val other = arg(0); val oe = (other.ty.head() as? TArray)?.elem ?: err("zip needs an array", span)
                    rt("nv_array_zip", TArray(TTuple(listOf(el, oe))), recv, other)
                }
                "enumerate", "enumerated", "indexed" -> rt("nv_array_enumerate", TArray(TTuple(listOf(TInt, el))), recv)
                "lazy", "asSequence", "stream" -> rt("nv_gen_from_array", TSeq(el), recv)
                "pushAll", "addAll", "appendAll", "extend" -> rt("nv_array_push_all", TUnit, recv, arg(0, recv.ty))
                "chunked", "chunks" -> rt("nv_array_chunked", TArray(recv.ty), recv, arg(0, TInt))
                "groupBy" -> { val k = meta(); val f = fn(0, listOf(el), k); rt("nv_array_group_by", TMap(k, recv.ty), recv, f, descOf(k), descOf(recv.ty)) }
                "minBy", "maxBy" -> { val k = meta(); val f = fn(0, listOf(el), k); rt("nv_array_extreme_by", TNullable(el), recv, f, descOf(k), XInt(if (name == "minBy") -1 else 1)) }
                else -> null
            }
        }
        is TMap -> {
            val k = t.key; val v = t.value
            return when (name) {
                "length", "len", "count", "size" -> rt("nv_map_len", TInt, recv)
                "isEmpty" -> XBin(BinaryOp.EQ, rt("nv_map_len", TInt, recv), XInt(0), TBool, null)
                "keys" -> rt("nv_map_keys", TArray(k), recv)
                "values" -> rt("nv_map_values", TArray(v), recv)
                "entries", "items" -> rt("nv_map_entries", TArray(TTuple(listOf(k, v), listOf("key", "value"))), recv)
                "contains", "containsKey", "has", "hasKey" -> rt("nv_map_has", TBool, recv, word(arg(0, k)))
                "get" -> if (args.size == 2) unword(rt("nv_map_get_or", TWord, recv, word(arg(0, k)), word(arg(1, v))), v)
                    else rt("nv_map_lookup", TNullable(v), recv, word(arg(0, k)))
                "getOrDefault", "getOr" -> unword(rt("nv_map_get_or", TWord, recv, word(arg(0, k)), word(arg(1, v))), v)
                "set", "put", "insert" -> rt("nv_map_set", TUnit, recv, word(arg(0, k)), word(copyIfStruct(arg(1, v))))
                "remove", "delete" -> rt("nv_map_remove", TBool, recv, word(arg(0, k)))
                "forEach", "each" -> rt("nv_map_each", TUnit, recv, arg(0, TFn(listOf(k, v), TUnit)))
                "setAll", "putAll", "addAll", "merge", "update" -> rt("nv_map_set_all", TUnit, recv, arg(0, recv.ty))
                "copy", "clone" -> rt("nv_map_copy", recv.ty, recv, descOf(k), descOf(v))
                "mapValues" -> { val u = meta(); val f = arg(0, TFn(listOf(v), u)); rt("nv_map_map_values", TMap(k, u), recv, f, descOf(k), descOf(u)) }
                else -> null
            }
        }
        TInt -> return when (name) {
            "toFloat" -> XConv(Conv.INT_TO_FLOAT, recv, TFloat)
            "toInt" -> recv
            "toChar" -> retype(recv, TChar)
            "abs" -> { val (l, a) = temp(recv, "a"); XBlock(listOf(l), XIf(XBin(BinaryOp.LT, a, XInt(0), TBool, null), XNeg(a), a, TInt)) }
            "pow" -> XBin(BinaryOp.POWER, recv, arg(0, TInt), TInt, span)
            "isEven" -> XBin(BinaryOp.EQ, XBin(BinaryOp.BIT_AND, recv, XInt(1), TInt, null), XInt(0), TBool, null)
            "isOdd" -> XBin(BinaryOp.NEQ, XBin(BinaryOp.BIT_AND, recv, XInt(1), TInt, null), XInt(0), TBool, null)
            // One processor instruction each, where the processor has it.
            "countOnes", "popCount" -> XPrim("int.ctpop", listOf(recv), TInt)
            "leadingZeros" -> XPrim("int.ctlz", listOf(recv), TInt)
            "trailingZeros" -> XPrim("int.cttz", listOf(recv), TInt)
            "byteSwap" -> XPrim("int.bswap", listOf(recv), TInt)
            "mulHigh" -> XPrim("int.mulhigh", listOf(recv, arg(0, TInt)), TInt)
            // Arithmetic that says what it does at the edge of `int`, whatever the build: `wrapping…`
            // keeps the low 64 bits, `checked…` gives nil when the result does not fit.
            "wrappingAdd" -> XPrim("int.wadd", listOf(recv, arg(0, TInt)), TInt)
            "wrappingSub" -> XPrim("int.wsub", listOf(recv, arg(0, TInt)), TInt)
            "wrappingMul" -> XPrim("int.wmul", listOf(recv, arg(0, TInt)), TInt)
            "checkedAdd", "checkedSub", "checkedMul" -> {
                val op = name.removePrefix("checked").lowercase()
                val (la, a) = temp(recv, "a"); val (lb, b) = temp(arg(0, TInt), "b")
                val ty = TNullable(TInt)
                XBlock(listOf(la, lb), XIf(XPrim("int.o$op", listOf(a, b), TBool), XNull(ty), retype(box(XPrim("int.w$op", listOf(a, b), TInt)), ty), ty))
            }
            "toHex", "hex" -> rt("nv_format", TStr, recv, XSym("nv_desc_int"), XStr("x"))
            "toBinary" -> rt("nv_format", TStr, recv, XSym("nv_desc_int"), XStr("b"))
            else -> null
        }
        TFloat -> return when (name) {
            "toInt", "truncate" -> XConv(Conv.FLOAT_TO_INT, recv, TInt)
            "toFloat" -> recv
            "abs" -> rt("fabs", TFloat, recv)
            "sqrt", "floor", "ceil", "round", "trunc", "sin", "cos", "tan", "exp", "log" -> rt(name, TFloat, recv)
            "pow" -> rt("pow", TFloat, recv, arg(0, TFloat))
            "isNaN", "isNan" -> XBin(BinaryOp.NEQ, recv, recv, TBool, null)
            "isInfinite" -> XBin(BinaryOp.EQ, rt("fabs", TFloat, recv), XFloat(Double.POSITIVE_INFINITY), TBool, null)
            "format", "toFixed" -> rt("nv_format", TStr, word(recv), XSym("nv_desc_float"),
                if (name == "toFixed") XBin(BinaryOp.PLUS, XBin(BinaryOp.PLUS, XStr("."), toStr(arg(0, TInt)), TStr, null), XStr("f"), TStr, null) else arg(0, TStr))
            else -> null
        }
        TChar -> return when (name) {
            "toInt", "code", "codePoint" -> retype(recv, TInt)
            "isDigit" -> rt("nv_char_is_digit", TBool, retype(recv, TInt))
            "isLetter", "isAlpha" -> rt("nv_char_is_letter", TBool, retype(recv, TInt))
            "isWhitespace", "isSpace" -> rt("nv_char_is_space", TBool, retype(recv, TInt))
            "isUpper" -> rt("nv_char_is_upper", TBool, retype(recv, TInt))
            "isLower" -> rt("nv_char_is_lower", TBool, retype(recv, TInt))
            "toUpper", "upper" -> retype(rt("nv_char_to_upper", TInt, retype(recv, TInt)), TChar)
            "toLower", "lower" -> retype(rt("nv_char_to_lower", TInt, retype(recv, TInt)), TChar)
            else -> null
        }
        is TResult -> return when (name) {
            "isOk" -> XNot(isErr(recv))
            "isErr" -> isErr(recv)
            "unwrap", "expect" -> { val (l, r) = temp(recv, "res"); XBlock(listOf(l, SIf(isErr(r), listOf(SExpr(panicX(rt("nv_error_message", TStr, unword(XLoad(r, 3), TAny))))), emptyList())), unword(XLoad(r, 3), t.ok)) }
            "unwrapOr" -> { val (l, r) = temp(recv, "res"); XBlock(listOf(l), XIf(isErr(r), arg(0, t.ok), unword(XLoad(r, 3), t.ok), t.ok)) }
            "value", "ok" -> { val (l, r) = temp(recv, "res"); val ty = TNullable(t.ok); XBlock(listOf(l), XIf(isErr(r), XNull(ty), retype(box(unword(XLoad(r, 3), t.ok)), ty), ty)) }
            "error", "err" -> { val (l, r) = temp(recv, "res"); val ty = TNullable(t.err); XBlock(listOf(l), XIf(isErr(r), retype(box(fromAny(unword(XLoad(r, 3), TAny), t.err)), ty), XNull(ty), ty)) }
            else -> null
        }
        TAny -> return when (name) {
            "message", "description", "msg" -> rt("nv_error_message", TStr, recv)
            "typeName" -> rt("nv_type_name", TStr, recv)
            else -> null
        }
        is TSeq -> {
            // The names an array has. What gives a sequence pulls nothing; what gives a value pulls only as far as it must.
            val el = t.elem
            fun fn(i: Int, ps: List<Ty>, ret: Ty) = arg(i, TFn(ps, ret))
            fun all() = rt("nv_gen_take", TArray(el), recv, XInt(Long.MAX_VALUE), descOf(el))
            return when (name) {
                "next" -> rt("nv_gen_next", TNullable(el), recv)
                "first" -> if (none()) rt("nv_gen_next", TNullable(el), recv) else rt("nv_gen_find", TNullable(el), recv, fn(0, listOf(el), TBool))
                "map" -> { val u = meta(); val f = fn(0, listOf(el), u); rt("nv_gen_map", TSeq(u), recv, f, descOf(u)) }
                "flatMap" -> { val u = meta(); val f = fn(0, listOf(el), TArray(u)); rt("nv_gen_flat_map", TSeq(u), recv, f, descOf(u)) }
                "filter", "where" -> rt("nv_gen_filter", recv.ty, recv, fn(0, listOf(el), TBool))
                "take", "limit" -> rt("nv_gen_limit", recv.ty, recv, arg(0, TInt))
                "drop", "skip" -> rt("nv_gen_drop", recv.ty, recv, arg(0, TInt))
                "takeWhile" -> rt("nv_gen_take_while", recv.ty, recv, fn(0, listOf(el), TBool))
                "dropWhile", "skipWhile" -> rt("nv_gen_drop_while", recv.ty, recv, fn(0, listOf(el), TBool))
                "zip" -> {
                    val other = arg(0)
                    val o = when (val ot = other.ty.head()) {
                        is TSeq -> other to ot.elem
                        is TArray -> rt("nv_gen_from_array", TSeq(ot.elem), other) to ot.elem
                        else -> err("zip needs a sequence or an array", span)
                    }
                    rt("nv_gen_zip", TSeq(TTuple(listOf(el, o.second))), recv, o.first)
                }
                "enumerate", "enumerated", "indexed" -> rt("nv_gen_enumerate", TSeq(TTuple(listOf(TInt, el))), recv)
                "chunked", "chunks" -> rt("nv_gen_chunked", TSeq(TArray(el)), recv, arg(0, TInt))
                "lazy" -> recv
                "toArray", "collect", "toList" -> all()
                "forEach", "each" -> rt("nv_gen_each", TUnit, recv, fn(0, listOf(el), TUnit))
                "reduce", "fold" -> {
                    val init = arg(0)
                    val acc: Ty = if (init.ty.head() == TInt && el.head() == TFloat) TFloat else init.ty
                    unword(rt("nv_gen_reduce", TWord, recv, word(coerce(init, acc, span)), fn(1, listOf(acc, el), acc)), acc)
                }
                "find" -> rt("nv_gen_find", TNullable(el), recv, fn(0, listOf(el), TBool))
                "any" -> if (none()) null else rt("nv_gen_any", TBool, recv, fn(0, listOf(el), TBool))
                "all" -> if (none()) null else rt("nv_gen_all", TBool, recv, fn(0, listOf(el), TBool))
                "count", "length", "size" -> if (none()) rt("nv_gen_count", TInt, recv) else rt("nv_gen_count", TInt, rt("nv_gen_filter", recv.ty, recv, fn(0, listOf(el), TBool)))
                // Anything else an array can answer needs every value: sum, min, max, join, sorted, …
                "sum", "product", "min", "max", "average", "mean", "sorted", "sortedBy", "reversed", "join", "distinct", "contains", "last", "groupBy", "minBy", "maxBy" ->
                    builtinMethod(all(), name, args, span)
                else -> null
            }
        }
        is TChan -> return when (name) {
            "send" -> rt("nv_chan_send", TUnit, recv, word(arg(0, t.elem)))
            "receive", "recv" -> rt("nv_chan_recv", TNullable(t.elem), recv)
            "tryReceive", "tryRecv" -> rt("nv_chan_try_recv", TNullable(t.elem), recv)
            "close" -> rt("nv_chan_close", TUnit, recv)
            "isClosed" -> rt("nv_chan_is_closed", TBool, recv)
            "length", "count" -> rt("nv_chan_len", TInt, recv)
            else -> null
        }
        is TBuffer -> return when (name) {
            "length", "len", "count", "size" -> if (none()) rt("nv_buffer_len", TInt, recv) else null
            "toArray" -> if (!none()) null else if (t.elem is TVec) err("a Buffer<f32x4> has no array form: read its elements, each an f64x4", span) else rt("nv_buffer_to_array", TArray(t.elem), recv)
            else -> null
        }
        is TTask -> return when (name) {
            "wait", "join", "get", "result" -> unword(rt("nv_task_wait", TWord, recv), t.elem)
            "isDone" -> rt("nv_task_done", TBool, recv)
            else -> null
        }
        TBool -> return when (name) { "toInt" -> XIf(recv, XInt(1), XInt(0), TInt); else -> null }
        is TFn -> return when (name) {
            "call", "invoke" -> { if (t.params.size != args.size) err("this function takes ${t.params.size} argument(s)", span); unword(XCallClosure(recv, t.params.mapIndexed { i, p -> word(arg(i, p)) }), t.ret) }
            else -> null
        }
        else -> return null
    }
}

// ── match ─────────────────────────────────────────────────────────────────

/**
 * A match on a sealed class, enum, bool, nullable or Result must cover every case. Arms with a guard, and
 * arms whose patterns look inside a case, cover nothing; a wildcard or a binding covers everything.
 */
/** Reports a match that misses a case of a closed type. True when the arms are known to cover every value. */
private fun Elaborator.checkExhaustive(m: MatchExpr, subjTy: Ty): Boolean {
    val h = subjTy.head()
    // An unguarded `_`, or a name that binds anything, takes whatever the other arms leave.
    val catchAll = m.arms.any { it.guard == null && (it.pattern is WildcardPattern ||
        (it.pattern is BindingPattern && h !is TEnum && h !is TNullable && !(h is TClass && h.info.kind == ClassKind.SEALED))) }
    val universe: List<String> = when {
        h is TClass && h.info.kind == ClassKind.SEALED -> h.info.variants.map { it.name }
        h is TEnum -> h.info.cases
        h == TBool -> listOf("true", "false")
        h is TNullable -> listOf("nil", "a value")
        h is TResult -> listOf("Ok", "Err")
        else -> return catchAll
    }
    if (universe.isEmpty()) return catchAll
    val all = universe.toSet()
    fun open(p: Pattern): Boolean = p is WildcardPattern || (p is BindingPattern && covers(p, h, all) == all)
    val covered = HashSet<String>()
    for (arm in m.arms) {
        if (arm.guard != null) continue
        covered += coversWith(arm.pattern, h, all, ::open) ?: return catchAll     // a pattern this check cannot classify
    }
    val missing = universe.filter { it !in covered }
    if (missing.isNotEmpty()) err("non-exhaustive match; missing cases: ${missing.joinToString(", ")}", m.span)
    return true
}

private fun Elaborator.covers(p: BindingPattern, h: Ty, all: Set<String>): Set<String> = when {
    h is TEnum && p.name in h.info.cases -> setOf(p.name)
    h is TNullable && p.name == "None" -> setOf("nil")
    p.name in all && lookupVar(p.name) == null -> setOf(p.name)
    else -> all
}

private fun Elaborator.coversWith(p: Pattern, h: Ty, all: Set<String>, open: (Pattern) -> Boolean): Set<String>? = when (p) {
    is WildcardPattern -> all
    is BindingPattern -> covers(p, h, all)
    is NilPattern -> setOf("nil")
    is OrPattern -> p.alternatives.fold<Pattern, Set<String>?>(emptySet()) { acc, a -> coversWith(a, h, all, open)?.let { c -> acc?.plus(c) } }
    is LiteralPattern -> when (val e = p.expr) {
        is BoolLitExpr -> if (h == TBool) setOf(e.value.toString()) else emptySet()
        is IdentExpr -> if (e.name in all) setOf(e.name) else emptySet()
        is MemberAccessExpr -> if (e.member in all) setOf(e.member) else emptySet()
        else -> emptySet()
    }
    is TypePattern -> {
        val name = p.typeName.parts.last()
        val subs = when (val a = p.args) { is PositionalTypePatternArgs -> a.patterns; is NamedTypePatternArgs -> a.fields.map { it.pattern }; else -> emptyList() }
        val whole = subs.all(open)
        when {
            h is TNullable && name == "Some" -> if (whole) setOf("a value") else emptySet()
            h is TNullable && name == "None" -> setOf("nil")
            h is TNullable -> null
            name in all -> if (whole) setOf(name) else emptySet()
            else -> null
        }
    }
    else -> emptySet()
}

private fun Elaborator.matchCore(m: MatchExpr, out: MutableList<S>, onNoMatch: List<S>, armBody: (MatchArm) -> List<S>) {
    val subj = expr(m.subject, null)
    val (let, whole) = temp(subj, "subj")
    out += let
    val total = checkExhaustive(m, subj.ty)
    var everyArmLeaves = true
    val matchLabel = fresh("\$match")
    val arms = mutableListOf<S>()
    val subjVar = (m.subject as? IdentExpr)?.let { lookupVar(it.name) }
    // After a `nil:` arm the subject is not nil: the arms below it see the value itself.
    var s: X = whole
    var subjTy = subj.ty
    var pastNil = false
    for (arm in m.arms) {
        scoped {
            val armLabel = fresh("\$arm")
            val o = mutableListOf<S>()
            if (pastNil && subjVar != null) cur.narrowed.last()[subjVar] = subjTy
            pattern(arm.pattern, s, subjTy, armLabel, o, subjVar)
            arm.guard?.let { g -> o += SIf(XNot(cond(g)), listOf(SBreak(armLabel)), emptyList()) }
            val body = armBody(arm)
            if (!diverges(body)) everyArmLeaves = false
            o += body
            o += SBreak(matchLabel)
            arms += SWhile(null, o, armLabel)
        }
        val inner = (subjTy.head() as? TNullable)?.inner
        if (inner != null && arm.guard == null && arm.pattern is NilPattern && !unresolved(inner) && inner.head() !is TNullable) {
            val (some, value) = temp(unbox(s, inner), "some")
            arms += some
            s = value; subjTy = inner; pastNil = true
        }
    }
    out += SWhile(null, arms + onNoMatch + SBreak(matchLabel), matchLabel)
    // Every value has an arm and every arm returns or jumps: nothing runs after the match.
    if (total && everyArmLeaves && m.arms.isNotEmpty()) out += SExpr(panicX(XStr("no match arm matched")))
}

internal fun Elaborator.matchStmt(m: MatchExpr, out: MutableList<S>, tail: Boolean) {
    matchCore(m, out, emptyList()) { arm ->
        when (val b = arm.body) {
            is BlockMatchArmBody -> block(b.stmts, tail)
            is ExprMatchArmBody -> {
                // `P: → e` in statement position: a value is returned from the function, an effect is just run.
                val rt = cur.retTy.head()
                val x = expr(b.expr, if (rt == TUnit || unresolved(cur.retTy)) null else (if (rt is TResult && cur.throwsTy != null) rt.ok else cur.retTy))
                if (rt == TUnit || x.ty.head() == TUnit || x.ty.head() == TNever) listOf(SExpr(x))
                else {
                    var v = x
                    if (rt is TResult && x.ty.head() !is TResult && cur.throwsTy != null) v = okOf(x, rt)
                    listOf(SReturn(copyIfStruct(coerce(v, cur.retTy, b.span))))
                }
            }
        }
    }
}

internal fun Elaborator.matchExpr(m: MatchExpr, expected: Ty?): X {
    // An arm that gives `nil` beside arms that give a T: the match is a `T?`.
    fun givesNil(a: MatchArm) = when (val b = a.body) {
        is ExprMatchArmBody -> b.expr is NilExpr
        is BlockMatchArmBody -> b.stmts.lastOrNull().let { (it is ExprStmt && it.expr is NilExpr) || (it is ReturnStmt && it.value is NilExpr) }
    }
    val ty: Ty = expected ?: if (m.arms.any { givesNil(it) }) TNullable(meta()) else meta()
    val res = Var(fresh("\$match"), ty, true)
    val out = mutableListOf<S>(SLet(res, null))
    fun give(x: X, span: SourceSpan?): List<S> = when {
        x.ty.head() == TNever -> listOf(SExpr(x))
        ty.head() == TUnit -> listOf(SExpr(x))
        x is XNull && ty.head() is TNullable -> listOf(SAssign(res, XNull(ty)))
        unresolved(ty) && x is XNull -> err("cannot infer the type of nil in this match arm", span)
        else -> listOf(SAssign(res, copyIfStruct(coerce(x, ty, span))))
    }
    matchCore(m, out, listOf(SExpr(panicX(XStr("no match arm matched"))))) { arm ->
        when (val b = arm.body) {
            is ExprMatchArmBody -> give(expr(b.expr, if (unresolved(ty)) null else ty), b.span)
            is BlockMatchArmBody -> scoped {
                val o = mutableListOf<S>()
                val last = b.stmts.lastOrNull()
                b.stmts.dropLast(1).forEach { stmt(it, o) }
                when (last) {
                    is ExprStmt -> o += give(expr(last.expr, if (unresolved(ty)) null else ty), last.span)
                    is ReturnStmt -> if (last.value != null) o += give(expr(last.value, if (unresolved(ty)) null else ty), last.span) else stmt(last, o)
                    null -> {}
                    else -> stmt(last, o)
                }
                o
            }
        }
    }
    if (unresolved(ty)) unify(ty, TUnit)
    return XBlock(out, if (ty.head() == TUnit) XUnit else XLocal(res))
}

/** Test [s] (a pure expression of type [ty]) against [p]; on failure jump out of [fail]. Bindings go in the current scope. */
private fun Elaborator.pattern(p: Pattern, s: X, ty: Ty, fail: String, out: MutableList<S>, subjVar: Var? = null) {
    fun failIf(c: X) { out += SIf(c, listOf(SBreak(fail)), emptyList()) }
    fun sub(x: X, name: String): X { val (l, t) = temp(x, name); out += l; return t }
    val h = ty.head()
    fun variantOf(name: String): ClassInfo? = classes[name]?.takeIf { ci ->
        ci.kind != ClassKind.INTERFACE && (h == TAny || (h is TClass && (ci.isSubclassOf(h.info))))
    }
    fun classPattern(ci: ClassInfo, args: TypePatternArgs?) {
        val base = h as? TClass
        if (base == null || base.info !== ci) failIf(XNot(rt("nv_is_a", TBool, s, XTypeInfo(ci))))
        val cty = TClass(ci, if (base != null && (ci.parent === base.info || ci === base.info) && base.args.size == ci.typeParams.size) base.args else ci.typeParams.map { meta() })
        val obj = retype(s, cty)
        if (subjVar != null) cur.narrowed.last()[subjVar] = cty
        val m = classSubst(cty)
        val fields = ci.fields.filter { !it.hidden }
        when (args) {
            is PositionalTypePatternArgs -> {
                if (args.patterns.size > fields.size) err("'${ci.name}' has ${fields.size} field(s), but the pattern lists ${args.patterns.size}", p.span)
                args.patterns.forEachIndexed { i, sp ->
                    val ft = fields[i].ty.subst(m)
                    pattern(sp, sub(unword(XLoad(obj, ci.fields.indexOf(fields[i]) + 2), ft), "f"), ft, fail, out)
                }
            }
            is NamedTypePatternArgs -> for (f in args.fields) {
                val idx = ci.fieldIndex(f.name)
                if (idx < 0) err("'${ci.name}' has no field '${f.name}'", f.span)
                val ft = ci.fields[idx].ty.subst(m)
                pattern(f.pattern, sub(unword(XLoad(obj, idx + 2), ft), "f"), ft, fail, out)
            }
            else -> {}
        }
    }
    when (p) {
        is WildcardPattern -> {}
        is BindingPattern -> {
            val name = p.name
            if (h is TEnum && name in h.info.cases) { failIf(XBin(BinaryOp.NEQ, retype(s, TInt), XInt(h.info.cases.indexOf(name).toLong()), TBool, null)); return }
            if (h is TNullable && name == "None") { failIf(XNot(XIsNull(s))); return }
            val v = variantOf(name)
            if (v != null && lookupVar(name) == null) { classPattern(v, null); return }
            out += SLet(declare(name, ty, false), s)
        }
        is LiteralPattern -> {
            val inner = if (h is TNullable) h.inner else ty
            if (h is TNullable) failIf(XIsNull(s))
            val subject = if (h is TNullable) sub(unbox(s, inner), "v") else s
            val v = expr(p.expr, if (unresolved(inner)) null else inner)
            failIf(XNot(equality(subject, v, p.span)))
        }
        is RangePattern -> {
            val r = p.range
            val lo = expr(r.start, ty); val hi = expr(r.end, ty)
            val openLeft = r.kind == RangeKind.OPEN || r.kind == RangeKind.HALF_OPEN_LEFT
            val openRight = r.kind == RangeKind.OPEN || r.kind == RangeKind.HALF_OPEN_RIGHT
            failIf(XNot(binary(if (openLeft) BinaryOp.GT else BinaryOp.GEQ, s, lo, p.span)))
            failIf(XNot(binary(if (openRight) BinaryOp.LT else BinaryOp.LEQ, s, hi, p.span)))
        }
        is NilPattern -> failIf(XNot(XIsNull(s)))
        is TypePattern -> {
            val name = p.typeName.parts.last()
            val subs = (p.args as? PositionalTypePatternArgs)?.patterns ?: emptyList()
            when {
                h is TResult && (name == "Ok" || name == "Err") -> {
                    failIf(if (name == "Ok") isErr(s) else XNot(isErr(s)))
                    if (subs.size > 1) err("$name takes one pattern", p.span)
                    subs.firstOrNull()?.let { sp ->
                        if (name == "Ok") pattern(sp, sub(unword(XLoad(s, 3), h.ok), "ok"), h.ok, fail, out)
                        else pattern(sp, sub(fromAny(unword(XLoad(s, 3), TAny), h.err), "err"), h.err, fail, out)
                    }
                }
                h is TNullable && name == "Some" -> { failIf(XIsNull(s)); subs.firstOrNull()?.let { pattern(it, sub(unbox(s, h.inner), "some"), h.inner, fail, out) } }
                h is TNullable && name == "None" -> failIf(XNot(XIsNull(s)))
                h is TNullable -> { failIf(XIsNull(s)); pattern(p, sub(unbox(s, h.inner), "some"), h.inner, fail, out) }
                h is TEnum -> {
                    val i = h.info.cases.indexOf(name)
                    if (i < 0) err("enum '${h.info.name}' has no case '$name'", p.span)
                    failIf(XBin(BinaryOp.NEQ, retype(s, TInt), XInt(i.toLong()), TBool, null))
                }
                else -> {
                    val prim: Ty? = when (name) { "int" -> TInt; "float" -> TFloat; "str" -> TStr; "bool" -> TBool; else -> null }
                    if (prim != null && h == TAny) {
                        failIf(XNot(if (prim == TStr) rt("nv_is_a", TBool, s, XSym("nv_type_str")) else rt("nv_any_is", TBool, s, descOf(prim))))
                        subs.firstOrNull()?.let { pattern(it, sub(fromAny(s, prim), "v"), prim, fail, out) }
                    } else {
                        val ci = classes[name] ?: err("unknown type or variant '$name' in pattern", p.span)
                        if (h !is TClass && h != TAny) err("a value of type ${ty.zonk().show()} cannot match '$name'", p.span)
                        if (h is TClass && !ci.isSubclassOf(h.info) && !h.info.isSubclassOf(ci)) err("'$name' is not a ${h.info.name}", p.span)
                        classPattern(ci, p.args)
                    }
                }
            }
        }
        is TuplePattern -> {
            val t = h as? TTuple ?: err("a tuple pattern needs a tuple, found ${ty.zonk().show()}", p.span)
            if (t.items.size != p.elements.size) err("the tuple has ${t.items.size} elements, the pattern ${p.elements.size}", p.span)
            p.elements.forEachIndexed { i, sp -> pattern(sp, sub(unword(XLoad(s, 4 + i), t.items[i]), "e"), t.items[i], fail, out) }
        }
        is OrPattern -> {
            val ok = Var(fresh("\$or"), TBool, true)
            out += SLet(ok, XBool(false))
            for (alt in p.alternatives) {
                val altLabel = fresh("\$alt")
                val o = mutableListOf<S>()
                val before = cur.scopes.last().size
                pattern(alt, s, ty, altLabel, o)
                if (cur.scopes.last().size != before) err("a pattern with alternatives cannot bind names", alt.span)
                o += SAssign(ok, XBool(true)); o += SBreak(altLabel)
                out += SIf(XNot(XLocal(ok)), listOf(SWhile(null, o, altLabel)), emptyList())
            }
            failIf(XNot(XLocal(ok)))
        }
    }
}

// ── select ────────────────────────────────────────────────────────────────

internal fun Elaborator.selectStmt(s: SelectStmt, out: MutableList<S>) {
    val recvs = s.arms.filterIsInstance<ReceiveSelectArm>()
    val after = s.arms.filterIsInstance<AfterSelectArm>().firstOrNull()
    val default = s.arms.filterIsInstance<DefaultSelectArm>().firstOrNull()
    val chans = recvs.map { a -> val x = expr(a.channel, null); if (x.ty.head() !is TChan) err("select receives from channels, found ${x.ty.zonk().show()}", a.channel.span); x }
    val arr = Var(fresh("\$chans"), TRaw, false)
    out += SLet(arr, rt("nv_alloc", TRaw, XInt(chans.size * 8L + 8)))
    chans.forEachIndexed { i, c -> out += SStore(XLocal(arr), i, c) }
    val timeout = after?.duration?.let { d -> d.amount * when (d.unit) { DurationUnit.MS -> 1L; DurationUnit.S -> 1000L; DurationUnit.M -> 60_000L; DurationUnit.H -> 3_600_000L } } ?: -1L
    val got = Var(fresh("\$sel"), TInt, false)
    val value = Var(fresh("\$val"), TRaw, false)
    out += SLet(value, rt("nv_alloc", TRaw, XInt(8)))
    out += SLet(got, rt("nv_select", TInt, XLocal(arr), XInt(chans.size.toLong()), XInt(if (default != null) 0 else timeout), XLocal(value)))
    // nv_select returns the index of the channel that delivered, -1 on timeout or default, -2 if every channel is closed.
    var chain: List<S> = when {
        default != null -> block(default.body)
        after != null -> block(after.body)
        else -> emptyList()
    }
    for (i in recvs.indices.reversed()) {
        val a = recvs[i]
        val elem = (chans[i].ty.head() as TChan).elem
        val body = scoped {
            val o = mutableListOf<S>()
            a.binding?.let { b -> o += SLet(declare(b, elem, false), unword(XLoad(XLocal(value), 0), elem)) }
            o += block(a.body); o
        }
        chain = listOf(SIf(XBin(BinaryOp.EQ, XLocal(got), XInt(i.toLong()), TBool, null), body, chain))
    }
    out += chain
}
