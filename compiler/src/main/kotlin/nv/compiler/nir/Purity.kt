package nv.compiler.nir

import nv.compiler.parser.FunctionDecl
import nv.compiler.parser.FunctionSignatureDecl
import nv.compiler.parser.Node

/**
 * Checks `pure fn`. A pure function has no effect on the world outside what it is given: no input
 * or output, no global that can change, no concurrency, no `unsafe`, `@c` or `@asm`, and no call to
 * anything that is not pure. It may change objects it created or was passed, `self` included.
 *
 * The check reads the elaborated program, so it sees what a call resolved to. A function written
 * with `fn` is pure only when it says so; a constructor, a lambda or a derived method is pure when
 * its body is. An `@extern` function declared pure is taken at its word.
 */
internal class Purity(private val elab: Elaborator) {
    private val known = HashMap<FnInfo, String?>()
    private val visiting = HashSet<FnInfo>()
    private val assigned = HashSet<Global>()
    private val bodies = HashMap<FnInfo, Fn>()

    fun check() {
        val program = elab.program
        for (f in program.fns) bodies[f.info] = f
        for (f in program.fns) scan(f.body) { if (it is SAssignGlobal) assigned += it.g }
        for (f in program.fns.toList()) {
            val info = f.info
            if (!info.isPure && !isModel(info)) continue
            val why = bodyEffect(info) ?: continue
            val what = if (isModel(info)) "the model of '${info.owner?.name}' must be pure, but it $why" else "'${info.name}' is declared pure, but it $why"
            elab.errors += Diagnostic(what, (info.decl as? Node)?.span, elab.fileOf[info] ?: "")
        }
        // A method that stands in for a pure one must be pure too: a caller of the pure one may reach it.
        for (c in elab.classes.values.distinct()) for ((name, ms) in c.methods) for (m in ms) {
            if (m.isPure || m.decl !is FunctionDecl) continue
            val over = (c.allInterfaces() + generateSequence(c.parent) { it.parent }).flatMap { it.methods[name].orEmpty() }.firstOrNull { it.isPure } ?: continue
            elab.errors += Diagnostic("'${c.name}.$name' replaces the pure method '${over.owner?.name}.$name', so it must be declared pure", (m.decl as? Node)?.span, elab.fileOf[m] ?: "")
        }
    }

    /** Null when calling [f] is allowed in a pure function, and otherwise why it is not. */
    private fun effectOf(f: FnInfo): String? {
        if (f.isPure || isModel(f)) return null
        known[f]?.let { return it }
        if (known.containsKey(f)) return null
        val declared = f.decl is FunctionDecl || f.decl is FunctionSignatureDecl
        val why = when {
            f.cSymbol != null -> "calls '${f.name}', an @extern function that is not declared pure"
            declared -> {
                val inside = bodyEffect(f)
                "calls '${f.name}', which is not declared pure" + (if (inside == null && f in bodies) " (its body has no effects, so it can be)" else "")
            }
            else -> bodyEffect(f)
        }
        known[f] = why
        return why
    }

    /** The first effect in the body of [f], or null. A function being looked at further up is taken as pure. */
    private fun bodyEffect(f: FnInfo): String? {
        val fn = bodies[f] ?: return null
        if (!visiting.add(f)) return null
        var why: String? = null
        try {
            val all = fn.body + (fn.exit?.checks ?: emptyList())
            scan(all) { n -> if (why == null) why = effect(n) }
        } finally { visiting.remove(f) }
        return why
    }

    private fun effect(n: Any): String? = when (n) {
        is XRt -> Runtime.effect(n.name)
        is XCall -> effectOf(n.fn)
        is XClosure -> effectOf(n.fn)
        is XFnRef -> effectOf(n.fn)?.let { "uses '${n.fn.name}' as a value, and that function is not pure" }
        is XCallDyn -> elab.classes.values.distinct().asSequence().flatMap { c -> c.methods[n.sel].orEmpty().asSequence() }
            .filter { !it.isAbstract }.firstNotNullOfOrNull { m -> effectOf(m)?.let { "calls the method '${n.sel}', and '${m.owner?.name}.${n.sel}' is not pure" } }
        is XCallClosure -> if (local(n.f)) null else "calls a function value that is neither a parameter nor a local"
        is XGlobal -> if (n.g in assigned || !fixed(n.g.ty)) "reads the global '${shown(n.g)}', which can change" else null
        is SAssignGlobal -> "assigns the global '${shown(n.g)}'"
        is XAsm -> "contains @asm"
        is SCBlock -> "contains an @c block"
        is XPrim -> if (n.op.startsWith("ptr.")) "reads or writes through a pointer" else null
        else -> null
    }

    /** A global's name as written: the elaborator numbers them. */
    private fun shown(g: Global) = g.shown

    private fun local(x: X): Boolean = when (x) { is XLocal -> true; is XConv -> local(x.x); is XLazy -> local(x.force()); else -> false }

    /** A type whose values cannot change, so that a global of it that is never assigned is a constant. */
    private fun fixed(t: Ty): Boolean = when (val h = t.head()) {
        TInt, TFloat, TBool, TStr, TUnit -> true
        is TNullable -> fixed(h.inner)
        is TClass -> h.info.kind == ClassKind.RECORD
        else -> h.zonk().show().let { it == "char" || it == "byte" } || elab.enums.values.any { it.name == h.zonk().show() }
    }
}

/**
 * `@since("0.3.0")` on a declaration of the library says which nv it arrived with. A package whose
 * nv.pkg states `nv = "0.2.0"` promises to build with that compiler, so its files may not call what
 * came later: the error is here, on the newer compiler, and not on the machine of whoever has the old one.
 */
internal class Since(private val elab: Elaborator) {
    private fun since(f: FnInfo): String? {
        fun of(anns: List<nv.compiler.parser.Annotation>?) = anns?.firstOrNull { it.name == "since" }?.args?.firstOrNull()?.value
            ?.let { (it as? nv.compiler.parser.AnnotationStrValue)?.value }
        val own = when (val d = f.decl) {
            is FunctionDecl -> of(d.annotations)
            is FunctionSignatureDecl -> of(d.annotations)
            is nv.compiler.parser.ComputedPropertyDecl -> of(d.annotations)
            else -> null
        }
        return own ?: of(f.owner?.annotations)
    }

    fun check() {
        val said = HashSet<String>()
        for (fn in elab.program.fns) {
            val file = elab.fileOf[fn.info] ?: continue
            if (file.startsWith("<")) continue
            val stated = elab.statedNv(file) ?: continue
            var line = (fn.info.decl as? Node)?.span?.start?.line ?: 0
            scan(fn.body + (fn.exit?.checks ?: emptyList())) { n ->
                if (n is SLine) line = n.line
                val target = when (n) { is XCall -> n.fn; is XClosure -> n.fn; is XFnRef -> n.fn; else -> null } ?: return@scan
                if (elab.fileOf[target]?.startsWith("<") != true) return@scan
                val arrived = since(target) ?: return@scan
                if (nv.compiler.Versions.compare(arrived, stated) <= 0 || !said.add("$file:$line:$target")) return@scan
                val at = nv.compiler.lexer.SourceLocation(0, line, 1)
                elab.errors += Diagnostic("'$target' is in the library since nv $arrived, and the nv.pkg of this package says it builds with nv $stated; write `nv = \"$arrived\"` there, or do without it",
                    nv.compiler.lexer.SourceSpan(at, at), file)
            }
        }
    }
}
