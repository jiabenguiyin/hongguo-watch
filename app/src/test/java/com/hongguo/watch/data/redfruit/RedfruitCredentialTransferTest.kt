package com.hongguo.watch.data.redfruit

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.GeneralSecurityException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotEquals

class RedfruitCredentialTransferTest {
    private val transfer = RedfruitCredentialTransfer
    private val fake = RedfruitCredentials("test=value; example=demo", "example-token", "123456789")
    private val json = transfer.export(fake, "1234", null)

    @Test fun plainJsonRoundTrip() {
        val data = JSONObject(json)
        assertEquals(fake.cookie, data.getString("cookie"))
        assertEquals(fake.token, data.getString("token"))
        assertEquals(5, data.length())
        val result = transfer.decode("\uFEFF  " + data.toString(2) + "\n")
        assertEquals(fake, result.credentials)
        assertEquals("1234", result.owner)
    }

    @Test fun optionalFieldsCanBeEmpty() {
        val minimal = RedfruitCredentials("example=demo")
        assertEquals(minimal, transfer.decode(transfer.export(minimal, "1", null)).credentials)
    }

    @Test fun rejectsBatchUnknownFormatAndOversizedInput() {
        for (invalid in listOf(
            "[$json]", "[$json,$json]", json + json, json.replace("-v1", "-v2"),
            json.dropLast(1) + "," + json.drop(1), "{}", " ".repeat(65537) + json,
            json.replace("\"token\"", "\"cookie\""), json.replace("\"1234\"", "1234"),
            json.replace("\"example-token\"", "[]"), json.replace("\"cookie\"", "\"other\""),
        )) {
            assertThrows(IllegalArgumentException::class.java) { transfer.decode(invalid) }
        }
    }

    @Test fun rejectsUnsafeHeaders() {
        for (value in listOf("", "a=b\r\nother: test", "a=b\u0000")) {
            val exported = transfer.export(fake.copy(cookie = value), "1", null)
            assertThrows(IllegalArgumentException::class.java) { transfer.decode(exported) }
        }
    }

    @Test fun handlesEscapedStrings() {
        val escaped = fake.copy(cookie = "sample=\"test/value\"; b=a\\b")
        assertEquals(escaped, transfer.decode(transfer.export(escaped, "1", null)).credentials)
    }

    @Test fun encryptedRoundTripAndWrongPassword() {
        val password = "0aB!#2".repeat(15)
        val encrypted = transfer.export(fake, "1234", password)
        assertTrue(transfer.isEncrypted(encrypted))
        assertFalse(transfer.isEncrypted(json))
        for (secret in listOf(fake.cookie, fake.token, password)) assertFalse(encrypted.contains(secret))
        assertEquals(fake, transfer.decode(encrypted, password).credentials)
        assertNotEquals(encrypted, transfer.export(fake, "1234", password))
        assertThrows(GeneralSecurityException::class.java) { transfer.decode(encrypted, "wrong") }
        assertThrows(IllegalArgumentException::class.java) { transfer.decode(encrypted) }
    }

    @Test fun acceptsShortPasswordAndRejectsTampering() {
        val encrypted = transfer.export(fake, "1234", "0")
        assertEquals(fake, transfer.decode(encrypted, "0").credentials)
        val offset = encrypted.length - 12
        val altered = encrypted.replaceRange(offset, offset + 1, if (encrypted[offset] == 'A') "B" else "A")
        assertThrows(GeneralSecurityException::class.java) { transfer.decode(altered, "0") }
    }

    @Test fun invalidPasswordNeverFallsBackToPlainText() {
        for (password in listOf("", "中文", "a中1", "a b", "１", "123\n")) {
            assertThrows(IllegalArgumentException::class.java) { transfer.export(fake, "1234", password) }
        }
    }
}
