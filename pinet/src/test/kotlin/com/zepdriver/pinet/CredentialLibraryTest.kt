package com.zepdriver.pinet

import com.zepdriver.pinet.data.Credential
import com.zepdriver.pinet.data.CredentialLibrary
import org.junit.Assert.assertEquals
import org.junit.Test

class CredentialLibraryTest {
    private fun cred(id: String, builtIn: Boolean, enabled: Boolean) =
        Credential(id, "u-$id", "p-$id", null, builtIn, enabled)

    @Test fun userCredentialsComeBeforeBuiltIns() {
        val user = listOf(cred("u1", builtIn = false, enabled = true), cred("u2", builtIn = false, enabled = true))
        val builtIn = listOf(cred("b1", builtIn = true, enabled = true))
        assertEquals(listOf("u1", "u2", "b1"), CredentialLibrary.toTry(user, builtIn).map { it.id })
    }

    @Test fun disabledEntriesAreSkipped() {
        val user = listOf(cred("u1", builtIn = false, enabled = false))
        val builtIn = listOf(
            cred("b1", builtIn = true, enabled = true),
            cred("b2", builtIn = true, enabled = false),
        )
        assertEquals(listOf("b1"), CredentialLibrary.toTry(user, builtIn).map { it.id })
    }

    @Test fun nothingEnabledMeansNothingToTry() {
        val user = listOf(cred("u1", builtIn = false, enabled = false))
        assertEquals(emptyList<Credential>(), CredentialLibrary.toTry(user, emptyList()))
    }
}
