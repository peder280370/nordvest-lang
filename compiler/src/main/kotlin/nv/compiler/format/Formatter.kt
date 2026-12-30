package nv.compiler.format

import nv.compiler.lexer.Symbols
import nv.compiler.lexer.TokenKind
import nv.compiler.parser.*
import nv.compiler.parser.Annotation as NvAnnotation

/**
 * Canonical Nordvest source formatter.
 *
 * Takes a parsed [SourceFile] AST and pretty-prints it as canonical Nordvest source.
 *
 * Key formatting rules:
 * - 4-space indentation per level
 * - Unicode operators preferred (→, ≠, ≤, ≥, ∧, ∨, ¬, ÷) unless [asciiMode] is true
 * - One blank line between top-level declarations
 * - Two blank lines before class/struct/interface/sealed/enum/record declarations
 * - Spaces around binary operators, after commas, after colons in type annotations
 * - No trailing whitespace
 * - Trailing newline
 */
class Formatter(private val asciiMode: Boolean = false) {

    private val sb = StringBuilder()
    private var indentLevel = 0
    private val indent get() = "    ".repeat(indentLevel)

    /** Comments not yet written, in source order. */
    private val pending = ArrayDeque<nv.compiler.lexer.Comment>()
    /** A comment that followed code on its line, waiting for that code's first output line. */
    private var trailing: String? = null
    /** Set while a doc comment or annotation is written, which a trailing comment must not attach to. */
    private var holdTrailing = false

    /**
     * Writes the comments that come before source line [line]. One with a line to itself keeps its
     * depth if that is deeper than the code that follows (a comment closing a block); a comment
     * that followed code on line [line] itself is kept for the end of the next line written.
     */
    private fun comments(line: Int) {
        if (line <= 0) return
        trailing?.let { sb.append(indent).append(it).append("\n"); trailing = null }
        while (pending.isNotEmpty() && pending.first().line < line) {
            val c = pending.removeFirst()
            writeComment(c)
            // A doc comment with an empty line under it describes the file, not what comes next: the line stays.
            if (c.text.startsWith("/**") && c.col == 1 && c.blankAfter && indentLevel == 0) sb.append("\n")
        }
        if (pending.isNotEmpty() && pending.first().line == line && !pending.first().ownLine) trailing = pending.removeFirst().text
    }

    private fun writeComment(c: nv.compiler.lexer.Comment) {
        val depth = if (c.ownLine) maxOf(indentLevel, (c.col - 1) / 4) else indentLevel
        val lines = c.text.split('\n')
        sb.append("    ".repeat(depth)).append(lines[0].trimEnd()).append("\n")
        for (l in lines.drop(1)) sb.append(l.trimEnd()).append("\n")
    }

    /** Comments indented under the previous declaration belong above the blank lines that separate it from the next. */
    private fun commentsClosing(line: Int) {
        while (pending.isNotEmpty() && pending.first().line < line && pending.first().ownLine && pending.first().col > 1) writeComment(pending.removeFirst())
    }

