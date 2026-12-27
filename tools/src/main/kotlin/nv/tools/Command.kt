package nv.tools

import java.io.File

/**
 * A command that cannot go on. Thrown wherever that is found, and caught in one place, [run]:
 * the message goes to standard error and the process ends with [code]. Nothing below `main`
 * ends the process itself, so a command can be called from a test, and what it had open is closed.
 */
internal class Stop(val code: Int, message: String? = null) : RuntimeException(message)

internal fun stop(message: String, code: Int = 1): Nothing = throw Stop(code, message)

/**
 * The arguments of a command, read against what it takes. A flag stands alone (`--release`); an
 * option has a value, after it or joined to it (`-o out`, `--contracts=all`). Anything else that
 * begins with a dash is refused, with the command's name: a flag that was mistyped, or meant for
 * another command, is not passed over in silence.
 *
 * With [passOn], the command runs a program and hands it what it does not know itself: everything
 * after the source file, or with no file everything, where `--` may stand in front.
 */
internal class Args(private val command: String, args: List<String>, flags: Set<String> = emptySet(), options: Set<String> = emptySet(), passOn: Boolean = false) {
    private val given = HashSet<String>()
    private val values = HashMap<String, String>()
    /** What is neither a flag nor an option, in the order given. */
    val rest: List<String>

    init {
        val out = ArrayList<String>()
        var i = 0
        var ours = true
        while (i < args.size) {
            val a = args[i++]
            val name = a.substringBefore('=')
            when {
                !ours -> out += a
                a in flags -> given += a
                name in options -> values[name] = if ('=' in a) a.substringAfter('=') else args.getOrNull(i++) ?: stop("nv $command: $name needs a value", 2)
                passOn -> { out += a; if (a.endsWith(".nv") || a == "--") ours = false }
                a.length > 1 && a.startsWith("-") -> stop("nv $command: unknown option '$a'" + (if (flags.isEmpty() && options.isEmpty()) "" else "; it takes ${(flags + options).sorted().joinToString(", ")}"), 2)
                else -> out += a
            }
        }
        rest = out
    }

    fun has(flag: String) = flag in given
    fun value(option: String): String? = values[option]
}

/**
 * How a program is built, as `run`, `build`, `debug`, `test` and `pkg dist` are told: see `--contracts`,
 * `--checked` and `--released` in the usage text. `--released` is not kept here: it is said to
 * [nv.compiler.Packages], which every reading of the packages asks, until the command ends ([run]).
 */
internal class BuildOptions(val contracts: String = "own", val checked: Boolean = false) {
    companion object {
        val FLAGS = setOf("--checked", "--released")
        val OPTIONS = setOf("--contracts")
        fun of(args: Args, levels: Set<String> = setOf("own", "all", "none")): BuildOptions {
            val level = args.value("--contracts") ?: "own"
            if (level !in levels) stop("nv: --contracts takes ${levels.toList().let { it.dropLast(1).joinToString(", ") + " or " + it.last() }}, not '$level'", 2)
            if (args.has("--released")) nv.compiler.Packages.released = true
            return BuildOptions(level, args.has("--checked"))
        }
    }
}

/** The package of the working directory: the nearest nv.pkg at or above it. */
internal fun project(): nv.compiler.Package? = nv.compiler.Packages.of(File(".").absoluteFile)

/** A path as the user would write it from the working directory. */
internal fun fromHere(f: File): File = runCatching { f.canonicalFile.relativeTo(File(".").canonicalFile) }.getOrDefault(f).let { if (it.path.isEmpty()) File(".") else it }

/** The entry file of the package of the working directory, for a command given no file. */
internal fun entryFile(command: String): File {
    val p = project() ?: stop("nv $command: expected <file.nv>, or a package to work in: there is no nv.pkg here or in a directory above (`nv pkg init` writes one)")
    if (p.entry == null) stop("nv $command: the package '${p.name}' is a library: ${fromHere(p.file).path} names no entry file. " +
        "`nv test` runs its tests; `entry = \"main.nv\"` makes it a program")
    return fromHere(p.entryFile!!)
}

/**
 * The source file a command works on and what else it was given: the file named first, or with
 * none the entry file of the package (then [named] is false).
 */
internal class Source(command: String, rest: List<String>) {
    val named = rest.firstOrNull()?.endsWith(".nv") == true
    val file: File = if (named) File(rest[0]) else entryFile(command)
    /** What follows the file; with no file, everything, without the `--` that may stand in front. */
    val others: List<String> = if (named) rest.drop(1) else if (rest.firstOrNull() == "--") rest.drop(1) else rest

    init { if (!file.exists()) stop("nv $command: file not found: ${file.path}") }
}
