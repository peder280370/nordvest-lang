package nv.compiler.doc

import nv.compiler.Compiler
import nv.compiler.lexer.Lexer
import nv.compiler.lexer.TokenKind
import nv.compiler.parser.*

/**
 * A doc comment in the fixed shape: a summary, any number of paragraphs, then fields.
 *
 *     /**
 *      * Read the whole file as UTF-8 text.
 *      *
 *      * nil:  the file does not exist
 *      *       or cannot be read.
 *      * see:  readLines, readBytes
 *      */
 *
 * The summary is the first paragraph, joined into one line. A field is a line that starts with one of
 * [FIELDS] and a colon; its value runs on over the lines indented past the field's name, up to a blank
 * line or the next field. Fields come last: a line of that shape before the last paragraph is prose.
 */
class DocComment(val summary: String, val body: String, val fields: Map<String, String>, val stray: List<String> = emptyList()) {
    // [stray]: the fields that are read as running text, because a line that follows one is not indented past it.


    /** The names in `see:` or `aka:`, which are lists separated by commas. */
    fun names(field: String): List<String> = fields[field]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

    companion object {
        /** The closed set of fields, in the order they are written. */
        val FIELDS = listOf("nil", "Err", "panics", "aka", "see")
        private val FIELD = Regex("^(${FIELDS.joinToString("|")}):(\\s+(.*))?$")

        /** The lines between the comment marks, without the leading ` * `. */
        fun lines(raw: String): List<String> {
            val inner = raw.trim().removePrefix("/**").removeSuffix("*/")
            val ls = inner.lines().map { l ->
                val t = l.trimStart()
                when { t.startsWith("* ") -> t.substring(2); t == "*" -> ""; t.startsWith("*") -> t.substring(1); else -> l }
            }.map { it.trimEnd() }
            // A comment on one line, or text that starts on the line of the opening mark.
            val min = ls.filter { it.isNotBlank() }.minOfOrNull { it.length - it.trimStart().length } ?: 0
            return ls.map { if (it.length >= min) it.substring(min) else it }.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
        }

        fun parse(raw: String): DocComment {
            val ls = lines(raw)
            // The fields are the trailing run of field lines, their continuations and blank lines.
            var from = ls.size
            var i = ls.size - 1
            while (i >= 0) {
                val l = ls[i]
                when {
                    FIELD.matches(l) -> from = i
                    l.isBlank() || l.startsWith(" ") -> {}
                    else -> break
                }
                i--
            }
            val fields = LinkedHashMap<String, String>()
            var name: String? = null
            for (l in ls.subList(from, ls.size)) {
                val m = FIELD.find(l)
                if (m != null) { name = m.groupValues[1]; fields[name] = m.groupValues[3].trim() }
                else if (l.isBlank()) name = null
                else if (name != null) fields[name] = (fields[name] + " " + l.trim()).trim()
            }
            val prose = ls.subList(0, from).dropLastWhile { it.isBlank() }
            val summary = prose.takeWhile { it.isNotBlank() }.joinToString(" ") { it.trim() }
            val body = prose.dropWhile { it.isNotBlank() }.dropWhile { it.isBlank() }.joinToString("\n")
            return DocComment(summary, body, fields, prose.mapNotNull { FIELD.find(it)?.groupValues?.get(1) })
        }
    }
}

/** One declaration without its body: what `nv outline` and `nv api` print. */
class OutlineEntry(
    /** `fn`, `property`, `model`, `subscript`, `field`, `invariant`, `class`, `struct`, `record`, `interface`, `sealed`, `enum`, `case`, `extend`, `type`, `let`, `var`, `law`. */
    val kind: String,
    val name: String,
    val line: Int,
    /** The declaration as written, on one line, without `@extern`. */
    val signature: String,
    val pub: Boolean,
    val pure: Boolean,
    val doc: DocComment?,
    /** The doc comment as written, with its marks. */
    val rawDoc: String?,
    /** `requires`, `ensures` and `example` clauses as written; a block example keeps its lines. */
    val clauses: List<String>,
    val members: List<OutlineEntry>,
    /** For a function: the type after the arrow as written, or null. */
    val returns: String? = null,
) {
    /** This entry and everything inside it, each with the names of what it is inside. */
    fun flat(prefix: String = ""): List<Pair<String, OutlineEntry>> {
        val q = if (prefix.isEmpty()) name else "$prefix.$name"
        return listOf(q to this) + members.flatMap { it.flat(q) }
    }

    fun onlyPub(): OutlineEntry = OutlineEntry(kind, name, line, signature, pub, pure, doc, rawDoc, clauses,
        members.filter { it.pub || it.kind in setOf("case", "invariant", "requires", "model") }.map { it.onlyPub() }, returns)
}

