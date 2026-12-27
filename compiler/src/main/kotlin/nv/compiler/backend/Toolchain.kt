package nv.compiler.backend

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Finds Clang, builds the C runtime once per runtime version, and links programs.
 *
 * The runtime sources travel inside the compiler as resources. They are
 * compiled into a cache directory keyed by their content, so a compiler
 * upgrade gets a fresh runtime and an unchanged one costs nothing.
 */
object Toolchain {
    private val RUNTIME_FILES = listOf(
        "nv_runtime.h", "nv_platform.h", "nv_gc.c", "nv_core.c", "nv_std.c", "nv_conc.c", "nv_lib.c", "nv_regex.c", "nv_gpu.c",
        "nv_platform_posix.c", "nv_platform_win32.c", METAL,
    )

    class LinkResult(val ok: Boolean, val output: String)

    private val isWindows = System.getProperty("os.name").lowercase().contains("win")
    private val isMac = System.getProperty("os.name").lowercase().contains("mac")

    /**
     * The part of the runtime that runs kernels through Metal. It is Objective-C, compiled on a Mac
     * only, and linked, with the frameworks it needs, only into a program that has a `gpu` expression.
     */
    private const val METAL = "nv_platform_metal.m"
    private val METAL_LINK = listOf("-framework", "Metal", "-framework", "Foundation", "-framework", "CoreGraphics")

    val clang: String? by lazy {
        listOf("clang", "cc").firstOrNull { cmd ->
            try {
                val p = ProcessBuilder(cmd, "--version").redirectErrorStream(true).start()
                val text = p.inputStream.bufferedReader().readText()
                p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0 && text.contains("clang")
            } catch (_: Exception) { false }
        }
    }

    private fun resource(name: String): ByteArray =
        Toolchain::class.java.getResourceAsStream("/nv/runtime/$name")?.readBytes() ?: error("missing runtime resource $name")

    /** Changes whenever the runtime sources change. */
    val runtimeFingerprint: String by lazy {
        val md = MessageDigest.getInstance("SHA-256")
        RUNTIME_FILES.forEach { md.update(it.toByteArray()); md.update(resource(it)) }
        md.update(RUNTIME_FLAGS.joinToString(" ").toByteArray())
        md.digest().joinToString("") { "%02x".format(it) }.take(16)
    }

    /** A directory of the per-user cache, made if it is not there. */
    fun cacheDir(name: String): File = File(cacheRoot(), name).also { it.mkdirs() }

    private fun cacheRoot(): File {
        System.getenv("NV_CACHE_DIR")?.let { return File(it) }
        val home = System.getProperty("user.home")
        return when {
            isWindows -> File(System.getenv("LOCALAPPDATA") ?: "$home\\AppData\\Local", "nordvest")
            System.getProperty("os.name").lowercase().contains("mac") -> File(home, "Library/Caches/nordvest")
            else -> File(System.getenv("XDG_CACHE_HOME") ?: "$home/.cache", "nordvest")
        }
    }

