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
        "nv_runtime.h", "nv_platform.h", "nv_gc.c", "nv_core.c", "nv_std.c", "nv_conc.c", "nv_lib.c", "nv_regex.c", "nv_gpu.c", "nv_bignum.c", "nv_deflate.c", "nv_unicode.c", "nv_unicode_tables.h",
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

    /** What a program carries that is not ours: the name, its version, its licence, and the notice that licence asks to go with it. */
    class Carried(val name: String, val version: String, val license: String, val notice: String, val whenCarried: String)

    /** The library a program that encrypts is linked with (ADR-013), for `nv pkg licenses`. */
    val carried: List<Carried> by lazy {
        val version = Regex("MBEDTLS_VERSION_STRING\\s+\"([^\"]+)\"").find(String(resource("mbedtls/include/mbedtls/build_info.h")))?.groupValues?.get(1) ?: "?"
        val sqlite = Regex("SQLITE_VERSION\\s+\"([^\"]+)\"").find(String(resource("sqlite/sqlite3.h")))?.groupValues?.get(1) ?: "?"
        listOf(Carried("Mbed TLS", version, "Apache-2.0 OR GPL-2.0-or-later (taken under Apache-2.0)", String(resource("mbedtls/LICENSE")),
            "in a program that encrypts (TLS in std.net, https in std.http) or checks a token (Jwt.verify, Ecdsa, Rsa.verifyPssSha256)"),
            Carried("SQLite", sqlite, "Public domain", SQLITE_NOTICE, "in a program that opens a database of std.sql.sqlite"))
    }

    /** What SQLite's authors say in place of a licence, at the head of each of its files. */
    private const val SQLITE_NOTICE = "The author disclaims copyright to this source code. In place of a legal notice, here is a blessing:\n\n" +
        "    May you do good and not evil.\n    May you find forgiveness for yourself and forgive others.\n    May you share freely, never taking more than you give.\n"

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
     * Windows, where nothing has been linked (ADR-011).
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

    /**
     * TLS, for a program that encrypts a connection (std.net): `nv_tls.c` and Mbed TLS, which travels with
     * the compiler as it was released (`runtime/mbedtls`, its files listed in `mbedtls.files`). It is
     * compiled the first time such a program is linked, into one archive in the cache, and linked only into
     * programs whose code names a function of [TLS]: nothing else of the runtime does.
     */
    private const val TLS = "nv_tls_"
    private const val TLS_SOURCE = "nv_tls.c"
    /** The authorities of a Mac's keychain: platform code, compiled on a Mac only, with the TLS library and the framework it reads them by. */
    private const val KEYCHAIN = "nv_platform_keychain.c"
    private val KEYCHAIN_LINK = listOf("-framework", "Security", "-framework", "CoreFoundation")
    private val TLS_INCLUDES = listOf(".", "mbedtls", "mbedtls/include", "mbedtls/library", "mbedtls/tf-psa-crypto/include",
        "mbedtls/tf-psa-crypto/core", "mbedtls/tf-psa-crypto/drivers/builtin/include", "mbedtls/tf-psa-crypto/drivers/builtin/src",
        "mbedtls/tf-psa-crypto/dispatch", "mbedtls/tf-psa-crypto/extras", "mbedtls/tf-psa-crypto/platform", "mbedtls/tf-psa-crypto/utilities")
    private val TLS_FLAGS: List<String> get() = listOf("-O2") + (if (isElf) listOf("-ffunction-sections", "-fdata-sections") else emptyList()) +
        TLS_INCLUDES.flatMap { listOf("-I", it) } +
        listOf("-DMBEDTLS_USER_CONFIG_FILE=\"nv_mbedtls_config.h\"", "-DTF_PSA_CRYPTO_USER_CONFIG_FILE=\"nv_crypto_config.h\"") +
        (if (isMac) listOf("-DNV_KEYCHAIN") else emptyList())

    /** The files of Mbed TLS that travel with the compiler, by their path under `runtime/`. */
    val tlsFiles: List<String> by lazy { String(resource("mbedtls.files")).lines().filter { it.isNotBlank() } }

    /**
     * The certificate authorities that the JDK running the compiler trusts (its `cacerts`), as PEM text,
     * without those that have run out. A program that encrypts carries them (`nv_tls_roots`), so that it
     * knows whom to trust on a machine that keeps no list in a file, or an old one, as macOS does.
     */
    val tlsRoots: String by lazy {
        try {
            val file = File(System.getProperty("java.home"), "lib/security/cacerts")
            val store = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType())
            file.inputStream().use { store.load(it, null) }
            val now = java.util.Date()
            store.aliases().toList().sorted().mapNotNull { store.getCertificate(it) as? java.security.cert.X509Certificate }
                .filter { it.notAfter.after(now) }
                .joinToString("") { c -> "-----BEGIN CERTIFICATE-----\n" + java.util.Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(c.encoded) + "\n-----END CERTIFICATE-----\n" }
        } catch (_: Exception) { "" }
    }

    /** [tlsRoots] as a C file that defines `nv_tls_roots`, a line of the text to a line of the file. */
    private fun rootsSource(): String = buildString {
        append("/* The certificate authorities of the JDK that built this, as PEM. Written by the compiler. */\n")
        append("const char nv_tls_roots[] =\n")
        tlsRoots.lines().filter { it.isNotEmpty() }.forEach { append("    \"").append(it).append("\\n\"\n") }
        append("    \"\";\nconst unsigned long nv_tls_roots_size = sizeof nv_tls_roots;\n")
    }

    /** What to add to the link of a program that encrypts: the archive, built if this compiler has not built it here. */
    @Synchronized
    fun tlsLibrary(): Pair<List<String>, String?> {
        val cc = clang ?: return emptyList<String>() to "clang was not found on PATH"
        val key = sha(runtimeFingerprint.toByteArray(), resource("mbedtls.files"), resource(TLS_SOURCE), resource(KEYCHAIN), tlsRoots.toByteArray(),
            resource("mbedtls/nv_mbedtls_config.h"), resource("mbedtls/nv_crypto_config.h"), TLS_FLAGS.joinToString(" ").toByteArray()).take(16)
        val dir = File(cacheRoot(), "tls-$key")
        val archive = File(dir, "libnvtls.a")
        if (File(dir, "ok").exists() && archive.exists()) return listOf(archive.absolutePath) to null
        val tmp = File(cacheRoot(), "tls-$key.tmp-${ProcessHandle.current().pid()}-${System.nanoTime()}")
        tmp.mkdirs()
        try {
            (tlsFiles + listOf(TLS_SOURCE, KEYCHAIN, "nv_runtime.h", "nv_platform.h")).forEach { File(tmp, it).apply { parentFile.mkdirs() }.writeBytes(resource(it)) }
            // The library's files have names of their own; an object is named by the whole path, since two directories could share one.
            File(tmp, "nv_tls_roots.c").writeText(rootsSource())
            val sources = tlsFiles.filter { it.endsWith(".c") } + TLS_SOURCE + "nv_tls_roots.c" + (if (isMac) listOf(KEYCHAIN) else emptyList())
            val failed = sources.parallelStream().map { s ->
                val flags = if (s == TLS_SOURCE || s == KEYCHAIN) listOf("-std=c11") else emptyList()
                val r = run(listOf(cc) + flags + TLS_FLAGS + listOf("-c", s, "-o", s.replace('/', '_').removeSuffix(".c") + ".o"), tmp)
                if (r.ok) null else "building TLS failed ($s):\n${r.output}"
            }.filter { it != null }.findFirst().orElse(null)
            if (failed != null) return emptyList<String>() to failed
            val objects = sources.map { it.replace('/', '_').removeSuffix(".c") + ".o" }
            val r = try { run(listOf("ar", "rcs", archive.name) + objects, tmp) } catch (e: java.io.IOException) { LinkResult(false, "ar was not found on PATH: ${e.message}") }
            if (!r.ok) return emptyList<String>() to "building TLS failed (the archive):\n${r.output}"
            // Only the archive is kept: the sources are in the compiler.
            dir.mkdirs()
            File(tmp, archive.name).copyTo(archive, overwrite = true)
            File(dir, "ok").writeText("")
        } finally { if (tmp.exists()) tmp.deleteRecursively() }
        return listOf(archive.absolutePath) to null
    }

    /**
     * SQLite, for a program that opens a database (std.sql.sqlite): `nv_sqlite.c` and the amalgamation,
     * which travels with the compiler as it was released (`runtime/sqlite`, ADR-014). As TLS is, it is
     * compiled the first time such a program is linked, into one archive in the cache, and linked only
     * into programs whose code names a function of [SQLITE].
     *
     * The flags are what the database is built to refuse and to hold: no extension is loaded, a string
     * in double quotes is not taken for a name, foreign keys are held, a new file is its owner's alone.
     * FTS5 is the search of text.
     */
    private const val SQLITE = "nv_sqlite_"
    private const val SQLITE_SOURCE = "nv_sqlite.c"
    private val SQLITE_FILES = listOf("sqlite/sqlite3.c", "sqlite/sqlite3.h")
    private val SQLITE_FLAGS: List<String> get() = listOf("-O2") + (if (isElf) listOf("-ffunction-sections", "-fdata-sections") else emptyList()) +
        listOf("-I", ".", "-I", "sqlite", "-DSQLITE_THREADSAFE=1", "-DSQLITE_DQS=0", "-DSQLITE_OMIT_LOAD_EXTENSION", "-DSQLITE_OMIT_DEPRECATED",
            "-DSQLITE_OMIT_SHARED_CACHE", "-DSQLITE_DEFAULT_FOREIGN_KEYS=1", "-DSQLITE_ENABLE_FTS5", "-DSQLITE_DEFAULT_FILE_PERMISSIONS=0600",
            "-DSQLITE_USE_ALLOCA", "-DSQLITE_DEFAULT_MEMSTATUS=0", "-DSQLITE_LIKE_DOESNT_MATCH_BLOBS", "-DSQLITE_TEMP_STORE=2")

    /** What to add to the link of a program that opens a database: the archive, built if this compiler has not built it here. */
    @Synchronized
    fun sqliteLibrary(): Pair<List<String>, String?> {
        val cc = clang ?: return emptyList<String>() to "clang was not found on PATH"
        val key = sha(runtimeFingerprint.toByteArray(), resource(SQLITE_SOURCE), resource(SQLITE_FILES[0]), resource(SQLITE_FILES[1]), SQLITE_FLAGS.joinToString(" ").toByteArray()).take(16)
        val dir = File(cacheRoot(), "sqlite-$key")
        val archive = File(dir, "libnvsqlite.a")
        if (File(dir, "ok").exists() && archive.exists()) return listOf(archive.absolutePath) to null
        val tmp = File(cacheRoot(), "sqlite-$key.tmp-${ProcessHandle.current().pid()}-${System.nanoTime()}")
        tmp.mkdirs()
        try {
            (SQLITE_FILES + listOf(SQLITE_SOURCE, "nv_runtime.h", "nv_platform.h")).forEach { File(tmp, it).apply { parentFile.mkdirs() }.writeBytes(resource(it)) }
            val sources = listOf(SQLITE_FILES[0], SQLITE_SOURCE)
            val failed = sources.parallelStream().map { s ->
                val flags = if (s == SQLITE_SOURCE) listOf("-std=c11") else emptyList()
                val r = run(listOf(cc) + flags + SQLITE_FLAGS + listOf("-c", s, "-o", File(s).name.removeSuffix(".c") + ".o"), tmp)
                if (r.ok) null else "building SQLite failed ($s):\n${r.output}"
            }.filter { it != null }.findFirst().orElse(null)
            if (failed != null) return emptyList<String>() to failed
            val r = try { run(listOf("ar", "rcs", archive.name) + sources.map { File(it).name.removeSuffix(".c") + ".o" }, tmp) } catch (e: java.io.IOException) { LinkResult(false, "ar was not found on PATH: ${e.message}") }
            if (!r.ok) return emptyList<String>() to "building SQLite failed (the archive):\n${r.output}"
            dir.mkdirs()
            File(tmp, archive.name).copyTo(archive, overwrite = true)
            File(dir, "ok").writeText("")
        } finally { if (tmp.exists()) tmp.deleteRecursively() }
        return listOf(archive.absolutePath) to null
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
        // A program that encrypts a connection takes TLS, which is built the first time one is linked.
        val tls = if ((listOf(irFile) + linked).any { f -> f.useLines { ls -> ls.any { TLS in it } } }) {
            val (library, why) = tlsLibrary()
            if (why != null) return LinkResult(false, why)
            library + (if (isMac) KEYCHAIN_LINK else emptyList())
        } else emptyList()
        // And one that opens a database takes SQLite, built the same way.
        val sqlite = if ((listOf(irFile) + linked).any { f -> f.useLines { ls -> ls.any { SQLITE in it } } }) {
            val (library, why) = sqliteLibrary()
            if (why != null) return LinkResult(false, why)
            library
        } else emptyList()
        @Suppress("NAME_SHADOWING") val extra = extra + gpu + tls + sqlite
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
            if (isWindows) { add("-lbcrypt"); add("-lws2_32") } else { add("-lm"); add("-lpthread") }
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