class FileOutline(val path: String, val module: String?, val doc: DocComment?, val entries: List<OutlineEntry>) {
    fun onlyPub() = FileOutline(path, module, doc, entries.filter { it.pub }.map { it.onlyPub() })
}

/**
 * What the `aka:` fields of the library say: the name a thing has in another language, and the declaration
 * that answers to it. Read from the library's source the first time a name is not found, and only then.
 */
object Aka {
    private val known: Pair<Map<String, Map<String, String>>, Map<String, String>> by lazy {
        val members = HashMap<String, MutableMap<String, String>>()
        val top = HashMap<String, String>()
        for (m in nv.compiler.nir.Elaborator.STD_MODULES) {
            val o = try { Outline.ofModule(m)?.onlyPub() } catch (_: Throwable) { null } ?: continue
            for (e in o.entries) {
                for (a in e.doc?.names("aka").orEmpty()) top.putIfAbsent(a.lowercase(), e.name)
                for (x in e.members) for (a in x.doc?.names("aka").orEmpty()) members.getOrPut(e.name) { HashMap() }.putIfAbsent(a.lowercase(), x.name)
            }
        }
        Pair(members, top)
    }

    /** The member of library class [cls] that is called [name] elsewhere. */
    fun member(cls: String, name: String): String? = known.first[cls]?.get(name.lowercase())?.takeIf { it != name }

    /** The library function or type that is called [name] elsewhere. */
    fun top(name: String): String? = known.second[name.lowercase()]?.takeIf { it != name }
}

object Outline {
    /** The declaration, in the outline [o], that starts on [line]. */
    fun at(o: FileOutline, line: Int): OutlineEntry? = o.entries.flatMap { it.flat() }.map { it.second }.firstOrNull { it.line == line }


    /** The outline of [source], or null when it cannot be read as a program at all. A file with errors gives what parsed. */
    fun of(source: String, path: String): FileOutline? {
        val lexer = Lexer(source)
        val tokens = try { lexer.tokenize() } catch (_: Exception) { return null }
        val file = when (val r = try { Parser(tokens, path).parse() } catch (_: Exception) { return null }) {
            is ParseResult.Success -> r.file
            is ParseResult.Recovered -> r.file
            is ParseResult.Failure -> return null
        }
        // A doc comment reaches the parser only as the first thing in a file; anywhere else the lexer keeps it with the comments.
        val docs = tokens.filter { it.kind == TokenKind.DOC_COMMENT }.associate { it.span.end.line to it.text } +
            lexer.comments.filter { it.text.startsWith("/**") && it.ownLine }.associate { it.line + it.text.count { c -> c == '\n' } to it.text }
        // The lines that end with a bracket still open are the lexer's to say: it knows that the
        // last `[` of `[0, n[` closes the interval, which the characters alone do not show.
        return Builder(source.lines(), docs, lexer.openLines).file(file, path)
    }

    /** The outline of a library module such as `fs`, from the source packed with the compiler. */
    fun ofModule(name: String): FileOutline? {
        val text = Compiler::class.java.getResourceAsStream("/std/${name.replace('.', '/')}.nv")?.bufferedReader()?.readText() ?: return null
        return of(text, "<std>/${name.replace('.', '/')}.nv")
    }

    private val ANNOTATION_LINE = Regex("""^\s*(@\w+(\([^)]*\))?\s*)+$""")
    private val EXTERN = Regex("""@extern\([^)]*\)\s*""")
    private val CLAUSE = Regex("""^(requires|ensures|example)\b""")

    private class Builder(val lines: List<String>, val docsByEndLine: Map<Int, String>, val openAfter: Set<Int>) {

        fun line(n: Int) = lines.getOrElse(n - 1) { "" }
        fun indent(s: String) = s.length - s.trimStart().length

        /** The first line of the declaration that starts at or after [from]: annotations on lines of their own are passed over. */
        fun headLine(from: Int): Int {
            var n = from
            while (n <= lines.size && (line(n).isBlank() || ANNOTATION_LINE.matches(line(n)))) n++
            return n
        }

