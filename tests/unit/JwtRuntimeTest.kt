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
}
