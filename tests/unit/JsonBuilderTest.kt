package nv.tests

import nv.tools.asLong
import nv.tools.asMap
import nv.tools.asStr
import nv.tools.buildJson
import nv.tools.parseJson
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** The JSON writer and reader that the language server and the `--json` outputs use. */
class JsonBuilderTest {

    @Test fun `JSON builder produces valid JSON for simple object`() {
        val json = buildJson {
            str("key", "value")
            num("count", 42)
            bool("flag", true)
        }
        assertTrue(json.startsWith("{"))
        assertTrue(json.endsWith("}"))
        assertTrue(json.contains("\"key\":\"value\""))
        assertTrue(json.contains("\"count\":42"))
        assertTrue(json.contains("\"flag\":true"))
    }

    @Test fun `JSON builder handles nested objects`() {
        val json = buildJson {
            obj("outer") {
                str("inner", "value")
            }
        }
        assertTrue(json.contains("\"outer\":{"))
        assertTrue(json.contains("\"inner\":\"value\""))
    }

    @Test fun `JSON builder handles arrays`() {
        val json = buildJson {
            arr("items", listOf("a", "b", "c"))
        }
        assertTrue(json.contains("\"items\":[\"a\",\"b\",\"c\"]"))
    }

    @Test fun `JSON parser round trips simple object`() {
        val input = """{"name":"Alice","age":30,"active":true}"""
        val parsed = parseJson(input).asMap()
        assertNotNull(parsed)
        assertEquals("Alice", parsed!!["name"].asStr())
        assertEquals(30L, parsed["age"].asLong())
        assertEquals(true, parsed["active"] as? Boolean)
    }

    @Test fun `JSON parser handles nested objects`() {
        val input = """{"a":{"b":{"c":42}}}"""
        val parsed = parseJson(input).asMap()
        val b = parsed?.get("a").asMap()?.get("b").asMap()
        assertEquals(42L, b?.get("c").asLong())
    }

    @Test fun `JSON parser handles arrays`() {
        val input = """{"items":[1,2,3]}"""
        val parsed = parseJson(input).asMap()
        @Suppress("UNCHECKED_CAST")
        val items = parsed?.get("items") as? List<Any?>
        assertNotNull(items)
        assertEquals(3, items!!.size)
    }

    @Test fun `JSON escapes special characters`() {
        val json = buildJson {
            str("text", "hello\nworld\ttab\"quote\"")
        }
        assertFalse(json.contains("\n"))
        assertFalse(json.contains("\t"))
        assertTrue(json.contains("\\n"))
        assertTrue(json.contains("\\t"))
        assertTrue(json.contains("\\\""))
    }
}

/** `nv.compiler.Json`: the one writer and reader, and the one statement of how a string is escaped. */
class JsonTest {
    private val json = nv.compiler.Json

    @Test fun `a value is written and read back as itself`() {
        val value = mapOf("s" to "a \"quoted\" \\ line\nnext\ttab \u0001 ∀ 🙂", "n" to 42L, "f" to 1.5, "t" to true, "z" to null,
            "list" to listOf(1L, "two", listOf<Any?>(), mapOf<String, Any?>()), "o" to mapOf("k" to "v"))
        assertEquals(value, json.parse(json.write(value)))
    }

    @Test fun `a string that looks like JSON is still a string`() {
        // The language server once passed a result on as it was when it began with a bracket.
        assertEquals("{\"result\":\"[not a list]\"}", json.write(mapOf("result" to "[not a list]")))
        assertEquals("[not a list]", json.parse(json.write(mapOf("result" to "[not a list]"))).asMap()!!["result"])
    }

    @Test fun `control characters are escaped and a number JSON cannot write is null`() {
        assertEquals("\"\\u0001\\n\"", json.string("\u0001\n"))
        assertEquals("[null,1.5,3]", json.write(listOf(Double.NaN, 1.5, 3)))
    }

    @Test fun `text that is JSON already stands as it is`() {
        assertEquals("{\"a\":{\"x\":1}}", buildJson { raw("a", "{\"x\":1}") })
    }

    @Test fun `text that is not JSON ends the reader instead of holding it`() {
        assertEquals(listOf<Any?>(null, null), json.parse("[?, #"))
        assertNull(json.parse(""))
    }
}
