package nv.compiler.parser

import nv.compiler.lexer.Lexer
import nv.compiler.lexer.SourceSpan

/**
 * `@derive(Value)`: a class, struct or record as a `Value` of std.value and back, written from its fields.
 *
 *     pub fn toValue() → Value                               a map from the name of each field to what it holds
 *     pub static fn fromValue(v: Value) → Result<T, str>     the object such a map describes
 *
 * The two are written here as Nordvest and parsed, so they are methods like any the program wrote: the
 * elaborator checks them, `nv prove` and the editor see them, and a type that writes one of them itself
 * keeps its own. Every token of the text carries the place of the annotation, which is where an error
 * in it is reported (a field whose class derives no Value, say).
 *
 * A field is an int, float, bool or str, a `Value`, a type that has the two methods itself, an array
 * or a map from str of those, or any of them with `?`. The fields are those of the constructor and of
 * the body, without the `@lazy` ones. Reading wants every field of the constructor that is not
 * nullable; a field of the body keeps what its initialiser gave where the map does not name it, and a
 * `let` of the body always does. The conversions are `Fields` of std.value.
 *
 * A class also gets `field(name) → any?` and `setField(name, to) → bool`, and is a `Fielded` of
 * std.value: every field read by its name, and the `var` fields of its body set by name, which is
 * how a library hands an object what it read for it. A field of the
 * body that is `weak` is a reference back to what the object belongs to: it is in
 * neither `toValue` nor `fromValue`, and can be set.
 */
object DeriveValue {
    class Problem(val message: String, val span: SourceSpan)

    private class Field(val name: String, val type: TypeNode, val inConstructor: Boolean, val mutable: Boolean, val span: SourceSpan, val back: Boolean = false)

    private class Refused(val why: String, val span: SourceSpan) : Exception()

    /** The types `Fields` of std.value writes and reads itself; `Decimal` and `BigInt` are those of std.bignum, which cannot say `toValue` themselves, since std.value is over them. */
    private val SCALARS = mapOf("int" to "Int", "float" to "Float", "bool" to "Bool", "str" to "Str", "Decimal" to "Decimal", "BigInt" to "BigInt")

    /**
     * The names of the methods the derivation adds to a type with these annotations and members:
     * `toValue` and `fromValue`, less what the type writes itself; none where it does not derive Value.
     * An outline says them, since they are in no line of the source.
     */
    fun added(annotations: List<Annotation>, members: List<Decl>, isClass: Boolean = false): List<String> {
        if (derives(annotations) == null) return emptyList()
        val own = members.filterIsInstance<FunctionDecl>().map { it.name }
        return (listOf("toValue", "fromValue") + (if (isClass) listOf("field", "setField") else emptyList())).filter { it !in own }
    }

    private fun derives(annotations: List<Annotation>): Annotation? = annotations.firstOrNull { a ->
        a.name == "derive" && a.args.any { ((it.value as? AnnotationIdentValue)?.name?.text ?: (it.value as? AnnotationStrValue)?.value) == "Value" }
    }

    /**
     * Where the file says `@derive(Value)`. What the derivation wrote stands there, token on token,
     * so nothing an editor is told about a name or an expression in such a place is about the source.
     */
    fun places(file: SourceFile): List<SourceSpan> {
        val out = ArrayList<SourceSpan>()
        fun all(decls: List<Decl>) {
            for (d in decls) when (d) {
                is ClassDecl -> derives(d.annotations)?.let { out += it.span }
                is StructDecl -> derives(d.annotations)?.let { out += it.span }
                is RecordDecl -> derives(d.annotations)?.let { out += it.span }
                is ConditionalCompilationBlock -> { all(d.thenDecls); all(d.elseDecls) }
                else -> {}
            }
        }
        all(file.declarations)
        return out
    }

    /** Where the file writes the `Value` of a `@derive(Value)`: the one name there that the source says. */
    fun named(file: SourceFile): List<SourceSpan> {
        val out = ArrayList<SourceSpan>()
        fun of(annotations: List<Annotation>) {
            val a = derives(annotations) ?: return
            for (arg in a.args) (arg.value as? AnnotationIdentValue)?.takeIf { it.name.text == "Value" }?.let { out += it.span }
        }
        fun all(decls: List<Decl>) {
            for (d in decls) when (d) {
                is ClassDecl -> of(d.annotations)
                is StructDecl -> of(d.annotations)
                is RecordDecl -> of(d.annotations)
                is ConditionalCompilationBlock -> { all(d.thenDecls); all(d.elseDecls) }
                else -> {}
            }
        }
        all(file.declarations)
        return out
    }

