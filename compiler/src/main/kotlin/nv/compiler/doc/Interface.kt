package nv.compiler.doc

import nv.compiler.lexer.Lexer
import nv.compiler.nir.ClassInfo
import nv.compiler.nir.ClassKind
import nv.compiler.nir.Elaborator
import nv.compiler.nir.FnInfo
import nv.compiler.nir.Global
import nv.compiler.nir.TUnit
import nv.compiler.nir.Ty
import nv.compiler.nir.head
import nv.compiler.nir.repr
import nv.compiler.nir.show
import nv.compiler.nir.zonk
import nv.compiler.parser.*

/**
 * The interface file of a module: its public declarations without their bodies, which a program
 * that uses the compiled package is checked against (PLAN.txt M13). It is Nordvest, so every tool
 * reads it as it reads a source file, and `todo()` stands where a body was: the body is in the
 * package's code. This is the stub file of Python and the `external` declaration of Kotlin.
 *
 * The text of a declaration is the source's (`Outline`); what the source leaves to inference, the
 * type of a field or of a result, is written out from what the elaborator found. A type lists
 * every slot of its objects in order, since the program lays an object out as the package did:
 * a field that is not public is there as `_p<slot>`, with a type that says only how wide it is.
 * A type that is not public is there too, at `pub(pkg)` and without members, because a public
 * declaration may name it; a program cannot.
 */
object Interface {
    const val EXT = ".nvi"

    fun of(source: String, path: String, elab: Elaborator, title: String): String? {
        val lexer = Lexer(source)
        val tokens = try { lexer.tokenize() } catch (_: Exception) { return null }
        val file = when (val r = try { Parser(tokens, path).parse() } catch (_: Exception) { return null }) {
            is ParseResult.Success -> r.file
            is ParseResult.Recovered -> r.file
            is ParseResult.Failure -> return null
        }
        val outline = Outline.of(source, path) ?: return null
        return Writer(source.lines(), outline, elab, elab.fileTables[path] ?: emptyMap()).file(file, title)
    }

    private class Writer(val lines: List<String>, outline: FileOutline, val elab: Elaborator, val table: Map<String, Any>) {
        val out = StringBuilder()
        /** The outline's entries, without the `@if(…)` or `@else` that a declaration stands under: the interface is of one machine. */
        val entries = outline.entries.flatMap { it.flat() }.map { it.second }.map { e ->
            val sig = e.signature.replace(Regex("""^((@if\([^)]*\)|@else)\s+)+"""), "")
            if (sig == e.signature) e else OutlineEntry(e.kind, e.name, e.line, sig, e.pub, e.pure, e.doc, e.rawDoc, e.clauses, e.members, e.returns)
        }

        /** Whether [d], under an `@if`, is the declaration that this build took: the elaborator's has the same line. */
        fun taken(d: Decl): Boolean {
            val line = when (val x = table[nameOf(d) ?: return true]) {
                is FnInfo -> ((x.decl as? Elaborator.ExtFn)?.decl ?: x.decl as? Decl)?.span?.start?.line
                is ClassInfo -> x.decl?.span?.start?.line
                is Global -> elab.globalDecls.firstOrNull { it.first === x }?.second?.span?.start?.line
                else -> null
            } ?: return true
            return line == d.span.start.line
        }

        /** The outline's entry for [d]: the text of the declaration as it was written. */
        fun entry(d: Decl, name: String): OutlineEntry? =
            entries.filter { it.name == name && it.line >= d.span.start.line }.minByOrNull { it.line }

