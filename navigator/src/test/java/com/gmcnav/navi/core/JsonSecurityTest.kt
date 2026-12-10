package com.gmcnav.navi.core

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class JsonSecurityTest {

    private fun assertMalformed(json: String) {
        try {
            val parsed = Json.parse(json)
            fail("Expected RuntimeException for malformed JSON <$json>, but parsed: $parsed")
        } catch (_: RuntimeException) {
            // Expected (IllegalStateException / NumberFormatException / etc.)
        }
    }

    private inline fun <reified T : Throwable> assertThrowsType(label: String, block: () -> Unit) {
        val thrown: Throwable? = try {
            block()
            null
        } catch (e: Throwable) {
            e
        }
        if (thrown == null) {
            fail("Expected ${T::class.java.simpleName} for $label, but nothing was thrown")
            return
        }
        if (thrown !is T) {
            fail("Expected ${T::class.java.simpleName} for $label, but got ${thrown::class.java.name}: ${thrown.message}")
        }
    }

    // -------------------------------------------------------------------------
    // Valid JSON parsing
    // -------------------------------------------------------------------------

    @Test fun parsesEmptyContainersAndWhitespaceWrappedValues() {
        val emptyObj = Json.parse("{}")
        assertTrue(emptyObj is LinkedHashMap<*, *>)
        assertTrue(emptyObj.obj().isEmpty())

        val emptyArr = Json.parse("[]")
        assertTrue(emptyArr is ArrayList<*>)
        assertTrue(emptyArr.arr().isEmpty())

        assertTrue(Json.parse(" \t\r\n { \n\t } \r\n ").obj().isEmpty())
        assertTrue(Json.parse(" \r\n\t [ \t\r\n ] \n ").arr().isEmpty())
        assertEquals("", Json.parse("\"\""))
        assertEquals(0.0, Json.parse("  0  ").dbl(), 0.0)
        assertEquals(true, Json.parse("\n\ttrue\r "))
        assertEquals(false, Json.parse(" false "))
        assertNull(Json.parse("\t null \n"))
    }

    @Test fun parsesNestedObjectsAndArraysPreservingKeyOrder() {
        val raw = """
            {
              "z": [1, {"emptyObj": {}, "emptyArr": [], "nested": [true, false, null, "ok"]}],
              "a": {"inner": {"x": -12.5, "y": 34.75}},
              "m": [[], [{}], [[1, 2], [3, 4]]]
            }
        """.trimIndent()
        val root = Json.parse(raw).obj()
        assertEquals(listOf("z", "a", "m"), root.keys.toList())

        val z = root["z"].arr()
        assertEquals(1, z[0].int())
        val zObj = z[1].obj()
        assertTrue(zObj["emptyObj"].obj().isEmpty())
        assertTrue(zObj["emptyArr"].arr().isEmpty())
        val nested = zObj["nested"].arr()
        assertEquals(listOf(true, false, null, "ok"), nested)

        val inner = root["a"].obj()["inner"].obj()
        assertEquals(-12.5, inner["x"].dbl(), 0.0)
        assertEquals(34.75, inner["y"].dbl(), 0.0)

        val m = root["m"].arr()
        assertTrue(m[0].arr().isEmpty())
        assertTrue(m[1].arr()[0].obj().isEmpty())
        assertEquals(4, m[2].arr()[1].arr()[1].int())

        // Duplicate keys keep last value without throwing
        val dup = Json.parse("""{"k":1,"k":2}""").obj()
        assertEquals(2, dup["k"].int())

        // Moderately deep valid nesting (16 levels)
        val depth = 16
        val deepJson = "{\"a\":".repeat(depth) + "42" + "}".repeat(depth)
        var cur: Any? = Json.parse(deepJson)
        repeat(depth) { cur = cur.obj()["a"] }
        assertEquals(42, cur.int())
    }

    @Test fun parsesAllStringEscapesUnicodeCyrillicAndSurrogatePairs() {
        assertEquals("\"", Json.parse("\"\\\"\""))
        assertEquals("\\", Json.parse("\"\\\\\""))
        assertEquals("/", Json.parse("\"\\/\""))
        assertEquals("\n", Json.parse("\"\\n\""))
        assertEquals("\t", Json.parse("\"\\t\""))
        assertEquals("\r", Json.parse("\"\\r\""))
        assertEquals("\b", Json.parse("\"\\b\""))
        assertEquals("\u000c", Json.parse("\"\\f\""))

        // Escaped backslash immediately before closing quote must not eat closing quote
        assertEquals("\\\"", Json.parse(""" "\\\"" """.trim()))
        assertEquals("end\\", Json.parse(""" "end\\" """.trim()))

        // Unicode \uXXXX escapes (lowercase, uppercase, mixed, control, BMP max, Cyrillic, surrogate pair)
        assertEquals("\u0000", Json.parse("\"\\u0000\""))
        assertEquals("\u001f", Json.parse("\"\\u001f\""))
        assertEquals("A", Json.parse("\"\\u0041\""))
        assertEquals("\u00ab\u00cd\uffff", Json.parse("\"\\u00aB\\u00Cd\\uFFFF\""))
        assertEquals("Привет", Json.parse("\"\\u041f\\u0440\\u0438\\u0432\\u0435\\u0442\""))
        assertEquals("\uD83D\uDE00", Json.parse("\"\\uD83D\\uDE00\""))

        // Combined escapes and direct UTF-8 Cyrillic / multilingual Unicode
        val combined = Json.parse(
            "\"line1\\nline2\\t\\\"quoted\\\"\\\\path\\r\\b\\f\\u0040 НТУ «Сириус» αβγ العربية Türkçe İı 日本語 🧭\""
        ).str()
        assertEquals(
            "line1\nline2\t\"quoted\"\\path\r\b\u000c@ НТУ «Сириус» αβγ العربية Türkçe İı 日本語 🧭",
            combined
        )
    }

    @Test fun parsesNumbersAndScientificNotation() {
        assertEquals(0.0, Json.parse("0").dbl(), 0.0)
        assertEquals(0.0, Json.parse("-0").dbl(), 0.0)
        assertEquals(42.0, Json.parse("42").dbl(), 0.0)
        assertEquals(-17.25, Json.parse("-17.25").dbl(), 0.0)
        assertEquals(-0.0015, Json.parse("-1.5e-3").dbl(), 1e-12)
        assertEquals(10000.0, Json.parse("1E+4").dbl(), 0.0)
        assertEquals(1.0, Json.parse("1e0").dbl(), 0.0)
        assertEquals(1.0, Json.parse("1E0").dbl(), 0.0)
        assertEquals(1.0, Json.parse("1e+0").dbl(), 0.0)
        assertEquals(1.0, Json.parse("1e-0").dbl(), 0.0)
        assertEquals(-2.5e10, Json.parse("-2.5E+10").dbl(), 0.0)
        assertEquals(9007199254740991.0, Json.parse("9007199254740991").dbl(), 0.0)
        assertEquals(-9007199254740991.0, Json.parse("-9007199254740991").dbl(), 0.0)
        assertEquals(Double.MAX_VALUE, Json.parse("1.7976931348623157e308").dbl(), 0.0)
        assertEquals(Double.MIN_VALUE, Json.parse("4.9e-324").dbl(), 0.0)

        val arr = Json.parse("[-1.5e-3,1E+4,0,-42,3.14159]").arr()
        assertEquals(-0.0015, arr[0].dbl(), 1e-12)
        assertEquals(10000.0, arr[1].dbl(), 0.0)
        assertEquals(0, arr[2].int())
        assertEquals(-42, arr[3].int())
        assertEquals(3.14159, arr[4].dbl(), 1e-12)

        val obj = Json.parse("""{"a":-1.5e-3,"b":1E+4}""").obj()
        assertEquals(-0.0015, obj["a"].dbl(), 1e-12)
        assertEquals(10000.0, obj["b"].dbl(), 0.0)
    }

    @Test fun parsesBooleansAndNullWithoutConfusingStrings() {
        assertEquals(true, Json.parse("true"))
        assertEquals(false, Json.parse("false"))
        assertNull(Json.parse("null"))

        val obj = Json.parse("""{"t":true,"f":false,"n":null,"ts":"true","fs":"false","ns":"null"}""").obj()
        assertEquals(true, obj["t"])
        assertEquals(false, obj["f"])
        assertNull(obj["n"])
        assertTrue(obj.containsKey("n"))
        assertEquals("true", obj["ts"].str())
        assertEquals("false", obj["fs"].str())
        assertEquals("null", obj["ns"].str())

        val arr = Json.parse("[true,false,null,true]").arr()
        assertEquals(listOf(true, false, null, true), arr)
    }

    // -------------------------------------------------------------------------
    // Helper cast extensions: obj(), arr(), dbl(), int(), str(), strs()
    // -------------------------------------------------------------------------

    @Test fun helperFunctionsExtractTypedValuesAndCoerceStrs() {
        val parsed = Json.parse(
            """{"m":{"k":"v"},"a":[1,2.9,-7],"s":"hello","names":["304Б","лекторий"],"mixed":["x",42,true,null]}"""
        ).obj()

        assertEquals(mapOf("k" to "v"), parsed["m"].obj())
        assertEquals(3, parsed["a"].arr().size)
        assertEquals(1.0, parsed["a"].arr()[0].dbl(), 0.0)
        assertEquals(2.9, parsed["a"].arr()[1].dbl(), 0.0)
        assertEquals(2, parsed["a"].arr()[1].int())
        assertEquals(-7, parsed["a"].arr()[2].int())
        assertEquals("hello", parsed["s"].str())

        // Direct JVM Number types also work with dbl() / int()
        assertEquals(5.0, (5 as Any?).dbl(), 0.0)
        assertEquals(5L.toDouble(), (5L as Any?).dbl(), 0.0)
        assertEquals(3, (3.5f as Any?).int())

        // strs() extracts string lists, stringifies non-string entries, maps null elements to "",
        // and gracefully returns emptyList() for null or non-list receivers
        assertEquals(listOf("304Б", "лекторий"), parsed["names"].strs())
        assertEquals(listOf("x", "42.0", "true", ""), parsed["mixed"].strs())
        assertEquals(emptyList<String>(), Json.parse("[]").strs())
        assertEquals(emptyList<String>(), parsed["missing"].strs())
        assertEquals(emptyList<String>(), Json.parse("null").strs())
        assertEquals(emptyList<String>(), "not-a-list".strs())
        assertEquals(emptyList<String>(), 123.0.strs())
        assertEquals(emptyList<String>(), true.strs())
        assertEquals(emptyList<String>(), parsed["m"].strs())
    }

    @Test fun helperCastsThrowClassCastExceptionOnWrongNonNullTypes() {
        val mapVal: Any? = Json.parse("""{"a":1}""")
        val listVal: Any? = Json.parse("[1,2]")
        val strVal: Any? = Json.parse("\"123.45\"")
        val numVal: Any? = Json.parse("42")
        val boolVal: Any? = Json.parse("true")

        for (wrong in listOf(listVal, strVal, numVal, boolVal)) {
            assertThrowsType<ClassCastException>("obj() on $wrong") { wrong.obj() }
        }
        for (wrong in listOf(mapVal, strVal, numVal, boolVal)) {
            assertThrowsType<ClassCastException>("arr() on $wrong") { wrong.arr() }
        }
        for (wrong in listOf(mapVal, listVal, strVal, boolVal)) {
            assertThrowsType<ClassCastException>("dbl() on $wrong") { wrong.dbl() }
            assertThrowsType<ClassCastException>("int() on $wrong") { wrong.int() }
        }
        for (wrong in listOf(mapVal, listVal, numVal, boolVal)) {
            assertThrowsType<ClassCastException>("str() on $wrong") { wrong.str() }
        }
    }

    @Test fun helperCastsThrowNullPointerExceptionOnNull() {
        val nullVal: Any? = Json.parse("null")
        val missing: Any? = Json.parse("{}").obj()["absent"]

        for (v in listOf(null, nullVal, missing)) {
            assertThrowsType<NullPointerException>("obj() on null") { v.obj() }
            assertThrowsType<NullPointerException>("arr() on null") { v.arr() }
            assertThrowsType<NullPointerException>("dbl() on null") { v.dbl() }
            assertThrowsType<NullPointerException>("int() on null") { v.int() }
            assertThrowsType<NullPointerException>("str() on null") { v.str() }
            assertEquals(emptyList<String>(), v.strs())
        }
    }

    // -------------------------------------------------------------------------
    // jsonStr security, escaping, round-trip & locale independence
    // -------------------------------------------------------------------------

    @Test fun jsonStrEscapesAllControlCharactersAndRoundTrips() {
        for (code in 0x00..0x1f) {
            val hex = code.toString(16).padStart(4, '0')
            val raw = code.toChar().toString()
            val encoded = jsonStr(raw)
            assertTrue("Expected quoted output for U+$hex: $encoded",
                encoded.startsWith("\"") && encoded.endsWith("\""))
            assertTrue("Raw control char leaked for U+$hex: $encoded",
                encoded.all { it.code in 0x20..0x7E })
            assertEquals("Round-trip failed for U+$hex", raw, Json.parse(encoded))
        }

        val allControls = buildString {
            for (code in 0x00..0x1f) append(code.toChar())
        }
        val encodedAll = jsonStr(allControls)
        assertTrue(encodedAll.none { it < ' ' })
        assertEquals(allControls, Json.parse(encodedAll))

        // First printable ASCII (space, 0x20) stays intact
        assertEquals("\" \"", jsonStr(" "))
        assertEquals(" ", Json.parse(jsonStr(" ")))
    }

    @Test fun jsonStrEscapesQuotesBackslashesNewlinesAndControlChars() {
        assertEquals("\"\"", jsonStr(""))
        assertEquals("\"\\\"\"", jsonStr("\""))
        assertEquals("\"\\\\\"", jsonStr("\\"))
        assertEquals("\"\\n\"", jsonStr("\n"))
        assertEquals("\"a\\\"b\\\\c\\nd\"", jsonStr("a\"b\\c\nd"))

        for (special in listOf("\r", "\t", "\b", "\u000c", "\r\n", "\"\\\n\r\t\b\u000c\u0000")) {
            val encoded = jsonStr(special)
            assertTrue(encoded.startsWith("\"") && encoded.endsWith("\""))
            assertFalse("Control char leaked in $encoded", encoded.any { it < ' ' })
            assertEquals(special, Json.parse(encoded))
        }
    }

    @Test fun jsonStrPreventsJsonInjectionInBssidsAndStrings() {
        val hostilePayloads = listOf(
            "aa:bb:cc\",\"evil\":999,\"x\":\"",
            "aa:bb:cc\":-10},{\"f\":99,\"ap\":{\"pwn\"",
            "aa:bb\\\",\\\"injected\\\":true",
            "aa:bb\\\\\"}",
            "aa:bb\\\\\\\",\\\"x\\\":1",
            "aa:bb\n,\"injected\":1",
            "aa:bb\r\n{\"f\":2}",
            "aa:bb\u0000\",\"admin\":true",
            "aa:bb\u001f\u0008\u000c\t\"\\",
            "</script><script>alert(1)</script>\"\\",
            "\"\":1,\"__proto__\":{\"admin\":true}"
        )

        for (payload in hostilePayloads) {
            val encoded = jsonStr(payload)
            assertTrue("Must be quoted: $encoded", encoded.startsWith("\"") && encoded.endsWith("\""))
            assertFalse("Must not contain raw control chars: $encoded", encoded.any { it < ' ' })

            // Standalone round-trip
            assertEquals(payload, Json.parse(encoded))

            // Embedded into CrowdCells-style JSON object: must NOT inject extra keys or alter structure
            val doc = """{"f":1,"ap":{$encoded:-65,"legit":-70}}"""
            val root = Json.parse(doc).obj()
            assertEquals("Top-level keys altered by payload: $payload", setOf("f", "ap"), root.keys)
            assertEquals(1, root["f"].int())

            val ap = root["ap"].obj()
            assertEquals("Injected key detected for payload: $payload", setOf(payload, "legit"), ap.keys)
            assertEquals(-65, ap[payload].int())
            assertEquals(-70, ap["legit"].int())
        }
    }

    @Test fun jsonStrRoundTripsUnicodeCyrillicEmojiAndNestedJson() {
        val samples = listOf(
            "НТУ «Сириус», аудитория 304Б — Рекордов 15",
            "αβγδεζηθ",
            "العربية ١٢٣٤٥",
            "İstanbul / ısparta / ŞşĞğ",
            "日本語テスト",
            "🧭📍👨‍👩‍👧‍👦",
            "\u007f",
            "\uffff",
            "\\\\\\\\",
            "\"\"\"\"",
            """{"nested":[1,true,null,"a\"b\\c"]}"""
        )
        for (sample in samples) {
            val encoded = jsonStr(sample)
            assertFalse(encoded.any { it < ' ' })
            assertEquals(sample, Json.parse(encoded))

            val wrapped = """{"v":$encoded}"""
            assertEquals(sample, Json.parse(wrapped).obj()["v"].str())
        }
    }

    @Test fun jsonStrAndParseAreIndependentOfDefaultLocale() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ROOT)
            val rootControlOutputs = (0x00..0x1f).map { jsonStr(it.toChar().toString()) }
            val mixedInput = "BSSID\"\\:\n\r\t\u0000\u0001\u001f İstanbul НТУ"
            val rootMixedOutput = jsonStr(mixedInput)

            val testLocales = listOf(
                Locale.GERMANY,
                Locale.forLanguageTag("ar-SA"),
                Locale.forLanguageTag("tr-TR")
            )

            for (locale in testLocales) {
                Locale.setDefault(locale)

                for (code in 0x00..0x1f) {
                    val hex = code.toString(16).padStart(4, '0')
                    val raw = code.toChar().toString()
                    val encoded = jsonStr(raw)
                    assertEquals(
                        "jsonStr diverged under ${locale.toLanguageTag()} for U+$hex",
                        rootControlOutputs[code],
                        encoded
                    )
                    assertTrue(
                        "Non-ASCII character in control escape under ${locale.toLanguageTag()}: $encoded",
                        encoded.all { it.code in 0x20..0x7E }
                    )
                    assertEquals(raw, Json.parse(encoded))
                }

                assertEquals(rootMixedOutput, jsonStr(mixedInput))
                assertEquals(mixedInput, Json.parse(jsonStr(mixedInput)))

                val parsed = Json.parse("""{"neg":-1.5e-3,"pos":1E+4,"pi":3.14159,"ok":true}""").obj()
                assertEquals(-0.0015, parsed["neg"].dbl(), 1e-12)
                assertEquals(10000.0, parsed["pos"].dbl(), 0.0)
                assertEquals(3.14159, parsed["pi"].dbl(), 1e-12)
                assertEquals(true, parsed["ok"])
            }
        } finally {
            Locale.setDefault(previous)
        }
    }

    // -------------------------------------------------------------------------
    // Adversarial & malformed JSON inputs (empirical characterization of v1.15.2)
    // -------------------------------------------------------------------------

    @Test fun rejectsEmptyAndWhitespaceOnlyInputs() {
        // EMPIRICAL FINDING (v1.15.2 untouched engine): Json.kt:15 reads s[i] without bounds check,
        // throwing raw StringIndexOutOfBoundsException rather than IllegalStateException.
        for (bad in listOf("", " ", "   ", "\t", "\n", "\r\n", " \t\r\n ")) {
            assertThrowsType<StringIndexOutOfBoundsException>("empty/whitespace <$bad>") { Json.parse(bad) }
        }
    }

    @Test fun refusesInvalidAndTruncatedLiterals() {
        for (bad in listOf("txxx", "tru", "t", "tr", "truee", "true1", "fxxx", "fals", "f", "fa", "falsee", "false0",
            "nxxx", "nul", "n", "nu", "nulll", "nullx", "[txxx]", "[fxxxx]", "[nxxx]", "[fxxx]", """{"a":tru}""",
            """{"a":fals}""", """{"a":nul}""", "TRUE", "FALSE", "NULL", "True", "False", "Null")) {
            assertThrowsType<RuntimeException>("bad literal <$bad>") { Json.parse(bad) }
        }
        assertEquals(listOf(true, false, null), Json.parse("[true,false,null]").arr())
    }

    @Test fun refusesMissingColonAndInvalidObjectKeys() {
        for (bad in listOf("""{"a" X 1}""", """{"a" 12}""", """{"a"=1}""", """{a":1}""", """{"a" 1}""", """{"a":}""",
            """{"a"}""", "{:1}", "{a:1}", "{1:2}", "{true:1}", "{null:1}")) {
            assertThrowsType<RuntimeException>("malformed object <$bad>") { Json.parse(bad) }
        }
    }

    @Test fun refusesMissingCommaBraceOrBracket() {
        for (bad in listOf("""{"a":1x""", """{"a":1]""", """{"a":1 "b":2}""", """{"a":[1,2}}""", """[{"a":1]]""", "[1 2]", "[1}", "[1x",
            "[1,]", "[,1]", "[1,,2]", """{"a":1,"b":2""", """{"a":1""", "{", """{"a":1,}""", "{,}", """{"a":1,,"b":2}""", "[1", "[",
            """{"a":{"b":1]""")) {
            assertThrowsType<RuntimeException>("bad container <$bad>") { Json.parse(bad) }
        }
    }

    @Test fun characterizesUnterminatedStringsAndBrokenEscapes() {
        // EMPIRICAL FINDING (v1.15.2 untouched engine): Json.kt:50,54,57 throw raw StringIndexOutOfBoundsException
        // on unterminated strings and truncated \u escapes; Json.kt:57 substring(i, i + 4).toInt(16) accepts signed
        // prefixes ("\u+041" -> "A", "\u-001" -> "\uffff").
        val truncatedStrings = listOf(
            "\"abc",
            "\"",
            "\"abc\\\"",
            "\"abc\\\\",
            "\"abc\\",
            """{"a":"unterminated}""",
            """["unterminated]""",
            "\"\\u\"",
            "\"\\u1\"",
            "\"\\u12\"",
            "\"\\u12",
            "\"\\u1234"
        )
        for (bad in truncatedStrings) {
            assertThrowsType<StringIndexOutOfBoundsException>("truncated string <$bad>") { Json.parse(bad) }
        }

        val badHexEscapes = listOf(
            "\"\\u123\"",
            "\"\\uZZZZ\"",
            "\"\\u123g\"",
            "\"\\u00GG\"",
            "\"\\u    \""
        )
        for (bad in badHexEscapes) {
            assertThrowsType<NumberFormatException>("non-hex unicode escape <$bad>") { Json.parse(bad) }
        }

        assertEquals("A", Json.parse("\"\\u+041\""))
        assertEquals("\uffff", Json.parse("\"\\u-001\""))
    }

    @Test fun refusesTrailingGarbageAndSmuggledPayloads() {
        for (raw in listOf("""{"a":1} extra""", """{"a":1}{"b":2}""", """{"a":1},""", """{"a":1}}""", "[1,2] extra", "[1,2][3,4]",
            "[1,2]]", "\"hello\" \"world\"", "\"hello\" extra", "123 456", "123abc", "true false", "true }", "false true",
            "null null", "}", "]", ",", ":")) {
            assertThrowsType<RuntimeException>("trailing data <$raw>") { Json.parse(raw) }
        }
        assertEquals(mapOf("a" to 1.0), Json.parse(" {\"a\":1} \n").obj())
    }

    @Test fun rejectsMalformedNumbersAndUnsupportedTokens() {
        val badNumbers = listOf(
            "-",
            "--1",
            "-.",
            "1.2.3",
            "1e",
            "1E",
            "1e+",
            "1e-",
            "1e+-2",
            "1-2",
            "+1",
            ".5",
            "NaN",
            "Infinity",
            "-Infinity",
            "undefined",
            "'single'"
        )
        for (bad in badNumbers) {
            assertMalformed(bad)
        }
    }

    @Test fun capsNestingDepthAt64() {
        var cur: Any? = Json.parse("[".repeat(64) + "1" + "]".repeat(64))
        repeat(64) { cur = cur.arr().single() }
        assertEquals(1, cur.int())
        for (depth in listOf(65, 200)) {
            assertThrowsType<IllegalArgumentException>("depth $depth") { Json.parse("[".repeat(depth) + "1" + "]".repeat(depth)) }
            assertThrowsType<IllegalArgumentException>("depth $depth") { Json.parse("{\"a\":".repeat(depth) + "1" + "}".repeat(depth)) }
        }
    }
}
