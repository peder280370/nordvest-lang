package nv.compiler

import nv.compiler.backend.LlvmEmitter
import nv.compiler.backend.Toolchain
import nv.compiler.nir.Elaborator
import nv.compiler.parser.SourceFile
import nv.compiler.backend.detectHostArch
import nv.compiler.nir.show
import nv.compiler.nir.zonk
import nv.compiler.nir.memberList
import nv.compiler.lexer.Lexer
import nv.compiler.lexer.LexerError
import nv.compiler.lexer.TokenKind
import nv.compiler.parser.ParseResult
import nv.compiler.parser.Parser
import nv.compiler.parser.toCompileError

/**
 * The compiler pipeline: source text → tokens → AST → NIR (typed, desugared) → LLVM IR.
 *
 * `import a.b` is resolved to the library module of that name (packaged with
 * the compiler) or to a file next to the importing source: `a/b.nv`, then `b.nv`.
 */
object Compiler {
    /** The release number, from `nv/version.txt`: the one place it is written. The archive of a release is named after it. */
    val VERSION: String by lazy { Compiler::class.java.getResourceAsStream("/nv/version.txt")!!.bufferedReader().readText().trim() }

    /** A short reference to the language as this compiler runs it (`nv guide`). Its programs are compiled and run by GuideTest. */
    val guide: String by lazy { Compiler::class.java.getResourceAsStream("/nv/guide.md")!!.bufferedReader().readText() }

    /** Identifies this build of the compiler and its runtime; part of every cache key. */
    val fingerprint: String by lazy {
        val jar = try { java.io.File(Compiler::class.java.protectionDomain.codeSource.location.toURI()) } catch (_: Exception) { null }
        val stamp = if (jar != null && jar.isFile) "${jar.length()}-${jar.lastModified()}" else "dev"
        "$VERSION-$stamp-${Toolchain.runtimeFingerprint}"
    }

    /**
     * Lex and parse one file. A file with syntax errors still gives a tree when the parser could
     * recover; the lines it gave up on are then in [damaged], and the errors in [errors].
     */
    private fun parseSource(
        source: String, path: String, errors: MutableList<CompileError>, damaged: MutableMap<String, Set<Int>>? = null,
        undeclared: MutableSet<String> = HashSet(),
    ): SourceFile? {
        val lexer = Lexer(source)
        val tokens = try { lexer.tokenize() } catch (e: LexerError) {
            errors += CompileError(e.message ?: "Lexer error", path, e.location.line, e.location.col, code = "lexical"); return null
        }
        val slashes = if (path.startsWith("<std>")) emptyList() else divisionWrittenAsComment(tokens, lexer.comments, path)
        // The methods a `@derive(Value)` writes are part of the file from here on.
        fun derived(file: SourceFile): SourceFile {
            val problems = mutableListOf<nv.compiler.parser.DeriveValue.Problem>()
            return nv.compiler.parser.DeriveValue.expand(file, problems).also {
                errors += problems.map { p -> CompileError(p.message, path, p.span.start.line, p.span.start.col, p.span.end.line, p.span.end.col, "derive-value") }
            }
        }
        return when (val r = parsedOf(tokens, path, ::derived)) {
            is ParseResult.Success -> {
                moduleLine(r.file, path)?.let { errors += it }
                errors += slashes
                if (slashes.isNotEmpty() && damaged != null) damaged[path] = slashes.map { it.line }.toSet()
                r.file
            }
            is ParseResult.Recovered -> {
                val own = r.errors.map { it.toCompileError(path) } + slashes
                errors += own
                if (damaged == null) null else {
                    val lines = own.map { it.line }.toSet()
                    damaged[path] = lines
                    // What a reported line was declaring is unknown to the elaborator, and not for it to report.
                    undeclared += tokens.filter { it.kind == TokenKind.IDENT && it.span.start.line in lines }.map { it.text }
                    r.file
                }
            }
            is ParseResult.Failure -> { errors += r.errors.map { it.toCompileError(path) }; null }
        }
    }

    private fun parsedOf(tokens: List<nv.compiler.lexer.Token>, path: String, derived: (SourceFile) -> SourceFile): ParseResult = when (val r = Parser(tokens, path).parse()) {
        is ParseResult.Success -> ParseResult.Success(derived(r.file))
        is ParseResult.Recovered -> r.copy(file = derived(r.file))
        is ParseResult.Failure -> r
    }

