package nv.tools

import nv.compiler.Compiler
import nv.compiler.Dependency
import nv.compiler.Package
import nv.compiler.Packages
import nv.compiler.Versions
import java.io.File

// ── nv pkg ────────────────────────────────────────────────────────────────────

private const val USAGE = """nv pkg — packages (a directory with an nv.pkg)

Usage:
  nv pkg init [--lib]               write nv.pkg in the current directory
  nv pkg new <name> [--lib]         a new package in a directory of that name; --lib for a library
  nv pkg add <name> --path <dir>    depend on the package in <dir>
  nv pkg add <name> --git <url> [--version 1.2.0] [--dir <dir>]
                                    depend on a package from git: the tag v1.2.0, or <dir>/v1.2.0 for a
                                    package in a directory of the repository; the newest tag if no version
  nv pkg install                    fetch the dependencies from git and write nv.lock
  nv pkg local <name> <dir>         build with the checkout of <name> in <dir> in place of what nv.pkg names
                                    for it: a line in nv.local, which is passed over where <dir> is missing
  nv pkg local <name> --remove      take that line out; `nv pkg local` alone lists them
  nv pkg dist [-o dir] [--contracts none|both] [--sign <key file>]
                                    write the package without its source, and those it depends on by path:
                                    interface files and LLVM IR in <name>-<version>/, and one zip of them
  nv pkg key <file>                 a new key pair to sign with: the private key into the file, the public one printed
  nv pkg sign <file>… --key <key file>
                                    write <file>.sig for any file
  nv pkg verify <file> --key <public key> [--sig <file>]
                                    is the file what the holder of the key signed
  nv pkg add <name> --url <zip> --version 1.2.0 [--key <public key>] [--sig <url>]
                                    depend on a package in a zip that `nv pkg dist` wrote
  nv pkg list [--released] [--of <program>]
                                    the packages of this build and where they are; or those a built program holds
  nv pkg licenses [--notices]       the licence each package of the build states, and of what the compiler adds to a program"""

internal fun cmdPkg(given: List<String>): Int {
    val rest = given.drop(1)
    when (val sub = given.firstOrNull()) {
        null, "help" -> println(USAGE)
        "init" -> pkgInit(Args("pkg init", rest, flags = setOf("--lib")))
        "new" -> pkgNew(Args("pkg new", rest, flags = setOf("--lib")))
        "add" -> pkgAdd(Args("pkg add", rest, options = setOf("--path", "--git", "--url", "--version", "--dir", "--key", "--sig")))
        "list" -> return pkgList(Args("pkg list", rest, flags = setOf("--released"), options = setOf("--of")))
        "local" -> return pkgLocal(Args("pkg local", rest, flags = setOf("--remove")))
        "install" -> { Args("pkg install", rest); install(here("install")) }
        "dist" -> return pkgDist(Args("pkg dist", rest, BuildOptions.FLAGS, BuildOptions.OPTIONS + setOf("-o", "--sign")))
        "sign" -> pkgSign(Args("pkg sign", rest, options = setOf("--key")))
        "verify" -> pkgVerify(Args("pkg verify", rest, options = setOf("--key", "--sig")))
        "key" -> pkgKey(Args("pkg key", rest))
        "licenses", "licences" -> return pkgLicenses(Args("pkg licenses", rest, flags = setOf("--notices")))
        else -> stop("nv pkg: unknown subcommand '$sub'")
    }
    return 0
}

/** The package of the working directory, for a command that needs one. */
private fun here(command: String): Package = project() ?: stop("nv pkg $command: there is no nv.pkg here or in a directory above; `nv pkg init` writes one")

private fun manifest(name: String, entry: String?) = Packages.manifest(name, Compiler.VERSION.substringBefore('-'), entry)

/** Refuses a name that a package cannot have, in the words nv.pkg would be refused with. */
private fun checkName(name: String, command: String) {
    val problems = Packages.parse(File(name), manifest(name, null)).problems
    if (problems.isNotEmpty()) stop("nv pkg $command: ${problems.first().message.removePrefix("nv.pkg: ")}")
}

