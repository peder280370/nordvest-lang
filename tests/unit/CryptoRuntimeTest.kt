package nv.tests

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64

/**
 * std.crypto (nv_ed25519_*) and sha512 of std.hash, held against the JDK's own Ed25519 and SHA-512.
 */
class CryptoRuntimeTest : NvCompilerTestBase() {
    private fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)

    @Test fun `the runtime has the functions`() {
        assertTrue(runtimeDefines("nv_ed25519_verify"))
        assertTrue(runtimeDefines("nv_ed25519_verify_bytes"))
        assertTrue(runtimeDefines("nv_hash_sha512"))
    }

    @Test fun `signatures made by the JDK verify, and nothing else does`() {
        assumeTrue(clangAvailable())
        val lines = StringBuilder(); val expected = StringBuilder()
        val random = java.util.Random(7)
        // Messages around the block size of SHA-512, where padding goes wrong if it does.
        for (n in listOf(0, 1, 47, 48, 63, 64, 111, 112, 127, 128, 300)) {
            val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
            val message = ByteArray(n) { ('a' + random.nextInt(26)).code.toByte() }
            val sig = Signature.getInstance("Ed25519").apply { initSign(pair.private); update(message) }.sign()
            val key = b64(pair.public.encoded.takeLast(32).toByteArray()); val text = String(message)
            val bytes = message.joinToString(", ", "[", "]") { (it.toInt() and 255).toString() }
            val other = sig.clone().also { it[40] = (it[40].toInt() xor 1).toByte() }
            lines.appendLine("    print(Ed25519.verify(\"$key\", \"$text\", \"${b64(sig)}\"))"); expected.appendLine("true")
            lines.appendLine("    let b$n: [int] = $bytes")
            lines.appendLine("    print(Ed25519.verifyBytes(\"$key\", b$n, \"${b64(sig)}\"))"); expected.appendLine("true")
            lines.appendLine("    print(Ed25519.verify(\"$key\", \"${text}x\", \"${b64(sig)}\"))"); expected.appendLine("false")
            lines.appendLine("    print(Ed25519.verify(\"$key\", \"$text\", \"${b64(other)}\"))"); expected.appendLine("false")
        }
        val out = runProgramOrSkip(compileOk("module test\nimport std.crypto\nfn main()\n$lines"))
        assertEquals(expected.toString().trim(), out.trim())
    }

    @Test fun `a signature with S not below the group order is refused`() {
        assumeTrue(clangAvailable())
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val sig = Signature.getInstance("Ed25519").apply { initSign(pair.private); update("m".toByteArray()) }.sign()
        // S + L is the same point and a different text: accepting it would let anyone make a second signature.
        val l = java.math.BigInteger("7237005577332262213973186563042994240857116359379907606001950938285454250989")
        val s = java.math.BigInteger(1, sig.copyOfRange(32, 64).reversedArray()).add(l).toByteArray().reversedArray().copyOf(32)
        val forged = sig.copyOf(32) + s
        val key = b64(pair.public.encoded.takeLast(32).toByteArray())
        val out = runProgramOrSkip(compileOk("""
            module test
            import std.crypto
            fn main()
                print(Ed25519.verify("$key", "m", "${b64(sig)}"))
                print(Ed25519.verify("$key", "m", "${b64(forged)}"))
                print(Ed25519.verify("$key", "m", "short"))
                print(Ed25519.verify("AAAA", "m", "${b64(sig)}"))
        """.trimIndent()))
        assertEquals("true\nfalse\nfalse\nfalse", out.trim())
    }

    @Test fun `sha512 is the JDK's`() {
        assumeTrue(clangAvailable())
        val texts = listOf("", "abc", "a".repeat(111), "a".repeat(112), "a".repeat(128), "a".repeat(1000))
        val out = runProgramOrSkip(compileOk("module test\nimport std.hash\nfn main()\n" + texts.joinToString("\n") { "    print(sha512(\"$it\"))" } + "\n"))
        assertEquals(texts.joinToString("\n") { t -> MessageDigest.getInstance("SHA-512").digest(t.toByteArray()).joinToString("") { "%02x".format(it) } }, out.trim())
    }

    private fun url(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    private fun letters(random: java.util.Random, n: Int) = String(ByteArray(n) { ('a' + random.nextInt(26)).code.toByte() })

    @Test fun `the runtime has the keyed hash, the secrets and the RSA check`() {
        for (name in listOf("nv_crypto_hmac_sha256", "nv_crypto_hmac_sha256_url", "nv_crypto_same", "nv_crypto_random_bytes",
            "nv_crypto_random_token", "nv_crypto_random_hex", "nv_crypto_rsa_verify_sha256", "nv_plat_random",
            "nv_crypto_hmac_sha256_bytes", "nv_crypto_pbkdf2_sha256", "nv_hash_sha256_bytes")) assertTrue(runtimeDefines(name), name)
    }

    @Test fun `HMAC-SHA256 over bytes, SHA-256 of bytes and PBKDF2 are the JDK's`() {
        assumeTrue(clangAvailable())
        val random = java.util.Random(23); val lines = StringBuilder(); val expected = StringBuilder()
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        fun bytes(b: ByteArray) = "Bytes.of([${b.joinToString(", ") { (it.toInt() and 0xff).toString() }}])"
        // Bytes of every value, which no text holds; keys and salts around the block of the hash; lengths that are no multiple of it.
        for ((n, rounds, length) in listOf(Triple(0, 1, 32), Triple(1, 2, 20), Triple(16, 4096, 32), Triple(64, 100, 33), Triple(65, 7, 64), Triple(200, 3, 100))) {
            val key = ByteArray(maxOf(n, 1)).also { random.nextBytes(it) }; val message = ByteArray(n * 3 % 131).also { random.nextBytes(it) }
            val mac = javax.crypto.Mac.getInstance("HmacSHA256").apply { init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256")) }.doFinal(message)
            lines.appendLine("    println(Hmac.sha256Bytes(${bytes(key)}, ${bytes(message)}).toHex())"); expected.appendLine(hex(mac))
            lines.appendLine("    println(sha256Bytes(${bytes(message)}).toHex())"); expected.appendLine(hex(MessageDigest.getInstance("SHA-256").digest(message)))
            // The JDK takes a password as characters, and makes bytes of them as UTF-8.
            val password = letters(random, maxOf(n, 1)); val salt = ByteArray(n % 40 + 1).also { random.nextBytes(it) }
            val derived = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(javax.crypto.spec.PBEKeySpec(password.toCharArray(), salt, rounds, length * 8)).encoded
            lines.appendLine("    println(Pbkdf2.sha256(Bytes.ofStr(\"$password\"), ${bytes(salt)}, $rounds, $length).toHex())"); expected.appendLine(hex(derived))
        }
        val out = runProgramOrSkip(compileOk("module test\nimport std.bytes\nimport std.crypto\nimport std.hash\nfn main()\n$lines"))
        assertEquals(expected.toString().trim(), out.trim())
    }

    @Test fun `sha256 and HMAC-SHA256 are the JDK's`() {
        assumeTrue(clangAvailable())
        val random = java.util.Random(11); val lines = StringBuilder(); val expected = StringBuilder()
        // Lengths around the block of SHA-256, for the message and for the key (one longer than a block is hashed first).
        for (n in listOf(0, 1, 54, 55, 56, 57, 63, 64, 65, 119, 120, 128, 500)) {
            val text = letters(random, n); val key = letters(random, listOf(0, 1, 32, 63, 64, 65, 200)[n % 7])
            val mac = javax.crypto.Mac.getInstance("HmacSHA256").apply { init(javax.crypto.spec.SecretKeySpec(if (key.isEmpty()) ByteArray(1) else key.toByteArray(), "HmacSHA256")) }
            // The JDK takes no empty key; a key is filled with zeros to the block, so one zero byte is the same key.
            val want = mac.doFinal(text.toByteArray())
            lines.appendLine("    println(sha256(\"$text\"))"); expected.appendLine(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) })
            lines.appendLine("    println(Hmac.sha256(\"$key\", \"$text\"))"); expected.appendLine(want.joinToString("") { "%02x".format(it) })
            lines.appendLine("    println(Hmac.sha256Url(\"$key\", \"$text\"))"); expected.appendLine(url(want))
            lines.appendLine("    println(Hmac.verify(\"$key\", \"$text\", \"${url(want)}\"), Hmac.verify(\"${key}x\", \"$text\", \"${url(want)}\"))"); expected.appendLine("true false")
        }
        val out = runProgramOrSkip(compileOk("module test\nimport std.crypto\nimport std.hash\nfn main()\n$lines"))
        assertEquals(expected.toString().trim(), out.trim())
    }

    @Test fun `RS256 signatures made by the JDK verify, and nothing else does`() {
        assumeTrue(clangAvailable())
        val random = java.util.Random(5); val lines = StringBuilder(); val expected = StringBuilder()
        fun sign(algorithm: String, key: java.security.PrivateKey, text: String) = Signature.getInstance(algorithm).apply { initSign(key); update(text.toByteArray()) }.sign()
        fun number(n: java.math.BigInteger) = url(n.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())
        for ((bits, exponent) in listOf(2048 to 65537L, 2048 to 3L, 3072 to 65537L, 4096 to 65537L, 2048 to 4294967297L)) {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(java.security.spec.RSAKeyGenParameterSpec(bits, java.math.BigInteger.valueOf(exponent))) }.generateKeyPair()
            val public = pair.public as java.security.interfaces.RSAPublicKey
            val n = number(public.modulus); val e = number(public.publicExponent); val text = letters(random, 40 + bits / 100)
            val sig = sign("SHA256withRSA", pair.private, text)
            val changed = sig.clone().also { it[sig.size - 1] = (it[sig.size - 1].toInt() xor 1).toByte() }
            fun check(n: String, e: String, text: String, sig: String, want: Boolean) {
                lines.appendLine("    println(Rsa.verifySha256(\"$n\", \"$e\", \"$text\", \"$sig\"))"); expected.appendLine(want)
            }
            check(n, e, text, url(sig), true)
            check(n, e, text, b64(sig), true)                                          // the other alphabet, with its padding
            check(n, e, text + "x", url(sig), false)
            check(n, e, text, url(changed), false)
            check(n, e, text, url(sig.copyOf(sig.size - 1)), false)                    // shorter than the key
            check(n, e, text, url(ByteArray(1) + sig), false)                          // longer than the key
            check(n, e, text, url(sign("SHA1withRSA", pair.private, text)), false)     // another hash
            check(n, e, text, url(sign("SHA512withRSA", pair.private, text)), false)
            check(n, e, text, url(sign("SHA384withRSA", pair.private, text)), false)
            check(n, e, text, url(public.modulus.toByteArray().takeLast(sig.size).toByteArray()), false)   // the modulus itself: not below it
            check(n, e, text, url(ByteArray(sig.size)), false)                         // zero
            check(n, e, text, url(ByteArray(sig.size - 1) + 1), false)                 // one
        }
        // A key of 1024 bits signs rightly and is refused all the same.
        val small = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
        val smallKey = small.public as java.security.interfaces.RSAPublicKey
        lines.appendLine("    println(Rsa.verifySha256(\"${number(smallKey.modulus)}\", \"AQAB\", \"m\", \"${url(sign("SHA256withRSA", small.private, "m"))}\"))"); expected.appendLine(false)
        val out = runProgramOrSkip(compileOk("module test\nimport std.crypto\nfn main()\n$lines"))
        assertEquals(expected.toString().trim(), out.trim())
    }

    @Test fun `secrets are of the length asked for and never the same twice`() {
        assumeTrue(clangAvailable())
        val out = runProgramOrSkip(compileOk("""
            module test
            import std.crypto
            fn main()
                let tokens = [Secret.token() for i in [0, 200[]
                println(tokens.unique().length, ∀ t ∈ tokens: t.length == 43)
                println(Secret.token(0) == "", Secret.token(1).length, Secret.token(2).length, Secret.token(48).length, Secret.hex(20).length)
                let many = Secret.bytes(20000)
                let mean = (∑ b ∈ many: b) / 20000
                println(many.length, ∀ b ∈ many: 0 ≤ b ∧ b ≤ 255, mean > 120.0 ∧ mean < 135.0, many.unique().length)
                println(Secret.same("a", "a"), Secret.same("a", "b"), Secret.same("a", "ab"), Secret.same("ab", "a"), Secret.same("", ""))
        """.trimIndent()))
        assertEquals("200 true\ntrue 2 3 64 40\n20000 true true 256\ntrue false false false true", out.trim())
    }
}
