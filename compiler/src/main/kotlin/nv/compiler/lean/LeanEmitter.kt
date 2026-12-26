package nv.compiler.lean

import nv.compiler.lexer.SourceSpan
import nv.compiler.nir.*
import nv.compiler.parser.*

/** One thing in the emitted Lean that Lean checks: a contract, a theorem or a law. */
class LeanItem(
    /** The Nordvest name: a function, or `law (line n)`. */
    val name: String,
    /** `contract`, `theorem` or `law`. */
    val kind: String,
    /** Where it is in the Nordvest file. */
    val file: String, val line: Int,
    /** Its lines in the Lean text, counted from 1, both inclusive. */
    val leanFrom: Int, val leanTo: Int,
    /** The clauses it states, as written. */
    val clauses: List<String>,
    /** The names in Lean of what was proved, for `#print axioms`. */
    val theorems: List<String>,
    /** Where what is to be proved is written: the `ensures` clauses, first to last, or the claim of a law. */
    val proves: SourceSpan? = null,
)

/** A pure function that was left out, or that was written out without its contract, and why. */
class LeanSkip(val name: String, val file: String, val line: Int, val reason: String)

/** A library function whose meaning was taken from its `ensures result == …` equation, unproved here. */
class LeanTrust(val name: String, val file: String, val equation: String)

class LeanModule(val text: String, val items: List<LeanItem>, val skipped: List<LeanSkip>, val trusted: List<LeanTrust>)

/** Something the translation does not cover. The function it is in is left out and the reason reported. */
internal class NotProvable(val reason: String, val span: SourceSpan? = null) : Exception(reason)

/**
 * Writes the pure functions of a file as Lean 4 definitions with their contracts
 * (`docs/decisions/ADR-005-proofs-in-lean.md`, `tests/proofs/README.md`). It reads the syntax tree, and asks the
 * elaborator for the type of each expression and for what a name refers to.
 *
 * What comes out:
 * - a `pure fn` with a contract is a `def … : Id T` (or `Except E T`) carrying `requires` and
 *   `ensures`, which Lean proves when it compiles the definition;
 * - a recursive function without loops, or one that a specification calls, is a plain `def` and a
 *   theorem `f.spec`;
 * - a sealed class is an inductive type, a struct or record a structure;
 * - a top-level law is a theorem;
 * - a library function is the right-hand side of its `ensures result == …` equation.
 */