/** Fetches what [pkg] depends on from git, writes nv.lock and says what the build now holds. */
private fun install(pkg: Package) {
    val result = try { Install.run(pkg) } catch (e: Install.Failed) { stop(e.message ?: "nv pkg install: failed") }
    if (result.rows.isEmpty()) { println("nv pkg install: '${pkg.name}' depends on nothing; there is no nv.lock to write"); return }
    for (r in result.rows) println("  ${r.name} ${r.version}  ${r.where}" + (if (r.name in result.fetched) "  (fetched)" else ""))
    println("nv pkg install: ${result.rows.size} package${if (result.rows.size == 1) "" else "s"} in nv.lock")
}

private fun pkgInit(args: Args) {
    val pkgFile = File("nv.pkg")
    if (pkgFile.exists()) stop("nv pkg init: nv.pkg already exists")
    val name = File(".").canonicalFile.name.lowercase().replace('-', '_')
    checkName(name, "init")
    // A program if there is a src/main.nv to be its entry, unless a library is asked for.
    pkgFile.writeText(manifest(name, "main.nv".takeIf { !args.has("--lib") && File("src", it).isFile }))
    File("src").mkdirs()
    println("nv pkg init: created nv.pkg for the package '$name'; its sources go in src/")
}

private fun pkgNew(args: Args) {
    val name = args.rest.firstOrNull() ?: stop("nv pkg new: expected <name>")
    val library = args.has("--lib")
    checkName(name, "new")
    val dir = File(name)
    if (dir.exists()) stop("nv pkg new: directory '$name' already exists")
    File(dir, "tests").mkdirs()
    File(dir, "src").mkdirs()
    if (library) {
        File(dir, "nv.pkg").writeText(manifest(name, null))
        File(dir, "src/$name.nv").writeText("/** A greeting for `who`. */\npub fn greeting(who: str) → str\n    example greeting(\"you\") == \"Hello, you!\"\n    → \"Hello, {who}!\"\n")
        File(dir, "tests/${name}_test.nv").writeText("import $name\nimport std.test\n\n@test\nfn greets()\n    assertEq(greeting(\"$name\"), \"Hello, $name!\")\n")
    } else {
        File(dir, "nv.pkg").writeText(manifest(name, "main.nv"))
        File(dir, "src/main.nv").writeText("fn main()\n    println(\"Hello from $name!\")\n")
    }
    println("nv pkg new: created the ${if (library) "library" else "program"} '$name' in $name/")
}

private fun pkgAdd(args: Args) {
    val pkg = here("add")
    val name = args.rest.firstOrNull() ?: stop("nv pkg add: expected <name> --path <dir>")
    fun version(v: String) = v.also { if (!Versions.valid(it)) stop("nv pkg add: a version is three numbers, as in 1.0.0; found $it") }
    val git = args.value("--git"); val zip = args.value("--url"); val dir = args.value("--path")
    val dependency: Dependency; val said: String
    if (zip != null) {
        val v = version(args.value("--version") ?: stop("nv pkg add: a package from a zip needs its version: --version 1.2.0"))
        dependency = Dependency(name, null, zip, v, null, 0, url = true, key = args.value("--key"), sig = args.value("--sig"))
        said = "$name $v from $zip"
    } else if (git != null) {
        val inside = args.value("--dir")?.trim('/')
        val v = version(args.value("--version") ?: try { Install.latest(git, inside) } catch (e: Install.Failed) { stop(e.message!!) }
            ?: stop("nv pkg add: $git has no tag `${Versions.tag(inside, "<version>")}`; a version of a package is such a tag" +
                (if (inside == null) ", and a package in a directory of the repository needs --dir <dir>" else "")))
        dependency = Dependency(name, null, git, v, inside, 0)
        said = "$name $v from $git"
    } else {
        if (dir == null) stop("nv pkg add: expected where the package is: nv pkg add $name --path <dir>, or nv pkg add $name --git <url> [--version 1.2.0] [--dir <dir>]")
        val target = (if (File(dir).isAbsolute) File(dir) else File(dir).absoluteFile).canonicalFile
        if (!File(target, "nv.pkg").isFile) stop("nv pkg add: there is no nv.pkg in $dir")
        val found = Packages.load(target)
        if (found.name != name) stop("nv pkg add: the package in $dir is named '${found.name}', not '$name'")
        // As written in nv.pkg the path is relative to the package root, wherever the command was run.
        val written = if (File(dir).isAbsolute) dir else target.relativeTo(pkg.root).path.replace('\\', '/')
        dependency = Dependency(name, written, null, null, null, 0)
        said = "$name at $written"
    }
    pkg.file.writeText(Packages.withDependency(pkg.file.readText(), dependency))
    println("nv pkg add: ${pkg.name} now depends on $said")
    if (git != null || zip != null) install(Packages.load(pkg.root))
}