    /**
     * Formats [file]. [comments] are the comments the lexer found in it ([nv.compiler.lexer.Lexer.comments]);
     * without them the output has none, since the syntax tree does not hold them.
     */
    fun format(file: SourceFile, comments: List<nv.compiler.lexer.Comment> = emptyList()): String {
        sb.clear()
        indentLevel = 0
        pending.clear(); pending.addAll(comments.sortedBy { it.line })
        // With the lexer's comments in hand every doc comment is among them, and is written from there,
        // where it stood and as it stood. Only without them is the one the parser kept all there is.
        docsArePending = comments.any { it.text.startsWith("/**") }
        trailing = null

        // Module declaration
        file.docComment?.takeIf { !docsArePending }?.let {
            val firstLine = (file.module?.span ?: file.imports.firstOrNull()?.span)?.start?.line ?: 0
            // Comments above the doc comment stay above it.
            while (pending.isNotEmpty() && pending.first().line < firstLine - it.lines().size) writeComment(pending.removeFirst())
            formatDocComment(it)
        }
        file.module?.let {
            comments(it.span.start.line)
            appendLine("module ${it.name.text}")
            appendLine("")
        }

        // Import declarations
        if (file.imports.isNotEmpty()) {
            for (imp in file.imports) {
                comments(imp.span.start.line)
                formatImport(imp)
            }
            appendLine("")
        }

        // Top-level declarations
        var first = true
        for (decl in file.declarations) {
            if (!first && !(decl is ExtendDecl && decl.inBody)) {
                commentsClosing(decl.span.start.line)
                if (isTypeDecl(decl)) {
                    appendLine("")
                    appendLine("")
                } else {
                    appendLine("")
                }
            }
            formatDecl(decl)
            first = false
        }

        // Comments after the last declaration
        trailing?.let { sb.append(it).append("\n"); trailing = null }
        while (pending.isNotEmpty()) writeComment(pending.removeFirst())

        // Trailing newline
        val result = sb.toString()
        return if (result.endsWith("\n")) result else result + "\n"
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    private fun appendLine(line: String) {
        if (line.isBlank()) {
            sb.append("\n")
        } else {
            sb.append(line.trimEnd())
            if (!holdTrailing) trailing?.let { sb.append("  ").append(it); trailing = null }
            sb.append("\n")
        }
    }

    private fun appendIndented(text: String) {
        appendLine("$indent$text")
    }

    private fun isTypeDecl(decl: Decl): Boolean = when (decl) {
        is ClassDecl, is StructDecl, is RecordDecl, is InterfaceDecl,
        is SealedClassDecl, is EnumDecl -> true
        else -> false
    }

    // ── Operators ─────────────────────────────────────────────────────────

    /** A symbol as this formatter writes it: the character, or its ASCII spelling (the table is `Symbols`). */
    private fun sym(kind: TokenKind) = Symbols.spell(kind, asciiMode)
    private fun arrow() = sym(TokenKind.ARROW)
    private fun neq()   = sym(TokenKind.NEQ)
    private fun leq()   = sym(TokenKind.LEQ)
    private fun geq()   = sym(TokenKind.GEQ)
    private fun and()   = sym(TokenKind.AND)
    private fun or()    = sym(TokenKind.OR)
    private fun not()   = sym(TokenKind.NOT)
    private fun intDiv() = sym(TokenKind.INT_DIV)

    // ── Declarations ──────────────────────────────────────────────────────

    private fun formatImport(imp: ImportDecl) {
        val pub = if (imp.isPub) "pub " else ""
        val alias = imp.alias?.let { " as $it" } ?: ""
        appendIndented("${pub}import ${imp.name.text}$alias")
    }

    private fun formatDecl(decl: Decl) {
        if (!(decl is ExtendDecl && decl.inBody)) comments(decl.span.start.line)
        when (decl) {
            is ModuleDecl      -> appendIndented("module ${decl.name.text}")
            is ImportDecl      -> formatImport(decl)
            is FunctionDecl    -> formatFunctionDecl(decl)
            is FunctionSignatureDecl -> formatFunctionSigDecl(decl)
            is ComputedPropertyDecl  -> formatComputedPropertyDecl(decl)
            is SubscriptDecl   -> formatSubscriptDecl(decl)
            is ClassDecl       -> formatClassDecl(decl)
            is StructDecl      -> formatStructDecl(decl)
            is RecordDecl      -> formatRecordDecl(decl)
            is InterfaceDecl   -> formatInterfaceDecl(decl)
            is SealedClassDecl -> formatSealedClassDecl(decl)
            is EnumDecl        -> formatEnumDecl(decl)
            is ExtendDecl      -> formatExtendDecl(decl)
            is TypeAliasDecl   -> formatTypeAliasDecl(decl)
            is InvariantDecl   -> appendIndented("invariant ${formatExpr(decl.condition)}")
            is RequiresDecl    -> appendIndented("requires ${formatExpr(decl.condition)}")
            is LawDecl         -> appendIndented(formatExpr(decl.claim))
            is LetDecl         -> formatLetDecl(decl)
            is VarDecl         -> formatVarDecl(decl)
            is FieldDecl       -> formatFieldDecl(decl)
            is AssocTypeDecl   -> {
                val bound = decl.bound?.let { ": ${formatType(it)}" } ?: ""
                appendIndented("type ${decl.name}$bound")
            }
            is InitBlock -> {
                appendIndented("init")
                indentLevel++
                for (stmt in decl.body) formatStmt(stmt)
                indentLevel--
            }
            is ConditionalCompilationBlock -> formatCCBlock(decl)
        }
    }

    private fun formatAnnotations(annotations: List<NvAnnotation>) {
        holdTrailing = true
        try { for (ann in annotations) appendIndented(formatAnnotation(ann)) } finally { holdTrailing = false }
    }

    private fun formatAnnotation(ann: NvAnnotation): String {
        if (ann.args.isEmpty()) return "@${ann.name}"
        val args = ann.args.joinToString(", ") { arg ->
            val prefix = arg.name?.let { "$it: " } ?: ""
            prefix + formatAnnotationArg(arg.value)
        }
        return "@${ann.name}($args)"
    }

    private fun formatAnnotationArg(v: AnnotationArgValue): String = when (v) {
        is AnnotationStrValue   -> "\"${v.value}\""
        is AnnotationBoolValue  -> v.value.toString()
        is AnnotationIdentValue -> v.name.text
        is AnnotationIntValue   -> v.text
    }

    private var docsArePending = false

    private fun formatDocComment(doc: String?) {
        doc ?: return
        if (docsArePending) return
        holdTrailing = true
        try { writeDocComment(doc) } finally { holdTrailing = false }
    }

    private fun writeDocComment(doc: String) {
        // The text as it stands between the marks: each line may begin with the ` * ` of the comment's
        // margin, which is not part of it. What follows the margin keeps its indentation (an example).
        val lines = doc.lines().map { line ->
            val t = line.trimStart()
            (if (t.startsWith("*")) t.drop(1).removePrefix(" ") else t).trimEnd()
        }.dropWhile { it.isEmpty() }.dropLastWhile { it.isEmpty() }
        if (lines.size <= 1) {
            appendIndented("/** ${lines.firstOrNull()?.trim() ?: ""} */")
        } else {
            appendIndented("/**")
            for (line in lines) {
                if (line.isEmpty()) appendIndented(" *")
                else appendIndented(" * $line")
            }
            appendIndented(" */")
        }
    }

    private fun formatVisibility(vis: Visibility): String = when (vis) {
        Visibility.PUBLIC       -> "pub "
        Visibility.PACKAGE      -> "pub(pkg) "
        Visibility.FILE_PRIVATE -> ""
    }

    private fun formatTypeParams(tps: List<TypeParam>): String {
        if (tps.isEmpty()) return ""
        return "<${tps.joinToString(", ") { tp ->
            val bound = tp.bound?.let { ": ${formatType(it)}" } ?: ""
            "${tp.name}$bound"
        }}>"
    }

    private fun formatWhereClause(wc: List<WhereConstraint>): String {
        if (wc.isEmpty()) return ""
        return " where ${wc.joinToString(", ") { "${it.typeName.text}: ${formatType(it.bound)}" }}"
    }

    private fun formatConstructorParams(params: List<ConstructorParam>): String {
        if (params.isEmpty()) return ""
        return "(${params.joinToString(", ") { cp ->
            val vis = formatVisibility(cp.visibility)
            val default = cp.default?.let { " = ${formatExpr(it)}" } ?: ""
            "${vis}${cp.name}: ${formatType(cp.type)}${default}"
        }})"
    }

    private fun formatParams(params: List<Param>): String {
        if (params.isEmpty()) return "()"
        return "(${params.joinToString(", ") { p ->
            val vararg = if (p.isVariadic) "..." else ""
            val default = p.default?.let { " = ${formatExpr(it)}" } ?: ""
            "${p.name}: ${formatType(p.type)}${vararg}${default}"
        }})"
    }

    private fun formatSuperTypes(types: List<TypeNode>, delegations: List<Pair<TypeNode, Expr>> = emptyList()): String {
        if (types.isEmpty()) return ""
        return " : " + types.joinToString(", ") { t ->
            val by = delegations.firstOrNull { it.first == t }?.second
            formatType(t) + (if (by != null) " by ${formatExpr(by)}" else "")
        }
    }

    // ── Function declarations ─────────────────────────────────────────────

    private fun formatFunctionDecl(decl: FunctionDecl) {
        formatDocComment(decl.docComment)
        // `static fn` reaches the tree as an annotation; it is written back as the word.
        formatAnnotations(decl.annotations.filter { it.name != "static" && it.name != "override" && it.name != "pure" })
        val vis = formatVisibility(decl.visibility)
        val static = (if (decl.annotations.any { it.name == "pure" }) "pure " else "") +
            (if (decl.annotations.any { it.name == "static" }) "static " else "") +
            (if (decl.annotations.any { it.name == "override" }) "override " else "")
        val tps = formatTypeParams(decl.typeParams)
        val params = formatParams(decl.params)
        val ret = decl.returnType?.let { " ${arrow()} ${formatType(it)}" } ?: ""
        val throws = decl.throwsType?.let { " throws ${formatType(it)}" } ?: ""
        appendIndented("${vis}${static}fn ${decl.name}${tps}${params}${ret}${throws}")
        indentLevel++
        for (c in decl.requires) { comments(c.span.start.line); appendIndented("requires ${formatExpr(c.condition)}") }
        for (c in decl.ensures) { comments(c.span.start.line); appendIndented("ensures ${formatExpr(c.condition)}") }
        for (x in decl.examples) formatExample(x)
        for (stmt in decl.body) formatStmt(stmt)
        indentLevel--
    }

    private fun formatExample(x: Example) {
        comments(x.span.start.line)
        if (x.setup.isEmpty()) { appendIndented("example ${formatExpr(x.condition)}"); return }
        appendIndented("example")
        indentLevel++
        for (s in x.setup) formatStmt(s)
        comments(x.condition.span.start.line)
        appendIndented(formatExpr(x.condition))
        indentLevel--
    }

    private fun formatFunctionSigDecl(decl: FunctionSignatureDecl) {
        formatAnnotations(decl.annotations.filter { it.name != "pure" })
        val vis = formatVisibility(decl.visibility) + (if (decl.annotations.any { it.name == "pure" }) "pure " else "")
        val tps = formatTypeParams(decl.typeParams)
        val params = formatParams(decl.params)
        val ret = decl.returnType?.let { " ${arrow()} ${formatType(it)}" } ?: ""
        val throws = decl.throwsType?.let { " throws ${formatType(it)}" } ?: ""
        appendIndented("${vis}fn ${decl.name}${tps}${params}${ret}${throws}")
        indentLevel++
        for (c in decl.requires) { comments(c.span.start.line); appendIndented("requires ${formatExpr(c.condition)}") }
        for (c in decl.ensures) { comments(c.span.start.line); appendIndented("ensures ${formatExpr(c.condition)}") }
        for (x in decl.examples) formatExample(x)
        indentLevel--
    }

    private fun formatComputedPropertyDecl(decl: ComputedPropertyDecl) {
        // `model → T` is a line of its own kind: no `fn`, and no visibility to write.
        val isModel = decl.annotations.any { it.name == "model" }
        val words = setOf("model", "pure", "static", "override")
        formatAnnotations(decl.annotations.filter { it.name !in words })
        val vis = formatVisibility(decl.visibility) + listOf("pure", "static", "override").filter { w -> decl.annotations.any { it.name == w } }.joinToString("") { "$it " }
        appendIndented(if (isModel) "model ${arrow()} ${formatType(decl.returnType)}" else "${vis}fn ${decl.name} ${arrow()} ${formatType(decl.returnType)}")
        indentLevel++
        if (decl.setter != null) {
            appendIndented("get")
            indentLevel++
            formatClauses(decl.requires, decl.ensures, decl.examples)
            for (stmt in decl.getter) formatStmt(stmt)
            indentLevel--
            appendIndented("set(${decl.setter.paramName})")
            indentLevel++
            formatClauses(decl.setter.requires, decl.setter.ensures, emptyList())
            for (stmt in decl.setter.body) formatStmt(stmt)
            indentLevel--
        } else {
            formatClauses(decl.requires, decl.ensures, decl.examples)
            for (stmt in decl.getter) formatStmt(stmt)
        }
        indentLevel--
    }

    private fun formatClauses(requires: List<Contract>, ensures: List<Contract>, examples: List<Example>) {
        for (c in requires) { comments(c.span.start.line); appendIndented("requires ${formatExpr(c.condition)}") }
        for (c in ensures) { comments(c.span.start.line); appendIndented("ensures ${formatExpr(c.condition)}") }
        for (x in examples) formatExample(x)
    }

    private fun formatSubscriptDecl(decl: SubscriptDecl) {
        val words = setOf("pure", "override")
        formatAnnotations(decl.annotations.filter { it.name !in words })
        val vis = formatVisibility(decl.visibility) + listOf("pure", "override").filter { w -> decl.annotations.any { it.name == w } }.joinToString("") { "$it " }
        val params = formatParams(decl.params + listOfNotNull(decl.setterValueParam))
        val ret = decl.returnType?.let { " ${arrow()} ${formatType(it)}" } ?: ""
        if (decl.isSetter) {
            appendIndented("${vis}fn []=${params}${ret}")
        } else {
            appendIndented("${vis}fn []${params}${ret}")
        }
        indentLevel++
        formatClauses(decl.requires, decl.ensures, decl.examples)
        for (stmt in decl.body) formatStmt(stmt)
        indentLevel--
    }

    // ── Type declarations ─────────────────────────────────────────────────

    private fun formatClassDecl(decl: ClassDecl) {
        formatDocComment(decl.docComment)
        formatAnnotations(decl.annotations)
        val vis = formatVisibility(decl.visibility)
        val tps = formatTypeParams(decl.typeParams)
        val ctor = formatConstructorParams(decl.constructorParams)
        val supers = formatSuperTypes(decl.superTypes, decl.delegations)
        val where = formatWhereClause(decl.whereClause)
        appendIndented("${vis}class ${decl.name}${tps}${ctor}${supers}${where}")
        indentLevel++
        var first = true
        for (m in decl.members) {
            if (!first) {
                if (isTypeDecl(m)) appendLine("")
            }
            formatDecl(m)
            first = false
        }
        indentLevel--
    }

    private fun formatStructDecl(decl: StructDecl) {
        formatDocComment(decl.docComment)
        formatAnnotations(decl.annotations)
        val vis = formatVisibility(decl.visibility)
        val tps = formatTypeParams(decl.typeParams)
        val ctor = formatConstructorParams(decl.constructorParams)
        val supers = formatSuperTypes(decl.superTypes)
        val where = formatWhereClause(decl.whereClause)
        appendIndented("${vis}struct ${decl.name}${tps}${ctor}${supers}${where}")
        indentLevel++
        for (m in decl.members) formatDecl(m)
        indentLevel--
    }

    private fun formatRecordDecl(decl: RecordDecl) {
        formatDocComment(decl.docComment)
        formatAnnotations(decl.annotations)
        val vis = formatVisibility(decl.visibility)
        val tps = formatTypeParams(decl.typeParams)
        val ctor = formatConstructorParams(decl.constructorParams)
        val supers = formatSuperTypes(decl.superTypes)
        val where = formatWhereClause(decl.whereClause)
        appendIndented("${vis}record ${decl.name}${tps}${ctor}${supers}${where}")
        indentLevel++
        for (m in decl.members) formatDecl(m)
        indentLevel--
    }

    private fun formatInterfaceDecl(decl: InterfaceDecl) {
        formatDocComment(decl.docComment)
        formatAnnotations(decl.annotations)
        val vis = formatVisibility(decl.visibility)
        val tps = formatTypeParams(decl.typeParams)
        val supers = formatSuperTypes(decl.superTypes)
        val where = formatWhereClause(decl.whereClause)
        appendIndented("${vis}interface ${decl.name}${tps}${supers}${where}")
        indentLevel++
        for (m in decl.members) formatDecl(m)
        indentLevel--
    }

    private fun formatSealedClassDecl(decl: SealedClassDecl) {
        formatDocComment(decl.docComment)
        formatAnnotations(decl.annotations)
        val vis = formatVisibility(decl.visibility)
        val tps = formatTypeParams(decl.typeParams)
        val supers = formatSuperTypes(decl.superTypes)
        appendIndented("${vis}sealed class ${decl.name}${tps}${supers}")
        indentLevel++
        for (v in decl.variants) {
            comments(v.span.start.line)
            val params = if (v.params.isEmpty()) "" else formatConstructorParams(v.params)
            appendIndented("${v.name}${params}")
        }
        indentLevel--
    }

    private fun formatEnumDecl(decl: EnumDecl) {
        formatDocComment(decl.docComment)
        formatAnnotations(decl.annotations)
        val vis = formatVisibility(decl.visibility)
        val rawType = decl.rawType?.let { ": ${formatType(it)}" } ?: ""
        appendIndented("${vis}enum ${decl.name}${rawType}")
        indentLevel++
        for (case in decl.cases) {
            comments(case.span.start.line)
            val raw = case.rawValue?.let { " = ${formatExpr(it)}" } ?: ""
            val assoc = if (case.associatedParams.isEmpty()) "" else formatConstructorParams(case.associatedParams)
            appendIndented("${case.name}${assoc}${raw}")
        }
        indentLevel--
    }

    private fun formatExtendDecl(decl: ExtendDecl) {
        // The methods in the body of a sealed class: under its variants, as they were written.
        if (decl.inBody) {
            indentLevel++
            for (m in decl.members) { appendLine(""); formatDecl(m) }
            indentLevel--
            return
        }
        val target = formatType(decl.target)
        val confs = if (decl.conformances.isEmpty()) "" else " : ${decl.conformances.joinToString(", ") { formatType(it) }}"
        val where = formatWhereClause(decl.whereClause)
        appendIndented("extend ${target}${confs}${where}")
        indentLevel++
        var first = true
        for (m in decl.members) {
            if (!first) appendLine("")
            formatDecl(m)
            first = false
        }
        indentLevel--
    }

    private fun formatTypeAliasDecl(decl: TypeAliasDecl) {
        formatAnnotations(decl.annotations)
        val vis = formatVisibility(decl.visibility)
        val tps = formatTypeParams(decl.typeParams)
        appendIndented("${vis}type ${decl.name}${tps} = ${formatType(decl.aliasedType)}")
    }

    private fun formatLetDecl(decl: LetDecl) {
        formatAnnotations(decl.annotations)
        val vis = formatVisibility(decl.visibility)
        val weak = if (decl.isWeak) "weak " else ""
        val typeAnn = decl.typeAnnotation?.let { ": ${formatType(it)}" } ?: ""
        val init = decl.initializer?.let { " = ${formatExpr(it)}" } ?: ""
        appendIndented("${vis}${weak}let ${decl.name}${typeAnn}${init}")
    }

    private fun formatVarDecl(decl: VarDecl) {
        formatAnnotations(decl.annotations)
        val vis = formatVisibility(decl.visibility)
        val weak = if (decl.isWeak) "weak " else ""
        val typeAnn = decl.typeAnnotation?.let { ": ${formatType(it)}" } ?: ""
        val init = decl.initializer?.let { " = ${formatExpr(it)}" } ?: ""
        appendIndented("${vis}${weak}var ${decl.name}${typeAnn}${init}")
    }

    private fun formatFieldDecl(decl: FieldDecl) {
        formatAnnotations(decl.annotations)
        val vis = formatVisibility(decl.visibility)
        val weak = if (decl.isWeak) "weak " else ""
        val kw = if (decl.isMutable) "var" else "let"
        val init = decl.initializer?.let { " = ${formatExpr(it)}" } ?: ""
        appendIndented("${vis}${weak}${kw} ${decl.name}: ${formatType(decl.typeAnnotation)}${init}")
    }

    private fun formatCCBlock(decl: ConditionalCompilationBlock) {
        val pred = formatCCPredicate(decl.predicate)
        appendIndented("@if($pred)")
        indentLevel++
        for (d in decl.thenDecls) formatDecl(d)
        indentLevel--
        if (decl.elseDecls.isNotEmpty()) {
            appendIndented("@else")
            indentLevel++
            for (d in decl.elseDecls) formatDecl(d)
            indentLevel--
        }
    }

    private fun formatCCPredicate(pred: CCPredicate): String = when (pred) {
        is CCPlatform -> "platform == \"${pred.platform}\""
        is CCArch     -> "arch == \"${pred.arch}\""
        is CCDebug    -> "debug"
        is CCRelease  -> "release"
        is CCFeature  -> "feature(\"${pred.feature}\")"
    }

    // ── Types ─────────────────────────────────────────────────────────────

    private fun formatType(type: TypeNode): String = when (type) {
        is NamedTypeNode -> {
            val targs = if (type.typeArgs.isEmpty()) "" else "<${type.typeArgs.joinToString(", ") { formatType(it) }}>"
            "${type.name.text}${targs}"
        }
        is NullableTypeNode -> "${formatType(type.inner)}${"?".repeat(type.depth)}"
        is ArrayTypeNode    -> "[${formatType(type.element)}]"
        is MatrixTypeNode   -> "[[${formatType(type.element)}]]"
        is MapTypeNode      -> "[${formatType(type.key)}: ${formatType(type.value)}]"
        is TupleTypeNode    -> {
            val fields = type.fields.joinToString(", ") { f ->
                val name = f.name?.let { "$it: " } ?: ""
                "$name${formatType(f.type)}"
            }
            "($fields)"
        }
        is FnTypeNode -> {
            val params = type.paramTypes.joinToString(", ") { formatType(it) }
            "(${params}) ${arrow()} ${formatType(type.returnType)}"
        }
        is PtrTypeNode -> "ptr<${formatType(type.inner)}>"
    }

    // ── Statements ────────────────────────────────────────────────────────

    private fun formatStmt(stmt: Stmt) {
        comments(stmt.span.start.line)
        when (stmt) {
            is LetStmt -> {
                val weak = if (stmt.isWeak) "weak " else ""
                val binding = formatBinding(stmt.binding)
                val typeAnn = stmt.typeAnnotation?.let { ": ${formatType(it)}" } ?: ""
                if (appendWithSpawnBlock("${weak}let ${binding}${typeAnn} = ", stmt.initializer)) return
                val init = stmt.initializer?.let { " = ${formatExpr(it)}" } ?: ""
                appendIndented("${weak}let ${binding}${typeAnn}${init}")
            }
            is VarStmt -> {
                val weak = if (stmt.isWeak) "weak " else ""
                val binding = formatBinding(stmt.binding)
                val typeAnn = stmt.typeAnnotation?.let { ": ${formatType(it)}" } ?: ""
                if (appendWithSpawnBlock("${weak}var ${binding}${typeAnn} = ", stmt.initializer)) return
                val init = stmt.initializer?.let { " = ${formatExpr(it)}" } ?: ""
                appendIndented("${weak}var ${binding}${typeAnn}${init}")
            }
            is ReturnStmt -> {
                if (appendWithSpawnBlock("${arrow()} ", stmt.value)) return
                // `→` alone gives nothing back and is an error: a function that returns nothing is left with `return`.
                appendIndented(stmt.value?.let { "${arrow()} ${formatExpr(it)}" } ?: "return")
            }
            is IfStmt      -> formatIfStmt(stmt)
            is GuardLetStmt -> {
                val typeAnn = stmt.typeAnnotation?.let { ": ${formatType(it)}" } ?: ""
                appendIndented("guard let ${stmt.name}${typeAnn} = ${formatExpr(stmt.value)} else")
                indentLevel++
                for (s in stmt.elseBody) formatStmt(s)
                indentLevel--
            }
            is ForStmt -> {
                val label = stmt.label?.let { "@$it " } ?: ""
                appendIndented("${label}for ${formatBinding(stmt.binding)} in ${formatExpr(stmt.iterable)}${stmt.guard?.let { " if ${formatExpr(it)}" } ?: ""}")
                indentLevel++
                for (c in stmt.invariants) { comments(c.span.start.line); appendIndented("invariant ${formatExpr(c.condition)}") }
                for (s in stmt.body) formatStmt(s)
                indentLevel--
            }
            is WhileStmt -> {
                val label = stmt.label?.let { "@$it " } ?: ""
                appendIndented("${label}while ${formatExpr(stmt.condition)}")
                indentLevel++
                for (c in stmt.invariants) { comments(c.span.start.line); appendIndented("invariant ${formatExpr(c.condition)}") }
                stmt.decreases?.let { c -> comments(c.span.start.line); appendIndented("decreases ${formatExpr(c.condition)}") }
                for (s in stmt.body) formatStmt(s)
                indentLevel--
            }
            is MatchStmt -> formatMatchExprLines(stmt.expr)
            is AssertStmt -> appendIndented("assert ${formatExpr(stmt.condition)}")
            is DeferStmt -> {
                when (val body = stmt.body) {
                    is SingleStmtDefer -> appendIndented("defer ${formatStmtInline(body.stmt)}")
                    is BlockDefer -> {
                        appendIndented("defer")
                        indentLevel++
                        for (s in body.stmts) formatStmt(s)
                        indentLevel--
                    }
                }
            }
            is ThrowStmt  -> appendIndented("throw ${formatExpr(stmt.expr)}")
            is SpawnBlockStmt -> {
                val caps = if (stmt.captureList.isEmpty()) "" else
                    "[${stmt.captureList.joinToString(", ") { if (it.isCopy) "copy ${it.name}" else it.name }}]"
                appendIndented("spawn $caps".trimEnd())
                indentLevel++
                for (s in stmt.body) formatStmt(s)
                indentLevel--
            }
            is SpawnStmt  -> appendIndented("spawn ${formatExpr(stmt.expr)}")
            is ParallelStmt -> {
                appendIndented("parallel")
                indentLevel++
                for (s in stmt.body) formatStmt(s)
                indentLevel--
            }
            is SelectStmt -> {
                appendIndented("select")
                indentLevel++
                for (arm in stmt.arms) {
                    comments(arm.span.start.line)
                    when (arm) {
                        is ReceiveSelectArm -> {
                            appendIndented("${arm.binding ?: "_"} from ${formatExpr(arm.channel)}:")
                            indentLevel++
                            for (s in arm.body) formatStmt(s)
                            indentLevel--
                        }
                        is AfterSelectArm -> {
                            val dur = formatDuration(arm.duration)
                            appendIndented("after $dur:")
                            indentLevel++
                            for (s in arm.body) formatStmt(s)
                            indentLevel--
                        }
                        is DefaultSelectArm -> {
                            appendIndented("default:")
                            indentLevel++
                            for (s in arm.body) formatStmt(s)
                            indentLevel--
                        }
                    }
                }
                indentLevel--
            }
            is BreakStmt    -> appendIndented("break${stmt.label?.let { " @$it" } ?: ""}")
            is ContinueStmt -> appendIndented("continue${stmt.label?.let { " @$it" } ?: ""}")
            is YieldStmt    -> appendIndented("yield ${formatExpr(stmt.expr)}")
            is UnsafeBlock  -> {
                appendIndented("unsafe")
                indentLevel++
                for (s in stmt.stmts) formatStmt(s)
                indentLevel--
            }
            is AsmStmt -> {
                val feats = if (stmt.features.isEmpty()) "" else ", ${stmt.features.joinToString(", ")}"
                appendIndented("@asm[${stmt.arch}${feats}]")
                indentLevel++
                for (instr in stmt.instructions) appendIndented("\"$instr\"")
                if (stmt.clobbers.isNotEmpty()) {
                    appendIndented("clobbers: [${stmt.clobbers.joinToString(", ") { "\"$it\"" }}]")
                }
                indentLevel--
            }
            is BytesStmt -> {
                val hex = stmt.bytes.joinToString(", ") { "0x${it.toString(16).padStart(2, '0')}" }
                appendIndented("@bytes[${stmt.arch}] $hex")
            }
            is CBlockStmt -> {
                appendIndented("@c")
                indentLevel++
                for (line in stmt.lines) appendIndented(line)
                indentLevel--
            }
            is CppBlockStmt -> {
                appendIndented("@cpp")
                indentLevel++
                for (line in stmt.lines) appendIndented(line)
                indentLevel--
            }
            is AssignStmt -> {
                val op = formatAssignOp(stmt.op)
                if (appendWithSpawnBlock("${formatExpr(stmt.target)} $op ", stmt.value)) return
                appendIndented("${formatExpr(stmt.target)} $op ${formatExpr(stmt.value)}")
            }
            is ExprStmt -> appendIndented(formatExpr(stmt.expr))
        }
    }

    /**
     * `prefix spawn [captures]` followed by an indented block, when [value] is the block form of
     * spawn. Returns false, writing nothing, for any other value.
     */
    private fun appendWithSpawnBlock(prefix: String, value: Expr?): Boolean {
        // A match as the value: its arms are the lines below, as for a match that is a statement.
        if (value is MatchExpr) { formatMatchExprLines(value, prefix); return true }
        val lambda = (value as? SpawnExpr)?.expr as? LambdaExpr ?: return false
        val body = lambda.body as? BlockLambdaBody ?: return false
        if (lambda.params.isNotEmpty()) return false
        val caps = if (lambda.captureList.isEmpty()) "" else
            " [${lambda.captureList.joinToString(", ") { if (it.isCopy) "copy ${it.name}" else it.name }}]"
        appendIndented("${prefix}spawn${caps}")
        indentLevel++
        for (s in body.stmts) formatStmt(s)
        indentLevel--
        return true
    }

    private fun formatStmtInline(stmt: Stmt): String {
        // For simple stmts that fit on one line; used by defer
        return when (stmt) {
            is ReturnStmt -> stmt.value?.let { "${arrow()} ${formatExpr(it)}" } ?: "return"
            is ExprStmt   -> formatExpr(stmt.expr)
            is BreakStmt  -> "break${stmt.label?.let { " @$it" } ?: ""}"
            is ContinueStmt -> "continue${stmt.label?.let { " @$it" } ?: ""}"
            is ThrowStmt  -> "throw ${formatExpr(stmt.expr)}"
            else -> { formatStmt(stmt); "" }
        }
    }

    private fun formatIfStmt(stmt: IfStmt) {
        val letBind = stmt.letBinding?.let {
            val typeAnn = it.typeAnnotation?.let { t -> ": ${formatType(t)}" } ?: ""
            "let ${it.name}${typeAnn} = "
        } ?: ""
        appendIndented("if ${letBind}${formatExpr(stmt.condition)}")
        indentLevel++
        for (s in stmt.thenBody) formatStmt(s)
        indentLevel--
        for (clause in stmt.elseIfClauses) {
            comments(clause.span.start.line)
            val clauseBind = clause.letBinding?.let {
                val typeAnn = it.typeAnnotation?.let { t -> ": ${formatType(t)}" } ?: ""
                "let ${it.name}${typeAnn} = "
            } ?: ""
            appendIndented("else if ${clauseBind}${formatExpr(clause.condition)}")
            indentLevel++
            for (s in clause.body) formatStmt(s)
            indentLevel--
        }
        stmt.elseBody?.let { eb ->
            appendIndented("else")
            indentLevel++
            for (s in eb) formatStmt(s)
            indentLevel--
        }
    }

    private fun formatMatchExprLines(expr: MatchExpr, prefix: String = "") {
        appendIndented("${prefix}match ${formatExpr(expr.subject)}")
        indentLevel++
        for (arm in expr.arms) {
            comments(arm.span.start.line)
            val guard = arm.guard?.let { " if ${formatExpr(it)}" } ?: ""
            val pat = formatPattern(arm.pattern)
            when (val body = arm.body) {
                is ExprMatchArmBody  -> appendIndented("${pat}:${guard} ${arrow()} ${formatExpr(body.expr)}")
                is BlockMatchArmBody -> {
                    // An arm written on one line stays on one: `1: print("one")`, `"TL": leading = n[0]`.
                    val only = body.stmts.singleOrNull()?.takeIf { it.span.start.line == arm.pattern.span.start.line }
                    val inline = when (only) {
                        is ExprStmt, is BreakStmt, is ContinueStmt, is ThrowStmt -> formatStmtInline(only)
                        is ReturnStmt -> if (only.value == null) "return" else null
                        is AssignStmt -> "${formatExpr(only.target)} ${formatAssignOp(only.op)} ${formatExpr(only.value)}"
                        else -> null
                    }
                    if (inline != null && "{ ... }" !in inline) { appendIndented("${pat}:${guard} $inline"); continue }
                    appendIndented("${pat}:${guard}")
                    indentLevel++
                    for (s in body.stmts) formatStmt(s)
                    indentLevel--
                }
            }
        }
        indentLevel--
    }

    private fun formatDuration(d: DurationLit): String {
        val unit = when (d.unit) {
            DurationUnit.MS -> "ms"
            DurationUnit.S  -> "s"
            DurationUnit.M  -> "m"
            DurationUnit.H  -> "h"
        }
        return "${d.amount}${unit}"
    }

    private fun formatAssignOp(op: AssignOp): String = when (op) {
        AssignOp.ASSIGN         -> "="
        AssignOp.PLUS_ASSIGN    -> "+="
        AssignOp.MINUS_ASSIGN   -> "-="
        AssignOp.STAR_ASSIGN    -> "*="
        AssignOp.SLASH_ASSIGN   -> "/="
        AssignOp.INT_DIV_ASSIGN -> "${intDiv()}="
        AssignOp.MOD_ASSIGN     -> "%="
        AssignOp.AMP_ASSIGN     -> "&="
        AssignOp.PIPE_ASSIGN    -> "|="
        AssignOp.XOR_ASSIGN     -> sym(TokenKind.XOR_OP) + "="
        AssignOp.LSHIFT_ASSIGN  -> "<<="
        AssignOp.RSHIFT_ASSIGN  -> ">>="
    }

    // ── Expressions ───────────────────────────────────────────────────────

    /** An expression on one line, as it is quoted in the message of a failed contract or claim. */
    fun expression(expr: Expr): String = formatExpr(expr)

    /** A loop or quantifier binding: `x` or `(a, b)`. */
    fun binding(binding: Binding): String = formatBinding(binding)

    private fun formatExpr(expr: Expr): String = when (expr) {
        is IntLitExpr   -> expr.text
        is FloatLitExpr -> expr.text
        is BoolLitExpr  -> expr.value.toString()
        is NilExpr      -> "nil"
        is CharLitExpr  -> expr.text
        is RawStringExpr -> expr.text
        is ConstPiExpr  -> sym(TokenKind.CONST_PI)
        is ConstInfExpr -> sym(TokenKind.CONST_INF)
        is ConstEExpr   -> sym(TokenKind.CONST_E)
        is IdentExpr    -> expr.name
        is WildcardExpr -> "_"
        is ParenExpr    -> "(${formatExpr(expr.inner)})"
        // After the arrow of the name a second arrow would not read: the way out is written with the word.
        is NamedErrorExpr -> "${expr.name} ${arrow()} " + (((expr.body as? JumpExpr)?.stmt as? ReturnStmt)?.let { r -> "return" + (r.value?.let { " " + formatExpr(it) } ?: "") } ?: formatExpr(expr.body))
        is JumpExpr     -> when (val j = expr.stmt) {
            is ReturnStmt -> j.value?.let { "${sym(TokenKind.ARROW)} ${formatExpr(it)}" } ?: "return"
            is BreakStmt -> "break" + (j.label?.let { " @$it" } ?: "")
            is ContinueStmt -> "continue" + (j.label?.let { " @$it" } ?: "")
            is ThrowStmt -> "throw ${formatExpr(j.expr)}"
            else -> error("not a jump")
        }

        is InterpolatedStringExpr -> {
            val parts = expr.parts.joinToString("") { part ->
                when (part) {
                    is StringTextPart          -> part.text
                    is StringInterpolationPart -> {
                        val fmt = part.formatSpec?.let { ":$it" } ?: ""
                        "{${formatExpr(part.expr)}${fmt}}"
                    }
                }
            }
            "\"$parts\""
        }

        is ChainedCompareExpr -> expr.operands.mapIndexed { i, o -> (if (i > 0) formatBinaryOp(expr.ops[i - 1]) + " " else "") + formatExpr(o) }.joinToString(" ")
        is BinaryExpr -> {
            val op = formatBinaryOp(expr.op)
            "${formatExprParenIfNeeded(expr.left, expr)} $op ${formatExprParenIfNeeded(expr.right, expr)}"
        }
        is UnaryExpr -> when (expr.op) {
            UnaryOp.NEGATE  -> "-${formatExprParenIfNeeded(expr.operand, expr)}"
            UnaryOp.NOT     -> "${not()}${formatExprParenIfNeeded(expr.operand, expr)}"
            UnaryOp.BIT_NOT -> "~${formatExprParenIfNeeded(expr.operand, expr)}"
        }

        is MemberAccessExpr -> "${formatExpr(expr.receiver)}.${expr.member}"
        is SafeNavExpr      -> "${formatExpr(expr.receiver)}?.${expr.member}"
        is CallExpr -> {
            val callee = formatExpr(expr.callee)
            val args = expr.args.joinToString(", ") { arg ->
                val name = arg.name?.let { "$it: " } ?: ""
                "$name${formatExpr(arg.expr)}"
            }
            val trailing = expr.trailingLambda?.let { " ${formatTrailingLambda(it)}" } ?: ""
            val typeArgs = if (expr.typeArgs.isEmpty()) "" else expr.typeArgs.joinToString(", ", "<", ">") { formatType(it) }
            // A lambda that is the only argument stands without the empty brackets: `xs.map { x → x * 2 }`.
            if (expr.trailingLambda != null && expr.args.isEmpty() && typeArgs.isEmpty()) "${callee}${trailing}" else "${callee}${typeArgs}(${args})${trailing}"
        }
        is IndexExpr -> {
            val indices = expr.indices.joinToString(", ") { idx ->
                when {
                    idx.isStar -> "*"
                    idx.expr != null -> formatExpr(idx.expr)
                    else -> ""
                }
            }
            "${formatExpr(expr.receiver)}[${indices}]"
        }
        is ResultPropagateExpr -> "${formatExpr(expr.operand)}?"
        is ForceUnwrapExpr     -> "${formatExpr(expr.operand)}!"
        is TypeTestExpr  -> "${formatExpr(expr.operand)} is ${formatType(expr.type)}"
        is SafeCastExpr  -> "${formatExpr(expr.operand)} as? ${formatType(expr.type)}"
        is ForceCastExpr -> "${formatExpr(expr.operand)} as! ${formatType(expr.type)}"
        is SpawnExpr     -> "spawn ${formatExpr(expr.expr)}"
        is ParExpr       -> "${formatExpr(expr.iterable)} ${if (expr.gpu) "gpu" else "par"}"

        is InlineIfExpr -> {
            val sb2 = StringBuilder()
            sb2.append("if ${formatExpr(expr.condition)} then ${formatExpr(expr.thenExpr)}")
            for (c in expr.elseIfClauses) {
                sb2.append(" else if ${formatExpr(c.condition)} then ${formatExpr(c.thenExpr)}")
            }
            sb2.append(" else ${formatExpr(expr.elseExpr)}")
            sb2.toString()
        }

        is ArrayLiteralExpr -> expr.elements.joinToString(", ") { formatExpr(it) }.let { if (expr.these) "{$it}" else "[$it]" }
        is MapLiteralExpr   -> "[${expr.entries.joinToString(", ") { "${formatExpr(it.key)}: ${formatExpr(it.value)}" }}]"
        is EmptyMapExpr     -> "[:]"
        is TupleLiteralExpr -> "(${expr.elements.joinToString(", ") { formatExpr(it) }})"

        is RangeExpr -> {
            val (open, close) = when (expr.kind) {
                RangeKind.CLOSED         -> Pair("[", "]")
                RangeKind.HALF_OPEN_RIGHT -> Pair("[", "[")
                RangeKind.OPEN           -> Pair("]", "[")
                RangeKind.HALF_OPEN_LEFT -> Pair("]", "]")
            }
            "${open}${formatExpr(expr.start)}, ${formatExpr(expr.end)}${close}"
        }

        is ListComprehensionExpr -> {
            val gens = expr.generators.joinToString(" ") { g ->
                "for ${formatBinding(g.binding)} in ${formatExpr(g.iterable)}${g.guard?.let { " if ${formatExpr(it)}" } ?: ""}"
            }
            val guard = expr.guard?.let { " if ${formatExpr(it)}" } ?: ""
            val key = expr.key?.let { "${formatExpr(it)}: " } ?: ""
            "[$key${formatExpr(expr.body)} ${gens}${guard}]"
        }

        is QuantifierExpr -> {
            val opStr = when (expr.op) {
                QuantifierOp.FORALL  -> sym(TokenKind.FORALL)
                QuantifierOp.EXISTS  -> sym(TokenKind.EXISTS)
                QuantifierOp.SUM     -> sym(TokenKind.SUM)
                QuantifierOp.PRODUCT -> sym(TokenKind.PRODUCT)
            }
            val bindPart = if (expr.binding != null && expr.iterable != null) {
                " ${formatBinding(expr.binding)} ${sym(TokenKind.ELEM_OF)} ${formatExpr(expr.iterable)}${expr.guard?.let { " if ${formatExpr(it)}" } ?: ""}:"
            } else ""
            val body = when (val b = expr.body) {
                is InlineQuantifierBody -> " ${formatExpr(b.expr)}"
                // `sum xs` would read as two names, so in ASCII the short form is written out.
                is BareIterableBody     -> if (asciiMode && bindPart.isEmpty()) " x in ${formatExpr(b.iterable)}: x"
                                           else " ${formatExpr(b.iterable)}"
                is BlockQuantifierBody  -> " { ... }" // inline repr
            }
            "${opStr}${bindPart}${body}"
        }

        is MatchExpr -> {
            // Inline match not typical but handled
            "match ${formatExpr(expr.subject)} { ... }"
        }

        is LambdaExpr -> formatLambdaInline(expr)

        is BuilderCallExpr -> {
            // Format as canonical multi-line builder block
            val fieldIndent = "$indent    "
            val lines = expr.assignments.joinToString("\n") { p ->
                "$fieldIndent${p.first} = ${formatExpr(p.second)}"
            }
            "${expr.typeName}.build\n$lines"
        }
    }

    /**
     * A lambda after the brackets of a call, in braces: on one line where its body is an expression, and
     * with its statements on the lines below, indented under the line the brace is on, where it is a block.
     */
    private fun formatTrailingLambda(expr: LambdaExpr): String {
        val head = formatLambdaInline(expr.copy(body = ExprLambdaBody(expr.span, NilExpr(expr.span))), trailing = true).removeSuffix("nil").trimEnd()
        val params = if (expr.params.isEmpty()) "" else " $head"
        val body = expr.body
        if (body is ExprLambdaBody) return if (expr.params.isEmpty()) "{ ${formatExpr(body.expr)} }" else "{ ${head} ${formatExpr(body.expr)} }"
        // The statements are written as any block is, and taken back out of what was written, so that they are part of this expression.
        val mark = sb.length
        val kept = trailing
        trailing = null
        indentLevel++
        for (s in (body as BlockLambdaBody).stmts) formatStmt(s)
        trailing?.let { sb.append(indent).append(it).append("\n"); trailing = null }
        indentLevel--
        trailing = kept
        val lines = sb.substring(mark)
        sb.setLength(mark)
        return "{$params\n$lines$indent}"
    }

    private fun formatLambdaInline(expr: LambdaExpr, trailing: Boolean = false): String {
        val caps = if (expr.captureList.isEmpty()) "" else
            "[${expr.captureList.joinToString(", ") { if (it.isCopy) "copy ${it.name}" else it.name }}] "
        val params = when {
            expr.params.isEmpty() -> if (trailing) "" else "() "
            expr.params.size == 1 && expr.params[0].type == null -> "${expr.params[0].name} "
            else -> {
                val ps = expr.params.joinToString(", ") { p ->
                    val t = p.type?.let { ": ${formatType(it)}" } ?: ""
                    "${p.name}${t}"
                }
                "(${ps}) "
            }
        }
        return when (val body = expr.body) {
            is ExprLambdaBody  -> "${caps}${params}${arrow()} ${formatExpr(body.expr)}"
            is BlockLambdaBody -> "${caps}${params}{ ... }"
        }
    }

    private fun formatExprParenIfNeeded(expr: Expr, parent: Expr): String {
        // Add parens around binary expressions when nested in certain contexts
        return if (expr is BinaryExpr && parent is BinaryExpr) {
            if (binaryOpPrecedence(expr.op) < binaryOpPrecedence(parent.op)) {
                "(${formatExpr(expr)})"
            } else {
                formatExpr(expr)
            }
        } else {
            formatExpr(expr)
        }
    }

    private fun binaryOpPrecedence(op: BinaryOp): Int = when (op) {
        BinaryOp.IMPLIES       -> 0
        BinaryOp.OR            -> 1
        BinaryOp.AND           -> 2
        BinaryOp.EQ, BinaryOp.NEQ, BinaryOp.LT, BinaryOp.GT,
        BinaryOp.LEQ, BinaryOp.GEQ, BinaryOp.ELEM_OF, BinaryOp.NOT_ELEM_OF -> 3
        BinaryOp.NULL_COALESCE, BinaryOp.NIL_PIPELINE -> 4
        BinaryOp.BIT_OR        -> 5
        BinaryOp.BIT_XOR       -> 6
        BinaryOp.BIT_AND       -> 7
        BinaryOp.LSHIFT, BinaryOp.RSHIFT -> 8
        BinaryOp.PLUS, BinaryOp.MINUS -> 9
        BinaryOp.STAR, BinaryOp.SLASH, BinaryOp.INT_DIV, BinaryOp.MOD -> 10
        BinaryOp.POWER         -> 11
        BinaryOp.PIPELINE      -> -1
    }

    private fun formatBinaryOp(op: BinaryOp): String = when (op) {
        BinaryOp.PLUS     -> "+"
        BinaryOp.MINUS    -> "-"
        BinaryOp.STAR     -> "*"
        BinaryOp.SLASH    -> "/"
        BinaryOp.INT_DIV  -> intDiv()
        BinaryOp.MOD      -> "%"
        BinaryOp.POWER    -> "^"
        BinaryOp.BIT_AND  -> "&"
        BinaryOp.BIT_OR   -> "|"
        BinaryOp.BIT_XOR  -> sym(TokenKind.XOR_OP)
        BinaryOp.LSHIFT   -> "<<"
        BinaryOp.RSHIFT   -> ">>"
        BinaryOp.AND      -> and()
        BinaryOp.OR       -> or()
        BinaryOp.IMPLIES  -> sym(TokenKind.IMPLIES)
        BinaryOp.ELEM_OF  -> sym(TokenKind.ELEM_OF)
        BinaryOp.NOT_ELEM_OF -> sym(TokenKind.NOT_ELEM_OF)
        BinaryOp.EQ       -> "=="
        BinaryOp.NEQ      -> neq()
        BinaryOp.LT       -> "<"
        BinaryOp.GT       -> ">"
        BinaryOp.LEQ      -> leq()
        BinaryOp.GEQ      -> geq()
        BinaryOp.PIPELINE -> sym(TokenKind.PIPELINE)
        BinaryOp.NIL_PIPELINE -> if (asciiMode) Symbols.NIL_PIPELINE_ASCII else Symbols.NIL_PIPELINE
        BinaryOp.NULL_COALESCE -> "??"
    }

    // ── Patterns ─────────────────────────────────────────────────────────

    private fun formatPattern(pattern: Pattern): String = when (pattern) {
        is OrPattern      -> pattern.alternatives.joinToString(" | ") { formatPattern(it) }
        is LiteralPattern -> formatExpr(pattern.expr)
        is RangePattern   -> formatExpr(pattern.range)
        is NilPattern     -> "nil"
        is WildcardPattern -> "_"
        is BindingPattern -> pattern.name
        is TypePattern -> {
            val args = when (val a = pattern.args) {
                is PositionalTypePatternArgs -> if (a.patterns.isEmpty()) "" else "(${a.patterns.joinToString(", ") { formatPattern(it) }})"
                is NamedTypePatternArgs      -> if (a.fields.isEmpty()) "" else "(${a.fields.joinToString(", ") { "${it.name}: ${formatPattern(it.pattern)}" }})"
                is NoTypePatternArgs         -> ""
            }
            "${pattern.typeName.text}${args}"
        }
        is TuplePattern -> "(${pattern.elements.joinToString(", ") { formatPattern(it) }})"
    }

    // ── Bindings ─────────────────────────────────────────────────────────

    private fun formatBinding(binding: Binding): String = when (binding) {
        is IdentBinding -> binding.name
        is TupleBinding -> "(${binding.names.joinToString(", ")})"
    }
}
