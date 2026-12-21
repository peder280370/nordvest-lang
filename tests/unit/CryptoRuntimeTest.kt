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
}