    /** The file with the two methods added to each type that derives Value. */
    fun expand(file: SourceFile, problems: MutableList<Problem>): SourceFile {
        fun all(decls: List<Decl>): List<Decl> = decls.map { d ->
            when (d) {
                is ClassDecl -> derives(d.annotations)?.let { a ->
                    val more = made(d.name, d.typeParams, d.constructorParams, d.members, a, problems, settable = true)
                    val both = listOf("field", "setField").all { name -> more.any { it is FunctionDecl && it.name == name } }
                    val fielded = FIELDED.takeIf { both && d.superTypes.none { (it as? NamedTypeNode)?.name?.text == "Fielded" } }
                    d.copy(members = d.members + more, superTypes = d.superTypes + listOfNotNull(fielded, valued(d.superTypes, more)))
                } ?: d
                is StructDecl -> derives(d.annotations)?.let { a ->
                    val more = made(d.name, d.typeParams, d.constructorParams, d.members, a, problems)
                    d.copy(members = d.members + more, superTypes = d.superTypes + listOfNotNull(valued(d.superTypes, more)))
                } ?: d
                is RecordDecl -> derives(d.annotations)?.let { a ->
                    val more = made(d.name, d.typeParams, d.constructorParams, d.members, a, problems)
                    d.copy(members = d.members + more, superTypes = d.superTypes + listOfNotNull(valued(d.superTypes, more)))
                } ?: d
                is ConditionalCompilationBlock -> d.copy(thenDecls = all(d.thenDecls), elseDecls = all(d.elseDecls))
                else -> d
            }
        }
        if (file.declarations.none { it is ClassDecl || it is StructDecl || it is RecordDecl || it is ConditionalCompilationBlock }) return file
        return file.copy(declarations = all(file.declarations))
    }

    /** The type `Fielded`, which a class with a derived `field` and `setField` is. */
    private val FIELDED: TypeNode by lazy { superType("Fielded") }

    /** The type `Valued`, which a type with a derived `toValue` is: what a generic type asks of its parameter (`Mapped<T: Valued>`). */
    private val VALUED: TypeNode by lazy { superType("Valued") }

    private fun superType(name: String): TypeNode {
        val r = Parser(Lexer("class Derived__ : $name\n    fn nothing__()\n        return\n").tokenize(), "<derive>").parse() as ParseResult.Success
        return (r.file.declarations.single() as ClassDecl).superTypes.single()
    }

    private fun valued(supers: List<TypeNode>, made: List<Decl>): TypeNode? =
        VALUED.takeIf { made.any { it is FunctionDecl && it.name == "toValue" } && supers.none { (it as? NamedTypeNode)?.name?.text == "Valued" } }

    private fun made(name: String, typeParams: List<TypeParam>, params: List<ConstructorParam>, members: List<Decl>, at: Annotation, problems: MutableList<Problem>, settable: Boolean = false): List<Decl> {
        if (typeParams.isNotEmpty()) { problems += Problem("@derive(Value) is not for a generic type: '$name' has type parameters, and what they stand for is not known where its fields are read", at.span); return emptyList() }
        val fields = params.map { Field(it.name, it.type, true, false, it.span) } +
            members.filterIsInstance<FieldDecl>().filter { f -> f.annotations.none { it.name == "lazy" } }.map { Field(it.name, it.typeAnnotation, false, it.isMutable, it.span, it.isWeak) }
        val own = members.filterIsInstance<FunctionDecl>().map { it.name }.toSet()
        val text = try {
            buildString {
                append("class Derived__\n")
                // A reference back to what the object belongs to is no part of its value.
                val held = fields.filter { !it.back }
                if ("toValue" !in own) append(writer(held))
                if ("fromValue" !in own) append(reader(name, held))
                if (settable && "field" !in own) append(getter(fields))
                if (settable && "setField" !in own) append(setter(fields))
                append("    fn nothing__()\n        return\n")
            }
        } catch (e: Refused) { problems += Problem(e.why, e.span); return emptyList() }
        val tokens = Lexer(text).tokenize().map { it.copy(span = at.span) }
        val parsed = when (val r = Parser(tokens, "<derive>").parse()) {
            is ParseResult.Success -> r.file
            else -> { problems += Problem("internal: what @derive(Value) wrote for '$name' does not parse:\n$text", at.span); return emptyList() }
        }
        return (parsed.declarations.single() as ClassDecl).members.filter { it is FunctionDecl && it.name != "nothing__" }
    }

