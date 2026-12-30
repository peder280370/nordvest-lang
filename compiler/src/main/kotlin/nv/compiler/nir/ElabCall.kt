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
            throw ElabError("${e.message} for parameter '${p.name}' of ${signature(f)}", e.span, e.file, code = e.code, expected = e.expected, found = e.found)
        }
        adapt(copyIfStruct(fitted), p.ty)
    }
    if (map.isNotEmpty()) checkBounds(f, map, span)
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
/** The names every type answers to: as a bound they ask for nothing and give no method. */
private val MARKERS = setOf("Any", "Printable", "Equatable", "Hashable", "Comparable", "Copyable")

/**
 * What a declaration says a type parameter of its own is: `<T: I>`, and `where T: I` on a type. A value of
 * the parameter then has the members of `I` (bounded quantification, as in Java, Swift and Kotlin), and a
 * type given for it must be one.
 */
private fun Elaborator.boundsIn(decl: Any?, name: String, owner: ClassInfo?): List<TClass> {
    val (tps, wh) = when (decl) {
        is FunctionDecl -> decl.typeParams to emptyList()
        is FunctionSignatureDecl -> decl.typeParams to emptyList()
        is ClassDecl -> decl.typeParams to decl.whereClause
        is StructDecl -> decl.typeParams to decl.whereClause
        is RecordDecl -> decl.typeParams to decl.whereClause
        is InterfaceDecl -> decl.typeParams to decl.whereClause
        else -> return emptyList()
    }
    val nodes = tps.filter { it.name == name }.mapNotNull { it.bound } + wh.filter { it.typeName.text == name }.map { it.bound }
    if (nodes.isEmpty()) return emptyList()
    val scope = tps.map { it.name }.toSet() + (owner?.typeParams ?: emptyList())
    return nodes.filter { !(it is NamedTypeNode && it.name.text in MARKERS) }.map {
        val t = resolveType(it, scope).head()
        (t as? TClass)?.also { c -> fillClass(c.info) } ?: throw ElabError("a type parameter is bounded by an interface or a class, and '${t.show()}' is neither", it.span, code = "bound-not-met")
    }
}

private fun Elaborator.boundsOf(f: FnInfo, name: String): List<TClass> {
    val ci = f.owner ?: (f.decl as? Elaborator.Ctor)?.cls
    if (f.decl !is FunctionDecl && f.decl !is FunctionSignatureDecl && ci == null) return emptyList()
    return inFile(fileOf[f] ?: ci?.let { fileOf[it] } ?: currentFile) { boundsIn(f.decl, name, ci) + (ci?.let { boundsIn(it.decl, name, it) } ?: emptyList()) }
}

/** The bounds of a type parameter that is in scope where the elaborator is. */
internal fun Elaborator.boundsHere(name: String): List<TClass> {
    var c: FnCtx? = cur
    while (c != null) {
        boundsOf(c.info, name).ifEmpty { null }?.let { return it }
        c = c.parent
    }
    return emptyList()
}