    /**
     * A `module a.b` line in a file of a package: the path gives the module its name, so the line
     * is not needed, and one that says something else is an error.
     */
    private fun moduleLine(file: SourceFile, path: String): CompileError? {
        val written = file.module?.name ?: return null
        if (path.startsWith("<")) return null
        val expected = Packages.of(java.io.File(path))?.moduleOf(java.io.File(path)) ?: return null
        if (written.text == expected) return null
        val s = written.span
        return CompileError("this file is the module '$expected', which its place in the package gives it, and the line says '${written.text}'; " +
            "write `module $expected`, or leave the line out", path, s.start.line, s.start.col, s.end.line, s.end.col, "module-name",
            expected = expected, found = written.text,
            fixes = listOf(Suggestion("write `$expected`", s, expected).toFix(path)))
    }

    /**
     * `x = a // 2` and `x = a // b`: a comment that holds nothing but a number or a name used in
     * the file, one space at most after an operand, on a line whose value goes somewhere. In
     * Python that is integer division; here the divisor would vanish. A note of the expected
     * output after a call (`print(x)   // 25`) is left alone.
     */
    private fun divisionWrittenAsComment(tokens: List<nv.compiler.lexer.Token>, comments: List<nv.compiler.lexer.Comment>, path: String): List<CompileError> {
        if (comments.isEmpty()) return emptyList()
        val operands = setOf(TokenKind.IDENT, TokenKind.INT_LIT, TokenKind.FLOAT_LIT, TokenKind.RPAREN, TokenKind.RBRACKET)
        val names by lazy { tokens.filter { it.kind == TokenKind.IDENT }.map { it.text }.toSet() }
        val lastOnLine = HashMap<Int, nv.compiler.lexer.Token>()
        val layout = setOf(TokenKind.NEWLINE, TokenKind.INDENT, TokenKind.DEDENT, TokenKind.EOF)
        val used = setOf(TokenKind.ASSIGN, TokenKind.ARROW, TokenKind.RETURN, TokenKind.IF, TokenKind.WHILE, TokenKind.PLUS_ASSIGN, TokenKind.MINUS_ASSIGN, TokenKind.STAR_ASSIGN)
        val valueUsed = HashSet<Int>()
        for (t in tokens) if (t.kind !in layout && t.span.start.line > 0) {
            lastOnLine[t.span.start.line] = t
            if (t.kind in used) valueUsed += t.span.start.line
        }
        val out = mutableListOf<CompileError>()
        for (c in comments) {
            if (c.ownLine || !c.text.startsWith("//") || c.text.startsWith("///")) continue
            val before = lastOnLine[c.line] ?: continue
            if (before.kind !in operands || before.span.start.col >= c.col || c.line !in valueUsed) continue
            if (before.span.end.line != c.line || c.col - before.span.end.col > 1) continue
            val body = c.text.removePrefix("//").trim()
            val divisor = body.matches(Regex("\\d[\\d_]*(\\.\\d+)?")) || (body.matches(Regex("[\\p{L}_][\\p{L}\\p{N}_]*")) && body in names)
            if (divisor) out += CompileError("`//` starts a comment, so `// $body` is not part of the expression; integer division is `a ÷ b`. If a comment is meant, put it on a line of its own",
                path, c.line, c.col, c.line, c.col + 2, "comment-as-division",
                fixes = listOf(Fix("write `÷`", listOf(TextEdit(path, c.line, c.col, c.line, c.col + 2, "÷")))))
        }
        return out
    }

    private val libraryCache = java.util.concurrent.ConcurrentHashMap<String, SourceFile>()

    private fun libraryModule(name: String, errors: MutableList<CompileError>): SourceFile? {
        libraryCache[name]?.let { return it }
        val text = Compiler::class.java.getResourceAsStream("/std/${name.replace('.', '/')}.nv")?.bufferedReader()?.readText() ?: return null
        val file = parseSource(text, "<std>/${name.replace('.', '/')}.nv", errors) ?: return null
        libraryCache[name] = file
        return file
    }

