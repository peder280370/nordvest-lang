package nv.tools

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * The zip that carries packages (PLAN.txt M13 step 4): a directory for each package,
 * `<name>-<version>/`, and `nv.index`, which has a line for each in the form of nv.lock.
 * The same directories give the same bytes: the entries are in order and carry no time.
 */
object Zip {
    const val INDEX = "nv.index"

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** A zip of the directories [dirs] of [root], with [index] as its `nv.index`. */
    fun pack(root: File, dirs: List<String>, index: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            fun put(name: String, bytes: ByteArray) {
                val e = ZipEntry(name)
                e.time = 315532800000L          // 1980-01-01: the earliest a zip can say, the same on every run
                z.putNextEntry(e); z.write(bytes); z.closeEntry()
            }
            put(INDEX, index.toByteArray())
            for (d in dirs.sorted()) File(root, d).walkTopDown().filter { it.isFile && it.name != ".DS_Store" }
                .map { it.relativeTo(root).path.replace('\\', '/') }.sorted().forEach { put(it, File(root, it).readBytes()) }
        }
        return out.toByteArray()
    }

    /** Unpacks into [dest], by way of a directory beside it, so that a half-unpacked zip is never taken for a whole one. */
    fun unpack(bytes: ByteArray, dest: File) {
        val tmp = File(dest.parentFile.also { it.mkdirs() }, "unpacking-${System.nanoTime()}")
        try {
            val base = tmp.canonicalFile
            ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    val f = File(base, e.name).canonicalFile
                    // A name that climbs out of the directory is an attack, not a package.
                    if (!f.path.startsWith(base.path + File.separator)) throw Install.Failed("nv pkg install: the zip has an entry outside itself: ${e.name}")
                    if (e.isDirectory) f.mkdirs() else { f.parentFile.mkdirs(); f.writeBytes(z.readBytes()) }
                }
            }
            if (!dest.exists() && !tmp.renameTo(dest)) tmp.copyRecursively(dest, overwrite = true)
        } finally { tmp.deleteRecursively() }
    }

    /** `${NAME}` in an address is the environment's, so that what lets one fetch is not written in nv.pkg. */
    private fun expanded(url: String): String = Regex("""\$\{([A-Za-z_][A-Za-z0-9_]*)}""").replace(url) { m ->
        System.getenv(m.groupValues[1]) ?: throw Install.Failed("nv pkg install: the address $url names \${${m.groupValues[1]}}, which is not set in the environment")
    }

    /** The address of the file that goes with [url]: its name with [suffix], in front of any `?…`. */
    fun beside(url: String, suffix: String): String = url.substringBefore('?') + suffix + (if ('?' in url) "?" + url.substringAfter('?') else "")

    /** The bytes at [url]: `https://…`, `http://…`, `file:…` or a path; null where there is nothing. */
    fun fetch(url: String): ByteArray? {
        val u = expanded(url)
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            val f = if (u.startsWith("file:")) File(java.net.URI(u)) else File(u)
            return if (f.isFile) f.readBytes() else null
        }
        return try {
            val client = java.net.http.HttpClient.newBuilder().followRedirects(java.net.http.HttpClient.Redirect.NORMAL).build()
            val r = client.send(java.net.http.HttpRequest.newBuilder(java.net.URI(u)).header("User-Agent", "nv").build(), java.net.http.HttpResponse.BodyHandlers.ofByteArray())
            if (r.statusCode() == 200) r.body() else null
        } catch (e: java.io.IOException) { throw Install.Failed("nv pkg install: cannot reach ${url.substringBefore('?')}: ${e.message}") }
    }
}

/**
 * Signatures on a zip of packages: Ed25519, the key and the signature in Base64. The public key
 * is the 32 bytes of RFC 8032, so that `Ed25519.verify` of the library checks the same signature.
 */
object Signing {
    private val X509 = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)

    /** A new pair: the private key as it is kept in a file, and the public key as it is written on a dependency's line. */
    fun generate(): Pair<String, String> {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        return Base64.getEncoder().encodeToString(pair.private.encoded) to Base64.getEncoder().encodeToString(pair.public.encoded.takeLast(32).toByteArray())
    }

    fun sign(privateKey: String, bytes: ByteArray): String {
        val key = KeyFactory.getInstance("Ed25519").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(privateKey.trim())))
        return Base64.getEncoder().encodeToString(Signature.getInstance("Ed25519").apply { initSign(key); update(bytes) }.sign())
    }

    fun verify(publicKey: String, bytes: ByteArray, signature: String): Boolean = try {
        val raw = Base64.getDecoder().decode(publicKey.trim())
        val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(X509 + raw))
        raw.size == 32 && Signature.getInstance("Ed25519").apply { initVerify(key); update(bytes) }.verify(Base64.getDecoder().decode(signature.trim()))
    } catch (_: Exception) { false }
}