/** Holds the types a call settled for [f]'s type parameters to their bounds. */
private fun Elaborator.checkBounds(f: FnInfo, map: Map<String, Ty>, span: SourceSpan?) {
    for (tp in f.typeParams) for (b in boundsOf(f, tp)) {
        val given = map[tp]?.zonk()?.head() ?: continue
        val met = when (given) {
            is TMeta -> true
            is TClass -> given.info.isSubclassOf(b.info)
            is TParam -> boundsHere(given.name).any { it.info.isSubclassOf(b.info) }
            else -> false
        }
        if (!met) throw ElabError("'${given.show()}' is not a '${b.info.name}', which ${signature(f)} asks of its type parameter '$tp'", span, code = "bound-not-met")
    }
}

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
    // A type whose own line has a syntax error has no constructor either: that is the same error, not a second one.
    if (ctors[ci] == null && damaged[fileOf[ci]]?.contains(ci.decl?.span?.start?.line) == true) err(FOLLOWS_FROM_AN_ERROR, span)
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
            // Inside a type a bare name is the type's own before it is a function of the file: the nearest scope, in a program as in the library.
            val sc = cur.selfClass
            if (sc != null) {
                val self = lookupVar("self")
                if (self != null && (sc.findMethods(name).isNotEmpty() || sc.fieldIndex(name) >= 0 || sc.findProperty(name) != null))
                    return callMethod(XLocal(self), name, args, expected, e.span, typeArgs)
                sc.statics[name]?.firstOrNull()?.let { return callFn(it, null, args, expected, e.span, emptyMap(), typeArgs) }
            }
            fns[name]?.takeIf { it in userFns }?.let { recordUse(c.span, name, it); return callFn(it, null, args, expected, e.span, emptyMap(), typeArgs) }
            classes[name]?.let { recordUse(c.span, name, it); return construct(it, args, expected, e.span, typeArgs) }
            vecType(name)?.let { return vecConstruct(it, args, e.span) }
            // A file of the library means its own function before a built-in of that name, as a program does:
            // else a module's `typeName` is the module's when it is tested as a program, and the built-in when it is used.
            if (currentFile.startsWith("<std>")) (fileTables[currentFile]?.get(name) as? FnInfo)?.let { recordUse(c.span, name, it); return callFn(it, null, args, expected, e.span, emptyMap(), typeArgs) }
            builtinCall(name, args, typeArgs, expected, e.span)?.let { return it }
            fns[name]?.let { recordUse(c.span, name, it); return callFn(it, null, args, expected, e.span, emptyMap(), typeArgs) }
            globals[name]?.let { return callClosure(XGlobal(read(it)), args, e.span) }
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
                        is Global -> return callClosure(XGlobal(read(m)), args, e.span)
                        else -> {
                            builtinCall(c.member, args, typeArgs, expected, e.span)?.let { return it }
                            err("module '${qualName(c.receiver)}' has no function '${c.member}'", c.span)
                        }
                    }
                }
                else -> {}
            }
            val recv = expr(c.receiver, null)
            if (recv.ty.head() == TUnit) noValue(c.receiver, "called `${c.member}` on")
            (recv.ty.head() as? TClass)?.info?.findMethods(c.member)?.firstOrNull()?.let { recordUse(memberSpan(c.span, c.member), c.member, it) }
            return callMethod(recv, c.member, args, expected, e.span, typeArgs)
        }
        is SafeNavExpr -> return safeNav(c.receiver) { obj -> callMethod(obj, c.member, args, null, e.span, typeArgs) }
        else -> return callClosure(expr(c, null), args, e.span)
    }
}

internal fun Elaborator.callMethod(recv: X, name: String, args: List<CallArg>, expected: Ty?, span: SourceSpan?, typeArgs: List<Ty>?): X {
    if (recv.ty.head() == TUnit) noValue(null, "called `$name` on", span)
    // A value of a bounded type parameter is one of its bound.
    (recv.ty.head() as? TParam)?.let { p ->
        boundsHere(p.name).firstOrNull { it.info.findMethods(name).isNotEmpty() || it.info.fieldIndex(name) >= 0 || it.info.findProperty(name) != null }
            ?.let { return callMethod(retype(recv, it), name, args, expected, span, typeArgs) }
    }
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
                        stmts += SStore(c, Layout.FIELDS + idx, copyIfStruct(coerce(expr(a.expr, ft), ft, a.span)))
                    }
                    return XBlock(stmts, c)
                }
                "equals" -> if (args.size == 1) return equality(recv, expr(args[0].expr, recv.ty), span)
                "compare", "compareTo" -> if (args.size == 1) return rt("nv_cmp", TInt, word(recv), word(coerce(expr(args[0].expr, recv.ty), recv.ty, span)), descOf(t))
            }
            extMethods[t.info.name]?.get(name)?.let { return callFn(it, recv, args, expected, span, emptyMap(), typeArgs) }
            err("'${t.info.name}' has no method '$name'" + memberHint(name, t.info), span)
        }
        is TNullable -> err("the receiver may be nil; use ?. or unwrap it before calling '$name'" + step(name, "nil"), span)
        is TMeta -> err("cannot infer the type of the receiver of '$name'; add a type annotation", span)
        else -> {
            val key = when (t) { TInt -> "int"; TFloat -> "float"; TStr -> "str"; TBool -> "bool"; TChar -> "char"; is TArray -> "array"; is TMap -> "map"; is TEnum -> t.info.name; else -> "" }
            extMethods[key]?.get(name)?.let { f ->
                val m = HashMap<String, Ty>()
                return callFn(f, recv, args, expected, span, m, typeArgs)
            }
            builtinMethod(recv, name, args, span)?.let { return it }
            err("'${recv.ty.zonk().show()}' has no method '$name'" + (if (t is TResult) step(name, "an Err") else "").ifEmpty { nearest(name, builtins.names(recv.ty)) }, span)
        }
    }
}