    /** The public names of the library's modules, so that programs can use them without an import. What a module keeps to itself is not a name of the library. */
    private val libraryIndex: Pair<Map<String, String>, Map<String, String>> by lazy {
        val fns = HashMap<String, String>(); val types = HashMap<String, String>()
        val fnRe = Regex("""^(?:@\w+(?:\([^)]*\))?\s+)*pub\s+(?:pure\s+)?fn\s+([A-Za-z_][A-Za-z0-9_]*)""")
        val tyRe = Regex("""^(?:@\w+(?:\([^)]*\))?\s+)*pub\s+(?:sealed\s+class|class|struct|record|interface|enum)\s+([A-Za-z_][A-Za-z0-9_]*)""")
        for (m in Elaborator.STD_MODULES) {
            val text = Compiler::class.java.getResourceAsStream("/std/${m.replace('.', '/')}.nv")?.bufferedReader()?.readText() ?: continue
            for (line in text.lineSequence()) {
                fnRe.find(line)?.let { fns.putIfAbsent(it.groupValues[1], m) }
                tyRe.find(line)?.let { types.putIfAbsent(it.groupValues[1], m) }
            }
        }
        fns to types
    }

    /** The front half of the pipeline: parse, load what is imported, elaborate. */
    private class Front(val errors: MutableList<CompileError>, val dependencies: List<String>, val elab: Elaborator?, val program: nv.compiler.nir.Program?,
        val main: SourceFile? = null, val graph: Package.Graph? = null)