internal class LeanEmitter(
    private val main: SourceFile,
    private val analysis: Analysis,
    private val elab: Elaborator,
    private val hints: String?,
) {
    /** What is written before the hints, so that a hint can speak of it: the types, the constants and the library's functions. */
    private val pre = ArrayList<String>()
    private val body = ArrayList<String>()
    private var into = body
    private val lineNo get() = body.size + 1
    private val items = ArrayList<LeanItem>()
    private val skipped = ArrayList<LeanSkip>()
    private val trusted = ArrayList<LeanTrust>()

    // ── What the file declares ────────────────────────────────────────────────────────────────

    private class FnSrc(val decl: FunctionDecl, val file: String, val owner: Decl?)

    private val fnsByName = LinkedHashMap<String, FnSrc>()
    private val methods = HashMap<Pair<String, String>, FnSrc>()
    private val variantOwner = HashMap<String, SealedClassDecl>()
    private val dataDecls = LinkedHashMap<String, Decl>()
    private val constants = HashMap<String, LetDecl>()
    private val enumCases = HashSet<String>()

    private val types = HashMap<SourceSpan, Ty>().also { m -> for ((s, t) in analysis.types) m[s] = t }

    /** What a function became: null while it is being written (a call to it is then a recursive one). */
    private enum class Form { PLAIN, ID, EXCEPT }
    private val formOf = HashMap<FunctionDecl, Form?>()
    private val failed = HashMap<FunctionDecl, String>()
    private val emittedTypes = HashSet<String>()
    private val emittedConsts = HashSet<String>()
    private val libraryDefs = HashMap<FnInfo, String?>()

    // ── Per function state ────────────────────────────────────────────────────────────────────

    private var file = main.sourcePath
    private var self: Decl? = null
    private var current: FunctionDecl? = null
    private var inDo = false
    private var inSpec = 0
    private var names = HashMap<String, String>()
    private var mutable = HashSet<String>()
    private var locals = HashSet<String>()
    private var calledPlain = LinkedHashSet<String>()
    private var callsSelf = false
    /** Names whose type is nullable: where the program has narrowed one to its value, Lean takes the value out. */
    private var optional = HashSet<String>()

    fun emit(): LeanModule {
        collect(main.declarations, main.sourcePath)
        for (d in main.declarations) when (d) {
            is SealedClassDecl, is StructDecl, is RecordDecl, is EnumDecl -> attempt((d as? SealedClassDecl)?.name ?: nameOf(d), d.span) { needType(nameOf(d)) }
            else -> {}
        }
        for (src in fnsByName.values + methods.values) if (src.file == main.sourcePath && isPure(src.decl)) try { need(src) } catch (_: NotProvable) {}
        for (d in main.declarations) if (d is LawDecl) law(d)
        for (d in main.declarations) if (d is ClassDecl) classBody(d)
        val head = ArrayList<String>()
        head += "import Nordvest"; head += "open Std.WP Nv"; head += ""
        head += pre
        if (hints != null) { head += "-- The hints file, as its author wrote it." // Its own `import` lines let it be opened as a Lean file by itself; here the imports are already made.
            head += hints.trimEnd().lines().map { if (it.startsWith("import ")) "-- $it" else it }; head += "" }
        val shift = head.size
        val placed = items.map { LeanItem(it.name, it.kind, it.file, it.line, it.leanFrom + shift, it.leanTo + shift, it.clauses, it.theorems, it.proves) }
        return LeanModule((head + body).joinToString("") { it + "\n" }, placed, skipped, trusted)
    }

    private fun nameOf(d: Decl): String = when (d) {
        is SealedClassDecl -> d.name; is StructDecl -> d.name; is RecordDecl -> d.name; is EnumDecl -> d.name; is ClassDecl -> d.name
        else -> "?"
    }

    private fun isPure(f: FunctionDecl) = f.annotations.any { it.name == "pure" }

    private fun collect(decls: List<Decl>, path: String) {
        for (d in decls) when (d) {
            is FunctionDecl -> fnsByName.putIfAbsent(d.name, FnSrc(d, path, null))
            is SealedClassDecl -> { dataDecls[d.name] = d; d.variants.forEach { variantOwner[it.name] = d } }
            is StructDecl -> { dataDecls[d.name] = d; d.members.filterIsInstance<FunctionDecl>().forEach { methods[d.name to it.name] = FnSrc(it, path, d) } }
            is RecordDecl -> { dataDecls[d.name] = d; d.members.filterIsInstance<FunctionDecl>().forEach { methods[d.name to it.name] = FnSrc(it, path, d) } }
            is EnumDecl -> { dataDecls[d.name] = d; d.cases.forEach { enumCases += it.name } }
            is LetDecl -> constants[d.name] = d
            else -> {}
        }
    }

    // ── Output ────────────────────────────────────────────────────────────────────────────────

    private fun line(s: String) { into += s }
    private inline fun early(block: () -> Unit) { val saved = into; into = pre; try { block() } finally { into = saved } }
    private fun lines(ls: List<String>) = ls.forEach(::line)

    private inline fun attempt(name: String, span: SourceSpan, block: () -> Unit) {
        try { block() } catch (e: NotProvable) { skipped += LeanSkip(name, file, (e.span ?: span).start.line, e.reason) }
    }

    private fun no(reason: String, span: SourceSpan? = null): Nothing = throw NotProvable(reason, span)

    private val reserved = setOf("at", "from", "end", "fun", "do", "then", "else", "if", "match", "with", "have", "show", "open", "in", "let", "def",
        "theorem", "example", "by", "where", "instance", "class", "structure", "inductive", "namespace", "section", "variable", "universe",
        "import", "Type", "Prop", "Sort", "forall", "exists", "return", "mut", "for", "while", "unless", "try", "catch", "finally", "macro",
        "syntax", "deriving", "extends", "private", "protected", "partial", "unsafe", "set_option", "attribute", "local", "using", "calc",
        "obtain", "suffices", "nomatch", "nofun", "prefix", "infix", "infixl", "infixr", "postfix", "notation", "elab", "termination_by", "decreasing_by", "invariant", "requires", "ensures", "decreasing", "assert")

    /** What the prelude defines: a name of the program that is one of these gets a mark, since both are in scope. */
    private val prelude = setOf("len", "range", "idiv", "imod", "firstIndexOf", "mapSet", "mapRemove")

    private fun id(n: String): String = if (n in reserved || n.any { !(it.isLetterOrDigit() || it == '_' || it == '\'') }) "«$n»" else if (n in prelude) "$n'" else n

    // ── Types ─────────────────────────────────────────────────────────────────────────────────

    private fun leanType(t: TypeNode): String = when (t) {
        is NamedTypeNode -> {
            val n = t.name.parts.last()
            val base = when (n) {
                "int" -> "Int"; "bool" -> "Bool"; "str" -> "String"; "char" -> "Char"; "unit" -> "Unit"
                "float" -> no("float has no model in Lean yet", t.span)
                else -> {
                    typeArgs[n]?.let { return it }
                    elab.currentFile = file; val info = elab.classes[n]
                    val m = info?.let { modelled(TClass(it)) }
                    if (m != null) return modelType(m, t.typeArgs.map { leanType(it) }) ?: no("this type has no model in Lean", t.span)
                    if (info != null && info.kind == ClassKind.CLASS) no("the class '$n' states no `model`, so there is nothing to reason about it with", t.span)
                    if (n in dataDecls) needType(n); id(n)
                }
            }
            if (t.typeArgs.isEmpty()) base else "($base ${t.typeArgs.joinToString(" ") { atomType(it) }})"
        }
        is NullableTypeNode -> "(Option ${atomType(t.inner)})"
        is ArrayTypeNode -> "(List ${atomType(t.element)})"
        is TupleTypeNode -> "(" + t.fields.joinToString(" × ") { leanType(it.type) } + ")"
        is FnTypeNode -> "(" + (t.paramTypes.map { leanType(it) } + leanType(t.returnType)).joinToString(" → ") + ")"
        // A map keeps the order in which its keys were added: a list of pairs.
        is MapTypeNode -> "(List (${leanType(t.key)} × ${leanType(t.value)}))"
        else -> no("this type has no model in Lean", t.span)
    }.let(::bare)

    /** A type as an argument of another: the outer parentheses stay. */
    private fun atomType(t: TypeNode): String { val s = leanType(t); return if (' ' in s) "($s)" else s }

    private fun bare(s: String): String {
        if (!s.startsWith("(") || !s.endsWith(")")) return s
        var depth = 0
        for ((i, c) in s.withIndex()) { if (c == '(') depth++; if (c == ')') { depth--; if (depth == 0 && i < s.length - 1) return s } }
        return s.substring(1, s.length - 1)
    }

    private fun leanType(t: Ty): String? = when (val h = t.zonk().head()) {
        TInt -> "Int"; TBool -> "Bool"; TStr -> "String"; TChar -> "Char"; TUnit -> "Unit"
        is TArray -> leanType(h.elem)?.let { "List ${paren(it)}" }
        is TMap -> leanType(h.key)?.let { k -> leanType(h.value)?.let { v -> "List (${paren(k)} × ${paren(v)})" } }
        is TNullable -> leanType(h.inner)?.let { "Option ${paren(it)}" }
        is TTuple -> h.items.map { leanType(it) }.let { if (it.any { x -> x == null }) null else it.joinToString(" × ") { x -> paren(x!!) } }
        is TClass -> when (h.info.kind) {
            ClassKind.VARIANT -> h.info.parent?.name?.let(::id)
            ClassKind.CLASS -> modelled(h)?.let { modelType(it, h.args.map { a -> leanType(a) }) }
            ClassKind.STRUCT, ClassKind.RECORD, ClassKind.SEALED -> id(h.info.name) + h.args.map { leanType(it) }.let { a -> if (a.isEmpty() || a.any { x -> x == null }) "" else a.joinToString("") { x -> " " + paren(x!!) } }
            else -> null
        }
        is TEnum -> id(h.info.name)
        is TParam -> typeArgs[h.name] ?: id(h.name)
        is TFn -> (h.params + h.ret).map { leanType(it) }.let { if (it.any { x -> x == null }) null else it.joinToString(" → ") { x -> paren(x!!) } }
        else -> null
    }

    private fun paren(s: String) = if (' ' in s) "($s)" else s

    private fun ty(e: Expr): Ty? = (if (file == main.sourcePath) types[e.span] else analysis.otherTypes[file to e.span])?.zonk()?.head()

    /** Writes the declaration of a struct, record, sealed class or enum, once, before its first use. */
    private fun needType(name: String) {
        if (!emittedTypes.add(name)) return
        val d = dataDecls[name] ?: return
        val buf = ArrayList<String>()
        fun derive(fields: List<ConstructorParam>, selfName: String): String {
            // An inductive type that holds a list of itself cannot derive these.
            val nested = fields.any { f -> mentions(f.type, selfName) && f.type !is NamedTypeNode }
            return if (nested) "" else "deriving DecidableEq"
        }
        when (d) {
            is SealedClassDecl -> {
                val tps = d.typeParams.joinToString("") { " (${id(it.name)} : Type)" }
                buf += "inductive ${id(d.name)}$tps where"
                for (v in d.variants) buf += "  | ${id(v.name)}" + v.params.joinToString("") { " (${id(it.name)} : ${leanType(it.type)})" }
                derive(d.variants.flatMap { it.params }, d.name).let { if (it.isNotEmpty()) buf += it }
                d.variants.firstOrNull { v -> v.params.none { mentions(it.type, d.name) } }?.let { v ->
                    if (d.typeParams.isEmpty() && v.params.all { defaultOf(it.type) != null })
                        buf += "instance : Inhabited ${id(d.name)} := ⟨.${id(v.name)}" + v.params.joinToString("") { " " + defaultOf(it.type)!! } + "⟩"
                }
            }
            is StructDecl, is RecordDecl -> {
                val params = if (d is StructDecl) d.constructorParams else (d as RecordDecl).constructorParams
                val tps = (if (d is StructDecl) d.typeParams else (d as RecordDecl).typeParams).joinToString("") { " (${id(it.name)} : Type)" }
                if (params.any { it.default != null }) no("'${name}' has a field with a default value", d.span)
                buf += "structure ${id(name)}$tps where"
                for (p in params) buf += "  ${id(p.name)} : ${leanType(p.type)}"
                buf += "deriving DecidableEq, Inhabited"
            }
            is EnumDecl -> {
                if (d.cases.any { it.associatedParams.isNotEmpty() }) no("an enum with associated values has no model in Lean yet", d.span)
                buf += "inductive ${id(name)} where"
                for (c in d.cases) buf += "  | ${id(c.name)}"
                buf += "deriving DecidableEq, Inhabited"
            }
            else -> return
        }
        early { lines(buf); line("") }
    }

    private fun mentions(t: TypeNode, name: String): Boolean = when (t) {
        is NamedTypeNode -> t.name.parts.last() == name || t.typeArgs.any { mentions(it, name) }
        is NullableTypeNode -> mentions(t.inner, name)
        is ArrayTypeNode -> mentions(t.element, name)
        is TupleTypeNode -> t.fields.any { mentions(it.type, name) }
        is FnTypeNode -> t.paramTypes.any { mentions(it, name) } || mentions(t.returnType, name)
        else -> false
    }

    private fun defaultOf(t: TypeNode): String? = when (t) {
        is NamedTypeNode -> when (t.name.parts.last()) { "int" -> "0"; "bool" -> "false"; "str" -> "\"\""; else -> "default" }
        is ArrayTypeNode -> "[]"
        is NullableTypeNode -> "none"
        else -> null
    }

    // ── Expressions ───────────────────────────────────────────────────────────────────────────

    /** Lean text, how tightly it binds, and whether it is a proposition where Nordvest has a `bool`. */
    private class Out(val text: String, val prec: Int, val prop: Boolean = false)

    private companion object {
        const val ATOM = 100; const val APP = 90; const val POW = 75; const val MUL = 70; const val ADD = 65
        const val CMP = 50; const val NOT = 40; const val AND = 35; const val OR = 30; const val IMP = 25; const val IFF = 20; const val LOW = 0
    }

    private fun at(o: Out, min: Int): String = if (o.prec < min) "(${o.text})" else o.text
    private fun atom(o: Out): String = at(o, ATOM)
    private fun app(fn: String, vararg args: Out) = Out(fn + args.joinToString("") { " " + atom(it) }, if (args.isEmpty()) ATOM else APP)

    /** A value: a `bool` is a `Bool`. */
    private fun value(e: Expr): Out { val o = ex(e); return if (o.prop) Out("decide (${o.text})", APP) else o }

    /** A condition: a `bool` may be a proposition, which is what Lean reasons about. */
    private fun prop(e: Expr): Out {
        val o = ex(e)
        if (o.prop) return o
        return when (o.text) {
            "true" -> Out("True", ATOM, prop = true)
            "false" -> Out("False", ATOM, prop = true)
            else -> if (ty(e) == TBool) Out("${at(o, CMP + 1)} = true", CMP, prop = true) else o
        }
    }

    private fun isIntLit(e: Expr): Boolean = e is IntLitExpr || (e is ParenExpr && isIntLit(e.inner))

    private fun stringLit(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\t", "\\t") + "\""

    private fun ex(e: Expr): Out = when (e) {
        is IntLitExpr -> Out(e.text.replace("_", ""), ATOM)
        is BoolLitExpr -> Out(if (e.value) "true" else "false", ATOM)
        is NilExpr -> Out("none", ATOM)
        is EmptyMapExpr -> Out("[]", ATOM)
        is CharLitExpr -> Out(e.text, ATOM)
        is RawStringExpr -> Out(stringLit(e.text.removePrefix("r").removeSurrounding("\"\"\"").removeSurrounding("\"")), ATOM)
        is InterpolatedStringExpr ->
            if (e.parts.all { it is StringTextPart }) Out(stringLit(e.parts.joinToString("") { (it as StringTextPart).text }), ATOM)
            else no("an interpolated string has no model in Lean yet", e.span)
        is ParenExpr -> ex(e.inner)
        is IdentExpr -> ident(e)
        is UnaryExpr -> when (e.op) {
            UnaryOp.NEGATE -> if (e.operand is IntLitExpr) Out("-" + e.operand.text.replace("_", ""), POW) else Out("-" + at(ex(e.operand), POW), POW)
            UnaryOp.NOT -> Out("¬ " + at(prop(e.operand), NOT), NOT, prop = true)
            UnaryOp.BIT_NOT -> no("bit operations have no model in Lean yet", e.span)
        }
        is BinaryExpr -> binary(e)
        is InlineIfExpr -> {
            var text = "if ${prop(e.condition).text} then ${value(e.thenExpr).text}"
            for (c in e.elseIfClauses) text += " else if ${prop(c.condition).text} then ${value(c.thenExpr).text}"
            Out(text + " else ${value(e.elseExpr).text}", LOW)
        }
        is ArrayLiteralExpr -> Out("[" + e.elements.joinToString(", ") { value(it).text } + "]", ATOM)
        is TupleLiteralExpr -> Out("(" + e.elements.joinToString(", ") { value(it).text } + ")", ATOM)
        is LambdaExpr -> lambda(e)
        is QuantifierExpr -> quantifier(e)
        is IndexExpr -> index(e)
        is MemberAccessExpr -> member(e)
        is CallExpr -> call(e)
        is MatchExpr -> Out(matchTerm(e, 1) { body -> when (body) {
            is ExprMatchArmBody -> value(body.expr).text
            is BlockMatchArmBody -> term(body.stmts, 2)
        } }, LOW)
        is ForceUnwrapExpr -> Out(atom(ex(e.operand)) + ".get!", APP)
        is ResultPropagateExpr -> {
            if (!inDo || inSpec > 0) no("'?' outside the statements of a function", e.span)
            Out("(← ${rawCall(e.operand)})", ATOM)
        }
        is RangeExpr -> no("an interval is only a value where something ranges over it", e.span)
        is FloatLitExpr -> no("float has no model in Lean yet", e.span)
        // A variable named `e` hides the constant, and reaches the tree as the constant.
        is ConstEExpr -> if ("e" in locals) Out("e", ATOM) else no("float has no model in Lean yet", e.span)
        else -> no("this expression (${e::class.simpleName}) has no model in Lean yet", e.span)
    }

    private fun ident(e: IdentExpr): Out {
        names[e.name]?.let {
            val whole = ' ' !in it || bare(it) != it
            return if (e.name in optional && ty(e).let { t -> t != null && t !is TNullable }) Out("${if (whole) it else "($it)"}.get!", APP) else Out(it, if (whole) ATOM else APP)
        }
        if (e.name in optional && ty(e).let { it != null && it !is TNullable }) return Out("${id(e.name)}.get!", APP)
        if (e.name in locals) {
            // An object that is its model may not get a second name: the two would change together, and in Lean they would not.
            if (e.name in mutable && modelled(ty(e)) != null && !returning) no("'${e.name}' is an object that this function changes, and here it is shared", e.span)
            return Out(id(e.name), ATOM)
        }
        fieldsOfSelf()?.let { if (e.name in it) return Out("self.${id(e.name)}", ATOM) }
        variantOwner[e.name]?.let { needType(it.name); return Out("${id(it.name)}.${id(e.name)}", ATOM) }
        constants[e.name]?.let { needConst(it); return Out(id(e.name), ATOM) }
        if (e.name == "self") return Out("self", ATOM)
        fnsByName[e.name]?.let { src ->
            need(src)
            if (formOf[src.decl] != Form.PLAIN) no("'${e.name}' is used as a value, and it is not a plain definition in Lean", e.span)
            return Out(id(e.name), ATOM)
        }
        return Out(id(e.name), ATOM)
    }

    private fun fieldsOfSelf(): Set<String>? = when (val d = self) {
        is StructDecl -> d.constructorParams.map { it.name }.toSet()
        is RecordDecl -> d.constructorParams.map { it.name }.toSet()
        is ClassDecl -> impl?.fields?.toSet()
        else -> null
    }

    private fun needConst(d: LetDecl) {
        if (!emittedConsts.add(d.name)) return
        val init = d.initializer ?: no("'${d.name}' has no value", d.span)
        val saved = saveState(); resetState(main.sourcePath, null)
        try {
            val t = d.typeAnnotation?.let { leanType(it) } ?: ty(init)?.let { leanType(it) } ?: no("the type of '${d.name}' is not known", d.span)
            val v = value(init).text
            early { line("def ${id(d.name)} : $t := $v"); line("") }
        } finally { restoreState(saved) }
    }

    private fun bin(op: String, p: Int, l: Out, r: Out, assoc: Char = 'l', prop: Boolean = false): Out {
        val (lp, rp) = when (assoc) { 'l' -> p to p + 1; 'r' -> p + 1 to p; else -> p + 1 to p + 1 }
        return Out("${at(l, lp)} $op ${at(r, rp)}", p, prop)
    }

    private fun binary(e: BinaryExpr): Out {
        val lt = ty(e.left)
        return when (e.op) {
            BinaryOp.PLUS -> when (lt) {
                is TArray, TStr -> bin("++", ADD, value(e.left), value(e.right))
                TInt -> bin("+", ADD, ex(e.left), ex(e.right))
                else -> no("'+' on ${lt?.show() ?: "this type"} has no model in Lean yet", e.span)
            }
            BinaryOp.MINUS -> intOp(e, lt) { bin("-", ADD, ex(e.left), ex(e.right)) }
            BinaryOp.STAR -> intOp(e, lt) { bin("*", MUL, ex(e.left), ex(e.right)) }
            BinaryOp.POWER -> intOp(e, lt) {
                if (isIntLit(e.right)) bin("^", POW, ex(e.left), ex(e.right), 'r')
                else Out("${at(ex(e.left), POW + 1)} ^ ${atom(ex(e.right))}.toNat", POW)
            }
            // `÷` rounds down. For a positive literal divisor that is Lean's `/`, which the arithmetic procedures know.
            BinaryOp.INT_DIV -> intOp(e, lt) {
                val lit = (e.right as? IntLitExpr)?.text?.replace("_", "")?.toLongOrNull()
                if (lit != null && lit > 0) bin("/", MUL, ex(e.left), ex(e.right)) else app("idiv", ex(e.left), ex(e.right))
            }
            // `%` truncates, so its sign is the sign of the left operand.
            BinaryOp.MOD -> intOp(e, lt) { app("imod", ex(e.left), ex(e.right)) }
            BinaryOp.SLASH -> no("'/' gives a float, which has no model in Lean yet", e.span)
            BinaryOp.EQ, BinaryOp.NEQ -> {
                val sym = if (e.op == BinaryOp.EQ) "=" else "≠"
                // In a specification `xs[i] == v` says that the index is inside the bounds too: an optional lookup.
                val l = lookup(e.left); val r = lookup(e.right)
                val lo = if (ty(e.left) == TBool) ex(e.left) else null
                val ro = if (ty(e.right) == TBool) ex(e.right) else null
                when {
                    lo != null && ro != null && (lo.prop || ro.prop) -> {
                        val iff = "${at(prop(e.left), IFF + 1)} ↔ ${at(prop(e.right), IFF + 1)}"
                        if (e.op == BinaryOp.EQ) Out(iff, IFF, prop = true) else Out("¬ ($iff)", NOT, prop = true)
                    }
                    inSpec > 0 && l != null && r == null -> Out("$l $sym some ${atom(value(e.right))}", CMP, prop = true)
                    inSpec > 0 && r != null && l == null -> Out("$r $sym some ${atom(value(e.left))}", CMP, prop = true)
                    else -> bin(sym, CMP, value(e.left), value(e.right), 'n', prop = true)
                }
            }
            BinaryOp.LT -> bin("<", CMP, ex(e.left), ex(e.right), 'n', prop = true)
            BinaryOp.LEQ -> bin("≤", CMP, ex(e.left), ex(e.right), 'n', prop = true)
            // Written the other way round, as Lean's own lemmas and its simplifier have them.
            BinaryOp.GT -> bin("<", CMP, ex(e.right), ex(e.left), 'n', prop = true)
            BinaryOp.GEQ -> bin("≤", CMP, ex(e.right), ex(e.left), 'n', prop = true)
            BinaryOp.AND -> bin("∧", AND, prop(e.left), prop(e.right), 'r', prop = true)
            BinaryOp.OR -> bin("∨", OR, prop(e.left), prop(e.right), 'r', prop = true)
            BinaryOp.IMPLIES -> bin("→", IMP, prop(e.left), prop(e.right), 'r', prop = true)
            BinaryOp.ELEM_OF, BinaryOp.NOT_ELEM_OF -> {
                val r = (e.right as? RangeExpr) ?: (e.right as? ArrayLiteralExpr)?.takeIf { it.elements.size == 2 && ty(e.left) == TInt }?.let { RangeExpr(it.span, RangeKind.CLOSED, it.elements[0], it.elements[1]) }
                val inside = if (r != null && ty(e.left) !is TArray) {
                    val x = ex(e.left)
                    val lo = if (r.kind == RangeKind.CLOSED || r.kind == RangeKind.HALF_OPEN_RIGHT) "≤" else "<"
                    val hi = if (r.kind == RangeKind.CLOSED || r.kind == RangeKind.HALF_OPEN_LEFT) "≤" else "<"
                    Out("${at(ex(r.start), CMP + 1)} $lo ${at(x, CMP + 1)} ∧ ${at(x, CMP + 1)} $hi ${at(ex(r.end), CMP + 1)}", AND, prop = true)
                } else null
                when {
                    inside != null -> if (e.op == BinaryOp.ELEM_OF) inside else Out("¬ (${inside.text})", NOT, prop = true)
                    else -> bin(if (e.op == BinaryOp.ELEM_OF) "∈" else "∉", CMP, value(e.left), value(e.right), 'n', prop = true)
                }
            }
            BinaryOp.NULL_COALESCE -> Out("${atom(ex(e.left))}.getD ${atom(value(e.right))}", APP)
            BinaryOp.PIPELINE, BinaryOp.NIL_PIPELINE -> no("'|>' has no model in Lean yet", e.span)
            else -> no("bit operations have no model in Lean yet", e.span)
        }
    }

    /** `xs[i]?` for an element of an array, and null for anything else. */
    private fun lookup(e: Expr): String? {
        val x = if (e is ParenExpr) e.inner else e
        if (x !is IndexExpr || ty(x.receiver) !is TArray || x.indices.size != 1) return null
        val i = x.indices[0].expr ?: return null
        if (i is RangeExpr) return null
        return "${atom(value(x.receiver))}[${ex(i).text}]?"
    }

    private inline fun intOp(e: BinaryExpr, lt: Ty?, make: () -> Out): Out =
        if (lt == TInt) make() else no("this operator on ${lt?.show() ?: "this type"} has no model in Lean yet", e.span)

    private fun lambda(e: LambdaExpr): Out {
        val added = e.params.map { it.name }.filter { locals.add(it) }
        val shadowed = e.params.mapNotNull { p -> names.remove(p.name)?.let { p.name to it } }
        val wasDo = inDo; inDo = false
        try {
            val body = when (val b = e.body) {
                is ExprLambdaBody -> value(b.expr).text
                is BlockLambdaBody -> term(b.stmts, 1)
            }
            return Out("fun ${e.params.joinToString(" ") { id(it.name) }} => $body", LOW)
        } finally { inDo = wasDo; locals.removeAll(added.toSet()); shadowed.forEach { names[it.first] = it.second } }
    }

    private fun <T> bound(binding: Binding?, block: () -> T): T {
        val ns = when (binding) { is IdentBinding -> listOf(binding.name); is TupleBinding -> binding.names; else -> emptyList() }
        val added = ns.filter { locals.add(it) }
        val shadowed = ns.mapNotNull { n -> names.remove(n)?.let { n to it } }
        try { return block() } finally { locals.removeAll(added.toSet()); shadowed.forEach { names[it.first] = it.second } }
    }

    private fun binder(b: Binding?): String = when (b) {
        is IdentBinding -> id(b.name)
        is TupleBinding -> "(" + b.names.joinToString(", ") { id(it) } + ")"
        else -> "_"
    }

    /** `[a, b]` where something ranges over it is the closed interval, though it is written as an array of two. */
    private fun interval(e: Expr?): RangeExpr? = when (e) {
        is RangeExpr -> e
        is ParenExpr -> interval(e.inner)
        is ArrayLiteralExpr -> if (e.elements.size == 2 && ty(e.elements[0]) == TInt && ty(e) !is TArray) RangeExpr(e.span, RangeKind.CLOSED, e.elements[0], e.elements[1]) else null
        else -> null
    }

    /** What something ranges over, as a list. */
    private fun listed(e0: Expr): Out = when (val e = interval(e0) ?: e0) {
        is ParExpr -> listed(e.iterable)
        is RangeExpr -> {
            val hi = if (e.kind == RangeKind.CLOSED || e.kind == RangeKind.HALF_OPEN_LEFT) Out(at(ex(e.end), ADD) + " + 1", ADD) else ex(e.end)
            val lo = if (e.kind == RangeKind.CLOSED || e.kind == RangeKind.HALF_OPEN_RIGHT) ex(e.start) else Out(at(ex(e.start), ADD) + " + 1", ADD)
            app("range", lo, hi)
        }
        else -> if (ty(e) is TArray) value(e) else no("only an array or an interval can be ranged over in Lean yet", e.span)
    }

    private fun quantifier(e: QuantifierExpr): Out {
        val it = e.iterable ?: (e.body as? BareIterableBody)?.iterable ?: no("this quantifier has no model in Lean yet", e.span)
        val bodyExpr = (e.body as? InlineQuantifierBody)?.expr
        if (e.body is BlockQuantifierBody) no("a quantifier with a block has no model in Lean yet", e.span)
        val b = binder(e.binding)
        return when (e.op) {
            QuantifierOp.FORALL, QuantifierOp.EXISTS -> {
                val body = bound(e.binding) { prop(bodyExpr ?: no("this quantifier has no model in Lean yet", e.span)) }
                val q = if (e.op == QuantifierOp.FORALL) "∀" else "∃"
                val r = interval(it)
                if (r != null && e.binding is IdentBinding && inSpec > 0) {
                    // Over an interval, in a specification: arithmetic, which is what the procedures decide.
                    val lo = if (r.kind == RangeKind.CLOSED || r.kind == RangeKind.HALF_OPEN_RIGHT) "≤" else "<"
                    val hi = if (r.kind == RangeKind.CLOSED || r.kind == RangeKind.HALF_OPEN_LEFT) "≤" else "<"
                    val a = "${at(ex(r.start), CMP + 1)} $lo $b"; val c = "$b $hi ${at(ex(r.end), CMP + 1)}"
                    if (e.op == QuantifierOp.FORALL) Out("∀ $b : Int, $a → $c → ${at(body, IMP)}", LOW, prop = true)
                    else Out("∃ $b : Int, $a ∧ $c ∧ ${at(body, AND)}", LOW, prop = true)
                } else Out("$q $b ∈ ${at(listed(it), CMP + 1)}, ${body.text}", LOW, prop = true)
            }
            QuantifierOp.SUM, QuantifierOp.PRODUCT -> {
                val xs = listed(it)
                val same = bodyExpr == null || (bodyExpr is IdentExpr && e.binding is IdentBinding && bodyExpr.name == e.binding.name)
                val mapped = if (same) xs else Out("${atom(xs)}.map (fun $b => ${bound(e.binding) { value(bodyExpr) }.text})", APP)
                if (e.op == QuantifierOp.SUM) Out("${atom(mapped)}.sum", APP) else Out("${atom(mapped)}.foldl (· * ·) 1", APP)
            }
        }
    }

    /** An `int` where Lean counts with a natural number. A literal is written as it is. */
    /**
     * An `int` as the natural number Lean indexes with. Digits and `+` alone are one already (as when a
     * literal has taken the place of a parameter: `i + 1` with 1 for i), and `.toNat` would not apply.
     */
    private fun toNat(o: Out): String = when {
        o.text.all { it.isDigit() } -> o.text
        o.text.all { it.isDigit() || it == ' ' || it == '+' } -> "(${o.text})"
        else -> atom(o) + ".toNat"
    }

    private fun index(e: IndexExpr): Out {
        val rt = ty(e.receiver)
        // `b[i]` on an object that is its model: what the contract of `fn [](…)` says it returns.
        modelledReceiver(e.receiver)?.let { (n, m) ->
            val call = CallExpr(e.span, MemberAccessExpr(e.span, e.receiver, "[]"), e.indices.map { CallArg(null, it.expr ?: no("this index has no model in Lean yet", e.span), it.span) }, null)
            val (after, result) = methodCall(m, id(n), "[]", call, rt)
            if (after != null) no("reading '$n[…]' changes '$n'", e.span)
            return result ?: no("'${m.decl.name}.[]' does not say what it returns (`ensures result == …`)", e.span)
        }
        if (rt !is TArray) no("indexing ${rt?.show() ?: "this type"} has no model in Lean yet", e.span)
        val xs = value(e.receiver)
        if (e.indices.size != 1) no("this index has no model in Lean yet", e.span)
        val i = e.indices[0].expr ?: no("this index has no model in Lean yet", e.span)
        if (i is RangeExpr) {
            // A slice, closed or half-open: drop what is before it and take what is in it.
            val from = if (i.kind == RangeKind.CLOSED || i.kind == RangeKind.HALF_OPEN_RIGHT) ex(i.start) else Out(at(ex(i.start), ADD) + " + 1", ADD)
            val to = if (i.kind == RangeKind.CLOSED || i.kind == RangeKind.HALF_OPEN_LEFT) Out(at(ex(i.end), ADD) + " + 1", ADD) else ex(i.end)
            val taken = Out("${atom(xs)}.take ${toNat(to)}", APP)
            return if (from.text == "0") taken else Out("${atom(taken)}.drop ${toNat(from)}", APP)
        }
        // No bounds obligation: out of bounds the program panics, and the theorems are about runs that return.
        return Out("${atom(xs)}[${ex(i).text}]!", ATOM)
    }

    private fun member(e: MemberAccessExpr): Out {
        val rt = ty(e.receiver)
        if (e.member == "model") modelledReceiver(e.receiver)?.let { return Out(id(it.first), ATOM) }
        // A computed property of an object that is its model: what the property's contract says it is.
        modelledReceiver(e.receiver)?.let { (n, m) ->
            if (m.methods[e.member]?.let { it.params.isEmpty() && asMethod.values.any { l -> l.any { f -> f === it } } } == true) {
                val (after, result) = methodCall(m, id(n), e.member, CallExpr(e.span, e, emptyList(), null), rt)
                if (after != null) no("the property '${e.member}' changes '$n'", e.span)
                return result ?: no("'${m.decl.name}.${e.member}' does not say what it is (`ensures result == …`)", e.span)
            }
        }
        if ((e.receiver as? IdentExpr)?.name == "self" && "self" !in locals) impl?.let { im ->
            if (e.member in im.fields) return names[e.member]?.let { Out(it, ATOM) } ?: Out(if (e.member in locals) id(e.member) else "self.${id(e.member)}", ATOM)
            if (e.member == "model") names["model"]?.let { return Out(it, ATOM) }
        }
        return when {
            rt is TTuple -> Out(atom(ex(e.receiver)) + when (e.member) { "first", "0" -> ".1"; "second", "1" -> ".2"; else -> no("this tuple member has no model in Lean yet", e.span) }, ATOM)
            rt is TClass && (rt.info.kind == ClassKind.STRUCT || rt.info.kind == ClassKind.RECORD) && rt.info.fieldIndex(e.member) >= 0 ->
                Out("${atom(ex(e.receiver))}.${id(e.member)}", ATOM)
            rt is TArray -> arrayMethod(e.receiver, e.member, emptyList(), e.span)
            rt is TStr && (e.member == "len" || e.member == "length") -> Out("(${atom(ex(e.receiver))}.length : Int)", ATOM)
            e.receiver is IdentExpr && dataDecls[e.receiver.name] is EnumDecl -> { needType(e.receiver.name); Out("${id(e.receiver.name)}.${id(e.member)}", ATOM) }
            else -> no("'.${e.member}' on ${rt?.show() ?: "this value"} has no model in Lean yet", e.span)
        }
    }

    private fun arrayMethod(recv: Expr, name: String, args: List<Expr>, span: SourceSpan): Out {
        val xs = atom(value(recv))
        fun a(i: Int) = args.getOrNull(i) ?: no("'$name' needs ${i + 1} argument${if (i > 0) "s" else ""}", span)
        return when (name) {
            "len", "size", "length", "count" -> if (args.isEmpty()) app("len", value(recv)) else no("'$name' with an argument has no model in Lean yet", span)
            "map" -> Out("$xs.map ${atom(ex(a(0)))}", APP)
            "filter", "where" -> Out("$xs.filter ${atom(ex(a(0)))}", APP)
            "fold" -> Out("$xs.foldl ${atom(ex(a(1)))} ${atom(value(a(0)))}", APP)
            "sum" -> Out("$xs.sum", APP)
            "reversed", "reverse" -> Out("$xs.reverse", APP)
            "contains", "includes", "has" -> Out("${at(value(a(0)), CMP + 1)} ∈ ${at(value(recv), CMP + 1)}", CMP, prop = true)
            "isEmpty" -> Out("${at(value(recv), CMP + 1)} = []", CMP, prop = true)
            "isNotEmpty" -> Out("${at(value(recv), CMP + 1)} ≠ []", CMP, prop = true)
            "take" -> Out("$xs.take ${toNat(ex(a(0)))}", APP)
            "drop", "skip" -> Out("$xs.drop ${toNat(ex(a(0)))}", APP)
            "concat" -> bin("++", ADD, value(recv), value(a(0)))
            "copy", "toArray" -> value(recv)
            "first" -> Out("$xs.head?", APP)
            "last" -> Out("$xs.getLast?", APP)
            "any" -> Out("$xs.any ${atom(ex(a(0)))}", APP)
            "all" -> Out("$xs.all ${atom(ex(a(0)))}", APP)
            "flatMap" -> Out("$xs.flatMap ${atom(ex(a(0)))}", APP)
            "zip" -> Out("$xs.zip ${atom(value(a(0)))}", APP)
            "unique" -> Out("$xs.eraseDups", APP)
            "indexOf" -> app("firstIndexOf", value(recv), value(a(0)))
            "sorted", "sort" -> no("'$name' has no model in Lean yet", span)
            else -> no("the array method '$name' has no model in Lean yet", span)
        }
    }

    /** A call as Lean wrote it, without deciding how a monadic result is taken out. Returns the text and the form. */
    private fun callText(e: CallExpr): Pair<Out, Form> {
        val args = e.args.map { it.expr } + listOfNotNull(e.trailingLambda)
        val callee = e.callee
        if (callee is MemberAccessExpr) {
            val rt = ty(callee.receiver)
            modelledReceiver(callee.receiver)?.let { (n, m) ->
                val (after, result) = methodCall(m, id(n), callee.member, e, rt)
                if (after != null) no("'${callee.member}' changes '$n' in the middle of an expression: give the call a line of its own", e.span)
                return (result ?: no("'${m.decl.name}.${callee.member}' does not say what it returns (`ensures result == …`)", e.span)) to Form.PLAIN
            }
            if (rt is TArray) return arrayMethod(callee.receiver, callee.member, args, e.span) to Form.PLAIN
            if (rt is TMap) return when (callee.member) {
                "keys" -> Out("${atom(value(callee.receiver))}.map Prod.fst", APP)
                "values" -> Out("${atom(value(callee.receiver))}.map Prod.snd", APP)
                "size", "len", "length" -> app("len", value(callee.receiver))
                "has", "contains", "containsKey", "hasKey" -> Out("${at(value(args.singleOrNull() ?: no("'${callee.member}' takes a key", e.span)), CMP + 1)} ∈ ${atom(value(callee.receiver))}.map Prod.fst", CMP, prop = true)
                "isEmpty" -> Out("${at(value(callee.receiver), CMP + 1)} = []", CMP, prop = true)
                else -> no("the map method '${callee.member}' has no model in Lean yet", e.span)
            } to Form.PLAIN
            if (rt is TClass && (rt.info.kind == ClassKind.STRUCT || rt.info.kind == ClassKind.RECORD)) {
                if (callee.member == "copy") {
                    if (e.args.any { it.name == null }) no("copy takes named arguments", e.span)
                    return Out("{ ${value(callee.receiver).text} with " + e.args.joinToString(", ") { "${id(it.name!!)} := ${value(it.expr).text}" } + " }", ATOM) to Form.PLAIN
                }
                val src = methods[rt.info.name to callee.member] ?: no("'${rt.info.name}.${callee.member}' has no model in Lean yet", e.span)
                val form = need(src)
                return app("${id(rt.info.name)}.${id(callee.member)}", *(listOf(value(callee.receiver)) + args.map { value(it) }).toTypedArray()) to form
            }
            if (rt == TInt) return when (callee.member) {
                "abs" -> Out("(${atom(ex(callee.receiver))}.natAbs : Int)", ATOM)
                "isEven" -> Out("${at(ex(callee.receiver), MUL)} % 2 = 0", CMP, prop = true)
                "isOdd" -> Out("${at(ex(callee.receiver), MUL)} % 2 = 1", CMP, prop = true)
                "toInt" -> ex(callee.receiver)
                else -> no("'int.${callee.member}' has no model in Lean yet", e.span)
            } to Form.PLAIN
            if (rt is TNullable) return when (callee.member) {
                "isSome" -> Out("${atom(ex(callee.receiver))}.isSome", APP)
                "isNone" -> Out("${atom(ex(callee.receiver))}.isNone", APP)
                else -> no("'.${callee.member}' on a nullable has no model in Lean yet", e.span)
            } to Form.PLAIN
            if (rt is TStr && (callee.member == "len" || callee.member == "length")) return Out("(${atom(ex(callee.receiver))}.length : Int)", ATOM) to Form.PLAIN
            no("'.${callee.member}(…)' on ${rt?.show() ?: "this value"} has no model in Lean yet", e.span)
        }
        val name = (callee as? IdentExpr)?.name ?: return app(atom(ex(callee)), *args.map { value(it) }.toTypedArray()) to Form.PLAIN
        if (name in locals) return app(id(name), *args.map { value(it) }.toTypedArray()) to Form.PLAIN
        when (name) {
            "len" -> { val a = args.single(); return (if (ty(a) == TStr) Out("(${atom(ex(a))}.length : Int)", ATOM) else app("len", value(a))) to Form.PLAIN }
            "old" -> {
                if (isOldModel(e) && oldModel != null) return Out(oldModel!!, if (' ' in oldModel!!) APP else ATOM) to Form.PLAIN
                impl?.let { im ->
                    // In a method, what a field was on entry is what `self` holds.
                    val savedNames = names
                    val hidden = im.fields.filter { locals.remove(it) }
                    names = HashMap(names).also { n -> im.fields.forEach { f -> n.remove(f) }; n["model"] = "self.model" }
                    try { return ex(args.single()) to Form.PLAIN } finally { names = savedNames; locals += hidden }
                }
                return ex(args.single()) to Form.PLAIN      // The arguments of a function are values: they are what they were.
            }
            "abs" -> return Out("(${atom(ex(args.single()))}.natAbs : Int)", ATOM) to Form.PLAIN
            "min", "max" -> if (args.size == 2) return app(name, ex(args[0]), ex(args[1])) to Form.PLAIN
            "Some" -> return app("some", value(args.single())) to Form.PLAIN
        }
        variantOwner[name]?.let { owner ->
            needType(owner.name)
            return app("${id(owner.name)}.${id(name)}", *ordered(e, owner.variants.first { it.name == name }.params.map { it.name }).map { value(it) }.toTypedArray()) to Form.PLAIN
        }
        (dataDecls[name] as? StructDecl)?.let { d -> needType(name); return app("${id(name)}.mk", *ordered(e, d.constructorParams.map { it.name }).map { value(it) }.toTypedArray()) to Form.PLAIN }
        (dataDecls[name] as? RecordDecl)?.let { d -> needType(name); return app("${id(name)}.mk", *ordered(e, d.constructorParams.map { it.name }).map { value(it) }.toTypedArray()) to Form.PLAIN }
        fnsByName[name]?.let { src ->
            if (src.decl === current) callsSelf = true
            val form = need(src)
            if (form == Form.PLAIN && src.decl !== current) calledPlain += id(name)
            return app(id(name), *ordered(e, src.decl.params.map { it.name }).map { value(it) }.toTypedArray()) to form
        }
        self?.let { owner ->
            methods[nameOf(owner) to name]?.let { src ->
                if (src.decl === current) callsSelf = true
                val form = need(src)
                return app("${id(nameOf(owner))}.${id(name)}", *(listOf(Out("self", ATOM)) + args.map { value(it) }).toTypedArray()) to form
            }
        }
        elab.currentFile = file; elab.fns[name]?.let { info -> return app(library(info, e.span), *args.map { value(it) }.toTypedArray()) to Form.PLAIN }
        no("'$name' has no model in Lean yet", e.span)
    }

    /** The arguments of a call in the order of the parameters. */
    private fun ordered(e: CallExpr, params: List<String>): List<Expr> {
        if (e.args.none { it.name != null }) return e.args.map { it.expr } + listOfNotNull(e.trailingLambda)
        val byName = e.args.filter { it.name != null }.associate { it.name!! to it.expr }
        val positional = e.args.filter { it.name == null }.map { it.expr }
        return params.mapIndexed { i, p -> positional.getOrNull(i) ?: byName[p] ?: no("the call leaves '$p' to its default, which has no model in Lean yet", e.span) }
    }

    private fun call(e: CallExpr): Out {
        val (o, form) = callText(e)
        return when (form) {
            Form.PLAIN -> o
            Form.ID -> if (inDo && inSpec == 0) Out("(← ${o.text})", ATOM) else Out("(${o.text}).run", APP)
            Form.EXCEPT -> if (inDo && inSpec == 0) Out("(← ${o.text})", ATOM) else no("a function that throws cannot be called in a specification", e.span)
        }
    }

    private fun rawCall(e: Expr): String = (e as? CallExpr)?.let { callText(it).first.text } ?: no("'?' on something that is not a call", e.span)

    // ── Library functions ─────────────────────────────────────────────────────────────────────

    /**
     * A function from another file. Its meaning is the right-hand side of its
     * `ensures result == …` clause, written as a definition; the body is not looked at.
     */
    private fun library(info: FnInfo, span: SourceSpan): String {
        libraryDefs[info]?.let { return it }
        // A declaration without a body (`@extern`, an interface) has its contract and nothing else.
        val decl = when (val d = info.decl) {
            is FunctionDecl -> d
            is FunctionSignatureDecl -> FunctionDecl(d.span, null, d.annotations, d.visibility, d.name, d.typeParams, d.params,
                d.returnType, d.throwsType, emptyList(), d.requires, d.ensures)
            else -> no("'${info.name}' has no model in Lean yet", span)
        }
        val path = elab.fileOf[info] ?: no("'${info.name}' has no model in Lean yet", span)
        val eq = decl.ensures.map { it.condition }.firstNotNullOfOrNull { c ->
            val b = (if (c is ParenExpr) c.inner else c) as? BinaryExpr
            if (b != null && b.op == BinaryOp.EQ && (b.left as? IdentExpr)?.name == "result") b.right else null
        }
        val saved = saveState(); resetState(path, null)
        try {
            decl.params.forEach { locals += it.name }
            val tps = decl.typeParams.joinToString("") { " {${id(it.name)} : Type} [Inhabited ${id(it.name)}] [DecidableEq ${id(it.name)}]" }
            val params = decl.params.joinToString("") { " (${id(it.name)} : ${leanType(it.type)})" }
            val ret = decl.returnType?.let { leanType(it) } ?: "Unit"
            // Without an equation, a body that is one expression says the same thing.
            val body = if (eq != null) value(eq).text else {
                if (decl.body.isEmpty() || anyStmt(decl.body) { it !is ReturnStmt && it !is IfStmt && it !is LetStmt }) no("it has no `ensures result == …` clause to reason with", span)
                term(decl.body, 1)
            }
            val name = id(info.name)
            restoreState(saved)
            libraryDefs[info] = name
            early {
                line("/-- `${info.name}` of ${path.removePrefix("<std>/").removeSuffix(".nv")}, as its ${if (eq != null) "contract" else "body"} defines it. -/")
                line("@[simp, grind =] def $name$tps$params : $ret := $body"); line("")
            }
            trusted += LeanTrust(info.name, path, if (eq != null) "result == " + sourceOf(eq, path) else "its body")
            return name
        } catch (e: NotProvable) {
            restoreState(saved)
            no("'${info.name}': ${e.reason}", span)
        }
    }

    private val sources = HashMap<String, List<String>>()
    internal var readSource: (String) -> String? = { null }

    /** The text of an expression as written, for comments and reports. */
    private fun sourceOf(e: Node, path: String = file): String {
        val text = sources.getOrPut(path) { readSource(path)?.split('\n') ?: emptyList() }
        val s = e.span
        if (text.isEmpty() || s.start.line <= 0 || s.start.line > text.size) return "…"
        if (s.end.line == s.start.line) return text[s.start.line - 1].substring((s.start.col - 1).coerceIn(0, text[s.start.line - 1].length), (s.end.col - 1).coerceIn(0, text[s.start.line - 1].length)).trim()
        return text[s.start.line - 1].substring((s.start.col - 1).coerceIn(0, text[s.start.line - 1].length)).trim() + " …"
    }

    // ── Classes with a model ──────────────────────────────────────────────────────────────────

    /**
     * A class that states a `model`. In Lean an object of it is its model, and a method is what its
     * `ensures model == …` and `ensures result == …` clauses say: the fields and bodies are not read.
     */
    private class Modelled(val decl: ClassDecl, val file: String, val model: ComputedPropertyDecl, all: List<FunctionDecl>) {
        val methods = all.associateBy { it.name }
    }

    /**
     * The members of a class that have a body and may have a contract, each as a method: a
     * computed property is one without parameters under its own name, its setter `set:name`, and
     * the subscripts `[]` and `[]=`. Proofs and clients treat them all as they treat a method.
     */
    private val asMethod = java.util.IdentityHashMap<Decl, List<FunctionDecl>>()

    /** The name a member goes by in Lean, in a definition and in a hint: `b[i]` is `get_index`, `b[i] = v` is `set_index`, a setter `set_name`. */
    private fun memberName(n: String): String = when { n == "[]" -> "get_index"; n == "[]=" -> "set_index"; n.startsWith("set:") -> "set_" + n.removePrefix("set:"); else -> n }
    private fun methodsOf(d: ClassDecl): List<FunctionDecl> = d.members.flatMap { m ->
        when (m) {
            is FunctionDecl -> listOf(m)
            is ComputedPropertyDecl -> if (m.annotations.any { it.name == "model" }) emptyList() else asMethod.getOrPut(m) {
                listOf(FunctionDecl(m.span, null, m.annotations, m.visibility, m.name, emptyList(), emptyList(), m.returnType, null, m.getter, m.requires, m.ensures, m.examples)) +
                    listOfNotNull(m.setter?.let { s -> FunctionDecl(s.span, null, m.annotations, m.visibility, "set:${m.name}", emptyList(),
                        listOf(Param(s.paramName, m.returnType, null, false, s.span)), null, null, s.body, s.requires, s.ensures, emptyList()) })
            }
            is SubscriptDecl -> asMethod.getOrPut(m) {
                listOf(FunctionDecl(m.span, null, m.annotations, m.visibility, if (m.isSetter) "[]=" else "[]", emptyList(), m.params + listOfNotNull(m.setterValueParam),
                    m.returnType, null, m.body, m.requires, m.ensures, m.examples))
            }
            else -> emptyList()
        }
    }

    private val modelledCache = HashMap<ClassInfo, Modelled?>()

    private fun modelled(t: Ty?): Modelled? {
        val info = (t as? TClass)?.info ?: return null
        if (info.kind != ClassKind.CLASS) return null
        return modelledCache.getOrPut(info) {
            val d = info.decl as? ClassDecl ?: return@getOrPut null
            val m = d.members.filterIsInstance<ComputedPropertyDecl>().firstOrNull { p -> p.annotations.any { it.name == "model" } } ?: return@getOrPut null
            Modelled(d, elab.fileOf[info] ?: return@getOrPut null, m, methodsOf(d))
        }
    }

    /** Type parameters of a modelled class and what stands for them, while one of its types is written. */
    private var typeArgs: Map<String, String> = emptyMap()

    private fun modelType(m: Modelled, args: List<String?>): String? {
        if (args.any { it == null }) return null
        val saved = typeArgs
        typeArgs = m.decl.typeParams.map { it.name }.zip(args.map { it!! }).toMap()
        try { return leanType(m.model.returnType) } finally { typeArgs = saved }
    }

    /** What `old(model)` is while a clause of a method is written. */
    private var oldModel: String? = null

    /** The right-hand side of the method's `ensures <what> == …` clause. */
    private fun equation(f: FunctionDecl, what: String): Expr? = f.ensures.map { it.condition }.firstNotNullOfOrNull { c ->
        val b = (if (c is ParenExpr) c.inner else c) as? BinaryExpr
        if (b != null && b.op == BinaryOp.EQ && (b.left as? IdentExpr)?.name == what) b.right else null
    }

    private fun isOldModel(e: Expr?): Boolean = e is CallExpr && (e.callee as? IdentExpr)?.name == "old" && (e.args.singleOrNull()?.expr as? IdentExpr)?.name == "model"

    /**
     * A call of a method on an object that is its model. Gives the model afterwards (null when the
     * method leaves it alone) and the value returned (null when the contract does not say), as Lean.
     */
    private fun methodCall(m: Modelled, obj: String, name: String, call: CallExpr, objTy: Ty?): Pair<String?, Out?> {
        val f = m.methods[name] ?: no("'${m.decl.name}.$name' has no model in Lean yet", call.span)
        val args = ordered(call, f.params.map { it.name }).map { atom(value(it)) }
        // A method that says nothing of the model leaves it alone when its body is plainly read-only.
        val modelEq = equation(f, "model") ?: if (leavesAlone(m, f)) null
            else no("'${m.decl.name}.$name' does not say what the model is afterwards (`ensures model == …`), and its body is not plainly read-only", call.span)
        val resultEq = equation(f, "result")
        val saved = saveState(); val savedOld = oldModel; val savedArgs = typeArgs
        val tyArgs = argsOf(m, objTy)
        try {
            resetState(m.file, null)
            typeArgs = tyArgs
            f.params.zip(args).forEach { (p, a) -> names[p.name] = a }
            names["model"] = obj; oldModel = obj
            val after = if (modelEq == null || isOldModel(modelEq)) null else value(modelEq)
            names["model"] = after?.let { atom(it) } ?: obj
            val result = resultEq?.let { value(it) }
            if (trusted.none { it.name == "${m.decl.name}.$name" })
                trusted += LeanTrust("${m.decl.name}.$name", m.file, (f.ensures.map { sourceOf(it.condition, m.file) } +
                    (if (modelEq == null) listOf("the model is left alone (found from its body, which only reads)") else emptyList())).joinToString("; "))
            return after?.text to result
        } finally { restoreState(saved); oldModel = savedOld; typeArgs = savedArgs }
    }

    private fun argsOf(m: Modelled, t: Ty?): Map<String, String> {
        val args = (t?.zonk()?.head() as? TClass)?.args?.map { leanType(it) } ?: return emptyMap()
        if (args.any { it == null }) return emptyMap()
        return m.decl.typeParams.map { it.name }.zip(args.map { paren(it!!) }).toMap()
    }

    /** The model of a new object: the model's expression over the fields as the class first sets them. */
    private fun newModel(m: Modelled, call: CallExpr): String {
        val ps = m.decl.constructorParams
        val byName = call.args.filter { it.name != null }.associate { it.name!! to it.expr }
        val positional = call.args.filter { it.name == null }.map { it.expr }
        val given = ps.mapIndexed { i, p -> (positional.getOrNull(i) ?: byName[p.name])?.let { atom(value(it)) } }
        val saved = saveState(); val savedArgs = typeArgs
        val tyArgs = argsOf(m, ty(call))
        try {
            resetState(m.file, null)
            typeArgs = tyArgs
            // A parameter the call leaves out is its default, which is written where the class is.
            ps.zip(given).forEach { (p, a) ->
                names[p.name] = a ?: "(${value(p.default ?: no("the call gives no '${p.name}'", call.span)).text} : ${leanType(p.type)})"
            }
            for (fd in m.decl.members.filterIsInstance<FieldDecl>()) {
                val init = fd.initializer ?: no("the field '${fd.name}' of '${m.decl.name}' has no first value", call.span)
                names[fd.name] = "(${value(init).text} : ${leanType(fd.typeAnnotation)})"
            }
            if (trusted.none { it.name == "${m.decl.name}()" }) trusted += LeanTrust("${m.decl.name}()", m.file, "its model over the fields as they are first set")
            return term(m.model.getter, 1)
        } finally { restoreState(saved); typeArgs = savedArgs }
    }

    /** The receiver of a method call, when it is a variable that holds an object with a model. */
    private fun modelledReceiver(e: Expr): Pair<String, Modelled>? {
        val n = (e as? IdentExpr)?.name ?: return null
        if (n !in locals) return null
        return modelled(ty(e))?.let { n to it }
    }

    /**
     * A statement whose value is a method call on a modelled object that changes it: the value is
     * taken first, then the object becomes its new model. Null when [e] is not such a call.
     */
    private fun changing(e: Expr?, depth: Int, bind: (String) -> List<String>): List<String>? {
        val call = e as? CallExpr ?: return null
        val callee = call.callee as? MemberAccessExpr ?: return null
        val (n, m) = modelledReceiver(callee.receiver) ?: return null
        val (after, result) = methodCall(m, id(n), callee.member, call, ty(callee.receiver))
        if (after == null) return null
        if (n !in mutable) no("it changes '$n', which it did not create: only what a function returns is modelled", call.span)
        val o = ArrayList<String>()
        o += bind(result?.text ?: no("'${m.decl.name}.${callee.member}' does not say what it returns (`ensures result == …`)", call.span))
        o += "${ind(depth)}${id(n)} := $after"
        return o
    }

    // ── The body of a class, against its model ────────────────────────────────────────────────

    /**
     * The method of a class that is being written from its body. In Lean the object is a structure
     * of its fields, `self`; a field the method changes is a variable that starts as `self` has it,
     * and the method returns the object as it is at the end, beside its value.
     */
    private class Impl(val fields: List<String>, val changed: Set<String>, val unit: Boolean, val keepsInv: Boolean, private val ident: (String) -> String) {
        val changes get() = changed.isNotEmpty()
        /** The object as the variables have it now. */
        fun now(): String = "⟨" + fields.joinToString(", ") { if (it in changed) ident(it) else "self.${ident(it)}" } + "⟩"
    }

    private var impl: Impl? = null

    /** What has to hold of [v], the value a function returns: its `ensures` clauses, and for a method the class invariant. */
    private fun postOf(v: String): String? {
        val im = impl
        val savedNames = names; val savedOld = oldModel
        names = HashMap(names)
        try {
            if (im == null) { names["result"] = v; return post?.let { ps -> spec { conj(ps) } } }
            val obj = if (!im.changes) "self" else if (im.unit) v else "$v.2"
            names["result"] = if (!im.changes) v else if (im.unit) "()" else "$v.1"
            names["model"] = "$obj.model"; oldModel = "self.model"
            if (im.changes) im.fields.forEach { names[it] = "$obj.${id(it)}" }
            val parts = spec { (post ?: emptyList()).map { at(prop(it.condition), AND + 1) } } + (if (im.keepsInv && im.changes) listOf("$obj.inv") else emptyList())
            return parts.joinToString(" ∧ ").ifEmpty { "True" }
        } finally { names = savedNames; oldModel = savedOld }
    }

    /** `xs.pop()` on an array that this function may change: the array, as Lean names it. */
    private fun taken(e: Expr?): String? {
        val callee = (e as? CallExpr)?.callee as? MemberAccessExpr ?: return null
        if (callee.member != "pop" && callee.member != "removeLast") return null
        val r = callee.receiver as? IdentExpr ?: return null
        if (ty(r) !is TArray || r.name !in locals) return null
        if (r.name !in mutable) no("it changes '${r.name}', which it did not create: only what a function returns is modelled", e.span)
        return id(r.name)
    }

    private fun eachExpr(stmts: List<Stmt>, f: (Expr) -> Unit) {
        fun walk(e: Expr?) {
            if (e == null) return
            f(e)
            when (e) {
                is CallExpr -> { walk(e.callee); e.args.forEach { walk(it.expr) }; walk(e.trailingLambda) }
                is BinaryExpr -> { walk(e.left); walk(e.right) }
                is UnaryExpr -> walk(e.operand)
                is ParenExpr -> walk(e.inner)
                is MemberAccessExpr -> walk(e.receiver)
                is IndexExpr -> { walk(e.receiver); e.indices.forEach { walk(it.expr) } }
                is InlineIfExpr -> { walk(e.condition); walk(e.thenExpr); e.elseIfClauses.forEach { walk(it.condition); walk(it.thenExpr) }; walk(e.elseExpr) }
                is ArrayLiteralExpr -> e.elements.forEach { walk(it) }
                is TupleLiteralExpr -> e.elements.forEach { walk(it) }
                is LambdaExpr -> when (val b = e.body) { is ExprLambdaBody -> walk(b.expr); is BlockLambdaBody -> eachExpr(b.stmts, f) }
                is MatchExpr -> { walk(e.subject); e.arms.forEach { a -> when (val b = a.body) { is ExprMatchArmBody -> walk(b.expr); is BlockMatchArmBody -> eachExpr(b.stmts, f) } } }
                is QuantifierExpr -> { walk(e.iterable); (e.body as? InlineQuantifierBody)?.let { walk(it.expr) } }
                is ResultPropagateExpr -> walk(e.operand)
                is ForceUnwrapExpr -> walk(e.operand)
                else -> {}
            }
        }
        anyStmt(stmts) { s ->
            when (s) {
                is LetStmt -> walk(s.initializer)
                is VarStmt -> walk(s.initializer)
                is ReturnStmt -> walk(s.value)
                is ExprStmt -> walk(s.expr)
                is AssignStmt -> { walk(s.target); walk(s.value) }
                is IfStmt -> { walk(s.condition); s.elseIfClauses.forEach { walk(it.condition) } }
                is WhileStmt -> walk(s.condition)
                is ForStmt -> walk(s.iterable)
                is MatchStmt -> walk(s.expr)
                is GuardLetStmt -> walk(s.value)
                is ThrowStmt -> walk(s.expr)
                else -> {}
            }
            false
        }
    }

    private val readsOnly = setOf("len", "size", "length", "count", "map", "filter", "where", "fold", "sum", "reversed", "contains", "includes", "has", "hasKey",
        "containsKey", "isEmpty", "isNotEmpty", "take", "drop", "skip", "concat", "copy", "toArray", "first", "last", "any", "all", "flatMap", "zip", "unique",
        "indexOf", "keys", "values", "entries", "get", "getOrDefault")

    /** The fields that the statements may change: assigned to, or the receiver of a call that is not known only to read. */
    private fun changedFields(stmts: List<Stmt>, fields: List<String>): Set<String> {
        val out = LinkedHashSet<String>()
        fun field(e: Expr?): String? = when (e) {
            is IdentExpr -> e.name.takeIf { it in fields }
            is MemberAccessExpr -> if ((e.receiver as? IdentExpr)?.name == "self") e.member.takeIf { it in fields } else field(e.receiver)
            is IndexExpr -> field(e.receiver)
            is ParenExpr -> field(e.inner)
            else -> null
        }
        anyStmt(stmts) { s -> if (s is AssignStmt) field(s.target)?.let { out += it }; false }
        eachExpr(stmts) { e ->
            val callee = (e as? CallExpr)?.callee as? MemberAccessExpr
            if (callee != null && callee.member !in readsOnly) field(callee.receiver)?.let { out += it }
        }
        return out
    }

    /**
     * True when the body of [f] is plainly read-only, so that the object it is called on is afterwards
     * what it was. It is a fact about the body, found here and not taken on trust: the method is pure,
     * assigns to nothing but a local of its own, calls on an array, map, string or number only what
     * reads it and on anything else nothing, calls no other method of the class, and hands no array
     * or object to a function. Whatever it cannot see through counts as a change.
     */
    private fun leavesAlone(m: Modelled, f: FunctionDecl): Boolean {
        if (!isPure(f)) return false
        val fields = m.decl.constructorParams.map { it.name } + m.decl.members.filterIsInstance<FieldDecl>().map { it.name }
        val builtin = setOf("len", "abs", "min", "max", "Some", "old")
        fun isValue(t: Ty?): Boolean = when (t) {
            TInt, TBool, TChar, TStr, TFloat, TUnit -> true
            is TEnum -> true
            is TNullable -> isValue(t.inner.zonk().head())
            else -> false
        }
        var alone = true
        fun assigns(stmts: List<Stmt>) { anyStmt(stmts) { s -> if (s is AssignStmt && (s.target as? IdentExpr)?.name.let { it == null || it in fields || it == "self" }) alone = false; false } }
        val savedFile = file
        file = m.file
        try {
            assigns(f.body)
            eachExpr(f.body) { e ->
                when (e) {
                    is LambdaExpr -> if (e.body is BlockLambdaBody) alone = false
                    is MatchExpr -> e.arms.forEach { a -> (a.body as? BlockMatchArmBody)?.let { assigns(it.stmts) } }
                    is CallExpr -> {
                        val callee = e.callee
                        val args = e.args.map { it.expr } + listOfNotNull(e.trailingLambda)
                        if (callee is MemberAccessExpr) {
                            val reads = when (val rt = ty(callee.receiver)) {
                                is TArray, is TMap -> callee.member in readsOnly
                                is TNullable -> callee.member == "isSome" || callee.member == "isNone"
                                else -> isValue(rt)
                            }
                            if (!reads) alone = false
                        } else if (callee is IdentExpr) {
                            if (callee.name in m.methods || callee.name in fields) alone = false
                            else if (callee.name !in builtin && args.any { !isValue(ty(it)) }) alone = false
                        } else alone = false
                    }
                    else -> {}
                }
            }
        } finally { file = savedFile }
        return alone
    }

    /**
     * A class of the file that states a `model`: its fields as a structure, the model and the
     * invariant as definitions over it, and each pure method that has something to prove as a
     * definition whose contract says what the method does to the model. Nothing else in the Lean
     * text refers to these: where the class is used, an object is its model.
     */
    private fun classBody(d: ClassDecl) {
        val methodsOf = methodsOf(d)
        val needs = d.members.filterIsInstance<RequiresDecl>()
        val invariants = d.members.filterIsInstance<InvariantDecl>()
        fun toProve(m: FunctionDecl) = m.ensures.isNotEmpty() || (invariants.isNotEmpty() && m.visibility == Visibility.PUBLIC)
        elab.currentFile = file; val info = elab.classes[d.name]
        val m = info?.let { modelled(TClass(it)) }
        if (m == null) {
            // Said out loud, so that a contract on a class is not mistaken for a proved one.
            for (f in methodsOf) if (isPure(f) && f.ensures.isNotEmpty()) skipped += LeanSkip("${d.name}.${f.name}", main.sourcePath, f.span.start.line,
                "the class '${d.name}' states no `model`, so there is nothing to prove its methods against: the contract is checked when the program runs")
            return
        }
        if (methodsOf.none { toProve(it) }) return
        val lname = "${id(d.name)}.Impl"
        val tps = d.typeParams.joinToString("") { " {${id(it.name)} : Type} [Inhabited ${id(it.name)}] [DecidableEq ${id(it.name)}]" }
        val selfTy = lname + d.typeParams.joinToString("") { " " + id(it.name) }
        val fieldDecls = d.members.filterIsInstance<FieldDecl>()
        val fields = d.constructorParams.map { it.name } + fieldDecls.map { it.name }
        val reading = Impl(fields, emptySet(), unit = false, keepsInv = false, ident = ::id)
        val hasInv: Boolean
        resetState(main.sourcePath, d)
        try {
            if (d.typeParams.any { it.bound != null }) no("a bounded type parameter has no model in Lean yet", d.span)
            for (t in d.superTypes) ((t as? NamedTypeNode)?.name?.parts?.last())?.let { n ->
                if (elab.classes[n]?.kind == ClassKind.CLASS) no("'${d.name}' extends '$n', and fields that are inherited have no model in Lean yet", d.span)
            }
            val buf = ArrayList<String>()
            buf += "/-- The fields of `${d.name}`, ${shortPath(main.sourcePath)}:${d.span.start.line}. Only the proofs of its methods see them: where a `${d.name}` is used, it is its model. -/"
            buf += "structure $lname${d.typeParams.joinToString("") { " (${id(it.name)} : Type)" }} where"
            for (p in d.constructorParams) buf += "  ${id(p.name)} : ${leanType(p.type)}"
            for (fd in fieldDecls) buf += "  ${id(fd.name)} : ${leanType(fd.typeAnnotation)}"
            buf += ""
            impl = reading
            buf += "/-- `model`: what a `${d.name}` is. -/"
            buf += "@[simp, grind =] def $lname.model$tps (self : $selfTy) : ${leanType(m.model.returnType)} :="
            buf += "  " + term(m.model.getter, 1)
            buf += ""
            if (invariants.isNotEmpty()) {
                names["model"] = "self.model"
                buf += "/-- ${invariants.joinToString("; ") { "`invariant ${sourceOf(it.condition)}`" }} -/"
                buf += "@[simp, grind =] def $lname.inv$tps (self : $selfTy) : Prop :="
                buf += "  " + spec { invariants.joinToString(" ∧ ") { at(prop(it.condition), AND + 1) } }
                buf += ""
                names.remove("model")
            }
            lines(buf)
            hasInv = invariants.isNotEmpty()
        } catch (e: NotProvable) {
            for (f in methodsOf) if (toProve(f)) skipped += LeanSkip("${d.name}.${f.name}", main.sourcePath, (e.span ?: d.span).start.line,
                "the fields, the model or the invariant of '${d.name}' could not be written: ${e.reason}")
            return
        }
        // A new object has to meet the invariant too.
        if (hasInv) {
            resetState(main.sourcePath, d)
            attempt("${d.name}()", d.span) {
                // A default is what a call leaves out; the definition takes the parameter either way.
                val params = d.constructorParams.joinToString("") { p -> locals += p.name; " (${id(p.name)} : ${leanType(p.type)})" }
                // What the constructor requires of its arguments is what a new object may rely on.
                val given = spec { needs.map { at(prop(it.condition), AND + 1) } }.let { if (it.isEmpty()) "" else " (h : ${it.joinToString(" ∧ ")})" }
                val first = d.constructorParams.map { id(it.name) } + fieldDecls.map { fd ->
                    "(${value(fd.initializer ?: no("the field '${fd.name}' has no first value", fd.span)).text} : ${leanType(fd.typeAnnotation)})"
                }
                val made = "($lname.new${d.constructorParams.joinToString("") { " " + id(it.name) }} : $selfTy)"
                val buf = ArrayList<String>()
                buf += "/-- A new `${d.name}`: its fields as they are first set. -/"
                buf += "@[simp, grind =] def $lname.new$tps$params : $selfTy := ⟨${first.joinToString(", ")}⟩"
                buf += ""
                lines(buf)
                val start = lineNo
                line("/-- A new `${d.name}` meets ${invariants.joinToString("; ") { "`invariant ${sourceOf(it.condition)}`" }}. -/")
                line("theorem $lname.new.spec$tps$params$given : $made.inv := by")
                line("  first")
                line("    | (nv_hint ${d.name}.new; done)")
                line("    | (simp; done)")
                line("    | (simp_all; done)")
                line("    | grind")
                items += LeanItem("${d.name}()", "theorem", main.sourcePath, d.span.start.line, start, lineNo - 1,
                    needs.map { "requires " + sourceOf(it.condition) } + invariants.map { "invariant " + sourceOf(it.condition) }, listOf("$lname.new.spec"),
                    SourceSpan(invariants.first().span.start, invariants.last().span.end))
                line("")
            }
        }
        for (f in methodsOf) {
            if (!toProve(f)) continue
            if (!isPure(f)) {
                skipped += LeanSkip("${d.name}.${f.name}", main.sourcePath, f.span.start.line,
                    "it is not declared pure, so its body is not proved: the contract is taken on trust where the class is used, and checked when the program runs")
                continue
            }
            resetState(main.sourcePath, d)
            current = f
            attempt("${d.name}.${f.name}", f.span) { method(d, f, lname, tps, selfTy, fields, hasInv) }
        }
        resetState(main.sourcePath, null)
    }

    private fun method(d: ClassDecl, f: FunctionDecl, cls: String, classTps: String, selfTy: String, fields: List<String>, hasInv: Boolean) {
        if (f.typeParams.any { it.bound != null }) no("a bounded type parameter has no model in Lean yet", f.span)
        if (f.throwsType != null) no("a method that throws is not proved against the model yet", f.span)
        if (anyStmt(f.body) { s -> mentionsCall(s, f.name) }) no("a method that calls itself is not proved against the model yet", f.span)
        anyStmt(f.body) { s -> if (s is WhileStmt && s.decreases == null) no("the while loop on line ${s.span.start.line} has no `decreases`, which a proof of the contract needs", s.span); false }
        val im = Impl(fields, changedFields(f.body, fields), unit = f.returnType == null, keepsInv = hasInv && f.visibility == Visibility.PUBLIC, ident = ::id)
        impl = im
        val lname = "$cls.${id(memberName(f.name))}"
        val tps = classTps + f.typeParams.joinToString("") { " {${id(it.name)} : Type} [Inhabited ${id(it.name)}] [DecidableEq ${id(it.name)}]" }
        val params = f.params.joinToString("") { p ->
            if (p.default != null || p.isVariadic) no("a default or variadic parameter has no model in Lean yet", p.span)
            " (${id(p.name)} : ${leanType(p.type)})"
        }
        f.params.forEach { locals += it.name; if (it.type is NullableTypeNode) optional += it.name }
        if (f.returnType is NullableTypeNode) optional += "result"
        val ret = f.returnType?.let { leanType(it) } ?: "Unit"
        val out = if (!im.changes) ret else if (im.unit) selfTy else "${paren(ret)} × ${paren(selfTy)}"
        post = f.ensures; retType = out; proving = true
        val buf = ArrayList<String>()
        buf += "/-- `${d.name}.${f.name}`, ${shortPath(main.sourcePath)}:${f.span.start.line}, from its body: what it does to the fields has to be what its contract says of the model. -/"
        buf += "def $lname$tps (self : $selfTy)$params : Id ${paren(out)}"
        val pre = spec { f.requires.map { at(prop(it.condition), AND + 1) } } + (if (im.keepsInv) listOf("self.inv") else emptyList())
        if (pre.isNotEmpty()) buf += "  requires " + pre.joinToString(" ∧ ")
        buf += "  ensures (result : $out) => " + postOf("result")
        buf += ":= do"
        inDo = true
        for (fl in fields) if (fl in im.changed) { buf += "  let mut ${id(fl)} := self.${id(fl)}"; locals += fl; mutable += fl }
        names["model"] = if (im.changes) "($cls.model ${im.now()})" else "self.model"
        oldModel = "self.model"
        try {
            buf += block(f.body, 1, tail = true)
        } finally { oldModel = null }
        if (!ends(f.body)) buf += "  return ${if (im.changes) im.now() else "()"}"
        buf += "where finally"; buf += "  | spec => nv_hint ${d.name}.${memberName(f.name)}"
        val start = lineNo
        lines(buf)
        val clauses = clauses(f) + (if (im.keepsInv) d.members.filterIsInstance<InvariantDecl>().map { "invariant " + sourceOf(it.condition) } else emptyList())
        items += LeanItem("${d.name}.${f.name}", "contract", main.sourcePath, f.span.start.line, start, lineNo - 1, clauses, listOf("$lname.spec"),
            proves(f) ?: d.members.filterIsInstance<InvariantDecl>().firstOrNull()?.span)
        line("")
    }

    // ── State ─────────────────────────────────────────────────────────────────────────────────

    private class State(val file: String, val self: Decl?, val current: FunctionDecl?, val inDo: Boolean, val inSpec: Int, val names: HashMap<String, String>,
        val mutable: HashSet<String>, val locals: HashSet<String>, val calledPlain: LinkedHashSet<String>, val callsSelf: Boolean, val optional: HashSet<String>,
        val impl: Impl?, val post: List<Contract>?, val retType: String, val proving: Boolean, val viaRet: Boolean, val loopDepth: Int, val returning: Boolean)

    private fun saveState() = State(file, self, current, inDo, inSpec, names, mutable, locals, calledPlain, callsSelf, optional,
        impl, post, retType, proving, viaRet, loopDepth, returning)
    private fun restoreState(s: State) {
        file = s.file; self = s.self; current = s.current; inDo = s.inDo; inSpec = s.inSpec; names = s.names; mutable = s.mutable
        locals = s.locals; calledPlain = s.calledPlain; callsSelf = s.callsSelf; optional = s.optional
        impl = s.impl; post = s.post; retType = s.retType; proving = s.proving; viaRet = s.viaRet; loopDepth = s.loopDepth; returning = s.returning
    }
    private fun resetState(path: String, owner: Decl?) {
        file = path; self = owner; current = null; inDo = false; inSpec = 0; names = HashMap(); mutable = HashSet(); locals = HashSet()
        calledPlain = LinkedHashSet(); callsSelf = false; optional = HashSet()
        impl = null; post = null; retType = "Unit"; proving = false; viaRet = false; loopDepth = 0; returning = false
    }

    private fun <T> spec(block: () -> T): T { inSpec++; try { return block() } finally { inSpec-- } }

    // ── Functions ─────────────────────────────────────────────────────────────────────────────

    private fun anyStmt(stmts: List<Stmt>, p: (Stmt) -> Boolean): Boolean = stmts.any { s ->
        p(s) || when (s) {
            is IfStmt -> anyStmt(s.thenBody, p) || s.elseIfClauses.any { anyStmt(it.body, p) } || (s.elseBody?.let { anyStmt(it, p) } ?: false)
            is WhileStmt -> anyStmt(s.body, p)
            is ForStmt -> anyStmt(s.body, p)
            is MatchStmt -> s.expr.arms.any { a -> (a.body as? BlockMatchArmBody)?.let { anyStmt(it.stmts, p) } ?: false }
            is GuardLetStmt -> anyStmt(s.elseBody, p)
            else -> false
        }
    }

    /** True when [name] is called somewhere inside a specification of the file: such a function has to be a plain definition. */
    private val calledInSpecs: Set<String> by lazy {
        val found = HashSet<String>()
        fun walk(e: Expr?) {
            when (e) {
                null -> {}
                is CallExpr -> { (e.callee as? IdentExpr)?.let { found += it.name }; walk(e.callee); e.args.forEach { walk(it.expr) } }
                is BinaryExpr -> { walk(e.left); walk(e.right) }
                is UnaryExpr -> walk(e.operand)
                is ParenExpr -> walk(e.inner)
                is MemberAccessExpr -> walk(e.receiver)
                is IndexExpr -> { walk(e.receiver); e.indices.forEach { walk(it.expr) } }
                is QuantifierExpr -> { walk(e.iterable); (e.body as? InlineQuantifierBody)?.let { walk(it.expr) } }
                is InlineIfExpr -> { walk(e.condition); walk(e.thenExpr); walk(e.elseExpr) }
                is ArrayLiteralExpr -> e.elements.forEach { walk(it) }
                is LambdaExpr -> (e.body as? ExprLambdaBody)?.let { walk(it.expr) }
                else -> {}
            }
        }
        fun stmts(ss: List<Stmt>) { anyStmt(ss) { s -> when (s) { is WhileStmt -> { s.invariants.forEach { walk(it.condition) }; walk(s.decreases?.condition) }; is ForStmt -> s.invariants.forEach { walk(it.condition) }; is AssertStmt -> walk(s.condition); else -> {} }; false } }
        for (src in fnsByName.values + methods.values) {
            (src.decl.requires + src.decl.ensures).forEach { walk(it.condition) }
            stmts(src.decl.body)
        }
        for (d in main.declarations) if (d is LawDecl) walk(d.claim)
        found
    }

    /** Writes [src] if it has not been written, and says what form it took. */
    private fun need(src: FnSrc): Form {
        val f = src.decl
        if (f in formOf) return formOf[f] ?: Form.PLAIN.also { if (f !== current) no("'${f.name}' and '${current?.name}' call each other, which has no model in Lean yet", f.span) }
        failed[f]?.let { no("it calls '${f.name}', which was left out: $it", null) }
        if (!isPure(f)) no("'${f.name}' is not declared pure", f.span)
        val saved = saveState()
        formOf[f] = null
        try {
            resetState(src.file, src.owner)
            current = f
            val form = function(src)
            formOf[f] = form
            return form
        } catch (e: NotProvable) {
            formOf.remove(f); failed[f] = e.reason
            skipped += LeanSkip(qualified(src), src.file, (e.span ?: f.span).start.line, e.reason)
            restoreState(saved)
            no("it calls '${f.name}', which was left out: ${e.reason}", null)
        } finally { if (formOf[f] != null) restoreState(saved) }
    }

    private fun qualified(src: FnSrc) = (src.owner?.let { nameOf(it) + "." } ?: "") + src.decl.name

    private fun function(src: FnSrc): Form {
        val f = src.decl
        if (f.typeParams.any { it.bound != null }) no("a bounded type parameter has no model in Lean yet", f.span)
        val loops = anyStmt(f.body) { it is WhileStmt || it is ForStmt }
        val assigns = anyStmt(f.body) { it is AssignStmt || (it is VarStmt) || it is AssertStmt || it is ThrowStmt || it is BreakStmt || it is ContinueStmt ||
            (it is LetStmt && it.initializer?.let { i -> modelled(ty(i)) != null } == true) }
        val effects = anyStmt(f.body) { it is ExprStmt }
        val recursive = anyStmt(f.body) { s -> mentionsCall(s, f.name) }
        val hasContract = f.requires.isNotEmpty() || f.ensures.isNotEmpty()
        val wantsPlain = !loops && !assigns && !effects && f.throwsType == null && (recursive || !hasContract || f.name in calledInSpecs)
        val lname = (src.owner?.let { id(nameOf(it)) + "." } ?: "") + id(f.name)
        val tps = f.typeParams.joinToString("") { " {${id(it.name)} : Type} [Inhabited ${id(it.name)}] [DecidableEq ${id(it.name)}]" }
        src.owner?.let { needType(nameOf(it)) }
        val selfParam = src.owner?.let { " (self : ${id(nameOf(it))})" } ?: ""
        val params = selfParam + f.params.joinToString("") { p ->
            if (p.default != null || p.isVariadic) no("a default or variadic parameter has no model in Lean yet", p.span)
            " (${id(p.name)} : ${leanType(p.type)})"
        }
        val argNames = (if (src.owner != null) listOf("self") else emptyList()) + f.params.map { id(it.name) }
        f.params.forEach { locals += it.name; if (it.type is NullableTypeNode) optional += it.name }
        if (f.returnType is NullableTypeNode) optional += "result"
        val ret = f.returnType?.let { leanType(it) } ?: "Unit"
        val retAtom = if (' ' in ret) "($ret)" else ret
        val doc = "/-- `${qualified(src)}`, ${shortPath(src.file)}:${f.span.start.line} -/"
        val buf = ArrayList<String>()
        buf += doc

        if (wantsPlain) {
            inDo = false
            val body = term(f.body, 1)
            // Without a contract its body is all there is to know about it, so the automation may look inside.
            buf += "${if (recursive) "" else "@[simp, grind =] "}def $lname$tps$params : $ret :="
            buf += body.lines().let { ls -> if (ls.first().startsWith(" ")) ls else listOf("  " + ls.first()) + ls.drop(1) }
            lines(buf); line("")
            formOf[f] = Form.PLAIN
            if (f.ensures.isNotEmpty()) {
                val call = if (argNames.isEmpty()) lname else "$lname ${argNames.joinToString(" ")}"
                names["result"] = call
                calledPlain = LinkedHashSet()
                val hyps = spec { f.requires.mapIndexed { i, c -> " (h${i + 1} : ${prop(c.condition).text})" } }.joinToString("")
                val post = spec { conj(f.ensures) }
                names.remove("result")
                val others = calledPlain.filter { it != lname }
                val withDefs = (listOf(lname) + others).joinToString(", ")
                val t0 = lineNo
                line("/-- ${f.ensures.joinToString("; ") { "`ensures ${sourceOf(it.condition)}`" }} -/")
                line("theorem $lname.spec$tps$params$hyps : $post := by")
                line("  first")
                line("    | (nv_hint ${f.name}; done)")
                if (recursive) line("    | (fun_induction $lname ${argNames.joinToString(" ")} <;> grind [${others.joinToString(", ")}])")
                line("    | (simp [$withDefs]; done)")
                line("    | (unfold $lname; grind [${others.joinToString(", ")}])")
                items += LeanItem(qualified(src), "theorem", src.file, f.span.start.line, t0, lineNo - 1, clauses(f), listOf("$lname.spec"), proves(f))
                line("")
            }
            return Form.PLAIN
        }

        // The monadic form: the statements as a `do` block, the clauses on the definition.
        val form = if (f.throwsType != null) Form.EXCEPT else Form.ID
        formOf[f] = null
        val monad = if (f.throwsType != null) "Except ${atomType(f.throwsType)}" else "Id"
        var contract = hasContract
        var whyNot: String? = null
        if (contract) {
            anyStmt(f.body) { s -> if (s is WhileStmt && s.decreases == null && whyNot == null) whyNot = "the while loop on line ${s.span.start.line} has no `decreases`, which a proof of the contract needs"; false }
            if (recursive) whyNot = whyNot ?: "it is recursive and has loops or assignments, which Lean's contracts do not cover yet"
            if (whyNot != null) contract = false
        }
        buf += "def $lname$tps$params : $monad $retAtom"
        if (contract) {
            spec {
                if (f.requires.isNotEmpty()) buf += "  requires " + conj(f.requires)
                if (f.ensures.isNotEmpty()) buf += "  ensures (result : $ret) => " + conj(f.ensures)
                if (f.throwsType != null) buf += "  throws (_e : ${leanType(f.throwsType)}) => True"
            }
        }
        buf += ":= do"
        inDo = true
        post = if (contract && f.ensures.isNotEmpty()) f.ensures else null
        retType = ret
        proving = contract
        val body = block(f.body, 1, tail = true)
        buf += body.ifEmpty { listOf("  pure ()") }
        if (contract) { buf += "where finally"; buf += "  | spec => nv_hint ${f.name}" }
        val start = lineNo
        lines(buf)
        if (contract) items += LeanItem(qualified(src), "contract", src.file, f.span.start.line, start, lineNo - 1, clauses(f), listOf("$lname.spec"), proves(f))
        else if (whyNot != null) skipped += LeanSkip(qualified(src), src.file, f.span.start.line, "written without its contract: $whyNot")
        line("")
        return form
    }

    private fun shortPath(p: String) = p.substringAfterLast('/')

    private fun proves(f: FunctionDecl): SourceSpan? =
        if (f.ensures.isEmpty()) null else SourceSpan(f.ensures.first().span.start, f.ensures.last().span.end)

    private fun clauses(f: FunctionDecl): List<String> =
        f.requires.map { "requires " + sourceOf(it.condition) } + f.ensures.map { "ensures " + sourceOf(it.condition) }

    private fun mentionsCall(s: Stmt, name: String): Boolean {
        var found = false
        fun walk(e: Expr?) {
            when (e) {
                null -> {}
                is CallExpr -> { if ((e.callee as? IdentExpr)?.name == name) found = true; walk(e.callee); e.args.forEach { walk(it.expr) }; e.trailingLambda?.let { walk(it) } }
                is BinaryExpr -> { walk(e.left); walk(e.right) }
                is UnaryExpr -> walk(e.operand)
                is ParenExpr -> walk(e.inner)
                is MemberAccessExpr -> walk(e.receiver)
                is IndexExpr -> { walk(e.receiver); e.indices.forEach { walk(it.expr) } }
                is InlineIfExpr -> { walk(e.condition); walk(e.thenExpr); e.elseIfClauses.forEach { walk(it.condition); walk(it.thenExpr) }; walk(e.elseExpr) }
                is ArrayLiteralExpr -> e.elements.forEach { walk(it) }
                is TupleLiteralExpr -> e.elements.forEach { walk(it) }
                is LambdaExpr -> (e.body as? ExprLambdaBody)?.let { walk(it.expr) }
                is MatchExpr -> { walk(e.subject); e.arms.forEach { a -> when (val b = a.body) { is ExprMatchArmBody -> walk(b.expr); is BlockMatchArmBody -> if (anyStmt(b.stmts) { mentionsCall(it, name) }) found = true } } }
                is QuantifierExpr -> { walk(e.iterable); (e.body as? InlineQuantifierBody)?.let { walk(it.expr) } }
                is ResultPropagateExpr -> walk(e.operand)
                is ForceUnwrapExpr -> walk(e.operand)
                else -> {}
            }
        }
        when (s) {
            is LetStmt -> walk(s.initializer)
            is VarStmt -> walk(s.initializer)
            is ReturnStmt -> walk(s.value)
            is ExprStmt -> walk(s.expr)
            is AssignStmt -> { walk(s.target); walk(s.value) }
            is IfStmt -> { walk(s.condition); s.elseIfClauses.forEach { walk(it.condition) } }
            is WhileStmt -> walk(s.condition)
            is ForStmt -> walk(s.iterable)
            is MatchStmt -> walk(s.expr)
            is GuardLetStmt -> walk(s.value)
            else -> {}
        }
        return found
    }

    // ── A body as a term ──────────────────────────────────────────────────────────────────────

    private fun ind(n: Int) = "  ".repeat(n)

    private fun ends(stmts: List<Stmt>): Boolean = when (val s = stmts.lastOrNull()) {
        is ReturnStmt -> true
        is IfStmt -> s.elseBody != null && ends(s.thenBody) && s.elseIfClauses.all { ends(it.body) } && ends(s.elseBody)
        is MatchStmt -> s.expr.arms.all { a -> when (val b = a.body) { is ExprMatchArmBody -> true; is BlockMatchArmBody -> ends(b.stmts) } }
        else -> false
    }

    /** Statements without loops or assignment, as one Lean term. The first line is not indented. */
    private fun term(stmts: List<Stmt>, depth: Int): String {
        val s = stmts.firstOrNull() ?: return "()"
        val rest = stmts.drop(1)
        return when (s) {
            is ReturnStmt -> s.value?.let { value(it).text } ?: "()"
            is ExprStmt -> if (rest.isEmpty()) value(s.expr).text else no("a statement with no effect on the result", s.span)
            is LetStmt -> {
                val init = s.initializer ?: no("a binding without a value", s.span)
                val t = s.typeAnnotation?.let { leanType(it) } ?: ty(init)?.let { leanType(it) }
                val v = value(init).text
                bound(s.binding) {
                    (s.binding as? IdentBinding)?.let { locals += it.name }; (s.binding as? TupleBinding)?.names?.forEach { locals += it }
                    "let ${binder(s.binding)}${if (t != null && s.binding is IdentBinding) " : $t" else ""} := $v\n${ind(depth)}${term(rest, depth)}"
                }
            }
            is IfStmt -> {
                if (s.letBinding != null) no("'if let' in a function without statements has no model in Lean yet", s.span)
                val arms = listOf(s.condition to s.thenBody) + s.elseIfClauses.map { c -> if (c.letBinding != null) no("'if let' has no model in Lean here", c.span); c.condition to c.body }
                val sb = StringBuilder()
                for ((i, arm) in arms.withIndex()) {
                    if (!ends(arm.second)) no("a branch that does not return", s.span)
                    sb.append(if (i == 0) "if " else "\n${ind(depth)}else if ").append(prop(arm.first).text).append(" then\n")
                    sb.append(ind(depth + 1)).append(term(arm.second, depth + 1))
                }
                sb.append("\n${ind(depth)}else\n${ind(depth + 1)}").append(term((s.elseBody ?: emptyList()) + rest, depth + 1))
                sb.toString()
            }
            is MatchStmt -> matchTerm(s.expr, depth) { body ->
                when (body) {
                    is ExprMatchArmBody -> if (rest.isEmpty()) value(body.expr).text else no("a match arm that does not return", s.span)
                    is BlockMatchArmBody -> term(if (ends(body.stmts)) body.stmts else body.stmts + rest, depth + 2)
                }
            }
            else -> no("this statement has no model in a Lean term", s.span)
        }
    }

    private fun matchTerm(m: MatchExpr, depth: Int, arm: (MatchArmBody) -> String): String {
        val subject = m.subject.let { if (it is ParenExpr) it.inner else it }
        val subjects = if (subject is TupleLiteralExpr) subject.elements else listOf(subject)
        val sb = StringBuilder("match ${subjects.joinToString(", ") { value(it).text }} with")
        for (a in m.arms) {
            if (a.guard != null) no("a guard on a match arm has no model in Lean yet", a.span)
            val pats = if (subjects.size > 1) (a.pattern as? TuplePattern)?.elements?.map { pattern(it) } ?: (if (a.pattern is WildcardPattern) subjects.map { "_" } else no("this pattern has no model in Lean yet", a.span))
                else listOf(pattern(a.pattern))
            val bindings = ArrayList<String>(); binds(a.pattern, bindings)
            val added = bindings.filter { locals.add(it) }
            try { sb.append("\n${ind(depth)}| ${pats.joinToString(", ")} =>\n${ind(depth + 1)}").append(arm(a.body)) }
            finally { locals.removeAll(added.toSet()) }
        }
        return sb.toString()
    }

    private fun binds(p: Pattern, out: MutableList<String>) {
        when (p) {
            is BindingPattern -> if (p.name !in variantOwner && p.name !in enumCases) out += p.name
            is TuplePattern -> p.elements.forEach { binds(it, out) }
            is OrPattern -> p.alternatives.forEach { binds(it, out) }
            is TypePattern -> when (val a = p.args) {
                is PositionalTypePatternArgs -> a.patterns.forEach { binds(it, out) }
                is NamedTypePatternArgs -> a.fields.forEach { binds(it.pattern, out) }
                else -> {}
            }
            else -> {}
        }
    }

    private fun pattern(p: Pattern, nested: Boolean = false): String = when (p) {
        is WildcardPattern -> "_"
        is NilPattern -> "none"
        is BindingPattern -> if (p.name in variantOwner || p.name in enumCases) ".${id(p.name)}" else id(p.name)
        is LiteralPattern -> value(p.expr).text.let { if (nested && it.startsWith("-")) "($it)" else it }
        is TuplePattern -> "(" + p.elements.joinToString(", ") { pattern(it) } + ")"
        is OrPattern -> p.alternatives.joinToString(" | ") { pattern(it) }
        is TypePattern -> {
            val name = p.typeName.parts.last()
            val text = when (name) {
                "Some" -> "some" + ((p.args as? PositionalTypePatternArgs)?.patterns?.joinToString("") { " " + pattern(it, true) } ?: " _")
                "None" -> "none"
                else -> if (variantOwner[name] == null && (dataDecls[p.typeName.parts.first()] is EnumDecl || name in enumCases)) ".${id(name)}" else {
                    val owner = variantOwner[name] ?: no("the pattern '$name' has no model in Lean yet", p.span)
                    val fields = owner.variants.first { it.name == name }.params
                    val subs = when (val a = p.args) {
                        is PositionalTypePatternArgs -> a.patterns.map { pattern(it, true) }
                        is NamedTypePatternArgs -> fields.map { f -> a.fields.firstOrNull { it.name == f.name }?.let { pattern(it.pattern, true) } ?: "_" }
                        else -> fields.map { "_" }
                    }
                    ".${id(name)}" + subs.joinToString("") { " $it" }
                }
            }
            if (nested && ' ' in text) "($text)" else text
        }
        is RangePattern -> no("an interval pattern has no model in Lean yet", p.span)
    }

    // ── A body as statements of a `do` block ──────────────────────────────────────────────────

    /** The `ensures` clauses of the function being written, when a proof of them is being asked for. */
    private var post: List<Contract>? = null
    private var retType = "Unit"
    private var proving = false
    /** Inside a loop whose `return`s have become `ret := some …; break`. */
    private var viaRet = false
    private var loopDepth = 0
    /** Writing the value of a `return`: an object may leave the function that made it. */
    private var returning = false

    private fun block(stmts: List<Stmt>, depth: Int, tail: Boolean = false): List<String> {
        val o = ArrayList<String>()
        val declared = ArrayList<String>()
        for ((i, s) in stmts.withIndex()) o += stmt(s, depth, declared, tail && i == stmts.size - 1)
        locals.removeAll(declared.toSet()); mutable.removeAll(declared.toSet())
        return o
    }

    private fun typed(annotation: TypeNode?, init: Expr): String = (annotation?.let { leanType(it) } ?: ty(init)?.let { leanType(it) })?.let { " : $it" } ?: ""

    private fun stmt(s: Stmt, depth: Int, declared: MutableList<String>, tail: Boolean): List<String> {
        val p = ind(depth)
        return when (s) {
            is LetStmt, is VarStmt -> {
                val isVar = s is VarStmt
                val binding = if (s is LetStmt) s.binding else (s as VarStmt).binding
                val init = (if (s is LetStmt) s.initializer else (s as VarStmt).initializer) ?: no("a variable without a first value has no model in Lean yet", s.span)
                val ann = if (s is LetStmt) s.typeAnnotation else (s as VarStmt).typeAnnotation
                val one = (binding as? IdentBinding)?.name
                // A second name for an array or map, where one of the two can be changed: in Lean they would not change together.
                ((if (init is ParenExpr) init.inner else init) as? IdentExpr)?.let { src ->
                    if (ty(src).let { it is TArray || it is TMap } && (isVar || src.name in mutable))
                        no("'${one ?: "this"}' is a second name for '${src.name}', and one of them can be changed: take a copy with .copy()", s.span)
                }
                // A new object of a class with a model: the variable holds the model, and methods change the variable.
                val made = if (one != null && init is CallExpr && init.callee is IdentExpr) modelled(ty(init))?.takeIf { it.decl.name == init.callee.name } else null
                if (made != null) {
                    val t = leanType(ty(init)!!) ?: no("the type of '$one' is not known", s.span)
                    val v = newModel(made, init as CallExpr)
                    if (locals.add(one!!)) declared += one
                    names.remove(one); mutable += one
                    return listOf("${p}let mut ${id(one)} : $t := $v")
                }
                if (one != null) taken(init)?.let { xs ->
                    if (locals.add(one)) declared += one
                    names.remove(one); if (isVar) mutable += one
                    return listOf("${p}let ${if (isVar) "mut " else ""}${id(one)}${typed(ann, init)} := $xs.getLast!", "$p$xs := $xs.dropLast")
                }
                if (one != null) changing(init, depth) { r ->
                    if (locals.add(one)) declared += one
                    names.remove(one); if (isVar) mutable += one
                    listOf("${p}let ${if (isVar) "mut " else ""}${id(one)}${typed(ann, init)} := $r")
                }?.let { return it }
                val v = value(init).text
                val ns = when (binding) { is IdentBinding -> listOf(binding.name); is TupleBinding -> binding.names }
                ns.forEach { if (locals.add(it)) declared += it; names.remove(it); if (isVar) mutable += it }
                listOf("${p}let ${if (isVar) "mut " else ""}${binder(binding)}${if (binding is IdentBinding) typed(ann, init) else ""} := $v")
            }
            is AssignStmt -> assign(s, depth)
            is ReturnStmt -> {
                returning = s.value is IdentExpr
                val o = ArrayList<String>()
                // `→ xs.pop()`: the value is taken first, then the array is shorter.
                val last = taken(s.value)?.let { xs -> o += "${p}let last := $xs.getLast!"; o += "$p$xs := $xs.dropLast"; "last" }
                val v0 = last ?: try { s.value?.let { value(it).text } } finally { returning = false }
                // A method that changes its object returns the object as it is now, beside its value.
                val im = impl
                val v = if (im == null || !im.changes) v0 else if (v0 == null) im.now() else "($v0, ${im.now()})"
                o + when {
                    viaRet -> listOf("${p}ret := some ${if (v == null) "()" else if (' ' in v || v.startsWith("-")) "($v)" else v}", "${p}break")
                    v == null -> listOf("${p}return")
                    else -> listOf("${p}return $v")
                }
            }
            is AssertStmt -> listOf("${p}assert ${spec { prop(s.condition) }.text}")
            is ThrowStmt -> listOf("${p}throw ${value(s.expr).text}")
            is BreakStmt -> if (s.label != null) no("a labelled break has no model in Lean yet", s.span) else listOf("${p}break")
            is ContinueStmt -> if (s.label != null) no("a labelled continue has no model in Lean yet", s.span) else listOf("${p}continue")
            is ExprStmt -> exprStmt(s, depth)
            is IfStmt -> ifStmt(s, depth)
            is GuardLetStmt -> {
                val v = value(s.value).text
                val o = ArrayList<String>()
                o += "${p}let some ${id(s.name)} := $v"
                o += "$p  | do"
                o += block(s.elseBody, depth + 2).ifEmpty { listOf("${ind(depth + 2)}pure ()") }
                if (locals.add(s.name)) declared += s.name
                o
            }
            is MatchStmt -> {
                val o = ArrayList<String>()
                val subject = s.expr.subject.let { if (it is ParenExpr) it.inner else it }
                val subjects = if (subject is TupleLiteralExpr) subject.elements else listOf(subject)
                o += "${p}match ${subjects.joinToString(", ") { value(it).text }} with"
                for (a in s.expr.arms) {
                    if (a.guard != null) no("a guard on a match arm has no model in Lean yet", a.span)
                    val pats = if (subjects.size > 1) (a.pattern as? TuplePattern)?.elements?.map { pattern(it) } ?: no("this pattern has no model in Lean yet", a.span) else listOf(pattern(a.pattern))
                    val bs = ArrayList<String>(); binds(a.pattern, bs)
                    val added = bs.filter { locals.add(it) }
                    try {
                        o += "$p| ${pats.joinToString(", ")} =>"
                        o += when (val b = a.body) {
                            is ExprMatchArmBody -> if (tail || viaRet) stmt(ReturnStmt(b.span, b.expr), depth + 1, ArrayList(), false) else listOf("${ind(depth + 1)}let _ := ${value(b.expr).text}")
                            is BlockMatchArmBody -> block(b.stmts, depth + 1).ifEmpty { listOf("${ind(depth + 1)}pure ()") }
                        }
                    } finally { locals.removeAll(added.toSet()) }
                }
                o
            }
            is WhileStmt -> whileLoop(s, depth)
            is ForStmt -> forLoop(s.plain(), depth)
            else -> no("this statement has no model in Lean yet", s.span)
        }
    }

    private fun assign(s: AssignStmt, depth: Int): List<String> {
        val p = ind(depth)
        val op = when (s.op) {
            AssignOp.ASSIGN -> null; AssignOp.PLUS_ASSIGN -> BinaryOp.PLUS; AssignOp.MINUS_ASSIGN -> BinaryOp.MINUS; AssignOp.STAR_ASSIGN -> BinaryOp.STAR
            AssignOp.INT_DIV_ASSIGN -> BinaryOp.INT_DIV; AssignOp.MOD_ASSIGN -> BinaryOp.MOD
            else -> no("this assignment has no model in Lean yet", s.span)
        }
        fun rhs(target: Expr): String = if (op == null) value(s.value).text else {
            // `x += e` reads x: the sum is typed by the target, which the elaborator recorded.
            if (ty(target) != TInt && !(op == BinaryOp.PLUS && (ty(target) is TArray || ty(target) == TStr))) no("this assignment has no model in Lean yet", s.span)
            val sym = when (op) { BinaryOp.PLUS -> if (ty(target) == TInt) "+" else "++"; BinaryOp.MINUS -> "-"; BinaryOp.STAR -> "*"; else -> null }
            if (sym != null) "${at(ex(target), ADD)} $sym ${at(value(s.value), MUL + 1)}"
            else if (op == BinaryOp.INT_DIV) "idiv ${atom(ex(target))} ${atom(value(s.value))}" else "imod ${atom(ex(target))} ${atom(value(s.value))}"
        }
        fun local(e: Expr): String {
            val n = (e as? IdentExpr)?.name ?: no("an assignment into something that is not a local variable has no model in Lean yet", s.span)
            if (n !in mutable) no("it changes '$n', which it did not create: only what a function returns is modelled", s.span)
            return id(n)
        }
        if (s.op == AssignOp.ASSIGN && s.target is IdentExpr) changing(s.value, depth) { r -> listOf("$p${local(s.target)} := $r") }?.let { return it }
        // `b[i] = v` and `o.p = v` on an object that is its model: the model afterwards is what `[]=` or the setter says.
        val through = when (val t = s.target) {
            is IndexExpr -> modelledReceiver(t.receiver)?.let { (n, m) ->
                Triple(n, m, CallExpr(s.span, MemberAccessExpr(s.span, t.receiver, "[]="),
                    t.indices.map { CallArg(null, it.expr ?: no("this index has no model in Lean yet", s.span), it.span) } + CallArg(null, s.value, s.value.span), null))
            }
            is MemberAccessExpr -> modelledReceiver(t.receiver)?.let { (n, m) ->
                Triple(n, m, CallExpr(s.span, MemberAccessExpr(s.span, t.receiver, "set:${t.member}"), listOf(CallArg(null, s.value, s.value.span)), null))
            }
            else -> null
        }
        through?.let { (n, m, call) ->
            if (s.op != AssignOp.ASSIGN) no("this assignment has no model in Lean yet: write `x = x + …` in full", s.span)
            val (after, _) = methodCall(m, id(n), (call.callee as MemberAccessExpr).member, call, ty(call.callee.receiver))
            if (after == null) return emptyList()
            if (n !in mutable) no("it changes '$n', which it did not create: only what a function returns is modelled", s.span)
            return listOf("$p${id(n)} := $after")
        }
        return when (val t = s.target) {
            is IdentExpr -> listOf("$p${local(t)} := ${rhs(t)}")
            is IndexExpr -> {
                if (ty(t.receiver) is TMap && s.op == AssignOp.ASSIGN && t.indices.size == 1 && t.indices[0].expr != null) {
                    val m = local(t.receiver)
                    return listOf("$p$m := mapSet $m ${atom(value(t.indices[0].expr!!))} ${atom(value(s.value))}")
                }
                if (ty(t.receiver) !is TArray || t.indices.size != 1 || t.indices[0].expr == null || t.indices[0].expr is RangeExpr) no("this assignment has no model in Lean yet", s.span)
                val xs = local(t.receiver)
                listOf("$p$xs := $xs.set ${toNat(ex(t.indices[0].expr!!))} ${atom(Out(rhs(t), LOW))}")
            }
            is MemberAccessExpr -> { val o = local(t.receiver); listOf("$p$o := { $o with ${id(t.member)} := ${rhs(t)} }") }
            else -> no("this assignment has no model in Lean yet", s.span)
        }
    }

    private fun exprStmt(s: ExprStmt, depth: Int): List<String> {
        val p = ind(depth)
        val e = s.expr
        // A method that changes a modelled object, called for that alone: what it returns is dropped.
        if (e is CallExpr && e.callee is MemberAccessExpr) modelledReceiver(e.callee.receiver)?.let { (n, m) ->
            val (after, _) = methodCall(m, id(n), e.callee.member, e, ty(e.callee.receiver))
            if (after == null) return emptyList()
            if (n !in mutable) no("it changes '$n', which it did not create: only what a function returns is modelled", s.span)
            return listOf("$p${id(n)} := $after")
        }
        if (e is CallExpr && e.callee is MemberAccessExpr) {
            val c = e.callee
            val recv = c.receiver
            if (ty(recv) is TArray && recv is IdentExpr) {
                val n = recv.name
                fun own(): String { if (n !in mutable) no("it changes '$n', which it did not create: only what a function returns is modelled", s.span); return id(n) }
                when (c.member) {
                    "push", "add", "append" -> return listOf("$p${own()} := ${id(n)} ++ [${value(e.args.single().expr).text}]")
                    "clear" -> return listOf("$p${own()} := []")
                    "removeLast", "pop" -> return listOf("$p${own()} := ${id(n)}.dropLast")
                }
            }
            if (ty(recv) is TMap && recv is IdentExpr) {
                val n = recv.name
                fun own(): String { if (n !in mutable) no("it changes '$n', which it did not create: only what a function returns is modelled", s.span); return id(n) }
                when (c.member) {
                    "remove", "delete" -> return listOf("$p${own()} := mapRemove ${id(n)} ${atom(value(e.args.single().expr))}")
                    "set" -> if (e.args.size == 2) return listOf("$p${own()} := mapSet ${id(n)} ${atom(value(e.args[0].expr))} ${atom(value(e.args[1].expr))}")
                    "clear" -> return listOf("$p${own()} := []")
                }
            }
        }
        // A call on an array or a map whose value is dropped is made for what it changes, and that is not known here.
        if (e is CallExpr && e.callee is MemberAccessExpr && ty(e.callee.receiver).let { it is TArray || it is TMap })
            no("'.${e.callee.member}(…)' is called for its effect, which has no model in Lean yet", s.span)
        if (e is CallExpr) {
            val (o, form) = callText(e)
            return if (form == Form.PLAIN) listOf("${p}let _ := ${o.text}") else listOf("${p}let _ ← ${o.text}")
        }
        no("this statement has no model in Lean yet", s.span)
    }

    private fun ifStmt(s: IfStmt, depth: Int): List<String> {
        val p = ind(depth)
        val o = ArrayList<String>()
        fun head(let: IfLetBinding?, cond: Expr): Pair<String, String?> =
            if (let != null) "if let some ${id(let.name)} := ${value(cond).text} then" to let.name else "if ${prop(cond).text} then" to null
        fun body(stmts: List<Stmt>, bound: String?): List<String> {
            val added = bound != null && locals.add(bound)
            try { return block(stmts, depth + 1).ifEmpty { listOf("${ind(depth + 1)}pure ()") } } finally { if (added) locals.remove(bound) }
        }
        val (h, b) = head(s.letBinding, s.condition)
        o += p + h; o += body(s.thenBody, b)
        for (c in s.elseIfClauses) { val (h2, b2) = head(c.letBinding, c.condition); o += "${p}else $h2"; o += body(c.body, b2) }
        s.elseBody?.let { o += "${p}else"; o += body(it, null) }
        return o
    }

    private fun invariantText(clauses: List<Contract>): Out? =
        if (clauses.isEmpty()) null else spec { Out(conj(clauses), if (clauses.size == 1) prop(clauses[0].condition).prec else AND) }

    /** The clauses as one condition. */
    private fun conj(clauses: List<Contract>): String =
        if (clauses.size == 1) prop(clauses[0].condition).text else clauses.joinToString(" ∧ ") { at(prop(it.condition), AND + 1) }

    private fun whileLoop(s: WhileStmt, depth: Int): List<String> {
        val p = ind(depth)
        if (s.label != null) no("a labelled loop has no model in Lean yet", s.span)
        if (proving && anyStmt(s.body) { it is ReturnStmt }) no("a return inside a while loop cannot be proved yet: leave the loop by its condition", s.span)
        val o = ArrayList<String>()
        val cond = prop(s.condition)
        o += "${p}while ${cond.text}"
        if (proving) {
            val inv = invariantText(s.invariants)
            // Lean does not assume by itself that the condition is false when the loop is left. Without `break` it is.
            val leaves = if (anyStmt(s.body) { it is BreakStmt }) null else "(exit → ¬ ${at(spec { prop(s.condition) }, NOT + 1)})"
            val text = listOfNotNull(inv?.let { if (leaves != null) at(it, AND + 1) else it.text }, leaves).joinToString(" ∧ ").ifEmpty { "True" }
            o += "$p  invariant exit => $text"
            s.decreases?.let { o += "$p  decreasing ${toNat(spec { ex(it.condition) })}" }
        }
        o += "${p}do"
        loopDepth++
        try { o += block(s.body, depth + 1).ifEmpty { listOf("${ind(depth + 1)}pure ()") } } finally { loopDepth-- }
        return o
    }

    private fun forLoop(s: ForStmt, depth: Int): List<String> {
        val p = ind(depth)
        if (s.label != null) no("a labelled loop has no model in Lean yet", s.span)
        val o = ArrayList<String>()
        val returns = anyStmt(s.body) { it is ReturnStmt }
        val useRet = returns && proving
        if (useRet && (loopDepth > 0 || viaRet)) no("a return inside nested loops cannot be proved yet", s.span)
        if (useRet) o += "${p}let mut ret : Option ${if (' ' in retType) "($retType)" else retType} := none"
        val xs = listed(s.iterable)
        o += "${p}for ${binder(s.binding)} in ${xs.text}"
        if (proving) {
            val usesRest = s.invariants.any { mentionsName(it.condition, "rest") } || useRet
            val savedSeen = names["seen"]; val savedRest = names["rest"]
            names["seen"] = "seen"; names["rest"] = "rest"
            val inv = invariantText(s.invariants)
            if (savedSeen != null) names["seen"] = savedSeen else names.remove("seen")
            if (savedRest != null) names["rest"] = savedRest else names.remove("rest")
            val head = "$p  invariant seen ${if (usesRest) "rest" else "_"} =>"
            if (useRet) {
                // A value returned early has to meet the postcondition, and nothing is left to visit.
                val after = postOf("v")
                o += "$head match ret with"
                o += "$p    | none => ${inv?.text ?: "True"}"
                o += "$p    | some v => rest = []" + (after?.let { " ∧ ($it)" } ?: "")
            } else o += "$head ${inv?.text ?: "True"}"   // Without one Lean has an invariant to find and reports that, not what is missing.
        }
        o += "${p}do"
        val wasRet = viaRet
        viaRet = useRet || wasRet
        loopDepth++
        try { bound(s.binding) {
            (s.binding as? IdentBinding)?.let { locals += it.name }; (s.binding as? TupleBinding)?.names?.forEach { locals += it }
            o += block(s.body, depth + 1).ifEmpty { listOf("${ind(depth + 1)}pure ()") }
        } } finally { loopDepth--; viaRet = wasRet }
        if (useRet) o += "${p}if let some v := ret then return v"
        return o
    }

    private fun mentionsName(e: Expr, name: String): Boolean = when (e) {
        is IdentExpr -> e.name == name
        is BinaryExpr -> mentionsName(e.left, name) || mentionsName(e.right, name)
        is UnaryExpr -> mentionsName(e.operand, name)
        is ParenExpr -> mentionsName(e.inner, name)
        is CallExpr -> mentionsName(e.callee, name) || e.args.any { mentionsName(it.expr, name) }
        is MemberAccessExpr -> mentionsName(e.receiver, name)
        is IndexExpr -> mentionsName(e.receiver, name) || e.indices.any { it.expr?.let { x -> mentionsName(x, name) } ?: false }
        is QuantifierExpr -> (e.iterable?.let { mentionsName(it, name) } ?: false) || ((e.body as? InlineQuantifierBody)?.let { mentionsName(it.expr, name) } ?: false)
        is InlineIfExpr -> mentionsName(e.condition, name) || mentionsName(e.thenExpr, name) || mentionsName(e.elseExpr, name)
        is RangeExpr -> mentionsName(e.start, name) || mentionsName(e.end, name)
        else -> false
    }

    // ── Laws ──────────────────────────────────────────────────────────────────────────────────

    private fun law(d: LawDecl) {
        val name = "law (line ${d.span.start.line})"
        resetState(main.sourcePath, null)
        attempt(name, d.span) {
            val q = d.claim as? QuantifierExpr ?: no("a law is a claim of the form `∀ x ∈ xs: p`", d.span)
            val body = (q.body as? InlineQuantifierBody)?.expr ?: no("a law is a claim of the form `∀ x ∈ xs: p`", d.span)
            val source = q.iterable
            val binders: String
            val hyp: String
            val bindingNames = when (val b = q.binding) { is IdentBinding -> listOf(b.name); is TupleBinding -> b.names; else -> emptyList() }
            if (source is CallExpr && (source.callee as? IdentExpr)?.name == "arbitrary") {
                val t = source.typeArgs.singleOrNull() ?: no("arbitrary needs its type written to be a theorem", d.span)
                val ts = if (q.binding is TupleBinding) (t as? TupleTypeNode)?.fields?.map { it.type } ?: no("the binding and the type of arbitrary do not match", d.span) else listOf(t)
                binders = bindingNames.zip(ts).joinToString("") { (n, ty) -> " (${id(n)} : ${leanType(ty)})" }
                hyp = ""
            } else {
                val src = source ?: no("a law is a claim of the form `∀ x ∈ xs: p`", d.span)
                val elem = (ty(src) as? TArray)?.elem?.let { leanType(it) } ?: (if (src is RangeExpr) "Int" else no("the type of what the law ranges over is not known", d.span))
                binders = " (${binder(q.binding)} : $elem)"
                hyp = spec { " (h : ${binder(q.binding)} ∈ ${at(listed(src), CMP + 1)})" }
            }
            bindingNames.forEach { locals += it }
            calledPlain = LinkedHashSet()
            val statement = spec { prop(body).text }
            val lname = "law_L${d.span.start.line}"
            val start = lineNo
            line("/-- `${sourceOf(d.claim)}` -/")
            line("theorem $lname$binders$hyp : $statement := by")
            line("  first")
            line("    | (nv_hint $lname; done)")
            line("    | (simp${if (calledPlain.isEmpty()) "" else " [${calledPlain.joinToString(", ")}]"}; done)")
            line("    | grind${if (calledPlain.isEmpty()) "" else " [${calledPlain.joinToString(", ")}]"}")
            items += LeanItem(name, "law", main.sourcePath, d.span.start.line, start, lineNo - 1, listOf(sourceOf(d.claim)), listOf(lname), d.span)
            line("")
        }
    }
}