        fun file(f: SourceFile, title: String): String {
            out.appendLine("// The interface of $title: what a program may use, without the bodies.")
            out.appendLine("// Written by `nv pkg dist`. The code is in code/, and `todo()` stands where a body is.")
            // What is above the first line of the program: the file's doc comment. Only comment lines are
            // ever taken from there, whatever the count of lines says: nothing of a body may reach an interface.
            val firstDecl = flat(f.declarations).firstOrNull()?.let { d -> entry(d, nameOf(d) ?: "")?.line?.let { l -> docStart(l) } }
            val first = listOfNotNull(f.module?.span?.start?.line, f.imports.firstOrNull()?.span?.start?.line).minOrNull() ?: firstDecl ?: 1
            var inComment = false
            val head = lines.take(first - 1).filter { l ->
                val t = l.trim()
                val keep = t.isEmpty() || inComment || t.startsWith("//") || t.startsWith("/*")
                if (t.startsWith("/*")) inComment = true
                if ("*/" in t) inComment = false
                keep
            }.dropWhile { it.isBlank() }
            if (head.any { it.isNotBlank() }) { out.appendLine(); head.dropLastWhile { it.isBlank() }.forEach { out.appendLine(it) } }
            out.appendLine()
            f.module?.let { out.appendLine(lines[it.span.start.line - 1].trim()) }
            for (i in f.imports) out.appendLine(lines[i.span.start.line - 1].trim())
            for (d in flat(f.declarations)) top(d)
            return out.toString().trimEnd() + "\n"
        }

        fun flat(ds: List<Decl>): List<Decl> = ds.flatMap { if (it is ConditionalCompilationBlock) (flat(it.thenDecls) + flat(it.elseDecls)).filter(::taken) else listOf(it) }

        /** The line a declaration's doc comment and annotations begin on, given the line of its head. */
        fun docStart(head: Int): Int {
            var n = head
            while (n > 1 && lines[n - 2].isNotBlank() && lines[n - 2].trimStart().let { it.startsWith("@") || it.startsWith("/**") || it.startsWith("*") || it.startsWith("//") }) n--
            return n
        }

        fun nameOf(d: Decl): String? = when (d) {
            is FunctionDecl -> d.name; is FunctionSignatureDecl -> d.name; is ClassDecl -> d.name; is StructDecl -> d.name; is RecordDecl -> d.name
            is InterfaceDecl -> d.name; is SealedClassDecl -> d.name; is EnumDecl -> d.name; is TypeAliasDecl -> d.name; is LetDecl -> d.name
            is VarDecl -> d.name; is ExtendDecl -> d.target.name.text; is ComputedPropertyDecl -> d.name; is FieldDecl -> d.name
            is SubscriptDecl -> if (d.isSetter) "[]=" else "[]"
            else -> null
        }

        fun doc(e: OutlineEntry?, indent: String) { e?.rawDoc?.lines()?.forEach { out.appendLine((indent + (if (it.trimStart().startsWith("*")) " " else "") + it.trim()).trimEnd()) } }
        fun clauses(e: OutlineEntry?, indent: String) { e?.clauses?.forEach { c -> c.lines().forEach { out.appendLine("$indent    $it") } } }
        fun shown(t: Ty) = t.zonk().show()

        /** A function, a property or a subscript with `todo()` for its body; [ret] is the result's type where the source left it to inference. */
        fun callable(e: OutlineEntry, indent: String, ret: Ty?, written: Boolean, body: List<String> = listOf("todo()")) {
            out.appendLine()
            doc(e, indent)
            val arrow = if (!written && ret != null && ret.zonk().head() != TUnit) " → ${shown(ret)}" else ""
            out.appendLine(indent + e.signature + arrow)
            clauses(e, indent)
            body.forEach { out.appendLine("$indent    $it") }
        }

        fun extern(d: FunctionSignatureDecl): String {
            val a = d.annotations.firstOrNull { it.name == "extern" } ?: return ""
            val args = a.args.mapNotNull { arg -> (arg.value as? AnnotationStrValue)?.let { v -> (arg.name?.let { "$it: " } ?: "") + "\"${v.value}\"" } }
            return "@extern(${args.joinToString(", ")}) "
        }