    private fun front(
        source: String, sourcePath: String, targetArch: String, testMode: Boolean, debugInfo: Boolean, analysis: nv.compiler.nir.Analysis?,
        release: Boolean = false, contracts: String = "own", checked: Boolean = false, alone: Boolean = false, platform: String? = null,
    ): Front {
        val errors = mutableListOf<CompileError>()
        val dependencies = mutableListOf<String>()
        val damaged = HashMap<String, Set<Int>>()
        val undeclared = HashSet<String>()
        val main = parseSource(source, sourcePath, errors, damaged, undeclared) ?: return Front(errors, dependencies, null, null)
        val syntaxErrors = errors.size
        val baseDir = java.io.File(sourcePath).absoluteFile.parentFile
        Elaborator.LIBRARY_NAMES.putAll(libraryIndex.first)
        Elaborator.LIBRARY_TYPES.putAll(libraryIndex.second)
        // The package the file belongs to, and those it can import (Package.kt). A file in no package has none.
        val graph = if (sourcePath.startsWith("<")) null else Packages.of(java.io.File(sourcePath))?.graph
        graph?.problems?.forEach { errors += CompileError(it.message, it.file, it.line, 1, it.line, 1, "package-file") }
        fun packageOf(file: String): Package? = Packages.rootOf(file)?.let { r -> graph?.packages?.values?.firstOrNull { it.root.path == r } }
        fun packaged(name: String): java.io.File? = name.split('.').let { graph?.packages?.get(it[0])?.module(it.drop(1)) }
        val parsed = HashMap<String, SourceFile?>()
        val elab = Elaborator(listOf(main), testMode, targetArch) { name ->
            // A package's own module shadows a library module only under its full name, `pkg.name`.
            (if ('.' in name) packaged(name) else null)?.let { f -> return@Elaborator parsed.getOrPut(f.path) { dependencies += f.path; parseSource(f.readText(), f.path, errors) } }
            libraryModule(name.removePrefix("std."), errors) ?: run {
                val rel = name.replace('.', '/')
                val candidates = listOfNotNull(packaged(name), java.io.File(baseDir, "$rel.nv"), java.io.File(baseDir, name.substringAfterLast('.') + ".nv"),
                    java.io.File(baseDir, "$rel/mod.nv"))
                candidates.firstOrNull { it.isFile && !sourcePath.startsWith("<") }?.let { f ->
                    parsed.getOrPut(f.path) { dependencies += f.path; parseSource(f.readText(), f.path, errors) }
                }
            }
        }
        // Inside a package its own name may be left out of an import: `objects` in a file of pdf is `pdf.objects`.
        elab.canonicalModule = { name, from ->
            val parts = name.split('.')
            val home = packageOf(from)
            if (graph == null || home == null || parts[0] in graph.packages || home.module(parts) == null) name
            else "${home.name}.$name"
        }
        elab.whyMissing = { name, from ->
            val parts = name.split('.'); val rel = parts.drop(1).joinToString("/")
            val there = graph?.packages?.get(parts[0])
            when {
                graph == null -> null
// A dependency that nv.pkg names and the graph does not hold: the line of nv.pkg has its own error.
                there == null && (packageOf(from) ?: graph.packages.values.first()).dependencies.any { it.name == parts[0] } ->
                    "the dependency '${parts[0]}' of nv.pkg could not be used, which is an error of its own"
                // The file is there and could not be used: its own errors are in the list.
                there?.module(parts.drop(1)) != null -> "its file ${there.module(parts.drop(1))!!.path} has errors of its own, which come first"
                // Written before the sources had a directory of their own, or by the habit of another language.
                there?.misplaced(parts.drop(1)) != null -> there.misplaced(parts.drop(1))!!.let { "the sources of a package are in `src/`: move ${it.path} to ${java.io.File(there.sources, it.relativeTo(there.root).path).path}" }
                there != null && rel.isEmpty() -> "the package '${there.name}' has no ${there.name}.nv or mod.nv in ${there.sources.path}"
                there != null -> "the package '${there.name}' has no $rel.nv in ${there.sources.path}"
                else -> (packageOf(from) ?: graph.packages.values.first()).let { own ->
                    own.misplaced(parts)?.let { "the sources of a package are in `src/`: move ${it.path} to ${java.io.File(own.sources, it.relativeTo(own.root).path).path}" }
                        ?: "it is not a library module (`std.…`), not a dependency in ${own.file.path}, and there is no ${name.replace('.', '/')}.nv in ${own.sources.path} or beside this file"
                }
            }
        }
        // A package imports what its own nv.pkg lists, not what a dependency happens to bring with it.
        elab.refuseImport = { name, from ->
            val first = name.substringBefore('.')
            val home = packageOf(from); val target = graph?.packages?.get(first)
            if (home == null || target == null || target === home || home.dependencies.any { it.name == first }) null
            else "the package '${home.name}' does not list '$first' in its nv.pkg, so it cannot import '$name'; '$first' is in this build because another package depends on it. Add it to [dependencies] in ${home.file.path}"
        }
        elab.ownPackage = Packages.rootOf(sourcePath)
        elab.statedNv = { file -> packageOf(file)?.nv }
        elab.unchecked = { file -> packageOf(file)?.built?.get("contracts") == "none" }
        // A compiled package comes as a module of its own: the program links it and sets it up before its own globals.
        val compiled = graph?.compiled.orEmpty().filter { !alone || it.root.path != elab.ownPackage }
        elab.inits = compiled.map { Package.init(it.name) }
        elab.program.linked = compiled.map { it.code(release).absolutePath }
        elab.platform = platform
        elab.order = graph?.order.orEmpty().map { p -> p.root.path to (if (p in compiled) Package.init(p.name) else null) }
        elab.whole = compiled.flatMap { c -> c.dependencies.mapNotNull { d -> graph?.packages?.get(d.name) } }.filter { !it.compiled }.map { it.root.path }.toSet()
        if (alone) { elab.alone = elab.ownPackage; elab.trace = false }
        elab.debugInfo = debugInfo
        elab.release = release
        elab.contracts = contracts
        // `+ - * ^` on int that do not fit stop the program, as a contract that fails does, and as with
        // contracts a release build leaves the check out: there they wrap. `--checked` keeps it in one.
        elab.checked = checked || !release
        elab.analysis = analysis
        elab.clausesOfInterfaces = analysis?.everyFile == true
        elab.damaged = damaged
        elab.poisoned += undeclared
        val program = try { elab.run() } catch (e: nv.compiler.nir.ElabError) {
            if (syntaxErrors == 0 || !damaged(e.file ?: sourcePath, e.span?.start?.line, damaged))
                errors += e.toCompileError(sourcePath)
            null
        } catch (e: RuntimeException) {
            // A tree the parser patched together can be one the elaborator was never written for.
            if (syntaxErrors == 0) throw e
            if (System.getenv("NV_DEBUG") != null) e.printStackTrace()
            null
        }
        errors += elab.errors
            .filter { it.message != nv.compiler.nir.FOLLOWS_FROM_AN_ERROR }
            .filter { syntaxErrors == 0 || !damaged(it.file.ifEmpty { sourcePath }, it.span?.start?.line, damaged) }
            .map { located(it.message, it.file.ifEmpty { sourcePath }, it.span, it.cause) }
        return Front(errors, dependencies, elab, program, main, graph)
    }