    private fun shown(t: TypeNode): String = when (t) {
        is NamedTypeNode -> t.name.text + (if (t.typeArgs.isEmpty()) "" else t.typeArgs.joinToString(", ", "<", ">") { shown(it) })
        is NullableTypeNode -> shown(t.inner) + "?".repeat(t.depth)
        is ArrayTypeNode -> "[${shown(t.element)}]"
        is MapTypeNode -> "[${shown(t.key)}: ${shown(t.value)}]"
        else -> "?"
    }

    private fun refuse(f: Field, t: TypeNode): Nothing = throw Refused(
        "@derive(Value) cannot write the field '${f.name}' of type ${shown(f.type)}" + (if (t !== f.type) " (${shown(t)})" else "") +
        ": a field is an int, float, bool or str, a Decimal or BigInt, a Value, a type that itself has toValue and fromValue, an array or a map from str of those, or one of them with `?`. " +
        "Write `toValue` and `fromValue` in the type by hand, and the derivation leaves them alone", f.span)

    private fun scalar(t: TypeNode): String? = (t as? NamedTypeNode)?.takeIf { it.typeArgs.isEmpty() }?.let { SCALARS[it.name.text] }
    private fun isValue(t: TypeNode) = t is NamedTypeNode && t.typeArgs.isEmpty() && t.name.text == "Value"

    /** `toValue`: each field put into a map under its name. */
    private fun writer(fields: List<Field>): String {
        val out = StringBuilder("    pub fn toValue() → Value\n        var out__: [str: Value] = [:]\n")
        var n = 0
        /** Lines that leave the Value of `expr`, which is of type `t`, in what the returned text names. */
        fun value(f: Field, t: TypeNode, expr: String, pad: String): String {
            scalar(t)?.let { return "Fields.of$it($expr)" }
            if (isValue(t)) return expr
            return when (t) {
                is NullableTypeNode -> {
                    if (t.depth != 1) refuse(f, t)
                    scalar(t.inner)?.let { return "Fields.of$it($expr)" }
                    val k = ++n
                    out.append("${pad}var n$k: Value = Fields.none()\n${pad}if let p$k = $expr\n")
                    val inner = value(f, t.inner, "p$k", "$pad    ")
                    out.append("$pad    n$k = $inner\n")
                    "n$k"
                }
                is ArrayTypeNode -> {
                    val k = ++n
                    out.append("${pad}var a$k: [Value] = []\n${pad}for e$k in $expr\n")
                    val inner = value(f, t.element, "e$k", "$pad    ")
                    out.append("$pad    a$k.push($inner)\n")
                    "Fields.list(a$k)"
                }
                is MapTypeNode -> {
                    if ((t.key as? NamedTypeNode)?.name?.text != "str") refuse(f, t)
                    val k = ++n
                    out.append("${pad}var m$k: [str: Value] = [:]\n${pad}for (k$k, e$k) in $expr\n")
                    val inner = value(f, t.value, "e$k", "$pad    ")
                    out.append("$pad    m$k[k$k] = $inner\n")
                    "Fields.map(m$k)"
                }
                is NamedTypeNode -> if (t.typeArgs.isEmpty()) "$expr.toValue()" else refuse(f, t)
                else -> refuse(f, t)
            }
        }
        for (f in fields) {
            val v = value(f, f.type, f.name, "        ")
            out.append("        out__[\"${f.name}\"] = $v\n")
        }
        out.append("        → Fields.map(out__)\n")
        return out.toString()
    }

    /** The type as `as?` can ask for it, where a setter takes the field: a name without arguments. */
    private fun asked(t: TypeNode): String? = (t as? NamedTypeNode)?.takeIf { it.typeArgs.isEmpty() }?.name?.text

    /** `field`: what each field holds, by its name. */
    private fun getter(fields: List<Field>): String {
        val out = StringBuilder("    pub fn field(name__: str) → any?\n")
        for (f in fields) out.append("        if name__ == \"${f.name}\"\n            → self.${f.name}\n")
        out.append("        → nil\n")
        return out.toString()
    }