/** What to write for the `map` of other languages on a value that may be missing: the pipe that passes it by. */
private fun step(name: String, missing: String): String =
    if (name in setOf("map", "flatMap", "andThen", "then", "and_then", "fmap", "bind", "let")) ". A step on the value is the pipe, which $missing passes by: `x ?▷ f(_)`" else ""

// ── member access ─────────────────────────────────────────────────────────

internal fun Elaborator.member(obj: X, name: String, span: SourceSpan?): X {
    if (obj.ty.head() == TUnit) noValue(null, "asked for `$name`", span)
    (obj.ty.head() as? TParam)?.let { p ->
        boundsHere(p.name).firstOrNull { it.info.findMethods(name).isNotEmpty() || it.info.fieldIndex(name) >= 0 || it.info.findProperty(name) != null }
            ?.let { return member(retype(obj, it), name, span) }
    }
    when (val t = obj.ty.head()) {
        is TClass -> {
            val m = classSubst(t)
            val idx = t.info.fieldIndex(name)
            if (idx >= 0) {
                checkVisible(name, fileOf[t.info], t.info.fields[idx].visibility, span)
                return unword(XLoad(obj, Layout.FIELDS + idx), t.info.fields[idx].ty.subst(m))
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
            return unword(XLoad(obj, Layout.TUPLE_ITEMS + i), t.items[i])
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
            return builtinMethod(obj, name, emptyList(), span) ?: err("'${obj.ty.zonk().show()}' has no member '$name'" + nearest(name, builtins.names(obj.ty)), span)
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
            // A static function named without its brackets is the function, as a value: `rows.map(Doc.fromValue)`.
            // One that takes nothing is called, as a property is, unless a function is what the place wants.
            target.statics[e.member]?.firstOrNull()?.let { f ->
                return if (f.params.isNotEmpty() || expected?.head() is TFn) fnRef(f, e.span) else callFn(f, null, emptyList(), expected, e.span)
            }
            err("'${target.name}' has no static member '${e.member}'" + staticHint(e.member, target), e.span)
        }
        is HashMap<*, *> -> when (val m = target[e.member]) {
            is Global -> return XGlobal(read(m))
            is FnInfo -> return fnRef(m, e.span)
            is EnumInfo, is ClassInfo -> err("'${e.member}' is a type, not a value", e.span)
            else -> {
                builtinConst(e.member)?.let { return it }
                err("module '${qualName(e.receiver)}' has no member '${e.member}'", e.span)
            }
        }
        else -> {}
    }
    val obj = expr(e.receiver, null)
    if (obj.ty.head() == TUnit) noValue(e.receiver, "asked for `${e.member}`")
    return member(obj, e.member, e.span)
}

private fun builtinConst(name: String): X? = when (name) {
    "PI", "pi" -> XFloat(Math.PI); "E", "e" -> XFloat(Math.E); "TAU", "tau" -> XFloat(2 * Math.PI)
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
            // `edges: true`: among the ints the ends of int, among the floats the far ends. It is asked for, since
            // a law that is true of the numbers a program meets is seldom true where `+` wraps.
            val edges = named("edges", 1)?.let { (it as? BoolLitExpr)?.value ?: throw ElabError("`edges` is written `true` or `false`, so that the claim says which values it is tried on", it.span, code = "arbitrary") } ?: false
            rt("nv_arbitrary", TArray(elem), generatorOf(elem, span, edges), count)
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

/**
 * A method of a built-in type: a row of [Builtins]. On a number an argument that the method does
 * not take is an error: `x.round(2)` once compiled and rounded to a whole number, with the 2 never looked at.
 */
internal fun Elaborator.builtinMethod(recv: X, name: String, args: List<CallArg>, span: SourceSpan?): X? {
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
    (recv.ty.head() as? TVec)?.let { v -> return vecMethod(recv, v, name, args) }
    ptrMember(recv, name, args, span)?.let { return it }
    if (args.isEmpty() && (name == "toString" || name == "str" || name == "description")) return toStr(recv)
    if (args.isEmpty() && (name == "hash" || name == "hashCode")) return whenKnown(recv.ty, TInt) { env -> rt("nv_hash", TInt, word(recv), descOf(recv.ty, env)) }
    return builtins.call(recv, name, args, span, taken)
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
    is TuplePattern -> if (h is TNullable && p.elements.all(open)) setOf("a value") else emptySet()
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
    // Where nothing says the type, the arms decide it together, as the elements of an array do: variants of one
    // sealed class meet at the class. So what each arm gives is stored once all of them have been read.
    val late = ArrayList<Triple<MutableList<S>, X, SourceSpan?>>()
    var hint: Ty? = null
    fun give(x: X, span: SourceSpan?): List<S> = when {
        x.ty.head() == TNever -> listOf(SExpr(x))
        ty.head() == TUnit -> listOf(SExpr(x))
        x is XNull && ty.head() is TNullable -> listOf(SAssign(res, XNull(ty)))
        unresolved(ty) && x is XNull -> err("cannot infer the type of nil in this match arm", span)
        expected == null -> { val slot = mutableListOf<S>(); late += Triple(slot, x, span); if (hint == null) hint = x.ty; listOf(SBlock(slot)) }
        else -> listOf(SAssign(res, copyIfStruct(coerce(x, ty, span))))
    }
    fun wanted(): Ty? = if (expected != null) ty else hint
    matchCore(m, out, listOf(SExpr(panicX(XStr("no match arm matched"))))) { arm ->
        when (val b = arm.body) {
            is ExprMatchArmBody -> give(expr(b.expr, wanted()), b.span)
            is BlockMatchArmBody -> scoped {
                val o = mutableListOf<S>()
                val last = b.stmts.lastOrNull()
                b.stmts.dropLast(1).forEach { stmt(it, o) }
                when (last) {
                    is ExprStmt -> o += give(expr(last.expr, wanted()), last.span)
                    is ReturnStmt -> if (last.value != null) o += give(expr(last.value, wanted()), last.span) else stmt(last, o)
                    null -> {}
                    else -> stmt(last, o)
                }
                o
            }
        }
    }
    if (late.isNotEmpty()) {
        var common: X = late[0].second
        for ((_, x, span) in late.drop(1)) common = XLocal(Var("\$join", join(common, x, span), false))
        val target = (ty.head() as? TNullable)?.inner ?: ty
        val met = common.ty.head().let { if (target !== ty && it is TNullable) it.inner else common.ty }
        if (!unify(target, met)) mismatch(target, met, m.span)
        for ((slot, x, span) in late) slot += if (ty.head() == TUnit) SExpr(x) else SAssign(res, copyIfStruct(coerce(x, ty, span)))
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
                    pattern(sp, sub(unword(XLoad(obj, Layout.FIELDS + ci.fields.indexOf(fields[i])), ft), "f"), ft, fail, out)
                }
            }
            is NamedTypePatternArgs -> for (f in args.fields) {
                val idx = ci.fieldIndex(f.name)
                if (idx < 0) err("'${ci.name}' has no field '${f.name}'", f.span)
                val ft = ci.fields[idx].ty.subst(m)
                pattern(f.pattern, sub(unword(XLoad(obj, Layout.FIELDS + idx), ft), "f"), ft, fail, out)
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
                        if (name == "Ok") pattern(sp, sub(unword(XLoad(s, Layout.RESULT_VALUE), h.ok), "ok"), h.ok, fail, out)
                        else pattern(sp, sub(fromAny(unword(XLoad(s, Layout.RESULT_VALUE), TAny), h.err), "err"), h.err, fail, out)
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
            // On a `(A, B)?` the pattern is the arm for a value: nil does not match, and the tuple is taken apart.
            if (h is TNullable && h.inner.head() is TTuple) { failIf(XIsNull(s)); pattern(p, sub(unbox(s, h.inner), "some"), h.inner, fail, out); return }
            val t = h as? TTuple ?: err("a tuple pattern needs a tuple, found ${ty.zonk().show()}", p.span)
            if (t.items.size != p.elements.size) err("the tuple has ${t.items.size} elements, the pattern ${p.elements.size}", p.span)
            p.elements.forEachIndexed { i, sp -> pattern(sp, sub(unword(XLoad(s, Layout.TUPLE_ITEMS + i), t.items[i]), "e"), t.items[i], fail, out) }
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