    /** A package compiled by itself: its code as one module, and its public declarations without bodies, a file for each module. */
    sealed class PackageResult {
        /** [unspecified]: the public pure functions that state no `ensures result == …`, which a proof about a caller cannot see into. */
        class Compiled(val llvmIr: String, val interfaces: Map<String, String>, val unspecified: List<String> = emptyList()) : PackageResult()
        class Failure(val errors: List<CompileError>) : PackageResult()
    }

    /**
     * The package [pkg] as a compiled package (`nv pkg dist`, ADR-010). The module holds the
     * package's own code: what it calls of the packages it depends on, it calls by symbol.
     * With [contracts] `none` the clauses inside the package are not checked. [target] is the
     * machine the code is for, `linux-x86_64`, where that is not this one: it decides `@if` and `@asm`.
     */
    fun packageModule(pkg: Package, contracts: String = "own", target: String? = null): PackageResult {
        val files = pkg.sources.walkTopDown().filter { it.isFile && it.name.endsWith(".nv") }.sortedBy { it.path }.toList()
        // A file that imports every module of the package stands in for the program.
        val entry = java.io.File(pkg.sources, ".dist.nv").path
        val source = files.mapNotNull { pkg.moduleOf(it) }.joinToString("") { "import $it\n" }
        val f = front(source, entry, target?.substringAfter('-') ?: detectHostArch(), testMode = false, debugInfo = false, analysis = null, contracts = contracts, alone = true,
            platform = target?.substringBefore('-'))
        val program = f.program; val elab = f.elab
        if (f.errors.isNotEmpty() || program == null || elab == null) return PackageResult.Failure(inOrder(f.errors, entry))
        return try {
            val ir = LlvmEmitter(program).emit()
            val interfaces = LinkedHashMap<String, String>()
            for (file in files) {
                val rel = file.relativeTo(pkg.sources).path.replace('\\', '/').removeSuffix(".nv") + nv.compiler.doc.Interface.EXT
                interfaces[rel] = nv.compiler.doc.Interface.of(file.readText(), file.path, elab, "${pkg.moduleOf(file)}, of ${pkg.name} ${pkg.version}")
                    ?: return PackageResult.Failure(listOf(CompileError("the file could not be read as a program", file.path, 0, 0, code = "internal")))
            }
            PackageResult.Compiled(ir, interfaces, elab.unspecified(pkg.root.path))
        } catch (e: nv.compiler.nir.ElabError) {
            PackageResult.Failure(inOrder(listOf(e.toCompileError(e.file?.ifEmpty { null } ?: entry)), entry))
        } catch (e: IllegalStateException) {
            PackageResult.Failure(listOf(CompileError(e.message ?: "internal compiler error", entry, 0, 0, code = "internal")))
        }
    }

    private fun nv.compiler.nir.ElabError.toCompileError(path: String) = located(message ?: "error", path, span, this)

    /** An error of the elaborator with its whole span and what it knows beyond the message. */
    private fun located(message: String, path: String, span: nv.compiler.lexer.SourceSpan?, cause: nv.compiler.nir.ElabError?): CompileError {
        val line = span?.start?.line ?: 0; val col = span?.start?.col ?: 0
        val endLine = span?.end?.line?.takeIf { it > 0 } ?: line
        return CompileError(message, path, line, col, endLine, span?.end?.col?.takeIf { it > 0 } ?: col,
            cause?.code ?: "", cause?.expected, cause?.found, listOfNotNull(cause?.fix?.toFix(path)))
    }

    /** Each error once, the main file's first, and within a file from the top down. */
    private fun inOrder(errors: List<CompileError>, main: String): List<CompileError> =
        errors.distinctBy { Triple(it.message, it.line, it.sourcePath) }
            .map { if (it.code.isEmpty()) it.copy(code = ErrorCodes.of(it.message)) else it }
            .sortedWith(compareBy<CompileError> { it.sourcePath != main }.thenBy { it.sourcePath }.thenBy { it.line }.thenBy { it.column })

    /** True for a position the parser already reported on, or one with no line at all. */
    private fun damaged(file: String, line: Int?, damaged: Map<String, Set<Int>>): Boolean =
        line == null || line <= 0 || damaged[file]?.contains(line) == true

