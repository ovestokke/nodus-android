package org.qosp.notes.data.sync.nodus

import org.junit.Assert.*
import org.junit.Test
import java.net.URLEncoder

/** Host parser/linkage checks, not an installed API24/native pairing acceptance. */
class NodusPairingCompatibilityTest {
    @Test fun pairingParserDoesNotLinkApi33OnlyCharsetDecoderOverload() {
        val type=NodusPairingLink.Companion::class.java
        val bytes=requireNotNull(type.getResourceAsStream("NodusPairingLink\$Companion.class")).use{it.readBytes()}
        val constants=bytes.toString(Charsets.ISO_8859_1)
        assertTrue(constants.contains("java/net/URLDecoder"))
        assertFalse("The parser class must not link URLDecoder.decode(String, Charset), which needs Android API33",
            constants.contains("(Ljava/lang/String;Ljava/nio/charset/Charset;)Ljava/lang/String;"))
        assertTrue("Use the API-compatible explicit UTF-8 name overload, not a platform default charset",
            constants.contains("(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;"))
    }
    @Test fun utf8PercentEncodedOriginKeysAndCodeRetainExactParserMeaning() {
        val origin="https://nøtes.example:8443"
        val encoded=URLEncoder.encode(origin,"UTF-8")
        val first=NodusPairingLink.parse("nodus://pair?origin=$encoded&%63ode=23456%2D789%41B")
        val second=NodusPairingLink.parse("nodus://pair?code=23456789ab&origin=$encoded")
        assertEquals(NodusOrigin.parse(origin).toString(),first.origin)
        assertEquals("23456-789AB",first.code);assertEquals(first,second)
    }
    @Test fun invalidAndAmbiguousPairingLinksStillFailClosed() {
        val origin="https%3A%2F%2Fnotes.example"
        for(raw in listOf(
            "nodus://pair?origin=$origin&code=23456-789AB&%63ode=23456-789AB",
            "nodus://pair?origin=$origin&code=23456-789AB&credential=synthetic",
            "nodus://pair?origin=$origin&code=23456+789AB",
            "nodus://pair?origin=$origin&code=23456%2B789AB",
            "nodus://pair?origin=$origin&code=23456-789A0",
            "nodus://pair?origin=$origin&code=%ZZ",
            "nodus://pair?origin=$origin&code=",
            "nodus://pair/path?origin=$origin&code=23456-789AB",
            "nodus://pair?origin=$origin&code=23456-789AB#fragment",
            "nodus://pair?origin=https%3A%2F%2Fuser%40notes.example&code=23456-789AB",
            "nodus://pair?origin=https%3A%2F%2Fnotes.example%0A&code=23456-789AB",
            "nodus://pair?origin=http%3A%2F%2Fnotes.example&code=23456-789AB"
        )) assertThrows("Must reject $raw",Exception::class.java){NodusPairingLink.parse(raw)}
    }
}