        fun top(d: Decl) {
            val name = nameOf(d) ?: return
            val e = entry(d, name) ?: return
            when (d) {
                is FunctionDecl -> (table[name] as? FnInfo)?.takeIf { elab.exported(it) && !it.isTest }?.let { callable(e, "", it.ret, d.returnType != null || d.throwsType != null) }
                is FunctionSignatureDecl -> (table[name] as? FnInfo)?.takeIf { elab.exported(it) }?.let { f ->
                    // With clauses it is a function of the package that checks and calls; without, the C function itself.
                    if (f.unchecked != null) callable(e, "", null, true)
                    else { out.appendLine(); doc(e, ""); out.appendLine(extern(d) + e.signature) }
                }
                is ClassDecl -> type(d, e, d.visibility, d.members, d.delegations.isNotEmpty())
                is StructDecl -> type(d, e, d.visibility, d.members)
                is RecordDecl -> type(d, e, d.visibility, d.members)
                is InterfaceDecl -> type(d, e, d.visibility, d.members)
                is SealedClassDecl -> asWritten(e, d.visibility)
                is EnumDecl -> asWritten(e, d.visibility)
                is TypeAliasDecl -> { out.appendLine(); doc(e, ""); out.appendLine(e.signature) }
                is LetDecl, is VarDecl -> (table[name] as? Global)?.let { g ->
                    val vis = if (d is LetDecl) d.visibility else (d as VarDecl).visibility
                    if (vis != Visibility.PUBLIC) return
                    out.appendLine(); doc(e, "")
                    out.appendLine("pub ${if (d is LetDecl) "let" else "var"} $name: ${shown(g.ty)}")
                }
                is ExtendDecl -> {
                    val members = d.members.filterIsInstance<FunctionDecl>().filter { it.visibility == Visibility.PUBLIC }
                    if (members.isEmpty()) return
                    out.appendLine(); out.appendLine(e.signature)
                    for (m in members) entry(m, m.name)?.let { me ->
                        if (m.returnType == null && m.throwsType == null && me.returns == null && returnsValue(m))
                            throw IllegalStateException("${m.name} (line ${m.span.start.line}): a public function that a package adds to a type must state the type of its result, for the interface of the compiled package")
                        callable(me, "    ", null, true)
                    }
                }
                else -> {}
            }
        }

        fun returnsValue(m: FunctionDecl): Boolean = m.body.any { it is ReturnStmt && it.value != null }

        /**
         * `pub` in front of a head, or `pub(pkg)` for a type that only the package's own interface files may name.
         * Such a type keeps its name, its type parameters and what it extends, and with [bare] loses its constructor.
         */
        fun head(e: OutlineEntry, vis: Visibility, bare: Boolean = false): String {
            val m = Regex("""(?:^|\s)(?:pub(?:\(pkg\))?\s+)?((?:class|struct|record|interface|sealed|enum)\b.*)$""").find(e.signature) ?: return e.signature
            var rest = m.groupValues[1]
            if (vis == Visibility.PUBLIC) return e.signature.substring(0, m.range.first).let { if (it.isEmpty()) "" else "$it " } + "pub " + rest
            if (bare) {
                // The parameters are the first bracket after the name and its type parameters.
                var k = 0; var angle = 0
                while (k < rest.length && !(rest[k] == '(' && angle == 0) && !(rest[k] == ':' && angle == 0)) { if (rest[k] == '<') angle++; if (rest[k] == '>') angle--; k++ }
                if (k < rest.length && rest[k] == '(') {
                    var depth = 0; var j = k
                    while (j < rest.length) { if (rest[j] == '(') depth++; if (rest[j] == ')') { depth--; if (depth == 0) break }; j++ }
                    rest = rest.substring(0, k) + rest.substring((j + 1).coerceAtMost(rest.length))
                }
            }
            return "pub(pkg) $rest"
        }