        /** The declaration's own text: its first line, and the lines after it while a bracket is open. */
        fun header(head: Int): Pair<String, Int> {
            var n = head
            val sb = StringBuilder()
            while (n <= lines.size) {
                val l = code(line(n))
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(l.trim())
                if (n !in openAfter) break
                n++
            }
            return EXTERN.replace(sb.toString(), "").replace(Regex("\\(\\s+"), "(").replace(Regex(",?\\s+\\)"), ")").trim() to n
        }

        /** [l] without a `//` comment at its end. */
        fun code(l: String): String {
            var inStr = false
            var k = 0
            while (k < l.length - 1) {
                val c = l[k]
                if (c == '\\') { k += 2; continue }
                if (c == '"') inStr = !inStr
                if (!inStr && c == '/' && l[k + 1] == '/') return l.substring(0, k).trimEnd()
                k++
            }
            return l
        }

        /** The doc comment that ends just above line [head], with only annotation lines between. */
        fun docAbove(head: Int): String? {
            var n = head - 1
            while (n >= 1 && ANNOTATION_LINE.matches(line(n))) n--
            return docsByEndLine[n]
        }

        /** The clause lines under the header that ends on line [last]: they open the body, so they come first. */
        fun clauses(last: Int, count: Int): List<String> {
            if (count == 0) return emptyList()
            val base = indent(line(headLineOf(last)))
            val out = ArrayList<String>()
            var n = last + 1
            while (n <= lines.size && out.size < count) {
                val l = line(n)
                val t = l.trim()
                if (t.isEmpty() || t.startsWith("//")) { n++; continue }
                if (code(t) == "get" && out.isEmpty()) { n++; continue }      // a property with `get` and `set`: the getter's clauses open its block
                if (indent(l) <= base || !CLAUSE.containsMatchIn(t)) break
                val own = indent(l)
                val sb = StringBuilder(code(t))
                n++
                // A block: `example` alone, with its statements under it.
                while (n <= lines.size && (line(n).isBlank() || indent(line(n)) > own)) {
                    if (line(n).isNotBlank()) sb.append('\n').append("    ".repeat(((indent(line(n)) - own) / 4).coerceAtLeast(1))).append(code(line(n).trim()))
                    n++
                }
                out += sb.toString()
            }
            return out
        }

        /** The line a header that ends on [last] began on. Headers of more than one line are rare; their first line is found by indentation. */
        fun headLineOf(last: Int): Int = headOf[last] ?: last
        val headOf = HashMap<Int, Int>()

        fun entry(kind: String, name: String, d: Decl, pub: Boolean, pure: Boolean = false, clauseCount: Int = 0, members: List<OutlineEntry> = emptyList(), ret: TypeNode? = null): OutlineEntry {
            val head = headLine(d.span.start.line)
            val (own, last) = header(head)
            headOf[last] = head
            // Annotations on the lines above belong to the declaration; `@extern` says only where the body is.
            var above = head - 1
            val notes = ArrayList<String>()
            while (above >= 1 && ANNOTATION_LINE.matches(line(above))) { notes.add(0, EXTERN.replace(line(above).trim(), "").trim()); above-- }
            val sig = (notes.filter { it.isNotEmpty() } + own).joinToString(" ")
            val raw = docAbove(head) ?: docAbove(d.span.start.line)
            val returns = ret?.let { r -> lines.getOrNull(r.span.start.line - 1)?.let { l -> l.substring((r.span.start.col - 1).coerceIn(0, l.length), if (r.span.end.line == r.span.start.line) (r.span.end.col - 1).coerceIn(0, l.length) else l.length).trim() } }
            return OutlineEntry(kind, name, head, sig, pub, pure, raw?.let(DocComment::parse), raw, clauses(last, clauseCount), members, returns)
        }

        fun pub(v: Visibility) = v != Visibility.FILE_PRIVATE