    /** `setField`: each `var` of the body set by its name, from a value of its type. */
    private fun setter(fields: List<Field>): String {
        val out = StringBuilder("    pub fn setField(name__: str, to__: any) → bool\n")
        for (f in fields) if (!f.inConstructor && f.mutable) {
            val t = (f.type as? NullableTypeNode)?.takeIf { it.depth == 1 }?.inner ?: f.type
            val one = asked(t)
            val each = (t as? ArrayTypeNode)?.let { asked(it.element) }?.takeIf { it !in listOf("int", "float", "bool", "char") }
            if (one == null && each == null) continue
            out.append("        if name__ == \"${f.name}\"\n")
            if (one != null) out.append("            let x__ = to__ as? $one ?? → false\n            self.${f.name} = x__\n")
            else out.append("            let xs__ = Fields.items(to__) ?? → false\n            var all__: [$each] = []\n            for x__ in xs__\n" +
                "                let e__ = x__ as? $each ?? → false\n                all__.push(e__)\n            self.${f.name} = all__\n")
            out.append("            → true\n")
        }
        out.append("        → false\n")
        return out.toString()
    }

    /** `fromValue`: the constructor called with what the map holds, then the fields of the body that it names. */
    private fun reader(name: String, fields: List<Field>): String {
        val out = StringBuilder("    pub static fn fromValue(v: Value) → Result<$name, str>\n")
        var n = 0
        /** Lines that leave, in what the returned text names, the `t` that the Value `expr` describes. */
        fun read(f: Field, t: TypeNode, expr: String, pad: String): String {
            val what = "\"${f.name}\""
            scalar(t)?.let { return "Fields.to$it($expr, $what)?" }
            if (isValue(t)) return expr
            return when (t) {
                is NullableTypeNode -> {
                    if (t.depth != 1) refuse(f, t)
                    val k = ++n
                    out.append("${pad}var n$k: ${shown(t)} = nil\n${pad}if let p$k = Fields.some($expr)\n")
                    val inner = read(f, t.inner, "p$k", "$pad    ")
                    out.append("$pad    n$k = $inner\n")
                    "n$k"
                }
                is ArrayTypeNode -> {
                    val k = ++n
                    out.append("${pad}var a$k: ${shown(t)} = []\n${pad}for e$k in Fields.toList($expr, $what)?\n")
                    val inner = read(f, t.element, "e$k", "$pad    ")
                    out.append("$pad    a$k.push($inner)\n")
                    "a$k"
                }
                is MapTypeNode -> {
                    if ((t.key as? NamedTypeNode)?.name?.text != "str") refuse(f, t)
                    val k = ++n
                    out.append("${pad}var m$k: ${shown(t)} = [:]\n${pad}for (k$k, e$k) in Fields.toMap($expr, $what)?\n")
                    val inner = read(f, t.value, "e$k", "$pad    ")
                    out.append("$pad    m$k[k$k] = $inner\n")
                    "m$k"
                }
                is NamedTypeNode -> if (t.typeArgs.isEmpty()) "${t.name.text}.fromValue($expr)?" else refuse(f, t)
                else -> refuse(f, t)
            }
        }
        /** Where the map's entry for a field comes from: one that may be nil need not be there. */
        fun entry(f: Field) = if (f.type is NullableTypeNode) "Fields.at(v, \"${f.name}\")" else "Fields.value(v, \"${f.name}\")?"
        // Each in a local of its own, so that the first field that is wrong is the one reported.
        val args = fields.filter { it.inConstructor }.mapIndexed { i, f ->
            val x = read(f, f.type, entry(f), "        ")
            out.append("        let c${i}__ = $x\n")
            "c${i}__"
        }
        out.append("        ${if (fields.any { !it.inConstructor && it.mutable }) "var" else "let"} made__ = $name(${args.joinToString(", ")})\n")
        for (f in fields) if (!f.inConstructor && f.mutable) {
            out.append("        if Fields.has(v, \"${f.name}\")\n")
            val x = read(f, f.type, entry(f), "            ")
            out.append("            made__.${f.name} = $x\n")
        }
        out.append("        → Ok(made__)\n")
        return out.toString()
    }
}