/** Says what is wrong with the packages of a build; true when something is. */
private fun problems(graph: Package.Graph): Boolean {
    for (x in graph.problems) System.err.println("${fromHere(File(x.file)).path}:${x.line}: error: ${x.message}")
    return graph.problems.isNotEmpty()
}

private fun pkgList(args: Args): Int {
    args.value("--of")?.let { of ->
        val binary = File(of)
        if (!binary.isFile) stop("nv pkg list: there is no file ${binary.path}")
        val rows = Install.recorded(binary) ?: stop("nv pkg list: ${binary.path} holds no list of packages: it was not built by `nv build` in a package")
        for (r in nv.compiler.Lock.parse(rows).values) println(listOfNotNull(r.name, r.version, r.path ?: r.git?.let { nv.compiler.Locked.where(it, r.dir) },
            r.commit?.take(12), r.hash, r.license?.let { "($it)" }).joinToString("  "))
        return 0
    }
    val pkg = here("list")
    if (args.has("--released")) Packages.released = true
    val graph = pkg.graph
    val locked = nv.compiler.Lock.read(pkg.root)
    val local = graph.local.associateBy { it.name }
    println("${pkg.name} ${pkg.version}  ${fromHere(pkg.root).path}  (${pkg.entry?.let { "program, entry $it" } ?: "library"})")
    for (p in graph.packages.values.drop(1)) println("  ${p.name} ${p.version}  " +
        (if (p.root.path in graph.fetched) locked[p.name]?.where ?: p.root.path else fromHere(p.root).path) +
        (local[p.name]?.let { "  (nv.local" + (it.version?.let { v -> ", in place of the release $v" } ?: "") + ")" } ?: ""))
    return if (problems(graph)) 1 else 0
}

/** `nv pkg local`: the lines of nv.local, written and taken out as nv.pkg's are by `nv pkg add`. */
private fun pkgLocal(args: Args): Int {
    val pkg = here("local")
    val file = File(pkg.root, nv.compiler.Local.FILE)
    val read = nv.compiler.Local.read(pkg.root)
    val name = args.rest.firstOrNull()
    if (name == null) {
        for (x in read.problems) System.err.println("${fromHere(File(x.file)).path}:${x.line}: error: ${x.message}")
        if (read.lines.isEmpty() && read.problems.isEmpty()) println("nv pkg local: '${pkg.name}' builds with what nv.pkg names; `nv pkg local <name> <dir>` puts a checkout in place of a package")
        for (l in read.lines) println("${l.name}  ${l.path}" + (if (File(l.dir(pkg.root), Package.FILE).isFile) "" else "  (not there: nv.pkg decides)"))
        return if (read.problems.isEmpty()) 0 else 1
    }
    val lines = (if (file.isFile) file.readLines() else emptyList()).dropLastWhile { it.isBlank() }
    val others = lines.filterNot { Regex("^\\s*" + Regex.escape(name) + "\\s*=").containsMatchIn(it) }
    if (args.has("--remove")) {
        if (others.size == lines.size) stop("nv pkg local: nv.local has no line for '$name'")
        if (others.all { it.isBlank() || it.trim().startsWith("#") }) file.delete() else file.writeText(others.joinToString("\n") + "\n")
        println("nv pkg local: '$name' is built from what nv.pkg names")
        return 0
    }
    val dir = args.rest.getOrNull(1) ?: stop("nv pkg local: expected the directory of the checkout: nv pkg local $name <dir>")
    val target = File(dir).absoluteFile.canonicalFile
    if (!File(target, Package.FILE).isFile) stop("nv pkg local: there is no nv.pkg in $dir")
    val found = Packages.load(target)
    if (found.name != name) stop("nv pkg local: the package in $dir is named '${found.name}', not '$name'")
    val named = Packages.asReleased { pkg.graph }
    if (named.problems.isEmpty() && name !in named.packages && name !in pkg.graph.packages)
        stop("nv pkg local: '${pkg.name}' has no package named '$name' in its build; nv.local replaces a package that nv.pkg, or the nv.pkg of a dependency, names")
    // As written the path is from the package root, wherever the command was run.
    val written = if (File(dir).isAbsolute) dir else target.relativeTo(pkg.root).path.replace('\\', '/')
    val head = if (lines.isEmpty()) listOf("# Checkouts to build from in place of what nv.pkg names. A line whose directory is missing is passed over.") else emptyList()
    file.writeText((head + others + "$name = { path = ${Packages.quoted(written)} }").joinToString("\n") + "\n")
    println("nv pkg local: '$name' is built from $written" + (pkg.dependencies.firstOrNull { it.name == name }?.version?.let { ", in place of the release $it" } ?: ""))
    return 0
}

