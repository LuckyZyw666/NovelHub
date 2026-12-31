package com.novelhub.android.storage

import org.junit.Assert.*
import org.junit.Test

class DownloadLogTest {
    @Test fun sanitizesSecretsAndControls() {
        val raw = "header x-tomato-password: supersecretvalue\npassword=\"abc123\" tomato_session=tok999"
        val clean = LogPolicy.sanitize(raw)
        assertFalse(clean.contains("supersecretvalue"))
        assertFalse(clean.contains("abc123"))
        assertFalse(clean.contains("tok999"))
        assertFalse(clean.contains('\n'))
        assertTrue(clean.contains("***"))
    }

    @Test fun validatesSafeLogNames() {
        assertTrue(LogPolicy.isSafeName("20261230-161000_tomato_t12.log"))
        assertTrue(LogPolicy.isSafeName("system.log"))
        assertTrue(LogPolicy.isSafeName("search.log"))
        assertFalse(LogPolicy.isSafeName("../secret.log"))
        assertFalse(LogPolicy.isSafeName("a/b.log"))
        assertFalse(LogPolicy.isSafeName("foo.txt"))
        assertFalse(LogPolicy.isSafeName("..log"))
    }

    @Test fun buildsSafeFileNameAndTruncatesTail() {
        val name = LogPolicy.safeFileName("other", "a/b:c?d 1234567890", "20261230-161000")
        assertTrue(LogPolicy.isSafeName(name))
        assertTrue(name.startsWith("20261230-161000_other_"))
        val tail = LogPolicy.truncateTail("0123456789abcdef", 6)
        assertTrue(tail.endsWith("abcdef"))
        assertTrue(tail.contains("已省略"))
    }
}