        /** What `@derive(Value)` adds to a type: in no line of the source, so they are said here, at the line of the type. */
        fun derived(type: String, d: Decl, annotations: List<nv.compiler.parser.Annotation>, members: List<Decl>): List<OutlineEntry> {
            val at = headLine(d.span.start.line)
            fun made(name: String, signature: String, returns: String, doc: String) =
                OutlineEntry("fn", name, at, signature, true, false, DocComment.parse(doc), doc, emptyList(), emptyList(), returns)
            return DeriveValue.added(annotations, members, d is ClassDecl).map { name ->
                if (name == "field") made(name, "pub fn field(name: str) → any?", "any?",
                    "/**\n * What the field with a name holds. Written by `@derive(Value)`.\n *\n * nil: the type has no such field, or the field holds nil.\n */")
                else if (name == "setField") made(name, "pub fn setField(name: str, to: any) → bool", "bool",
                    "/** Sets the `var` field of the body with a name, and says whether it did: false for another name, and for a value that is not of the field's type. Written by `@derive(Value)`. */")
                else if (name == "toValue") made(name, "pub fn toValue() → Value", "Value",
                    "/** The object as a `Map` from the name of each field to what it holds. Written by `@derive(Value)`. */")
                else made(name, "pub static fn fromValue(v: Value) → Result<$type, str>", "Result<$type, str>",
                    "/**\n * The object that a `Map` of its fields describes. Written by `@derive(Value)`.\n *\n * Err: the value is no map, or a field is missing or holds another kind of value; the reason names the field.\n */")
            }
        }

        fun decl(d: Decl): List<OutlineEntry> = when (d) {
            is FunctionDecl -> listOf(entry("fn", d.name, d, pub(d.visibility), d.annotations.any { it.name == "pure" }, d.requires.size + d.ensures.size + d.examples.size, ret = d.returnType))
            is FunctionSignatureDecl -> listOf(entry("fn", d.name, d, pub(d.visibility), d.annotations.any { it.name == "pure" }, d.requires.size + d.ensures.size + d.examples.size, ret = d.returnType))
            is ComputedPropertyDecl -> listOf(entry(if (d.annotations.any { it.name == "model" }) "model" else "property", d.name, d, pub(d.visibility), d.annotations.any { it.name == "pure" }, d.requires.size + d.ensures.size + d.examples.size, ret = d.returnType))
            is SubscriptDecl -> listOf(entry("subscript", if (d.isSetter) "[]=" else "[]", d, pub(d.visibility), d.annotations.any { it.name == "pure" }, d.requires.size + d.ensures.size + d.examples.size, ret = d.returnType))
            is FieldDecl -> listOf(entry("field", d.name, d, pub(d.visibility)))
            is InvariantDecl -> listOf(entry("invariant", "invariant", d, true))
            is RequiresDecl -> listOf(entry("requires", "requires", d, true))
            is ClassDecl -> listOf(entry("class", d.name, d, pub(d.visibility), members = d.members.flatMap(::decl) + derived(d.name, d, d.annotations, d.members)))
            is StructDecl -> listOf(entry("struct", d.name, d, pub(d.visibility), members = d.members.flatMap(::decl) + derived(d.name, d, d.annotations, d.members)))
            is RecordDecl -> listOf(entry("record", d.name, d, pub(d.visibility), members = d.members.flatMap(::decl) + derived(d.name, d, d.annotations, d.members)))
            is InterfaceDecl -> listOf(entry("interface", d.name, d, pub(d.visibility), members = d.members.flatMap(::decl).map { m -> if (m.pub) m else OutlineEntry(m.kind, m.name, m.line, m.signature, true, m.pure, m.doc, m.rawDoc, m.clauses, m.members, m.returns) }))
            is SealedClassDecl -> listOf(entry("sealed", d.name, d, pub(d.visibility), members = d.variants.map { v -> OutlineEntry("case", v.name, v.span.start.line, code(line(v.span.start.line)).trim(), true, false, null, null, emptyList(), emptyList()) }))
            is EnumDecl -> listOf(entry("enum", d.name, d, pub(d.visibility), members = d.cases.map { c -> OutlineEntry("case", c.name, c.span.start.line, code(line(c.span.start.line)).trim(), true, false, null, null, emptyList(), emptyList()) }))
            is ExtendDecl -> listOf(entry("extend", d.target.name.text, d, true, members = d.members.flatMap(::decl)).let { e ->
                // Written in the body of a sealed class: the line it starts on is its first method's, and says nothing of it.
                if (d.inBody) OutlineEntry(e.kind, e.name, e.line, "extend ${d.target.name.text}", e.pub, e.pure, null, null, emptyList(), e.members, null) else e })
            is TypeAliasDecl -> listOf(entry("type", d.name, d, pub(d.visibility)))
            is LetDecl -> listOf(entry("let", d.name, d, pub(d.visibility)))
            is VarDecl -> listOf(entry("var", d.name, d, pub(d.visibility)))
            is LawDecl -> listOf(entry("law", "law (line ${d.span.start.line})", d, false))
            is AssocTypeDecl -> listOf(entry("type", d.name, d, true))
            is ConditionalCompilationBlock -> (d.thenDecls + d.elseDecls).flatMap(::decl)
            else -> emptyList()
        }