        /** A sealed class or an enum: its cases are what it is, so they are there whoever may name it. */
        fun asWritten(e: OutlineEntry, vis: Visibility) {
            out.appendLine()
            if (vis == Visibility.PUBLIC) doc(e, "")
            out.appendLine(head(e, vis))
            e.members.filter { it.kind == "case" }.distinctBy { it.line }.forEach { out.appendLine("    " + it.signature) }
        }

        fun type(d: Decl, e: OutlineEntry, vis: Visibility, members: List<Decl>, delegates: Boolean = false) {
            val ci = table[e.name] as? ClassInfo ?: return
            val open = vis == Visibility.PUBLIC
            out.appendLine()
            if (open) doc(e, "")
            var h = head(e, vis, bare = true)
            if (delegates) h = h.replace(Regex("""\s+by\s+[^,]+"""), "")
            out.appendLine(h)
            val all = flat(members)
            if (open) all.filterIsInstance<RequiresDecl>().forEach { r -> entries.firstOrNull { it.kind == "requires" && it.line == r.span.start.line }?.let { out.appendLine("    " + it.signature) } }
            // Every slot after the inherited ones, the descriptors of the type parameters and the constructor's parameters, in order.
            val inherited = ci.parent?.fields?.size ?: ci.typeParams.size
            val declared = all.filterIsInstance<FieldDecl>().associateBy { it.name }
            for ((i, f) in ci.fields.withIndex()) {
                if (i < inherited || open && f.isCtorParam) continue
                val fd = declared[f.name]
                if (open && fd != null && fd.visibility == Visibility.PUBLIC && !f.hidden) {
                    doc(entry(fd, fd.name), "    ")
                    out.appendLine("    pub ${if (fd.isMutable) "var" else "let"} ${f.name}: ${shown(f.ty)}")
                } else out.appendLine("    let _p$i: ${when (f.ty.zonk().repr()) { "i64" -> "int"; "double" -> "float"; "i1" -> "bool"; else -> "any" }}")
            }
            if (!open) return
            for (m in all) when (m) {
                is FunctionDecl -> (ci.methods[m.name]?.firstOrNull { it.owner === ci } ?: ci.statics[m.name]?.firstOrNull())?.takeIf { elab.exported(it) && !it.isTest }?.let { f ->
                    entry(m, m.name)?.let { callable(it, "    ", f.ret, m.returnType != null || m.throwsType != null) }
                }
                is FunctionSignatureDecl -> entry(m, m.name)?.let { me ->
                    if (ci.kind != ClassKind.INTERFACE && m.visibility != Visibility.PUBLIC) return@let
                    out.appendLine(); doc(me, "    "); out.appendLine("    " + extern(m) + me.signature); clauses(me, "    ")
                }
                is ComputedPropertyDecl -> ci.properties[m.name]?.takeIf { elab.exported(it) }?.let { f ->
                    val me = entry(m, m.name) ?: return@let
                    when {
                        ci.kind == ClassKind.INTERFACE && m.getter.isEmpty() -> { out.appendLine(); doc(me, "    "); out.appendLine("    " + me.signature) }
                        m.setter != null -> callable(me, "    ", f.ret, true, listOf("get", "    todo()", "set(${m.setter.paramName})", "    todo()"))
                        else -> callable(me, "    ", f.ret, true)
                    }
                }
                is SubscriptDecl -> if (m.visibility == Visibility.PUBLIC) entry(m, if (m.isSetter) "[]=" else "[]")?.let { callable(it, "    ", null, true) }
                is FieldDecl -> if (m.visibility == Visibility.PUBLIC && m.annotations.any { it.name == "lazy" }) ci.properties[m.name]?.let { f ->
                    // The value is made on first use, by a function of the package: to a program it is a property.
                    out.appendLine(); doc(entry(m, m.name), "    ")
                    out.appendLine("    pub fn ${m.name} → ${shown(f.ret)}"); out.appendLine("        todo()")
                }
                else -> {}
            }
        }
    }
}
