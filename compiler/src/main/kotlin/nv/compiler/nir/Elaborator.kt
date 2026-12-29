package nv.compiler.nir

import nv.compiler.lexer.SourceSpan
import nv.compiler.parser.*
import nv.compiler.parser.Annotation

class ElabError(
    message: String, val span: SourceSpan?, val file: String? = null,
    /** The error's name, when the message alone does not decide it (nv.compiler.ErrorCodes). */
    val code: String? = null,
    /** For a type mismatch: the type the place requires and the type the expression has. */
    val expected: String? = null, val found: String? = null,
    val fix: nv.compiler.Suggestion? = null,
) : RuntimeException(message)

/**
 * The message of an error that is only the consequence of one already reported, such as a use of
 * a variable whose declaration failed. It stops the statement it is in and is never shown.
 */
const val FOLLOWS_FROM_AN_ERROR = "\u0000follows from an error"

class Diagnostic(val message: String, val span: SourceSpan?, val file: String, val cause: ElabError? = null)


/** State for the function being elaborated. A lambda's context points at its enclosing one. */
class FnCtx(val info: FnInfo, val parent: FnCtx?) {
    val scopes = ArrayDeque<HashMap<String, Var>>().apply { addLast(HashMap()) }
    val narrowed = ArrayDeque<HashMap<Var, Ty>>().apply { addLast(HashMap()) }
    /** Variables of enclosing functions used here: outer variable → local alias. */
    val captures = LinkedHashMap<Var, Var>()
    var retTy: Ty = TUnit
    var throwsTy: Ty? = null
    var selfClass: ClassInfo? = null
    var typeParams: Set<String> = emptySet()
    var seqElem: Ty? = null
    var file: String = ""
    /** Depth of enclosing `unsafe` blocks. */
    var unsafeDepth = 0
    /** The body of a `spawn` block: it may not capture a `var` of its surroundings by reference. */
    var isTask = false
}

/**
 * AST → NIR. Resolves names, infers and checks types, and removes every
 * construct the back end does not know: patterns, comprehensions, quantifiers,
 * `?`, `??`, `?.`, interpolation, methods, properties, lambdas, generics.
 *
 * The body is split across Elab*.kt as extension functions.
 */