    fun compile(
        source: String,
        sourcePath: String,
        targetArch: String = detectHostArch(),
        testMode: Boolean = false,
        debugInfo: Boolean = false,
        release: Boolean = false, contracts: String = "own", checked: Boolean = false,
    ): CompileResult {
        val f = front(source, sourcePath, targetArch, testMode, debugInfo, null, release, contracts, checked)
        val program = f.program
        if (f.errors.isNotEmpty() || program == null) return CompileResult.Failure(inOrder(f.errors, sourcePath))
        return try {
            CompileResult.IrSuccess(LlvmEmitter(program).emit(), f.dependencies, hasMain = testMode || program.main != null)
        } catch (e: nv.compiler.nir.ElabError) {
            CompileResult.Failure(inOrder(listOf(e.toCompileError(e.file?.ifEmpty { null } ?: sourcePath)), sourcePath))
        } catch (e: IllegalStateException) {
            CompileResult.Failure(listOf(CompileError(e.message ?: "internal compiler error", sourcePath, 0, 0, code = "internal")))
        }
    }

    /**
     * The program as the emitter is given it, or null where it has errors: what a test of a pass
     * over the NIR (`Hoist`, `Purity`) starts from, without reading the text of the IR.
     */
    fun nir(source: String, sourcePath: String, release: Boolean = false): nv.compiler.nir.Program? {
        val f = front(source, sourcePath, detectHostArch(), testMode = false, debugInfo = false, analysis = null, release = release)
        return f.program.takeIf { f.errors.isEmpty() }
    }

    /**
     * The pure functions of a file as Lean 4, with their contracts as what Lean is to prove
     * (`nv prove`). [hints] is Lean the user wrote for this file; it goes in front of the definitions.
     */
    fun lean(source: String, sourcePath: String, hints: String? = null): LeanResult {
        val analysis = nv.compiler.nir.Analysis().also { it.everyFile = true }
        // As for `nv test`, so that examples and laws are elaborated and their types known.
        val f = front(source, sourcePath, detectHostArch(), testMode = true, debugInfo = false, analysis = analysis)
        val elab = f.elab; val main = f.main
        if (f.errors.isNotEmpty() || elab == null || main == null || f.program == null) return LeanResult.Failure(inOrder(f.errors, sourcePath))
        val emitter = nv.compiler.lean.LeanEmitter(main, analysis, elab, hints)
        emitter.readSource = { path ->
            if (path == sourcePath) source
            else if (path.startsWith("<std>/")) Compiler::class.java.getResourceAsStream("/std/${path.removePrefix("<std>/")}")?.bufferedReader()?.readText()
            else runCatching { java.io.File(path).readText() }.getOrNull()
        }
        return LeanResult.Module(emitter.emit())
    }

    /** The prelude that emitted Lean imports, and the two files that make a directory a Lean package. */
    fun leanSupport(): Map<String, String> = listOf("Nordvest.lean", "lakefile.toml", "lean-toolchain").associateWith { name ->
        Compiler::class.java.getResourceAsStream("/nv/lean/$name")!!.bufferedReader().readText()
    }

