package nv.tests

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64

/** std.jwt against tokens that the JDK signed: the keys are new at each run, so nothing here is a remembered answer. */
class JwtRuntimeTest : NvCompilerTestBase() {
    private fun url(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun url(text: String) = url(text.toByteArray())
    private fun number(n: java.math.BigInteger) = url(n.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())

    @Test fun `a token signed by the JDK is taken with its key set, and with no other`() {
        assumeTrue(clangAvailable())
        val pairs = List(2) { KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair() }
        fun set(vararg which: Int) = which.joinToString(",", "{\"keys\":[", "]}") {
            val k = pairs[it].public as RSAPublicKey
            "{\"kty\":\"RSA\",\"kid\":\"k$it\",\"n\":\"${number(k.modulus)}\",\"e\":\"${number(k.publicExponent)}\"}"
        }
        fun token(key: Int, kid: String?, claims: String): String {
            val head = url("{\"alg\":\"RS256\"" + (kid?.let { ",\"kid\":\"$it\"" } ?: "") + "}") + "." + url(claims)
            return head + "." + url(Signature.getInstance("SHA256withRSA").apply { initSign(pairs[key].private); update(head.toByteArray()) }.sign())
        }
        val claims = "{\"sub\":\"u1\",\"iss\":\"idp\",\"aud\":\"app\",\"exp\":2000}"
        val good = token(0, "k0", claims)
        val cases = listOf(
            Triple(good, set(0, 1), "u1"),
            Triple(token(1, null, claims), set(0, 1), "u1"),                       // no key named: any of the set
            Triple(good, set(1), "refused"),                                       // the key is not in the set
            Triple(token(1, "k0", claims), set(0, 1), "refused"),                  // names one key, signed by the other
            Triple(good.substringBeforeLast('.') + "." + token(0, "k0", claims.replace("u1", "u2")).substringAfterLast('.'), set(0), "refused"),
            Triple(url("{\"alg\":\"none\"}") + "." + url(claims) + ".", set(0), "refused"),
        )
        val lines = cases.joinToString("\n") { (t, keys, _) ->
            "    println(show(Jwt.verify(\"$t\", Jwks.parse(r\"\"\"$keys\"\"\") ?? → println(\"no keys\"), issuer: \"idp\", audience: \"app\", at: 1000)))"
        }
        val out = runProgramOrSkip(compileOk("""
            |module test
            |import std.jwt
            |fn show(r: Result<Jwt>) → str
            |    match r
            |        Ok(t): → t.subject ?? "nobody"
            |        Err(e): → "refused"
            |fn main()
            |$lines
        """.trimMargin()))
        assertEquals(cases.joinToString("\n") { it.third }, out.trim())
    }

    @Test fun `tokens signed the other ways are taken with a key of their kind, and with no other`() {
        assumeTrue(clangAvailable())
        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val ec = KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val ed = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        fun fixed(n: java.math.BigInteger) = url(n.toByteArray().let { b -> ByteArray(32).also { out -> val from = maxOf(0, b.size - 32); b.copyInto(out, 32 - (b.size - from), from) } })
        val rsaKey = rsa.public as RSAPublicKey
        val point = (ec.public as java.security.interfaces.ECPublicKey).w
        val keys = "{\"keys\":[" +
            "{\"kty\":\"RSA\",\"kid\":\"r\",\"n\":\"${number(rsaKey.modulus)}\",\"e\":\"${number(rsaKey.publicExponent)}\"}," +
            "{\"kty\":\"EC\",\"crv\":\"P-256\",\"kid\":\"e\",\"x\":\"${fixed(point.affineX)}\",\"y\":\"${fixed(point.affineY)}\"}," +
            "{\"kty\":\"OKP\",\"crv\":\"Ed25519\",\"kid\":\"d\",\"x\":\"${url(ed.public.encoded.takeLast(32).toByteArray())}\"}]}"
        val pss = java.security.spec.PSSParameterSpec("SHA-256", "MGF1", java.security.spec.MGF1ParameterSpec.SHA256, 32, 1)
        fun signer(alg: String) = when (alg) {
            "RS256" -> Signature.getInstance("SHA256withRSA").apply { initSign(rsa.private) }
            "PS256" -> Signature.getInstance("RSASSA-PSS").apply { setParameter(pss); initSign(rsa.private) }
            "ES256" -> Signature.getInstance("SHA256withECDSAinP1363Format").apply { initSign(ec.private) }
            else -> Signature.getInstance("Ed25519").apply { initSign(ed.private) }
        }
        val claims = "{\"sub\":\"u1\",\"exp\":2000}"
        // A token that says `says` in its header, names the key `kid`, and is signed the way `signed`.
        fun token(says: String, kid: String, signed: String = says, body: String = claims): String {
            val head = url("{\"alg\":\"$says\",\"kid\":\"$kid\"}") + "." + url(body)
            return head + "." + url(signer(signed).apply { update(head.toByteArray()) }.sign())
        }
        val es = token("ES256", "e")
        val cases = listOf(
            token("RS256", "r") to "u1", token("PS256", "r") to "u1", es to "u1", token("EdDSA", "d") to "u1",
            token("RS256", "r", signed = "PS256") to "refused",            // says one way, signed the other
            token("PS256", "r", signed = "RS256") to "refused",
            token("ES256", "r") to "refused", token("RS256", "e", signed = "ES256") to "refused",      // a key of another kind
            token("EdDSA", "e", signed = "ES256") to "refused", token("ES256", "d", signed = "EdDSA") to "refused",
            es.substringBeforeLast('.') + "." + token("ES256", "e", body = claims.replace("u1", "u2")).substringAfterLast('.') to "refused",
            token("ES256", "e").let { it.substringBeforeLast('.') + "." + url(ByteArray(64)) } to "refused",                 // zeros for a signature
        )
        val lines = cases.joinToString("\n") { (t, _) -> "    println(show(Jwt.verify(\"$t\", keys, at: 1000)))" }
        val q = "\"\"\""
        val out = runProgramOrSkip(compileOk("""
            |module test
            |import std.jwt
            |fn show(r: Result<Jwt>) → str
            |    match r
            |        Ok(t): → t.subject ?? "nobody"
            |        Err(e): → "refused"
            |fn main()
            |    let keys = Jwks.parse(r$q$keys$q) ?? → println("no keys")
            |    println(keys.length)
            |$lines
        """.trimMargin()))
        assertEquals("3\n" + cases.joinToString("\n") { it.second }, out.trim())
    }
}