private fun pkgDist(args: Args): Int {
    val pkg = here("dist")
    val out = args.value("-o")?.let { File(it) } ?: File(pkg.root, "dist")
    val contracts = BuildOptions.of(args, levels = setOf("own", "none", "both")).contracts
    return Dist.run(pkg, out, contracts, args.value("--sign")?.let { File(it) })
}

/** Any file, signed as `nv pkg dist --sign` signs a zip: what a release of anything needs. */
private fun pkgSign(args: Args) {
    val key = File(args.value("--key") ?: stop("nv pkg sign: expected --key <key file>, as `nv pkg key <file>` writes one"))
    if (args.rest.isEmpty()) stop("nv pkg sign: expected the files to sign")
    val private = try { key.readText() } catch (_: Exception) { stop("nv pkg sign: cannot read the key file ${key.path}") }
    for (name in args.rest) {
        val f = File(name)
        if (!f.isFile) stop("nv pkg sign: not found: $name")
        val sig = try { Signing.sign(private, f.readBytes()) } catch (_: Exception) { stop("nv pkg sign: ${key.path} is not a key that `nv pkg key` wrote") }
        File(f.path + ".sig").writeText(sig + "\n")
        println("nv pkg sign: ${f.path}.sig")
    }
}

private fun pkgVerify(args: Args) {
    val key = args.value("--key") ?: stop("nv pkg verify: expected --key <public key>, the one its signer gives out")
    val f = File(args.rest.firstOrNull() ?: stop("nv pkg verify: expected the file to check"))
    val sig = File(args.value("--sig") ?: (f.path + ".sig"))
    if (!f.isFile) stop("nv pkg verify: not found: ${f.path}")
    if (!sig.isFile) stop("nv pkg verify: there is no signature ${sig.path}")
    if (!Signing.verify(key, f.readBytes(), sig.readText())) stop("nv pkg verify: ${f.path} is NOT signed by that key: the file was changed, or signed by someone else")
    println("nv pkg verify: ${f.path} is signed by that key")
}

private fun pkgKey(args: Args) {
    val file = File(args.rest.firstOrNull() ?: stop("nv pkg key: expected the file to write the private key to"))
    if (file.exists()) stop("nv pkg key: ${file.path} exists; a key is not written over")
    val (private, public) = Signing.generate()
    file.writeText(private + "\n")
    runCatching { file.setReadable(false, false); file.setReadable(true, true); file.setWritable(false, false); file.setWritable(true, true) }
    println("nv pkg key: the private key is in ${file.path}: keep it, and keep it out of the repository")
    println("the public key, for the line of whoever depends on what you sign:")
    println("  key = \"$public\"")
}

private fun pkgLicenses(args: Args): Int {
    val pkg = here("licenses")
    val graph = pkg.graph
    if (problems(graph)) return 1
    val carried = nv.compiler.backend.Toolchain.carried
    if (args.has("--notices")) { for (c in carried) { println("${c.name} ${c.version}\n"); println(c.notice.trimEnd()) }; return 0 }
    val width = (graph.packages.values.map { it.name.length + it.version.length + 1 } + carried.map { it.name.length + it.version.length + 1 }).max()
    for (p in graph.packages.values) println("${p.name} ${p.version}".padEnd(width) + "  " + (p.license ?: "none stated"))
    // What the compiler itself puts into a program, which is not a package and has a licence all the same.
    for (c in carried) println("${c.name} ${c.version}".padEnd(width) + "  ${c.license}, ${c.whenCarried}; its notice: nv pkg licenses --notices")
    return 0
}