        fun file(f: SourceFile, path: String): FileOutline {
            val entries = f.declarations.flatMap(::decl)
            val first = (f.module?.span?.start?.line ?: f.imports.firstOrNull()?.span?.start?.line ?: 0)
            val raw = f.docComment ?: docsByEndLine[first - 1]
            return FileOutline(path, f.module?.name?.text, raw?.let(DocComment::parse), entries)
        }
    }

    // ── lint ──────────────────────────────────────────────────────────────

    /** Something a doc comment owes: [rule] is `missing-summary`, `missing-nil`, `missing-err`, `field-not-read`, `unresolved-see` or `restates-signature`. */
    class Finding(val file: String, val line: Int, val rule: String, val symbol: String, val message: String) {
        override fun toString() = "$file:$line: doc[$rule]: $message"
    }

    private val DOCUMENTED = setOf("fn", "property", "subscript", "class", "struct", "record", "interface", "sealed", "enum", "type", "let")

    /**
     * What the public declarations of [o] lack: a summary on each; `nil:` where a function can give nil and `Err:`
     * where it can fail, since the type says that it happens and not when; and a `see:` that names something.
     * [known] says whether a name in `see:` exists outside this file.
     */
    fun lint(o: FileOutline, known: (String) -> Boolean = { false }): List<Finding> {
        val out = ArrayList<Finding>()
        val pub = o.onlyPub()
        val here = pub.entries.flatMap { it.flat() }.flatMap { (q, e) -> listOf(q, e.name) }.toSet()
        fun visit(q: String, e: OutlineEntry, siblings: Set<String>) {
            if (e.kind in DOCUMENTED) {
                val what = "${e.kind} $q"
                val d = e.doc
                if (d == null || d.summary.isEmpty()) out += Finding(o.path, e.line, "missing-summary", q, "$what has no doc comment")
                else {
                    val fails = e.returns?.startsWith("Result<") == true || Regex("\\)\\s*throws\\s").containsMatchIn(e.signature)
                    for (name in d.stray)
                        out += Finding(o.path, e.line, "field-not-read", q, "$what: its `$name:` field is read as running text, because a line after it is not indented: indent the lines that continue a field")
                    if (e.returns?.endsWith("?") == true && "nil" !in d.fields && "nil" !in d.stray)
                        out += Finding(o.path, e.line, "missing-nil", q, "$what can give nil: say when, in a `nil:` field")
                    if (fails && "Err" !in d.fields && "Err" !in d.stray)
                        out += Finding(o.path, e.line, "missing-err", q, "$what can fail: say when, in an `Err:` field")
                    for (n in d.names("see")) if (n !in siblings && n !in here && !known(n))
                        out += Finding(o.path, e.line, "unresolved-see", q, "$what: `see: $n` names nothing in this file or the library")
                    if (e.rawDoc?.let { Regex("@(param|return|returns)\\b").containsMatchIn(it) } == true)
                        out += Finding(o.path, e.line, "restates-signature", q, "$what: `@param` and `@return` repeat the signature; say what it cannot")
                }
            }
            val names = e.members.map { it.name }.toSet()
            e.members.forEach { visit("$q.${it.name}", it, names) }
        }
        val top = pub.entries.map { it.name }.toSet()
        pub.entries.forEach { visit(it.name, it, top) }
        return out
    }

    // ── text ──────────────────────────────────────────────────────────────