    /**
     * The lldb script that shows Nordvest values as the language writes them (`nv_lldb.py`), written to
     * the cache directory on first use. lldb loads it with `command script import <path>`.
     */
    @Synchronized
    fun debuggerScript(): File {
        val bytes = resource("nv_lldb.py")
        val key = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }.take(16)
        // The file name is the Python module name the script registers its functions under.
        val file = File(File(cacheRoot(), "lldb-$key"), "nv_lldb.py")
        if (!file.exists() || file.length() != bytes.size.toLong()) { file.parentFile.mkdirs(); file.writeBytes(bytes) }
        return file
    }

    private fun run(cmd: List<String>, dir: File? = null): LinkResult {
        val p = ProcessBuilder(cmd).redirectErrorStream(true).also { if (dir != null) it.directory(dir) }.start()
        val out = p.inputStream.bufferedReader().readText()
        val ok = p.waitFor(180, TimeUnit.SECONDS) && p.exitValue() == 0
        return LinkResult(ok, out)
    }

    private val isElf get() = !isMac && !isWindows

    /**
     * A program carries the runtime functions it can reach and no others: the linker drops the rest
     * ([UNREACHED]). Mach-O does that by symbol; ELF by section, so there each function and each
     * datum of the runtime gets a section of its own.
     */
    private val RUNTIME_FLAGS: List<String> get() = listOf("-std=c11", "-O2") + (if (isElf) listOf("-ffunction-sections", "-fdata-sections") else emptyList())

    /**
     * What tells the linker to leave out what nothing reaches. Not in a build for the debugger, which
     * calls runtime functions that the program itself never does (`nv_debug_describe`), and not on
     * Windows, where nothing has been linked (PLAN.txt D30).
     */
    private val UNREACHED: List<String> get() = when { isMac -> listOf("-Wl,-dead_strip"); isElf -> listOf("-ffunction-sections", "-Wl,--gc-sections"); else -> emptyList() }

    /** Object files of the runtime, building them if this runtime version has not been built here. */
    @Synchronized
    fun runtimeObjects(): Pair<List<File>, String?> {
        val cc = clang ?: return emptyList<File>() to "clang was not found on PATH"
        val dir = File(cacheRoot(), "rt-$runtimeFingerprint")
        val sources = RUNTIME_FILES.filter { it.endsWith(".c") }
        val objects = sources.map { File(dir, it.removeSuffix(".c") + ".o") }
        if (File(dir, "ok").exists() && objects.all { it.exists() } && (!isMac || File(dir, METAL.removeSuffix(".m") + ".o").exists())) return objects to null
        // Build in a private directory and move it into place, so concurrent builds do not see half a runtime.
        val tmp = File(cacheRoot(), "rt-$runtimeFingerprint.tmp-${ProcessHandle.current().pid()}-${System.nanoTime()}")
        tmp.mkdirs()
        try {
            RUNTIME_FILES.forEach { File(tmp, it).writeBytes(resource(it)) }
            for (s in sources) {
                val r = run(listOf(cc) + RUNTIME_FLAGS + listOf("-c", s, "-o", s.removeSuffix(".c") + ".o"), tmp)
                if (!r.ok) return emptyList<File>() to "building the runtime failed ($s):\n${r.output}"
            }
            if (isMac) {
                val r = run(listOf(cc, "-fobjc-arc", "-O2", "-c", METAL, "-o", METAL.removeSuffix(".m") + ".o"), tmp)
                if (!r.ok) return emptyList<File>() to "building the runtime failed ($METAL):\n${r.output}"
            }
            File(tmp, "ok").writeText("")
            if (!dir.exists() && !tmp.renameTo(dir)) {
                if (!File(dir, "ok").exists()) { dir.mkdirs(); tmp.listFiles()?.forEach { it.copyTo(File(dir, it.name), overwrite = true) } }
            }
        } finally { if (tmp.exists()) tmp.deleteRecursively() }
        return objects to null
    }

    /** In front of each line, at the top of a module, that names the code file of a compiled package to link with it. */
    const val LINKED = "; nv-link: "

    /** Link the LLVM IR in [irFile] with the runtime into [binFile]. */
    fun link(irFile: File, binFile: File, optimize: Boolean = false, extra: List<String> = emptyList(), debug: Boolean = false): LinkResult {
        val cc = clang ?: return LinkResult(false, "no clang found. Install clang and make sure it is on PATH.")
        val (objects, problem) = runtimeObjects()
        if (problem != null) return LinkResult(false, problem)
        // The C the program carries (@include, @c and @cpp blocks) is compiled next to the binary.
        val linked = irFile.useLines { ls -> ls.drop(1).takeWhile { it.startsWith(LINKED) }.map { File(it.removePrefix(LINKED)) }.toList() }
        linked.firstOrNull { !it.isFile }?.let { return LinkResult(false, "the code of a compiled package is missing: ${it.path}") }
        val all = (listOf(irFile) + linked).map { CCompanion.read(it) }
        val companions = mutableListOf<File>()
        var parts = all[0]
        fun companion(source: String, suffix: String, flags: List<String>, fixed: Boolean = false): LinkResult? {
            val srcFile = File(binFile.absolutePath + suffix)
            val obj = File(binFile.absolutePath + suffix + ".o")
            srcFile.writeText(source)
            val r = run(buildList {
                add(cc); addAll(flags); if (!fixed) add(if (optimize) "-O2" else "-O0"); if (debug && !fixed) add("-g")
                parts.dir?.let { add("-I"); add(it) }
                add("-c"); add(srcFile.absolutePath); add("-o"); add(obj.absolutePath)
            })
            srcFile.delete()
            if (!r.ok) return LinkResult(false, "compiling the program's C code failed:\n${r.output}")
            companions += obj
            return null
        }
        for ((i, p) in all.withIndex()) {
            parts = p
            val n = if (i == 0) "" else "$i"
            p.c?.let { src -> companion(src, ".nv$n.c", listOf("-std=c11"))?.let { return it } }
            p.cpp?.let { src -> companion(src, ".nv$n.cc", listOf("-x", "c++", "-std=c++17"))?.let { return it } }
            // Kernels are numeric code the compiler wrote: optimised in every build, with integers that wrap as `int` does.
            p.kernels?.let { src -> companion(src, ".nv$n.k.c", listOf("-std=c11", "-O2", "-fwrapv", "-ffp-contract=off"), fixed = true)?.let { return it } }
        }
        // A program with a kernel takes the part of the runtime that can run it on a graphics processor.
        val gpu = if (isMac && all.any { it.kernels != null }) listOf(File(objects[0].parentFile, METAL.removeSuffix(".m") + ".o").absolutePath) + METAL_LINK else emptyList()
        @Suppress("NAME_SHADOWING") val extra = extra + gpu
        try {
            // The code of a compiled package is compiled once and kept. An optimised build first asks for
            // optimisation across the modules, which gives back the inlining that separate modules cost;
            // where this Clang or its linker cannot, the build is made without, and that is remembered.
            val noLto = File(cacheDir("obj"), "no-lto-$clangKey")
            if (optimize && linked.isNotEmpty() && !noLto.exists()) {
                val (objs, why) = packageObjects(cc, linked, optimize, debug, lto = true)
                if (why == null) {
                    val r = run(linkCommand(cc, listOf(irFile) + objs, binFile, optimize, extra + "-flto", debug, objects, companions, all))
                    if (r.ok) return r
                }
                noLto.writeText("")
            }
            val (objs, why) = packageObjects(cc, linked, optimize, debug, lto = false)
            if (why != null) return LinkResult(false, why)
            return run(linkCommand(cc, listOf(irFile) + objs, binFile, optimize, extra, debug, objects, companions, all))
        } finally { companions.forEach { it.delete() } }
    }

    /** Names this Clang: an object it made is not one another version made. */
    private val clangKey: String by lazy {
        val text = try { ProcessBuilder(clang ?: "clang", "--version").redirectErrorStream(true).start().inputStream.bufferedReader().readText() } catch (_: Exception) { "" }
        sha(text.toByteArray()).take(12)
    }

    private fun sha(vararg parts: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        parts.forEach { md.update(it); md.update(0) }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * The code files of compiled packages as objects, from the per-user cache (`obj/`) where they are
     * there: the key is the file's bytes, the flags and the Clang. So a package costs its compile time once.
     */
    @Synchronized
    private fun packageObjects(cc: String, code: List<File>, optimize: Boolean, debug: Boolean, lto: Boolean): Pair<List<File>, String?> {
        val dir = cacheDir("obj")
        val out = ArrayList<File>()
        for (ll in code) {
            val flags = listOfNotNull(if (optimize) "-O2" else "-O0", if (debug) "-g" else null, if (lto) "-flto" else null)
            val obj = File(dir, sha(ll.readBytes(), flags.joinToString(" ").toByteArray(), clangKey.toByteArray()).take(32) + ".o")
            if (!obj.isFile) {
                val tmp = File(dir, obj.name + ".tmp-${ProcessHandle.current().pid()}-${System.nanoTime()}")
                val r = run(listOf(cc) + flags + listOf("-Wno-override-module", "-c", ll.absolutePath, "-o", tmp.absolutePath))
                if (!r.ok) { tmp.delete(); return emptyList<File>() to "compiling the code of a compiled package failed (${ll.path}):\n${r.output}" }
                if (!tmp.renameTo(obj)) { if (!obj.isFile) tmp.copyTo(obj, overwrite = true); tmp.delete() }
            }
            out += obj
        }
        return out to null
    }

    private fun linkCommand(
        cc: String, modules: List<File>, binFile: File, optimize: Boolean, extra: List<String>, debug: Boolean,
        objects: List<File>, companions: List<File>, parts: List<CCompanion.Parts>,
    ): List<String> {
        val cmd = buildList {
            add(cc)
            add(if (optimize) "-O2" else "-O0")
            if (debug) add("-g") else addAll(UNREACHED)
            add("-Wno-override-module")
            add("-o"); add(binFile.absolutePath)
            modules.forEach { add(it.absolutePath) }
            objects.forEach { add(it.absolutePath) }
            companions.forEach { add(it.absolutePath) }
            addAll(extra)
            parts.flatMap { it.libs }.distinct().forEach { add("-l$it") }
            if (parts.any { it.cpp != null } && !isWindows) add(if (System.getProperty("os.name").lowercase().contains("mac")) "-lc++" else "-lstdc++")
            if (isWindows) { add("-lbcrypt") } else { add("-lm"); add("-lpthread") }
        }
        return cmd
    }
}

/** The architecture this JVM runs on, in the names `@asm[...]` uses. */
fun detectHostArch(): String {
    val osArch = System.getProperty("os.arch") ?: ""
    return when {
        osArch == "aarch64" || osArch.contains("arm64") -> "arm64"
        osArch == "amd64" || osArch.contains("x86_64") -> "x86_64"
        else -> osArch
    }
}