class Elaborator(
    private val files: List<SourceFile>,
    internal val testMode: Boolean,
    internal val targetArch: String,
    private val loadModule: (String) -> SourceFile?,
) {
    /** The full name of a module, given the name an import of the file [from] wrote (`Package.kt`). */
    var canonicalModule: (name: String, from: String) -> String = { name, _ -> name }
    /** What to add to "cannot find module": where it was looked for, when that is known. */
    var whyMissing: (name: String, from: String) -> String? = { _, _ -> null }
    /** Why the file [from] may not import the module [name], though it exists; null when it may. */
    var refuseImport: (name: String, from: String) -> String? = { _, _ -> null }
    /** The root of the package the program belongs to; null for a file in no package. */
    var ownPackage: String? = null
    /** The `nv` that the nv.pkg of the package of [file] states, if it states one ([Since]). */
    var statedNv: (file: String) -> String? = { null }
    /**
     * Set to compile one package as a module of its own (`nv pkg dist`): its root. The module then
     * holds the package's code and nothing of the packages it depends on, which it calls by symbol.
     */
    var alone: String? = null
    /** Whether a panic says where it happened; as the build is (not in a release) unless set. A compiled package keeps no names. */
    var trace: Boolean? = null
    /** The set-up functions of the compiled packages this program links; with any, the build has several modules. */
    var inits: List<String> = emptyList()
    /**
     * For `nv prove`, which builds nothing: the functions of an interface file are elaborated like any
     * other, so that the types in their clauses are known. A proof about a caller reasons from them.
     */
    var clausesOfInterfaces = false
    /**
     * The packages of the build, each after those it depends on: the root of each, and for a compiled
     * one the function that sets its globals. Globals are set in this order, as Go sets its packages up.
     */
    var order: List<Pair<String, String?>> = emptyList()
    /** The operating system the code is for, where it is not this one: a compiled package is written for each. */
    var platform: String? = null
    /** The roots of the packages from source that a compiled package of the build depends on. */
    var whole: Set<String> = emptySet()

    /** A file of declarations without bodies: the interface of a compiled package. What it declares is in the package's code. */
    internal fun compiledFile(file: String?) = file != null && file.endsWith(".nvi")
    internal val dependencyFiles = HashMap<String, Boolean>()
    /** Set to collect types and name uses of the main file. */
    var analysis: Analysis? = null
    /** For each file with syntax errors, the lines the parser reported on: statements there are not elaborated. */
    var damaged: Map<String, Set<Int>> = emptyMap()
    /** Names whose declaration failed. A use of one is not a second error. */
    internal val poisoned = HashSet<String>()
    /** Statements left out because the parser reported on them. */
    internal var skipped = 0
    /** The intervals that were written as a literal of two elements after `in` ([iterated]). */
    internal val literalIntervals = java.util.IdentityHashMap<RangeExpr, Boolean>()
    /** While the `ensures` clauses of a function are elaborated: where the statements that evaluate `old(…)` on entry go. */
    internal var oldSink: MutableList<S>? = null
    /** True while the `requires` of a class is elaborated: the object does not exist yet. */
    internal var ctorClause = false
    internal inline fun <T> inCtorClause(block: () -> T): T { val saved = ctorClause; ctorClause = true; try { return block() } finally { ctorClause = saved } }
    /** The setters of `pub` properties: a class invariant is checked when one returns. */
    internal val publicSetters: MutableSet<SetterBlock> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
    /** The kind of clause being elaborated (`requires`, `ensures`, `invariant`, …), or null in ordinary code. */
    internal var clause: String? = null
    internal fun <T> inClause(word: String, block: () -> T): T { val saved = clause; clause = word; try { return block() } finally { clause = saved } }
    internal var oldCtx: FnCtx? = null
    /** The functions made from `example` clauses and laws: checked in every build, part of the program only under `nv test`. */
    private val checkedFns = HashSet<FnInfo>()
    internal val mainFile: String get() = files.firstOrNull()?.sourcePath ?: ""
    /** The statement or parameter being elaborated: where a variable declared now is declared. */
    internal var declSite: SourceSpan? = null
    /** Mark source lines in the tree so the back end can emit line tables. */
    var debugInfo = false
    /** A release build: `requires` and `ensures` are type-checked but not run, and `@if(release)` holds. */
    var release = false
    /** Which clauses run: `own` (all in the program's files, only `requires` in a dependency), `all` or `none`. */
    var contracts = "own"
    /** Built with `--checked`: see [Program.checked]. */
    var checked = false
    val errors = mutableListOf<Diagnostic>()
    val program = Program()

    /** The top-level names, as the file being elaborated sees them. */
    internal val scope = Scope(
        home = { fileOf[it] },
        visibility = { x ->
            when (x) {
                is FnInfo -> (x.decl as? FunctionDecl)?.visibility ?: (x.decl as? FunctionSignatureDecl)?.visibility
                is ClassInfo -> visibilityOf(x)
                else -> null
            }
        },
        module = { scopeOf(it) },
    )
    internal val classes = scope.Names(ClassInfo::class.java)
    internal val enums = scope.Names(EnumInfo::class.java)
    internal val aliases = HashMap<String, TypeAliasDecl>()
    internal val fns = scope.Names(FnInfo::class.java)
    internal val globals = scope.Names(Global::class.java)
    internal val fileTables get() = scope.tables
    internal val importsOf get() = scope.imports

    /** The file being elaborated: names are looked up from it. Set for a stretch of work with [inFile]. */
    internal var currentFile: String
        get() = scope.file
        set(value) { scope.file = value }

    /** Runs [block] as part of [file]: the names it uses are that file's, and afterwards the file is the one it was. */
    internal inline fun <T> inFile(file: String, block: () -> T): T = scope.seenFrom(file, block)

    internal val globalDecls = mutableListOf<Triple<Global, Decl, String>>()
    /** The globals whose initialisers are not elaborated yet, what each was elaborated to, and the function they are in. */
    internal val unsettled = HashMap<Global, Triple<Global, Decl, String>>()
    internal val settledAs = HashMap<Global, S>()
    internal var initCtx: FnCtx? = null
    internal val ctors = HashMap<ClassInfo, FnInfo>()
    internal val extMethods = HashMap<String, HashMap<String, FnInfo>>()
    internal val extProps = HashMap<String, HashMap<String, FnInfo>>()
    internal val enumCases = HashMap<String, MutableList<EnumInfo>>()
    internal val modules = HashMap<String, HashMap<String, Any>>()     // module alias → name → FnInfo | Global | ClassInfo
    internal val loadedModules = HashSet<String>()
    internal val fileOf = LinkedHashMap<Any, String>()
    /** The file that is std.sql: the library's, or the module itself where it is the program (`nv test --std sql`). Its `Sql` is what a literal becomes (sqlLiteral). */
    internal val sqlHome = HashSet<String>()
    internal val pending = ArrayDeque<FnInfo>()
    internal val initBlocks = HashMap<ClassInfo, MutableList<InitBlock>>()
    internal val delegations = HashMap<ClassInfo, List<Pair<TypeNode, Expr>>>()
    internal val userFns = mutableListOf<FnInfo>()

    internal lateinit var cur: FnCtx
    internal var metaCount = 0
    internal var uniq = 0

    internal fun meta() = TMeta(metaCount++)

    /** The members of the built-in types. */
    internal val builtins by lazy { Builtins(this) }
    internal fun fresh(base: String) = "$base${uniq++}"

    /**
     * The package and module that a file is, as the symbols of its declarations carry it:
     * `pdf.parser`, `std.bytes`; for a file in no package, its own name. A symbol must be the
     * same whatever program the file is compiled into, since a package can be compiled by
     * itself and linked (ADR-010).
     */
    internal fun scopeOf(file: String): String = scopes.getOrPut(file) {
        val f = java.io.File(file)
        val raw = when {
            file.startsWith("<std>/") -> "std." + file.removePrefix("<std>/").removeSuffix(".nv").replace('/', '.')
            file.isEmpty() || file.startsWith("<") -> "main"
            else -> nv.compiler.Packages.of(f)?.let { p ->
                p.moduleOf(f) ?: (p.name + "." + runCatching { f.canonicalFile.relativeTo(p.root.canonicalFile).path }.getOrDefault(f.name).removeSuffix(".nv").replace('\\', '.').replace('/', '.'))
            } ?: f.nameWithoutExtension
        }
        raw.replace(Regex("[^A-Za-z0-9_.]"), "_")
    }
    private val scopes = HashMap<String, String>()
    private val symbols = HashMap<String, Int>()

    /** `prefix.scope.name` for a declaration of the file being declared; a second of the same name there gets a number. */
    internal fun symbol(prefix: String, name: String): String {
        val base = "$prefix.${scopeOf(currentFile)}.$name"
        val n = symbols.merge(base, 1, Int::plus)!!
        return if (n == 1) base else "$base.$n"
    }
    internal fun err(msg: String, span: SourceSpan?): Nothing = throw ElabError(msg, span)

    // ── driver ────────────────────────────────────────────────────────────

    fun run(): Program {
        program.testMode = testMode
        program.targetArch = targetArch
        program.debugInfo = debugInfo
        program.trace = trace ?: !release
        program.checked = checked
        alone?.let { root -> program.packageTag = (nv.compiler.Packages.of(java.io.File(root, nv.compiler.Package.FILE))?.name ?: "p").replace(Regex("[^A-Za-z0-9_]"), "_") }
        guard(null) { loadLibrary("core") }
        for (f in files) guard(f.span) { declareFile(f, library = false) }
        checkOverrides()
        // Declarations the parser already reported on do not stop the bodies from being checked.
        if (errors.any { damaged[it.file]?.contains(it.span?.start?.line) != true }) return program
        elabGlobals()
        for (f in userFns.toList()) force(f)
        fns.anywhere("main")?.let { m -> if (fileOf[m] != null && m in userFns) program.main = m }
        // Nothing would be passed for them: the program would start with whatever the stack held.
        program.main?.takeIf { it.params.isNotEmpty() }?.let { m ->
            val d = m.decl as? FunctionDecl
            val file = fileOf[m]
            if (d != null && file != null) inFile(file) { guard(d.span) {
                throw ElabError("`main` takes no parameters: the arguments of the command line are `args()` of std.process", d.span, file, code = "main-parameters")
            } }
        }
        if (testMode) program.tests += userFns.filter { it.isTest }
        while (pending.isNotEmpty()) force(pending.removeFirst())
        inReadingOrder()
        if (alone != null || inits.isNotEmpty()) severalModules()
        // A test binary runs the @test functions: main() is checked like any function but left out.
        if (testMode) program.main?.let { m -> program.fns.removeAll { it.info === m }; program.main = null }
        else program.fns.removeAll { it.info in checkedFns }
        program.classes += classes.values.distinct()
        program.enums += enums.values.distinct()
        program.globals += globals.values.distinct()
        alone?.let { leaveOnly(it) }
        Purity(this).check()
        Since(this).check()
        if (program.kernels.isNotEmpty()) nv.compiler.backend.Kernels(program, errors).write()
        return program
    }

    private fun library(file: String?) = file == null || file.startsWith("<")

    /** Whether the compiled package that [file] is the interface of was built without its checks. */
    var unchecked: (file: String) -> Boolean = { false }

    /**
     * A function of a compiled package that states `requires`, where the package was built without
     * checks: the program checks them itself, in a function of its own that then calls the
     * package's. So the vendor's inner loops pay for no check, and a caller's mistake is still
     * caught, unless the program is built for release. True when [f] has become that function.
     */
    private fun atBoundary(f: FnInfo): Boolean {
        if (f.unchecked != null) return true
        val d = f.decl
        val file = fileOf[f] ?: return false
        val stated = when (d) { is FunctionDecl -> d.requires.isNotEmpty(); is Ctor -> classRequires(d.cls).isNotEmpty(); else -> false }
        if (!stated || release || contracts == "none" || !unchecked(file)) return false
        val theirs = FnInfo(f.name, f.llvmName, f.typeParams, f.params, f.ret, f.owner, d)
        theirs.isStatic = f.isStatic; theirs.throws = f.throws; theirs.isSequence = f.isSequence; theirs.isPure = f.isPure
        theirs.external = true; theirs.elaborated = true
        fileOf[theirs] = file
        f.unchecked = theirs
        f.llvmName = f.llvmName + ".checked"
        return true
    }

    /**
     * A build of several modules, each compiled by itself: a type of the library that two of them use
     * has a descriptor in both, and the linker keeps one. So each is written whole, with every
     * method, whatever this module happens to call (as C++ does with an inline function).
     */
    private fun severalModules() {
        program.modules = true
        if (alone == null) inPackageOrder()
        for (c in classes.values.toList()) if (library(fileOf[c]) && !c.external) { c.shared = true; needClass(c) }
        for (e in enums.values) if (library(fileOf[e])) e.shared = true
        // A package by itself is all of its functions, called here or not: who will call them is not known.
        // So is a package from source that a compiled package depends on, whose code calls into it.
        val all = whole + setOfNotNull(alone)
        if (all.isNotEmpty()) for (x in fileOf.keys.toList()) {
            val file = fileOf[x] ?: continue
            if (library(file) || compiledFile(file) || nv.compiler.Packages.rootOf(file) !in all) continue
            when (x) { is FnInfo -> if (x !in checkedFns) need(x); is ClassInfo -> { needClass(x); ctors[x]?.let { need(it) } } }
        }
        while (pending.isNotEmpty()) force(pending.removeFirst())
    }

    /**
     * A top-level `let` or `var` is set after those its initialiser reads, itself or through the
     * functions it reaches, wherever in the file each is written: the rule of Go. Among those that
     * are ready the one declared first goes first, so declarations that read nothing of each other
     * keep their order. Two that each need the other first have no order, which is an error.
     */
    private fun inReadingOrder() {
        val inits = program.globalInit.filterIsInstance<SAssignGlobal>()
        if (inits.isEmpty()) return
        val bodies = program.fns.associateBy { it.info }
        val readBy = HashMap<FnInfo, Set<Global>>()
        fun through(f: FnInfo, seen: MutableSet<FnInfo>, out: MutableSet<Global>) {
            if (!seen.add(f)) return
            readBy[f]?.let { out += it; return }
            val fn = bodies[f] ?: return
            scan(fn.body + (fn.exit?.checks ?: emptyList())) { n ->
                when (n) { is XGlobal -> out += n.g; is XCall -> through(n.fn, seen, out); is XClosure -> through(n.fn, seen, out); is XFnRef -> through(n.fn, seen, out) }
            }
        }
        fun needs(x: X): Set<Global> {
            val out = LinkedHashSet<Global>()
            scan(listOf(SExpr(x))) { n ->
                when (n) {
                    is XGlobal -> out += n.g
                    is XCall, is XClosure, is XFnRef -> {
                        val f = when (n) { is XCall -> n.fn; is XClosure -> n.fn; else -> (n as XFnRef).fn }
                        out += readBy.getOrPut(f) { LinkedHashSet<Global>().also { through(f, HashSet(), it) } }
                    }
                }
            }
            return out
        }
        val waiting = inits.associateWith { needs(it.x) }.toMutableMap()
        val unset = inits.mapTo(HashSet()) { it.g }
        val order = mutableListOf<S>()
        while (waiting.isNotEmpty()) {
            val next = waiting.entries.firstOrNull { (_, needed) -> needed.none { it in unset } }
            if (next == null) {
                val (stuck, needed) = waiting.entries.first()
                val (_, d, file) = globalDecls.first { it.first === stuck.g }
                val other = needed.first { it in unset }
                inFile(file) { guard(d.span) {
                    throw ElabError(if (other === stuck.g) "the initialiser of '${stuck.g.shown}' reads '${stuck.g.shown}' itself, before it has a value"
                        else "'${stuck.g.shown}' and '${other.shown}' each need the other to be set first: the initialiser of each reads the other, itself or through a function it calls",
                        d.span, file, code = "initialisation-cycle")
                } }
                return
            }
            order += next.key; unset -= next.key.g; waiting.remove(next.key)
        }
        program.globalInit = order + program.globalInit.filter { it !is SAssignGlobal }
    }

    /**
     * The program sets every global of the build: its own and those of packages from source here,
     * those of a compiled package by calling the package's function. A package comes after the ones
     * it depends on, compiled or not, so an initialiser may use what a dependency has set.
     */
    private fun inPackageOrder() {
        val home = globalDecls.associate { it.first to nv.compiler.Packages.rootOf(it.third) }
        val byRoot = program.globalInit.groupBy { (it as? SAssignGlobal)?.g?.let { g -> home[g] } }
        val out = mutableListOf<S>()
        for ((root, init) in order) {
            if (init == null) { out += byRoot[root].orEmpty(); continue }
            val f = FnInfo("init", init, emptyList(), emptyList(), TUnit, null, null).also { it.external = true; it.elaborated = true }
            out += SExpr(XCall(f, emptyList(), TUnit))
        }
        val placed = out.toHashSet()
        program.globalInit = out + program.globalInit.filter { it !in placed }
    }

    /** The exported pure functions of the package at [root] whose contract does not say what they return. */
    fun unspecified(root: String): List<String> = fileOf.entries.mapNotNull { (x, file) ->
        val f = x as? FnInfo ?: return@mapNotNull null
        val d = f.decl as? FunctionDecl ?: return@mapNotNull null
        if (!f.isPure || !exported(f) || library(file) || nv.compiler.Packages.rootOf(file) != nv.compiler.Packages.rootOf(root + "/" + nv.compiler.Package.FILE)) return@mapNotNull null
        val says = d.ensures.any { c -> ((if (c.condition is ParenExpr) (c.condition as ParenExpr).inner else c.condition) as? BinaryExpr)?.let { it.op == BinaryOp.EQ && (it.left as? IdentExpr)?.name == "result" } == true }
        if (says) null else (f.owner?.let { it.name + "." } ?: "") + f.name
    }

    /** Whether a program that uses the package may name the function: what its interface file lists and its module exports. */
    internal fun exported(f: FnInfo): Boolean {
        val owner = f.owner
        if (owner != null && !exported(owner)) return false
        val d = f.decl.let { if (it is ExtFn) it.decl else it }
        return when (d) {
            is FunctionDecl -> d.visibility == Visibility.PUBLIC || owner?.kind == ClassKind.INTERFACE
            is FunctionSignatureDecl -> d.visibility == Visibility.PUBLIC || owner?.kind == ClassKind.INTERFACE
            is ComputedPropertyDecl -> d.visibility == Visibility.PUBLIC || owner?.kind == ClassKind.INTERFACE || d.annotations.any { it.name == "model" }
            is SubscriptDecl -> d.visibility == Visibility.PUBLIC
            is Ctor -> true
            is SetterBlock, is LazyGetter, is Forwarder, is ConfigLoader -> owner != null
            else -> false
        }
    }
    internal fun exported(c: ClassInfo) = visibilityOf(c) == Visibility.PUBLIC
    internal fun exported(e: EnumInfo) = (e.decl as? EnumDecl)?.visibility == Visibility.PUBLIC

    /**
     * Makes the program the module of the package at [root] and nothing else. The functions of the
     * packages it depends on are left out and called by their symbols: the program that links this
     * module has them, from source or from a module of their own. What the package does not export,
     * and its copies of the library's functions, are hidden from the linker.
     */
    private fun leaveOnly(root: String) {
        fun own(file: String?) = file != null && !library(file) && nv.compiler.Packages.rootOf(file) == root
        val name = nv.compiler.Packages.of(java.io.File(root, nv.compiler.Package.FILE))?.name ?: java.io.File(root).name
        program.packageInit = nv.compiler.Package.init(name)
        program.main = null
        program.fns.removeAll { fn ->
            val file = fileOf[fn.info] ?: fn.writtenIn ?: fn.file
            when {
                library(file) -> { fn.info.hidden = true; false }
                own(file) -> { fn.info.hidden = !exported(fn.info); false }
                else -> { fn.info.external = true; true }
            }
        }
        for (c in program.classes) { val file = fileOf[c]; if (library(file)) continue; if (own(file)) c.hidden = !exported(c) else c.external = true }
        for (e in program.enums) { val file = fileOf[e]; if (library(file)) continue; if (own(file)) e.hidden = !exported(e) else e.external = true }
        val mine = HashSet<Global>()
        for ((g, d, file) in globalDecls) {
            if (!own(file)) { g.external = true; continue }
            mine += g
            g.hidden = when (d) { is LetDecl -> d.visibility; is VarDecl -> d.visibility; else -> Visibility.FILE_PRIVATE } != Visibility.PUBLIC
        }
        program.globalInit = program.globalInit.filter { it !is SAssignGlobal || it.g in mine }
    }

    /**
     * `override fn` must replace something: a method of a superclass, or one an interface of the class
     * declares. And a method that replaces a superclass method must say `override`.
     */
    private fun checkOverrides() {
        for (f in userFns) {
            val owner = f.owner ?: continue
            val decl = f.decl as? FunctionDecl ?: continue
            if (f.isStatic || owner.kind == ClassKind.INTERFACE) continue
            val marked = decl.annotations.any { it.name == "override" }
            var inherited: ClassInfo? = owner.parent
            while (inherited != null && inherited.methods[f.name] == null) inherited = inherited.parent
            val declaredByInterface = owner.allInterfaces().any { it.methods.containsKey(f.name) }
            val file = fileOf[f] ?: ""
            if (marked && inherited == null && !declaredByInterface)
                errors += Diagnostic("'${f.name}' is marked override, but no superclass or interface of '${owner.name}' has a method of that name", decl.span, file)
            if (!marked && inherited != null && inherited.kind != ClassKind.INTERFACE)
                errors += Diagnostic("'${f.name}' replaces the method of '${inherited.name}'; write `override fn ${f.name}`", decl.span, file)
        }
    }

    /** The visibility a type was declared with. A variant has that of its sealed class. */
    internal fun visibilityOf(ci: ClassInfo): Visibility? = when (val d = (if (ci.kind == ClassKind.VARIANT) ci.parent?.decl ?: ci.decl else ci.decl)) {
        is ClassDecl -> d.visibility
        is StructDecl -> d.visibility
        is RecordDecl -> d.visibility
        is InterfaceDecl -> d.visibility
        is SealedClassDecl -> d.visibility
        is EnumDecl -> d.visibility
        else -> null
    }

    internal fun checkVisible(name: String, home: String?, vis: Visibility?, span: SourceSpan?) = scope.checkVisible(name, home, vis, span)

    internal inline fun guard(span: SourceSpan?, block: () -> Unit) {
        try { block() } catch (e: ElabError) { errors += Diagnostic(e.message ?: "error", e.span ?: span, currentFile, e) }
    }

    /** Elaborate a function body if that has not happened yet. */
    internal fun force(f: FnInfo) {
        if (f.elaborated || f.inProgress || f.isAbstract || f.cSymbol != null) return
        if (compiledFile(fileOf[f]) && !clausesOfInterfaces && !atBoundary(f)) { f.external = true; f.elaborated = true; return }
        f.inProgress = true
        val savedCtx = if (::cur.isInitialized) cur else null
        inFile(fileOf[f] ?: currentFile) {
            try { elabFn(f) } catch (e: ElabError) {
                errors += Diagnostic(e.message ?: "error", e.span, currentFile, e)
            } finally {
                f.inProgress = false; f.elaborated = true
                if (savedCtx != null) cur = savedCtx
            }
        }
    }

    /** Mark a function as needed. User functions are all elaborated; library ones only on demand. */
    internal fun need(f: FnInfo) {
        if (f.elaborated || f.inProgress) return
        pending.addLast(f)
        // Creating an object makes every method of its class reachable through the method table.
        (f.decl as? Ctor)?.let { needClass(it.cls) }
    }

    private val neededClasses = HashSet<ClassInfo>()
    private fun needClass(ci: ClassInfo) {
        if (!neededClasses.add(ci)) return
        ci.methods.values.forEach { it.forEach(::need) }
        ci.properties.values.forEach(::need)
        ci.setters.values.forEach(::need)
        for (i in ci.allInterfaces()) {
            i.methods.values.forEach { l -> l.filter { !it.isAbstract }.forEach(::need) }
            i.properties.values.filter { !it.isAbstract }.forEach(::need)
        }
        ci.parent?.let(::needClass)
    }

    // ── library modules ───────────────────────────────────────────────────

    internal fun loadLibrary(name: String): Boolean {
        if (!loadedModules.add(name)) return true
        val file = loadModule(name) ?: return false
        // Declaring a file makes it the current one; the file that asked for the module is current again afterwards.
        inFile(currentFile) { declareFile(file, library = true, moduleName = name) }
        return true
    }

    // ── declarations ──────────────────────────────────────────────────────

    private fun flatten(decls: List<Decl>): List<Decl> = decls.flatMap { d ->
        if (d is ConditionalCompilationBlock) flatten(if (ccHolds(d.predicate)) d.thenDecls else d.elseDecls) else listOf(d)
    }

    private fun ccHolds(p: CCPredicate): Boolean = when (p) {
        is CCPlatform -> p.platform.lowercase() == (platform ?: hostPlatform())
        is CCArch -> normArch(p.arch) == normArch(targetArch)
        is CCDebug -> !release
        is CCRelease -> release
        is CCFeature -> false
    }

    internal fun normArch(a: String) = when (a.lowercase()) { "aarch64", "arm64" -> "arm64"; "x86_64", "amd64", "x64" -> "x86_64"; else -> a.lowercase() }
    internal fun hostPlatform(): String {
        val os = System.getProperty("os.name").lowercase()
        return when { "mac" in os || "darwin" in os -> "macos"; "win" in os -> "windows"; else -> "linux" }
    }

    internal fun declareFile(file: SourceFile, library: Boolean, moduleName: String? = null) {
        currentFile = file.sourcePath
        if (file.sourcePath == "<std>/sql.nv" || file.module?.name?.text == "std.sql") sqlHome += file.sourcePath
        val decls = flatten(file.declarations)
        val table = HashMap<String, Any>()
        fileTables[file.sourcePath] = table
        val modName = moduleName ?: file.module?.name?.text
        if (modName != null) {
            modules[modName] = table
            modules.putIfAbsent(modName.substringAfterLast('.'), table)
        }
        for (imp in file.imports) {
            val n = if (imp.name.text.startsWith("std.")) imp.name.text else canonicalModule(imp.name.text, file.sourcePath)
            val short = n.removePrefix("std.")
            if (n.startsWith("std.") && short in PLANNED_MODULES) {
                if (!library) errors += Diagnostic("std.$short is not available yet: the module is planned and not implemented (docs/roadmap.md)", imp.span, file.sourcePath)
                continue
            }
            if (!n.startsWith("std.")) refuseImport(n, file.sourcePath)?.let { why ->
                errors += Diagnostic(why, imp.span, file.sourcePath)
                continue
            }
            if (!n.startsWith("std.")) (loadModule(short) ?: loadModule(n))?.sourcePath?.takeIf { !it.startsWith("<") }?.let {
                importsOf.getOrPut(file.sourcePath) { LinkedHashSet() } += it
            }
            if (n.startsWith("std.") || loadModule(short) != null) {
                if (!loadLibrary(short)) loadLibrary(n)
                if (file.sourcePath.startsWith("<std>")) loadModule(short)?.sourcePath?.let { scope.libraryImports.getOrPut(file.sourcePath) { LinkedHashSet() } += it }
                (modules[short] ?: modules[n])?.let { t -> modules[imp.alias ?: n.substringAfterLast('.')] = t; modules[n] = t }
            } else if (!loadLibrary(n)) {
                // Also for a file that was imported: its author could not have seen the error otherwise.
                if (!library || !file.sourcePath.startsWith("<")) errors += Diagnostic("cannot find module '$n'" + (whyMissing(n, currentFile)?.let { ": $it" } ?: ""), imp.span, currentFile)
            } else {
                modules[n]?.let { t -> modules[imp.alias ?: n.substringAfterLast('.')] = t }
            }
        }
        // 1. type names
        val newClasses = mutableListOf<ClassInfo>()
        fun cls(name: String, kind: ClassKind, tps: List<TypeParam>, d: Decl, anns: List<Annotation>): ClassInfo {
            if (!library && classes[name]?.let { fileOf[it] == currentFile } == true) err("type '$name' is declared twice", d.span)
            val ci = ClassInfo(name, kind, tps.map { it.name }, d).also { it.home = scopeOf(currentFile); it.external = compiledFile(currentFile) }
            ci.annotations = anns
            // Parked for good (ADR-012): every object has a header, and nothing in the program is laid out as C would lay it out.
            anns.firstOrNull { it.name == "CLayout" }?.let {
                throw ElabError("there is no @CLayout: '$name' is not laid out as C lays out a struct. Pass its fields to an `@c` block as separate variables and build the C struct there",
                    it.span, code = "no-c-layout")
            }
            for (a in anns) if (a.name == "derive") for (arg in a.args) {
                val n = (arg.value as? AnnotationIdentValue)?.name?.text ?: (arg.value as? AnnotationStrValue)?.value ?: continue
                if (n == "All") ci.derives += listOf("Show", "Eq", "Compare", "Hash", "Copy") else ci.derives += n
            }
            if (anns.any { it.name == "newtype" }) ci.isNewtype = true
            classes[name] = ci; table[name] = ci; fileOf[ci] = currentFile; newClasses += ci
            return ci
        }
        for (d in decls) guard(d.span) {
            when (d) {
                is ClassDecl -> cls(d.name, ClassKind.CLASS, d.typeParams, d, d.annotations)
                is StructDecl -> cls(d.name, ClassKind.STRUCT, d.typeParams, d, d.annotations)
                is RecordDecl -> cls(d.name, ClassKind.RECORD, d.typeParams, d, d.annotations)
                is InterfaceDecl -> cls(d.name, ClassKind.INTERFACE, d.typeParams, d, d.annotations)
                is SealedClassDecl -> {
                    val base = cls(d.name, ClassKind.SEALED, d.typeParams, d, d.annotations)
                    for (v in d.variants) {
                        val vi = ClassInfo(v.name, ClassKind.VARIANT, base.typeParams, d).also { it.home = scopeOf(currentFile); it.external = compiledFile(currentFile) }
                        vi.parent = base; base.variants += vi; base.subclasses += vi
                        classes[v.name] = vi; table[v.name] = vi; fileOf[vi] = currentFile
                    }
                }
                is EnumDecl -> {
                    if (d.cases.any { it.associatedParams.isNotEmpty() }) {
                        val base = cls(d.name, ClassKind.SEALED, emptyList(), d, d.annotations)
                        for (c in d.cases) {
                            val vi = ClassInfo(c.name, ClassKind.VARIANT, emptyList(), d).also { it.home = scopeOf(currentFile); it.external = compiledFile(currentFile) }
                            vi.parent = base; base.variants += vi; base.subclasses += vi
                            classes[c.name] = vi; table[c.name] = vi; fileOf[vi] = currentFile
                        }
                    } else {
                        val ei = EnumInfo(d.name, d.cases.map { it.name }, null, d).also { it.home = scopeOf(currentFile); it.external = compiledFile(currentFile) }
                        d.cases.forEach { ei.rawValues += it.rawValue }
                        enums[d.name] = ei; table[d.name] = ei; fileOf[ei] = currentFile
                        for (c in d.cases) enumCases.getOrPut(c.name) { mutableListOf() } += ei
                    }
                }
                is TypeAliasDecl -> aliases[d.name] = d
                else -> {}
            }
        }
        // 2. members and signatures
        for (ci in newClasses) guard(ci.decl?.span) { fillClass(ci) }
        for (d in decls) guard(d.span) {
            when (d) {
                is FunctionDecl -> {
                    val f = declareFn(d.name, d.annotations, d.typeParams, d.params, d.returnType, d.throwsType, d, null, library)
                    if (!library && (fileTables[currentFile]?.get(d.name) as? FnInfo)?.let { it in userFns } == true) err("function '${d.name}' is declared twice", d.span)
                    if (library && fns.anywhere(d.name)?.let { it in userFns } == true) { table[d.name] = f; fns.behind(d.name, f) } else { fns[d.name] = f; table[d.name] = f }
                    if (!library) { userFns += f; declareExamples(d.name, d.examples) }
                }
                is LawDecl -> if (!library) declareChecked("law", "law (line ${d.span.start.line})", Checked(d.span, "", null, d.claim))
                is FunctionSignatureDecl -> {
                    val f = declareFn(d.name, d.annotations, d.typeParams, d.params, d.returnType, d.throwsType, d, null, library)
                    if (f.cSymbol == null) err("function '${d.name}' has no body and no @extern annotation", d.span)
                    if ((d.requires.isNotEmpty() && checksOn("requires")) || (d.ensures.isNotEmpty() && checksOn("ensures"))) {
                        // The declared function becomes the checks around a call of a twin that is the C function.
                        if (f.typeParams.isNotEmpty()) err("a generic @extern function cannot have requires or ensures clauses yet", d.span)
                        val twin = FnInfo(f.name, f.llvmName + ".unchecked", f.typeParams, f.params, f.ret, null, d)
                        twin.cSymbol = f.cSymbol; twin.foreignAbi = f.foreignAbi; twin.throws = f.throws; twin.isPure = f.isPure
                        fileOf[twin] = currentFile
                        f.cSymbol = null; f.unchecked = twin
                    }
                    if (!library) declareExamples(d.name, d.examples)
                    if (!(library && fns.anywhere(d.name)?.let { it in userFns } == true)) fns[d.name] = f else fns.behind(d.name, f)
                    table[d.name] = f
                }
                is LetDecl -> declareGlobal(d.name, d.typeAnnotation, d, table)
                is VarDecl -> declareGlobal(d.name, d.typeAnnotation, d, table)
                is ExtendDecl -> declareExtension(d, library)
                else -> {}
            }
        }
    }

    private fun declareGlobal(name: String, ann: TypeNode?, d: Decl, table: HashMap<String, Any>) {
        val g = Global(symbol("", name).removePrefix("."), if (ann != null) resolveType(ann, emptySet()) else meta(), name)
        g.external = compiledFile(currentFile)
        globals[name] = g; table[name] = g
        globalDecls += Triple(g, d, currentFile)
    }

    private fun declareExamples(of: String, examples: List<Example>) {
        if (compiledFile(currentFile)) return      // the package's own tests ran them
        for (x in examples) declareChecked("example of $of", "example of $of (line ${x.span.start.line})", Checked(x.span, of, x, null))
    }

    private fun declareChecked(name: String, shown: String, c: Checked) {
        val f = FnInfo(name, fresh("nv.x."), emptyList(), emptyList(), TUnit, null, c)
        f.isTest = true; f.testName = shown
        fileOf[f] = currentFile
        userFns += f; checkedFns += f
    }

    internal fun annStr(a: Annotation, key: String?): String? {
        val arg = a.args.firstOrNull { it.name == key } ?: (if (key == null || a.args.size == 1) a.args.firstOrNull { it.name == null } else null) ?: return null
        return when (val v = arg.value) { is AnnotationStrValue -> v.value; is AnnotationIdentValue -> v.name.text; is AnnotationIntValue -> v.text; is AnnotationBoolValue -> v.value.toString() }
    }

    internal fun declareFn(
        name: String, anns: List<Annotation>, tps: List<TypeParam>, params: List<Param>, ret: TypeNode?, throws: TypeNode?,
        decl: Any, owner: ClassInfo?, library: Boolean, on: String? = null,
    ): FnInfo {
        val tpNames = tps.map { it.name }
        val scope = tpNames.toSet() + (owner?.typeParams ?: emptyList())
        params.groupBy { it.name }.values.firstOrNull { it.size > 1 }?.let { err("'$name' has two parameters named '${it[0].name}'", it[1].span) }
        val ps = params.map { ParamInfo(it.name, resolveType(it.type, scope), it.default, it.isVariadic) }
        var rt: Ty = if (ret != null) resolveType(ret, scope) else if (decl is FunctionSignatureDecl || owner?.kind == ClassKind.INTERFACE) TUnit else meta()
        val th = throws?.let { resolveType(it, scope) }
        if (th != null) rt = TResult(if (ret == null) TUnit else rt, th)
        val llvm = when {
            owner != null && anns.any { it.name == "static" } -> "nv.s.${owner.sym}.$name"
            owner != null -> "nv.m.${owner.sym}.$name"
            name == "main" && !library -> "nv.user.main"
            // What is added to a type carries the type, so `show` on two types in one file are two names whatever else the file has.
            on != null -> symbol("nv.f", on.replace(Regex("[^A-Za-z0-9_]"), "_") + "." + name)
            else -> symbol("nv.f", name)
        }
        // `print` and "{x}" find this method by its name alone, so it has to be the one they expect.
        if (owner != null && (name == "toString" || name == "str") && anns.none { it.name == "static" } && (ps.isNotEmpty() || (ret != null && rt.head() != TStr)))
            throw ElabError("'$name' is the method that `print` and \"{…}\" call to show a ${owner.name}: it takes nothing and returns a str. Give this one another name",
                (decl as? Node)?.span, code = "display-method")
        val f = FnInfo(name, llvm, tpNames, ps, rt, owner, decl)
        f.throws = th
        f.isSequence = rt.head() is TSeq
        for (a in anns) when (a.name) {
            "extern" -> {
                // Parked for good (ADR-012): a mangled name says nothing of overloads, templates or `this`, and a @cpp block has them all.
                a.args.firstOrNull { it.name == "cxx" }?.let {
                    throw ElabError("there is no @extern(cxx: …): a C++ function is not declared by its name. Give '$name' a body with a `@cpp` block that calls it, and the C++ compiler finds the name, the overload and the template",
                        a.span, code = "no-cxx-extern")
                }
                val sym = annStr(a, "fn") ?: annStr(a, null) ?: name
                f.cSymbol = sym
                f.foreignAbi = !sym.startsWith("nv_")
                annStr(a, "lib")?.let { if (it !in setOf("c", "m", "pthread")) program.linkLibs += it }
            }
            // A C header for the program's companion C file: `@include("x.h")`, or
            // `@include("x.h", define: "X_IMPLEMENTATION")` for a single-header library.
            "include" -> {
                val header = a.args.firstOrNull { it.name == null }?.let { (it.value as? AnnotationStrValue)?.value }
                    ?: err("@include takes the header's name as a string", a.span)
                val define = annStr(a, "define")?.let { "#define $it\n" } ?: ""
                program.cIncludes += define + "#include " + (if (header.startsWith("<")) header else "\"$header\"")
                if (program.cDir == null && !currentFile.startsWith("<")) program.cDir = java.io.File(currentFile).absoluteFile.parent
            }
            "test" -> { f.isTest = true; f.testName = annStr(a, "description") ?: annStr(a, null) ?: name }
            "static" -> f.isStatic = true
            "pure" -> f.isPure = true
            "gpu" -> throw ElabError("there is no @gpu: a function is not marked for the graphics processor. Write `gpu` after the collection of a comprehension or a quantifier, as in `[$name(i) for i in [0, n[ gpu]`, and the functions that expression calls go with it",
                a.span, code = "gpu", fix = nv.compiler.Suggestion("remove @gpu", a.span, ""))
        }
        fileOf[f] = currentFile
        return f
    }

    private fun typeKey(t: NamedTypeNode): String = when (val n = t.name.text) {
        "int", "int64", "i64" -> "int"; "float", "float64", "f64" -> "float"; "str", "string" -> "str"
        "bool" -> "bool"; "char" -> "char"; "Array", "List" -> "array"; "Map" -> "map"; else -> n
    }

    private fun declareExtension(d: ExtendDecl, library: Boolean) {
        val key = typeKey(d.target)
        val ci = classes[key]
        for (m in flatten(d.members)) when (m) {
            is FunctionDecl -> {
                if (m.annotations.any { it.name == "static" }) throw ElabError("an extension adds methods to the values of a type, and a `static fn` belongs to the type's own declaration: " +
                    "write '${m.name}' as a function outside the `extend`", m.span, code = "static-in-extension")
                if (ci != null) {
                    val f = declareFn(m.name, m.annotations, m.typeParams, m.params, m.returnType, m.throwsType, m, ci, library)
                    ci.methods.getOrPut(m.name) { mutableListOf() }.add(0, f)
                    if (!library) userFns += f
                } else {
                    val f = declareFn(m.name, m.annotations, m.typeParams, m.params, m.returnType, m.throwsType, ExtFn(m, key), null, library, key)
                    extMethods.getOrPut(key) { HashMap() }[m.name] = f
                    if (!library) userFns += f
                }
                if (!library) declareExamples("${d.target.name.text}.${m.name}", m.examples)
            }
            is ComputedPropertyDecl -> {
                if (ci != null) {
                    val f = FnInfo("get:${m.name}", "nv.m.${ci.sym}.get.${m.name}", emptyList(), emptyList(), resolveType(m.returnType, ci.typeParams.toSet()), ci, m)
                    fileOf[f] = currentFile; ci.properties[m.name] = f
                    if (isModel(f)) f.isPure = true
                    if (!library) userFns += f
                } else {
                    val f = FnInfo(m.name, symbol("nv.f", key.replace(Regex("[^A-Za-z0-9_]"), "_") + "." + m.name), emptyList(), emptyList(), resolveType(m.returnType, emptySet()), null, ExtFn(m, key))
                    fileOf[f] = currentFile
                    extProps.getOrPut(key) { HashMap() }[m.name] = f
                    if (!library) userFns += f
                }
            }
            else -> {}
        }
        if (ci != null) for (c in d.conformances) (resolveType(c, ci.typeParams.toSet()).head() as? TClass)?.let { if (it.info !in ci.interfaces) ci.interfaces += it.info }
    }

    /** An extension member on a type that is not a class: `self` has the type named by [key]. */
    internal class ExtFn(val decl: Decl, val key: String)

    internal fun selfTypeOfKey(key: String): Ty = when (key) {
        "int" -> TInt; "float" -> TFloat; "str" -> TStr; "bool" -> TBool; "char" -> TChar
        "array" -> TArray(meta()); "map" -> TMap(meta(), meta())
        else -> enums[key]?.let { TEnum(it) } ?: TAny
    }

    private val filled = HashSet<ClassInfo>()

    private fun fillClass(ci: ClassInfo) {
        if (!filled.add(ci)) return
        val d = ci.decl
        val scope = ci.typeParams.toSet()
        val supers: List<TypeNode>; val ctorParams: List<ConstructorParam>; val members: List<Decl>
        when (d) {
            is ClassDecl -> { supers = d.superTypes; ctorParams = d.constructorParams; members = flatten(d.members); if (d.delegations.isNotEmpty()) delegations[ci] = d.delegations }
            is StructDecl -> { supers = d.superTypes; ctorParams = d.constructorParams; members = flatten(d.members) }
            is RecordDecl -> { supers = d.superTypes; ctorParams = d.constructorParams; members = flatten(d.members) }
            is InterfaceDecl -> { supers = d.superTypes; ctorParams = emptyList(); members = flatten(d.members) }
            is SealedClassDecl -> { supers = d.superTypes; ctorParams = emptyList(); members = emptyList() }
            else -> { supers = emptyList(); ctorParams = emptyList(); members = emptyList() }
        }
        val superNodes = supers + (delegations[ci]?.map { it.first } ?: emptyList())
        for (s in superNodes) {
            if (s is NamedTypeNode && s.name.text in setOf("Error", "Any", "Printable", "Equatable", "Hashable", "Comparable", "Copyable")) continue
            val st = resolveType(s, scope).head() as? TClass ?: continue
            fillClass(st.info)
            if (st.info.kind == ClassKind.INTERFACE) { ci.interfaces += st.info; ci.implemented += st }
            else {
                if (ci.parent != null) err("'${ci.name}' has more than one superclass", s.span)
                // The package's code calls the methods of its class directly, as it was compiled with no subclass in sight.
                if (st.info.external && !ci.external) err("'${ci.name}' cannot extend '${st.info.name}': a class of a compiled package is not open to subclasses; implement an interface of the package, or hold a '${st.info.name}' in a field", s.span)
                ci.parent = st.info; st.info.subclasses += ci
            }
        }
        val parent = ci.parent
        if (parent != null) ci.fields += parent.fields
        else for (tp in ci.typeParams) ci.fields += FieldInfo("$$tp", TRaw, false, null, false).also { it.hidden = true }
        val ctorPs = mutableListOf<ParamInfo>()
        fun addCtorParam(p: ConstructorParam, mutable: Boolean) {
            val ty = resolveType(p.type, scope)
            if (ctorPs.any { it.name == p.name }) err("'${ci.name}' has two parameters named '${p.name}'", p.span)
            ctorPs += ParamInfo(p.name, ty, p.default)
            if (ci.fields.none { it.name == p.name })
                ci.fields += FieldInfo(p.name, ty, mutable, p.default, true).also { if (ci.kind != ClassKind.VARIANT) it.visibility = p.visibility }
        }
        ctorParams.forEach { addCtorParam(it, true) }
        if (ci.kind == ClassKind.VARIANT) {
            val vp = when (d) {
                is SealedClassDecl -> d.variants.first { it.name == ci.name }.params
                is EnumDecl -> d.cases.first { it.name == ci.name }.associatedParams
                else -> emptyList()
            }
            vp.forEach { addCtorParam(it, false) }
        }
        if (d is SealedClassDecl || (d is EnumDecl && ci.kind == ClassKind.SEALED)) for (v in ci.variants) fillClass(v)
        ci.ctorParamCount = ctorPs.size
        // After the constructor's parameters, so that an interface file can give the slot as a field of its body.
        delegations[ci]?.forEachIndexed { i, _ -> ci.fields += FieldInfo("\$by.$i", TAny, false, null, false).also { it.hidden = true } }
        val inits = mutableListOf<InitBlock>()
        val bodyFields = HashSet<String>()
        for (m in members) when (m) {
            is FieldDecl -> {
                if (ctorPs.any { it.name == m.name } || !bodyFields.add(m.name))
                    err("'${ci.name}' already has a field named '${m.name}'", m.span)
                val f = FieldInfo(m.name, resolveType(m.typeAnnotation, scope), m.isMutable, m.initializer, false).also { it.visibility = m.visibility }
                if (m.annotations.any { it.name == "lazy" }) {
                    // The value lives in a hidden slot; a generated getter fills it on first use.
                    val slot = FieldInfo("$" + "lazy." + m.name, f.ty, true, null, false).also { it.hidden = true; it.lazyInit = m.initializer }
                    val flag = FieldInfo("$" + "set." + m.name, TBool, true, null, false).also { it.hidden = true }
                    ci.fields += slot; ci.fields += flag
                    val g = FnInfo("get:${m.name}", "nv.m.${ci.sym}.get.${m.name}", emptyList(), emptyList(), f.ty, ci, LazyGetter(slot, flag))
                    fileOf[g] = currentFile; ci.properties[m.name] = g; pendingOrUser(g)
                } else ci.fields += f
            }
            is FunctionDecl -> {
                val f = declareFn(m.name, m.annotations, m.typeParams, m.params, m.returnType, m.throwsType, m, ci, declaringLibraryNow())
                if (f.isStatic) {
                    if (ci.typeParams.isNotEmpty()) err("a generic class cannot have static functions yet", m.span)
                    ci.statics.getOrPut(m.name) { mutableListOf() } += f
                } else ci.methods.getOrPut(m.name) { mutableListOf() } += f
                pendingOrUser(f)
                if (!declaringLibraryNow()) declareExamples("${ci.name}.${m.name}", m.examples)
            }
            is FunctionSignatureDecl -> {
                val f = declareFn(m.name, m.annotations, m.typeParams, m.params, m.returnType, m.throwsType, m, ci, declaringLibraryNow())
                f.isAbstract = f.cSymbol == null
                ci.methods.getOrPut(m.name) { mutableListOf() } += f
            }
            is ComputedPropertyDecl -> {
                val ty = resolveType(m.returnType, scope)
                val g = FnInfo("get:${m.name}", "nv.m.${ci.sym}.get.${m.name}", emptyList(), emptyList(), ty, ci, m)
                fileOf[g] = currentFile; ci.properties[m.name] = g
                val pure = m.annotations.any { it.name == "pure" }
                if (pure) g.isPure = true
                if (ci.kind == ClassKind.INTERFACE && m.getter.isEmpty()) g.isAbstract = true else pendingOrUser(g)
                m.setter?.let { sb ->
                    val s = FnInfo("set:${m.name}", "nv.m.${ci.sym}.set.${m.name}", emptyList(), listOf(ParamInfo(sb.paramName, ty, null)), TUnit, ci, sb)
                    if (pure) s.isPure = true
                    if (m.visibility == Visibility.PUBLIC) publicSetters += sb
                    fileOf[s] = currentFile; ci.setters[m.name] = s; pendingOrUser(s)
                }
                if (!declaringLibraryNow()) declareExamples("${ci.name}.${m.name}", m.examples)
            }
            is SubscriptDecl -> {
                val name = if (m.isSetter) "[]=" else "[]"
                val ps = m.params.map { ParamInfo(it.name, resolveType(it.type, scope), it.default) } +
                    (m.setterValueParam?.let { listOf(ParamInfo(it.name, resolveType(it.type, scope), null)) } ?: emptyList())
                val f = FnInfo(name, "nv.m.${ci.sym}.$name", emptyList(), ps, m.returnType?.let { resolveType(it, scope) } ?: TUnit, ci, m)
                if (m.annotations.any { it.name == "pure" }) f.isPure = true
                fileOf[f] = currentFile
                ci.methods.getOrPut(name) { mutableListOf() } += f
                pendingOrUser(f)
                if (!declaringLibraryNow()) declareExamples("${ci.name}.$name", m.examples)
            }
            is InitBlock -> inits += m
            is RequiresDecl -> if (ci.kind !in setOf(ClassKind.CLASS, ClassKind.STRUCT, ClassKind.RECORD))
                err("`requires` here is the precondition of a constructor: it belongs in the body of a class, a struct or a record", m.span)
            is InvariantDecl -> if (ci.kind !in setOf(ClassKind.CLASS, ClassKind.STRUCT, ClassKind.RECORD))
                err("an invariant belongs in the body of a class, a struct or a record", m.span)
            else -> {}
        }
        if (inits.isNotEmpty()) initBlocks[ci] = inits
        // `: I by expr` — every member of I that the class does not define itself is forwarded to the delegate.
        delegations[ci]?.forEachIndexed { i, (node, _) ->
            val st = resolveType(node, scope).head() as? TClass ?: return@forEachIndexed
            val slot = ci.fields.first { it.name == "\$by.$i" }
            val seen = HashSet<ClassInfo>()
            fun forward(iface: ClassInfo, args: Map<String, Ty>) {
                if (!seen.add(iface)) return
                for ((name, overloads) in iface.methods) {
                    if (ci.methods.containsKey(name)) continue
                    for (m in overloads) {
                        if (m.typeParams.isNotEmpty()) continue
                        val ps = m.params.map { ParamInfo(it.name, it.ty.subst(args), null, it.variadic) }
                        val f = FnInfo(name, "nv.m.${ci.sym}.$name", emptyList(), ps, m.ret.subst(args), ci, Forwarder(slot, m, name))
                        fileOf[f] = currentFile
                        ci.methods.getOrPut(name) { mutableListOf() } += f
                        pendingOrUser(f)
                    }
                }
                for ((name, g) in iface.properties) {
                    if (ci.properties.containsKey(name) || ci.fields.any { it.name == name }) continue
                    val f = FnInfo("get:$name", "nv.m.${ci.sym}.get.$name", emptyList(), emptyList(), g.ret.subst(args), ci, Forwarder(slot, g, "get:$name"))
                    fileOf[f] = currentFile; ci.properties[name] = f; pendingOrUser(f)
                }
                iface.interfaces.forEach { forward(it, emptyMap()) }
            }
            forward(st.info, st.info.typeParams.zip(st.args).toMap())
        }
        if (ci.kind != ClassKind.INTERFACE && ci.kind != ClassKind.SEALED) {
            val ctor = FnInfo("new", "nv.new.${ci.sym}", ci.typeParams, ctorPs, TClass(ci, ci.typeParams.map { TParam(it) }), null, Ctor(ci))
            fileOf[ctor] = currentFile
            ctors[ci] = ctor
            // @config("prefix"): a generated `T.configLoad() → Result<T, str>` that reads the environment.
            ci.annotations.firstOrNull { it.name == "config" }?.let { a ->
                val f = FnInfo("configLoad", "nv.s.${ci.sym}.configLoad", emptyList(), emptyList(), TResult(TClass(ci, emptyList()), TStr), ci,
                    ConfigLoader(ci, annStr(a, null) ?: ci.name, ctorParams))
                f.isStatic = true
                fileOf[f] = currentFile
                ci.statics.getOrPut("configLoad") { mutableListOf() } += f
                pendingOrUser(f)
            }
        }
    }

    internal class ConfigLoader(val cls: ClassInfo, val prefix: String, val params: List<ConstructorParam>)
    internal class Ctor(val cls: ClassInfo)
    internal class LazyGetter(val slot: FieldInfo, val flag: FieldInfo)
    internal class Forwarder(val field: FieldInfo, val target: FnInfo, val selector: String)

    private fun pendingOrUser(f: FnInfo) { if (!declaringLibraryNow()) userFns += f }
    private fun declaringLibraryNow() = currentFile.startsWith("<std>")

    // ── types ─────────────────────────────────────────────────────────────

    internal fun resolveType(node: TypeNode, tps: Set<String>): Ty = when (node) {
        is NullableTypeNode -> TNullable(resolveType(node.inner, tps))
        is ArrayTypeNode -> TArray(resolveType(node.element, tps))
        is MatrixTypeNode -> TArray(TArray(resolveType(node.element, tps)))
        is MapTypeNode -> TMap(resolveType(node.key, tps), resolveType(node.value, tps))
        is TupleTypeNode -> when {
            node.fields.isEmpty() -> TUnit
            node.fields.size == 1 && node.fields[0].name == null -> resolveType(node.fields[0].type, tps)
            else -> TTuple(node.fields.map { resolveType(it.type, tps) }, node.fields.map { it.name })
        }
        is FnTypeNode -> TFn(node.paramTypes.map { resolveType(it, tps) }, resolveType(node.returnType, tps))
        is PtrTypeNode -> TPtr(when ((node.inner as? NamedTypeNode)?.name?.text) {
            "byte", "uint8", "u8", "char" -> "u8"; "int8", "i8" -> "i8"; "int16", "i16" -> "i16"
            "int32", "i32" -> "i32"; "uint32", "u32" -> "u32"; "float32", "f32" -> "f32"
            "float", "float64", "f64", "double" -> "f64"; "int", "int64", "i64", "uint", "uint64", "usize" -> "i64"
            else -> err("ptr<…> points at byte, int8, int16, int32, uint32, int, float32 or float", node.span)
        })
        is NamedTypeNode -> {
            val name = node.name.text
            val args = node.typeArgs.map { resolveType(it, tps) }
            fun arg(i: Int) = args.getOrNull(i) ?: err("type '$name' needs ${i + 1} type argument(s)", node.span)
            when {
                name in tps -> TParam(name)
                // A class of the program or the library wins over a built-in type of the same name.
                classes[name] != null -> classType(name, args, node)
                vecType(name) != null -> vecType(name)!!
                else -> when (name) {
                    "int", "int64", "int32", "int16", "int8", "i64", "i32", "uint", "uint64", "uint32", "uint8", "byte", "usize" -> TInt
                    "float", "float64", "float32", "f64", "f32", "double" -> TFloat
                    "bool" -> TBool
                    "str", "string", "String" -> TStr
                    "char" -> TChar
                    "unit", "void", "Unit" -> TUnit
                    "never", "Never" -> TNever
                    "Error", "Any", "any" -> TAny
                    "Self" -> cur.selfClass?.let { c -> TClass(c, c.typeParams.map { TParam(it) }) } ?: TAny
                    "Result" -> TResult(arg(0), args.getOrNull(1) ?: TAny)
                    "Sequence", "Iterator", "Seq", "Iterable" -> TSeq(arg(0))
                    "Channel" -> TChan(arg(0))
                    "Buffer" -> bufferType(arg(0), node.span)
                    "Task", "Future" -> TTask(args.getOrNull(0) ?: TUnit)
                    "Array", "List", "MutableList", "Set" -> if (classes[name] != null) classType(name, args, node) else TArray(arg(0))
                    "Map", "Dict", "MutableMap" -> if (classes[name] != null) classType(name, args, node) else TMap(arg(0), arg(1))
                    "Option", "Optional" -> if (classes[name] != null) classType(name, args, node) else TNullable(arg(0))
                    else -> {
                        val short = name.substringAfterLast('.')
                        aliases[short]?.let { a -> resolveType(a.aliasedType, a.typeParams.map { it.name }.toSet()).subst(a.typeParams.map { it.name }.zip(args).toMap()) }
                            ?: enums[short]?.let { recordUse(if (node.name.parts.size == 1) node.name.span else memberSpan(node.name.span, short), short, it); TEnum(it) }
                            ?: if (classes[short] != null) classType(short, args, node)
                            else if (libraryType(short)) resolveType(node, tps)
                            else err("unknown type '$name'" + didYouMean(name, types = true), node.span)
                    }
                }
            }
        }
    }

    /** `f64x2`, `f64x4`, `f64x8`, `i64x2`, `i64x4`, `i64x8`. */
    internal fun vecType(name: String): TVec? {
        // What a Buffer<f32x4> holds reads as f64x4, as an f32 reads as float: the name is accepted for it.
        if (name == "f32x4") return TVec(true, 4)
        val m = Regex("([fi])64x([248])").matchEntire(name) ?: return null
        return TVec(m.groupValues[1] == "f", m.groupValues[2].toInt())
    }

    internal fun requireUnsafe(what: String, span: SourceSpan?) {
        var c: FnCtx? = cur
        while (c != null) { if (c.unsafeDepth > 0) return; c = c.parent }
        err("$what is only allowed inside an unsafe block", span)
    }

    /** Library types are loaded when a program first names one. */
    private fun libraryType(name: String): Boolean {
        val mod = LIBRARY_TYPES[name] ?: return false
        if (mod in loadedModules) return false
        val ok = loadLibrary(mod)
        return ok && (classes[name] != null || enums[name] != null || aliases[name] != null)
    }

    private fun classType(name: String, args: List<Ty>, node: TypeNode): Ty {
        // Where a type is named is a use of it, as a call is of a function: an editor goes from there to the class.
        (node as? NamedTypeNode)?.let { n -> recordUse(if (n.name.parts.size == 1) n.name.span else memberSpan(n.name.span, name), name, classes[name]) }
        val ci = classes.getValue(name)
        checkVisible(ci.name, fileOf[ci], visibilityOf(ci), node.span)
        if (args.size != ci.typeParams.size) {
            if (args.isEmpty()) return TClass(ci, ci.typeParams.map { meta() })
            err("type '$name' takes ${ci.typeParams.size} type argument(s), not ${args.size}", node.span)
        }
        return TClass(ci, args)
    }

    internal fun classSubst(t: TClass): Map<String, Ty> = t.info.typeParams.zip(t.args).toMap()

    // ── descriptors and conversions ───────────────────────────────────────

    internal fun rt(name: String, ty: Ty, vararg args: X) = XRt(name, args.toList(), ty)
    internal fun word(x: X): X = if (x.ty.head() == TWord) x else XConv(Conv.TO_WORD, x, TWord)
    internal fun unword(x: X, ty: Ty): X = XConv(Conv.FROM_WORD, x, ty)
    internal fun retype(x: X, ty: Ty): X = XConv(Conv.RETYPE, x, ty)
    internal fun unresolved(t: Ty) = t.head() is TMeta

    /** Descriptors of the type parameters in scope, for nodes that are built later. */
    internal fun descEnv(): Map<String, X> {
        val out = HashMap<String, X>()
        var c: FnCtx? = cur
        val names = LinkedHashSet<String>()
        while (c != null) { names += c.typeParams; c = c.parent }
        for (n in names) out[n] = paramDesc(n)
        return out
    }

    private fun paramDesc(name: String): X {
        lookupVar("\$d.$name")?.let { return XLocal(it) }
        val sc = cur.selfClass
        if (sc != null) {
            val idx = sc.fields.indexOfFirst { it.name == "$$name" }
            val self = lookupVar("self")
            if (idx >= 0 && self != null) return unword(XLoad(XLocal(self), Layout.FIELDS + idx), TRaw)
        }
        return XSym(WORD)
    }

    /**
     * The descriptor of a word whose type is not known here: it reads as an int everywhere, but is
     * not `nv_desc_int` itself, which says that an array's elements are numbers the collector need
     * not look at. Anything that might be a reference gets this one.
     */
    internal val WORD = "nv_desc_word"

    internal fun descOf(ty: Ty, env: Map<String, X>? = null): X = when (val h = ty.head()) {
        TInt -> XSym("nv_desc_int")
        TWord -> XSym(WORD)
        TFloat -> XSym("nv_desc_float")
        TBool -> XSym("nv_desc_bool")
        TChar -> XSym("nv_desc_char")
        TUnit, TNever -> XSym("nv_desc_unit")
        is TEnum -> XEnumDesc(h.info)
        is TClass -> XSym(if (h.info.isValueType) "nv_desc_struct" else "nv_desc_ref")
        is TParam -> if (env != null) env[h.name] ?: XSym(WORD) else paramDesc(h.name)
        is TNullable -> XSym("nv_desc_opt")
        is TMeta -> { val e = env ?: descEnv(); XLazy(TRaw) { if (unresolved(h)) XSym(WORD) else descOf(h.zonk(), e) } }
        else -> XSym("nv_desc_ref")
    }

    /** Build now if the type is known, otherwise when the emitter asks. */
    internal fun whenKnown(t: Ty, result: Ty, build: (Map<String, X>?) -> X): X {
        if (!unresolved(t)) return build(null)
        val env = descEnv()
        return XLazy(result) { build(env) }
    }

    /**
     * How a `T?` holds a value of type `inner`. A reference that is never nil is its own `T?`, with NULL for
     * nil. A number, bool, char or enum, or another nullable, goes in an NvBox so that nil stays distinct from
     * every value. For a type parameter the descriptor decides at run time. nv_some and nv_opt_value in the
     * runtime follow the same rule, and [descOf] must give `nv_desc_opt` for exactly the types boxed here that
     * are pointers.
     */
    internal enum class Opt { BARE, BOXED, BY_DESC }
    internal fun optKind(inner: Ty): Opt {
        val h = inner.head()
        return when {
            h is TParam -> Opt.BY_DESC
            h is TNullable || h is TMeta -> Opt.BOXED
            inner.repr() == "ptr" -> Opt.BARE
            else -> Opt.BOXED
        }
    }

    /** A value as a `T?` of its own type. */
    internal fun box(x: X): X = whenKnown(x.ty, TNullable(x.ty)) { env ->
        when (optKind(x.ty)) {
            Opt.BARE -> retype(x, TNullable(x.ty))
            Opt.BY_DESC -> rt("nv_some", TNullable(x.ty), word(x), descOf(x.ty, env))
            Opt.BOXED -> rt("nv_box", TNullable(x.ty), word(x), descOf(x.ty, env))
        }
    }
    /** The value in a `T?` that is known not to be nil; [ty] is T. */
    internal fun unbox(x: X, ty: Ty): X = whenKnown(ty, ty) { env ->
        when (optKind(ty)) {
            Opt.BARE -> retype(x, ty)
            Opt.BY_DESC -> unword(rt("nv_opt_value", TWord, x, descOf(ty, env)), ty)
            Opt.BOXED -> unword(XLoad(x, Layout.BOX_VALUE), ty)
        }
    }

    /** A `T?` taken apart without a box: what to run first, whether there is a value, and the value. */
    internal class Taken(val pre: List<S>, val present: X, val value: X)

    /**
     * Where [x] is a runtime call whose `T?` would be an NvBox, and the caller is about to take it apart, the
     * call is made to the function's `_into` twin, which writes the value into a local variable. Null when
     * that does not apply; the caller then goes the ordinary way.
     */
    internal fun taken(x0: X): Taken? {
        // A generic call is retyped to what it gives here: the call is inside, the type outside.
        val x = if (x0 is XConv && x0.kind == Conv.RETYPE && x0.x is XCall) x0.x else x0
        if (x is XCall) {
            // A function of the program: it must itself say `T?` of such a type, since that decides how it is emitted.
            val f = x.fn
            // A generic function says `T?`: where this call has a number for T, the twin is called only
            // with such types, so what it returns is a box or nil there too.
            val said = (f.ret.head() as? TNullable)?.inner ?: return null
            val inner = if (said.head() is TParam) (x0.ty.zonk().head() as? TNullable)?.inner ?: return null else said
            if (x.slot != null || f.external || f.cSymbol != null || f.isAbstract || f.isSequence || unresolved(inner) || inner.head() is TNullable ||
                inner.head() is TParam || optKind(inner) != Opt.BOXED) return null
            f.into = true
            val slot = Var(fresh("\$slot"), TWord, true)
            val has = Var(fresh("\$has"), TBool, false)
            val call = XCall(f, x.args, TBool).also { it.slot = XAddr(slot) }
            return Taken(listOf(SLet(slot, XInt(0, TWord)), SLet(has, call)), XLocal(has), unword(XLocal(slot), inner))
        }
        val call = x as? XRt ?: return null
        val inner = (call.ty.head() as? TNullable)?.inner ?: return null
        if (call.name !in Runtime.INTO || unresolved(inner) || optKind(inner) != Opt.BOXED || inner.head() is TNullable) return null
        val slot = Var(fresh("\$slot"), TWord, true)
        val has = Var(fresh("\$has"), TBool, false)
        val pre = listOf<S>(SLet(slot, XInt(0, TWord)), SLet(has, XRt(call.name + "_into", call.args + XAddr(slot), TBool)))
        return Taken(pre, XLocal(has), unword(XLocal(slot), inner))
    }

    /** Any value as a self-describing object. */
    internal fun toAny(x: X): X = whenKnown(x.ty, TAny) { env ->
        when {
            x.ty.repr() == "ptr" -> retype(x, TAny)
            // What a type parameter stands for is known as the program runs: an object is itself, as it is where its type is written, and a number is boxed.
            x.ty.head() is TParam -> rt("nv_some", TAny, word(x), descOf(x.ty, env))
            else -> rt("nv_box", TAny, word(x), descOf(x.ty, env))
        }
    }
    internal fun fromAny(x: X, ty: Ty): X = whenKnown(ty, ty) { env ->
        when {
            ty.repr() == "ptr" -> retype(x, ty)
            ty.head() is TParam -> unword(rt("nv_opt_value", TWord, x, descOf(ty, env)), ty)
            else -> unword(XLoad(x, Layout.BOX_VALUE), ty)
        }
    }

    internal fun toStr(x: X): X = whenKnown(x.ty, TStr) { env ->
        when (x.ty.head()) {
            TStr -> x
            TInt -> rt("nv_int_to_str", TStr, x)
            TFloat -> rt("nv_float_to_str", TStr, x)
            TBool -> rt("nv_bool_to_str", TStr, x)
            TChar -> rt("nv_char_to_str", TStr, x)
            TUnit, TNever -> XBlock(listOf(SExpr(x)), XStr("()"))
            else -> rt("nv_to_str", TStr, word(x), descOf(x.ty, env))
        }
    }

    internal fun isFresh(x: X): Boolean = when (x) {
        is XCall, is XRt, is XCallDyn, is XCallClosure -> true
        is XConv -> x.kind != Conv.FROM_WORD && isFresh(x.x) || (x.kind == Conv.FROM_WORD && x.x !is XLoad && isFresh(x.x))
        is XBlock -> isFresh(x.result)
        else -> false
    }

    /** Value semantics for structs: binding or storing an existing struct copies it. */
    internal fun copyIfStruct(x: X): X = if (x.ty.isStruct() && !isFresh(x)) rt("nv_clone", x.ty, x) else x

    internal fun temp(x: X, name: String = "t"): Pair<S, XLocal> {
        val v = Var(fresh("$$name"), x.ty, false)
        return SLet(v, x) to XLocal(v)
    }

    // ── coercion ──────────────────────────────────────────────────────────

    internal fun coerce(x: X, to: Ty, span: SourceSpan?): X {
        val from = x.ty.head(); val t = to.head()
        if (from === t || from == TNever) return x
        if (t is TMeta) { if (!unify(t, from)) mismatch(to, x.ty, span); return x }
        if (from is TMeta) {
            if (t is TNullable && x !is XNull) {
                // An undetermined value flowing into T? is taken to be a T.
                if (!unify(from, t.inner)) mismatch(to, x.ty, span)
                return box(x)
            }
            if (!unify(from, t)) mismatch(to, x.ty, span); return x
        }
        if (t is TNullable) {
            if (x is XNull) return XNull(to)
            if (from is TNullable) {
                if (!unify(from.inner, t.inner)) {
                    val fi = from.inner.head(); val ti = t.inner.head()
                    if (fi is TClass && ti is TClass && fi.info.isSubclassOf(ti.info)) return retype(x, to)
                    if (ti == TAny) return retype(x, to)
                    mismatch(to, x.ty, span)
                }
                return x
            }
            return box(coerce(x, t.inner, span)).let { retype(it, to) }
        }
        if (t == TAny) return toAny(x)
        if (t == TFloat && from == TInt) return if (x is XInt) XFloat(x.v.toDouble()) else XConv(Conv.INT_TO_FLOAT, x, TFloat)
        if (t == TInt && from == TChar || t == TChar && from == TInt) return retype(x, to)
        if (t is TClass && from is TClass && from.info !== t.info && from.info.isSubclassOf(t.info)) {
            // Bind the target's type arguments from the source where the hierarchy shares parameters.
            if (from.info.parent === t.info && from.args.size == t.args.size) from.args.zip(t.args).forEach { (a, b) -> unify(a, b) }
            // And from the interface as the class names it: a Mapped<Doc> is a Mapping<Doc>, so a Mapping<U> that is given one has U.
            from.info.implemented.firstOrNull { it.info === t.info && it.args.size == t.args.size }?.let { named ->
                val own = from.info.typeParams.zip(from.args).toMap()
                if (own.size == from.info.typeParams.size) named.args.zip(t.args).forEach { (a, b) -> unify(a.subst(own), b) }
            }
            return retype(x, to)
        }
        if (t is TResult && from is TResult) {
            if (!unify(from.ok, t.ok)) mismatch(to, x.ty, span)
            unify(from.err, t.err)
            return retype(x, to)
        }
        if (t is TSeq && from is TArray && unify(t.elem, from.elem)) return rt("nv_gen_from_array", to, x)
        if (t is TFn && from is TFn && t.params.size == from.params.size) {
            for ((a, b) in t.params.zip(from.params)) if (!unify(a, b)) mismatch(to, x.ty, span)
            if (!unify(t.ret, from.ret) && t.ret.head() != TUnit) mismatch(to, x.ty, span)
            return retype(x, to)
        }
        if (!unify(from, t)) mismatch(to, x.ty, span)
        return x
    }

    internal fun mismatch(expected: Ty, found: Ty, span: SourceSpan?): Nothing {
        val e = expected.zonk().show(); val f = found.zonk().show()
        // A query from a string that was put together is how a stranger's words become SQL (injection).
        if (sqlClass(expected) != null && found.head() == TStr) throw ElabError(SQL_TEXT, span, code = "sql-text", expected = e, found = f)
        throw ElabError("type mismatch: expected $e, found $f", span, expected = e, found = f)
    }

    /** Common type of two branches. */
    internal fun join(a: X, b: X, span: SourceSpan?): Ty {
        val ta = a.ty.head(); val tb = b.ty.head()
        if (ta == TNever) return b.ty
        if (tb == TNever) return a.ty
        if (a is XNull && b is XNull) return a.ty
        if (a is XNull) return tb as? TNullable ?: TNullable(tb)
        if (b is XNull) return ta as? TNullable ?: TNullable(ta)
        if (ta is TNullable && tb !is TNullable && tb !is TMeta) return ta
        if (tb is TNullable && ta !is TNullable && ta !is TMeta) return tb
        if (ta == TFloat && tb == TInt || ta == TInt && tb == TFloat) return TFloat
        if (ta is TClass && tb is TClass && ta.info !== tb.info) {
            var c: ClassInfo? = ta.info
            while (c != null) { if (tb.info.isSubclassOf(c)) return TClass(c, if (c === ta.info) ta.args else if (c.typeParams.size == ta.args.size) ta.args else c.typeParams.map { meta() }); c = c.parent }
            for (i in ta.info.allInterfaces()) if (tb.info.isSubclassOf(i)) return TClass(i, i.typeParams.map { meta() })
        }
        if (ta == TUnit || tb == TUnit) return TUnit
        if (!unify(ta, tb)) mismatch(a.ty, b.ty, span)
        return a.ty
    }

    // ── scopes ────────────────────────────────────────────────────────────

    internal fun lookupVar(name: String, c: FnCtx = cur): Var? {
        for (i in c.scopes.indices.reversed()) c.scopes[i][name]?.let { return it }
        val p = c.parent ?: return null
        val outer = lookupVar(name, p) ?: return null
        c.captures[outer]?.let { return it }
        if (c.isTask && outer in userVars)
            err("a spawned block cannot capture the variable '$name'; write `spawn [copy $name]` to work on a copy, or pass values through a Channel", null)
        outer.boxed = true
        val inner = Var(name, outer.ty, outer.mutable).also { it.boxed = true }
        if (outer in userVars) userVars += inner
        c.captures[outer] = inner
        return inner
    }

    /** Variables declared with `var`, as opposed to parameters, loop variables and `let`. */
    internal val userVars = HashSet<Var>()
    private var declaringVar = false
    /** Runs [block], in which a variable declared mutable is one the program wrote with `var`. */
    internal fun <T> declaringVar(mutable: Boolean, block: () -> T): T { val saved = declaringVar; declaringVar = mutable; try { return block() } finally { declaringVar = saved } }

    internal fun declare(name: String, ty: Ty, mutable: Boolean): Var {
        val v = Var(name, ty, mutable)
        v.span = declSite; v.file = currentFile
        if (declaringVar && mutable) userVars += v
        if (name != "_") cur.scopes.last()[name] = v
        return v
    }

    internal inline fun <T> scoped(block: () -> T): T {
        cur.scopes.addLast(HashMap()); cur.narrowed.addLast(HashMap())
        try { return block() } finally { cur.scopes.removeLast(); cur.narrowed.removeLast() }
    }

    internal fun narrowedType(v: Var): Ty? {
        for (i in cur.narrowed.indices.reversed()) cur.narrowed[i][v]?.let { return it }
        return null
    }

    internal fun killNarrowing(v: Var) { cur.narrowed.forEach { it.remove(v) } }

    companion object {
        private const val SQL_TEXT = "a query is an Sql, and this is a str: text that was put together elsewhere, whose values would be part of the SQL. " +
            "Write the query as a literal where it is used, `db.query(\"select … where id = {id}\")`, and each `{value}` is bound to its place; " +
            "a part of a query kept in a variable is `let part: Sql = \"…\"`; `Sql.trusted(text)` is for text the program itself vouches for"

        /** Types that live in library modules and are loaded on first mention. */
        val LIBRARY_TYPES = java.util.concurrent.ConcurrentHashMap<String, String>()
        /** Functions that live in library modules and are loaded on first use. */
        val LIBRARY_NAMES = java.util.concurrent.ConcurrentHashMap<String, String>()
        /** Library modules that are planned (docs/roadmap.md) and do not exist yet: importing one says so. */
        val PLANNED_MODULES = setOf("debug")
        val STD_MODULES = listOf(
            "core", "string", "math", "collections", "iter", "fmt", "io", "fs", "process", "time", "rand", "hash",
            "json", "regex", "log", "test", "concurrent", "encoding", "bytes", "stats", "csv", "crypto", "value", "mime", "toml", "template", "xml", "html", "net", "url", "http", "jwt", "sql", "sql.sqlite", "sql.postgres",
            "bignum", "archive", "signal", "unicode",
        )
    }
}