    /** The file as declarations without bodies: a line number, the declaration, its clauses, and its summary as a comment above it. */
    fun text(o: FileOutline): String {
        val sb = StringBuilder(o.path).append('\n')
        o.doc?.summary?.takeIf { it.isNotEmpty() }?.let { sb.append("       // ").append(it).append('\n') }
        fun put(e: OutlineEntry, depth: Int) {
            val pad = "    ".repeat(depth)
            e.doc?.summary?.takeIf { it.isNotEmpty() }?.let { sb.append("       ").append(pad).append("// ").append(it).append('\n') }
            sb.append(e.line.toString().padStart(5)).append("  ").append(pad).append(e.signature).append('\n')
            for (c in e.clauses) for (l in c.lines()) sb.append("       ").append(pad).append("    ").append(l).append('\n')
            e.members.forEach { put(it, depth + 1) }
        }
        o.entries.forEach { put(it, 0) }
        return sb.toString()
    }

    /** One line for a listing: the declaration without `pub`, and its summary. */
    fun oneLine(e: OutlineEntry, indent: String = ""): String {
        val sig = indent + e.signature.removePrefix("pub(pkg) ").removePrefix("pub ")
        val summary = e.doc?.summary.orEmpty()
        return if (summary.isEmpty()) sig else sig.padEnd(44) + "  // " + summary
    }

    /** The public surface of a module: its doc comment, then a line for each declaration and each member. */
    fun listing(module: String, o: FileOutline): String {
        val sb = StringBuilder("std.$module")
        o.doc?.let { d ->
            if (d.summary.isNotEmpty()) sb.append(" — ").append(d.summary)
            if (d.body.isNotEmpty()) sb.append("\n\n").append(d.body)
        }
        sb.append("\n\n")
        fun put(e: OutlineEntry, depth: Int) {
            sb.append(oneLine(e, "    ".repeat(depth))).append('\n')
            e.members.forEach { put(it, depth + 1) }
        }
        o.onlyPub().entries.forEach { put(it, 0) }
        return sb.toString()
    }

    /** Everything about one declaration: where it is, its doc comment, itself, its clauses, and a line for each member. */
    fun full(module: String, qualified: String, e: OutlineEntry): String {
        val sb = StringBuilder("std.$module.$qualified    <std>/$module.nv:${e.line}\n")
        e.rawDoc?.let { raw -> sb.append("/**\n"); DocComment.lines(raw).forEach { sb.append((" * " + it).trimEnd()).append('\n') }; sb.append(" */\n") }
        sb.append(e.signature).append('\n')
        for (c in e.clauses) for (l in c.lines()) sb.append("    ").append(l).append('\n')
        fun put(m: OutlineEntry, depth: Int) {
            val pad = "    ".repeat(depth)
            sb.append(oneLine(m, pad)).append('\n')
            for (c in m.clauses) for (l in c.lines()) sb.append(pad).append("    ").append(l).append('\n')
            m.members.forEach { put(it, depth + 1) }
        }
        e.onlyPub().members.forEach { put(it, 1) }
        return sb.toString()
    }

    // ── JSON ──────────────────────────────────────────────────────────────

    fun str(s: String): String = nv.compiler.Json.string(s)

    fun json(e: OutlineEntry): String {
        val parts = ArrayList<String>()
        parts += "\"kind\":${str(e.kind)}"; parts += "\"name\":${str(e.name)}"; parts += "\"line\":${e.line}"
        parts += "\"signature\":${str(e.signature)}"; parts += "\"pub\":${e.pub}"
        if (e.kind == "fn") parts += "\"pure\":${e.pure}"
        e.doc?.let { d ->
            parts += "\"summary\":${str(d.summary)}"
            if (d.body.isNotEmpty()) parts += "\"doc\":${str(d.body)}"
            for ((k, v) in d.fields) parts += "${str(k)}:${str(v)}"
        }
        for (word in listOf("requires", "ensures", "example")) {
            val cs = e.clauses.filter { it.startsWith(word) }.map { it.removePrefix(word).trim() }
            if (cs.isNotEmpty()) parts += "${str(if (word == "example") "examples" else word)}:[${cs.joinToString(",", transform = ::str)}]"
        }
        if (e.members.isNotEmpty()) parts += "\"members\":[${e.members.joinToString(",") { json(it) }}]"
        return "{${parts.joinToString(",")}}"
    }

    fun json(o: FileOutline): String {
        val parts = ArrayList<String>()
        parts += "\"file\":${str(o.path)}"
        o.module?.let { parts += "\"module\":${str(it)}" }
        o.doc?.let { parts += "\"summary\":${str(it.summary)}" }
        parts += "\"declarations\":[${o.entries.joinToString(",") { "\n  " + json(it) }}\n]"
        return "{${parts.joinToString(",")}}"
    }
}