    /**
     * Checks a file without generating code and reports what an editor needs: its errors, the
     * type of each expression, where each name is declared, and the members of each type.
     */
    fun analyze(source: String, sourcePath: String): FileAnalysis {
        val analysis = nv.compiler.nir.Analysis()
        val f = front(source, sourcePath, detectHostArch(), testMode = false, debugInfo = false, analysis = analysis)
        val lines = source.split('\n')
        /** Narrows a declaration's span to the name inside it, when the name is on its first line. */
        fun nameAt(file: String?, span: nv.compiler.lexer.SourceSpan?, name: String): Position? {
            if (file == null || span == null || span.start.line <= 0) return null
            var col = span.start.col
            if (file == sourcePath) {
                val text = lines.getOrNull(span.start.line - 1) ?: ""
                val m = Regex("(?<![\\p{L}\\p{N}_])" + Regex.escape(name) + "(?![\\p{L}\\p{N}_])").find(text, (span.start.col - 1).coerceIn(0, text.length))
                if (m != null) col = m.range.first + 1
            }
            return Position(file, span.start.line, col)
        }
        // The methods of a `@derive(Value)` are elaborated at the annotation, and say nothing of the text there.
        val written = f.main?.let { nv.compiler.parser.DeriveValue.places(it) } ?: emptyList()
        fun source(span: nv.compiler.lexer.SourceSpan) = written.none { span.start.offset >= it.start.offset && span.end.offset <= it.end.offset }
        val types = analysis.types.filter { source(it.first) }.map { (span, ty) -> TypedSpan(span.start.line, span.start.col, span.end.line, span.end.col, span.end.offset - span.start.offset, ty.zonk().show()) }
        val used = analysis.uses.filter { source(it.span) }.distinctBy { it.span to it.name }.map { u -> NameUse(u.span.start.line, u.span.start.col, u.name, nameAt(u.defFile, u.defSpan, u.name), u.kind) }
        // The `Value` an annotation derives is the type of std.value, which the methods written for it use.
        val value = f.elab?.let { e -> e.inFile(sourcePath) { e.classes["Value"] }?.let { ci -> nameAt(e.fileOf[ci], ci.decl?.span, "Value") } }
        val uses = used + (f.main?.let { nv.compiler.parser.DeriveValue.named(it) } ?: emptyList()).map { NameUse(it.start.line, it.start.col, "Value", value, NameKind.TYPE) }
        val members = f.elab?.memberList() ?: emptyList()
        val holes = analysis.holes.map { h ->
            val ty = h.expected?.zonk()?.takeIf { it !is nv.compiler.nir.TMeta }?.show()
            Hole(sourcePath, h.span.start.line, h.span.start.col, h.span.end.line, h.span.end.col, ty, h.function)
        }
        return FileAnalysis(inOrder(f.errors, sourcePath), types, uses, members, holes)
    }
}

/** A place in a source file; line and column count from 1. */
data class Position(val file: String, val line: Int, val column: Int)
/** The expression from (startLine, startColumn) up to but not including (endLine, endColumn) has this type. */
data class TypedSpan(val startLine: Int, val startColumn: Int, val endLine: Int, val endColumn: Int, val length: Int, val type: String) {
    fun contains(line: Int, column: Int) =
        (line > startLine || (line == startLine && column >= startColumn)) && (line < endLine || (line == endLine && column < endColumn))
}
/** A name in the analysed file and where the thing it names is declared, if that has a source position. */
data class NameUse(val line: Int, val column: Int, val name: String, val definition: Position?, val kind: NameKind = NameKind.VARIABLE) {
    fun contains(l: Int, c: Int) = l == line && c >= column && c < column + name.length
}
/** What a name that was looked up turned out to name. */
enum class NameKind { VARIABLE, FUNCTION, TYPE }
/** A field, property or method of a type. */
data class Member(val owner: String, val name: String, val type: String, val isMethod: Boolean)
data class FileAnalysis(val errors: List<CompileError>, val types: List<TypedSpan>, val uses: List<NameUse>, val members: List<Member>,
    val holes: List<Hole> = emptyList())

/** A `todo()` in a file: its span, the type its place needs when one is known, and the function it stands in. */
data class Hole(val file: String, val line: Int, val column: Int, val endLine: Int, val endColumn: Int, val expected: String?, val function: String)

sealed class LeanResult {
    data class Module(val module: nv.compiler.lean.LeanModule) : LeanResult()
    data class Failure(val errors: List<CompileError>) : LeanResult()
}

sealed class CompileResult {
    data class Success(val outputPath: String) : CompileResult()
    /**
     * Textual LLVM IR, and the other source files it was built from (library modules excluded).
     * [hasMain] is false for a file with no `main()`: its IR is complete but cannot be linked into a program.
     */
    data class IrSuccess(val llvmIr: String, val dependencies: List<String> = emptyList(), val hasMain: Boolean = true) : CompileResult()
    data class Failure(val errors: List<CompileError>) : CompileResult()
}

/**
 * One error. It lies from ([line], [column]) up to but not including ([endLine], [endColumn]);
 * lines and columns count from 1 and a column is a character. [code] is its name (ErrorCodes).
 * A type mismatch carries the two types; [fixes] are edits that repair it without judgement.
 */
data class CompileError(
    val message: String,
    val sourcePath: String,
    val line: Int,
    val column: Int,
    val endLine: Int = line,
    val endColumn: Int = column,
    val code: String = "",
    val expected: String? = null,
    val found: String? = null,
    val fixes: List<Fix> = emptyList(),
)
