package nv.compiler.nir

import nv.compiler.lexer.SourceSpan
import nv.compiler.parser.Node

/**
 * What the elaborator learned about one file, kept for editor tooling: the type of each
 * expression and, for each name that was looked up, where the thing it names is declared.
 * Filled in only when [Elaborator.analysis] is set.
 */
class Analysis {
    /** A use of a name. [defFile] and [defSpan] are null for things without a source position. */
    class Use(val span: SourceSpan, val name: String, val defFile: String?, val defSpan: SourceSpan?, val kind: nv.compiler.NameKind = nv.compiler.NameKind.VARIABLE)

    /** A `todo()`: where it is, the type its place needs (null when nothing asks for one), and the function it is in. */
    class Hole(val span: SourceSpan, val expected: Ty?, val function: String)

    val holes = ArrayList<Hole>()
    val types = ArrayList<Pair<SourceSpan, Ty>>()
    val uses = ArrayList<Use>()
    /** With [everyFile], the types of the expressions of the other files as well, by file and span: `nv prove` reads the library's contracts. */
    var everyFile = false
    val otherTypes = HashMap<Pair<String, SourceSpan>, Ty>()
}

/** Where the name stands in `receiver.name`, whose span is [access]: its last characters. */
internal fun memberSpan(access: SourceSpan?, name: String): SourceSpan? {
    val end = access?.end ?: return null
    if (end.col <= name.length) return null
    return SourceSpan(end.copy(col = end.col - name.length, offset = end.offset - name.length), end)
}

/** Notes that the name at [span] refers to [target]: a variable, a function or a type. */
internal fun Elaborator.recordUse(span: SourceSpan?, name: String, target: Any?) {
    val a = analysis ?: return
    if (span == null || span.start.line <= 0 || currentFile != mainFile) return
    when (target) {
        is Var -> a.uses += Analysis.Use(span, name, target.file, target.span)
        is FnInfo -> a.uses += Analysis.Use(span, name, fileOf[target], (target.decl as? Node)?.span, nv.compiler.NameKind.FUNCTION)
        is ClassInfo -> a.uses += Analysis.Use(span, name, fileOf[target], target.decl?.span, nv.compiler.NameKind.TYPE)
        is EnumInfo -> a.uses += Analysis.Use(span, name, fileOf[target], target.decl?.span, nv.compiler.NameKind.TYPE)
    }
}

/** Fields, properties and methods of every type that was loaded, for completion. */
fun Elaborator.memberList(): List<nv.compiler.Member> {
    val out = ArrayList<nv.compiler.Member>()
    for (ci in classes.values.distinct()) {
        for (f in ci.fields) if (!f.hidden) out += nv.compiler.Member(ci.name, f.name, f.ty.zonk().show(), false)
        for ((name, p) in ci.properties) out += nv.compiler.Member(ci.name, name, p.ret.zonk().show(), false)
        for ((name, ms) in ci.methods) for (m in ms)
            out += nv.compiler.Member(ci.name, name, "(" + m.params.joinToString(", ") { it.name + ": " + it.ty.zonk().show() } + ") → " + m.ret.zonk().show(), true)
    }
    return out
}

/** ", did you mean 'x'?" when a name in scope is within two edits of [name]; otherwise empty. */
internal fun Elaborator.didYouMean(name: String, types: Boolean = false): String {
    val candidates = LinkedHashSet<String>()
    if (types) { candidates += classes.keys; candidates += enums.keys }
    else {
        var c: FnCtx? = cur
        while (c != null) { for (scope in c.scopes) candidates += scope.keys; c = c.parent }
        candidates += globals.keys; candidates += fns.keys; candidates += classes.keys
    }
    return nearest(name, candidates).ifEmpty { if (types) "" else nv.compiler.doc.Aka.top(name)?.let { ", did you mean '$it'?" } ?: "" }
}

/** The fields, properties and methods of a class and of the classes it extends. */
internal fun memberNames(ci: ClassInfo): Set<String> {
    val out = LinkedHashSet<String>()
    var c: ClassInfo? = ci
    while (c != null) { c.fields.forEach { if (!it.hidden) out += it.name }; out += c.properties.keys; out += c.methods.keys; c = c.parent }
    return out
}

/** As [nearest] over the members of [ci]; failing that, the member its doc comment says is called [name] elsewhere (`aka:`). */
internal fun memberHint(name: String, ci: ClassInfo): String =
    nearest(name, memberNames(ci)).ifEmpty { nv.compiler.doc.Aka.member(ci.name, name)?.let { "; did you mean '$it'?" } ?: "" }

/** As [memberHint] for what is called on the type itself: `Bytes.from` is `Bytes.of`. */
internal fun staticHint(name: String, ci: ClassInfo): String =
    nearest(name, ci.statics.keys).ifEmpty { nv.compiler.doc.Aka.member(ci.name, name)?.let { "; did you mean '${ci.name}.$it'?" } ?: "" }

/** "; did you mean 'x'?" for the candidate within two edits of [name], or nothing. */
internal fun nearest(name: String, candidates: Collection<String>): String {
    fun distance(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val row = IntArray(b.length + 1); row[0] = i
            for (j in 1..b.length) row[j] = minOf(prev[j] + 1, row[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = row
        }
        return prev[b.length]
    }
    val limit = if (name.length <= 3) 1 else 2
    val best = candidates.filter { it != name && !it.startsWith("$") && !it.startsWith("_") && it != "self" }
        .map { it to distance(name, it) }.filter { it.second <= limit }.minByOrNull { it.second } ?: return ""
    return "; did you mean '${best.first}'?"
}
