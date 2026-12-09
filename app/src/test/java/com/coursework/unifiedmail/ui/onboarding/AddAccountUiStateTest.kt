package com.coursework.unifiedmail.ui.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AddAccountUiStateTest {

    private val complete = AddAccountUiState(
        displayName = "Work",
        emailAddress = "me@example.com",
        username = "me",
        password = "secret",
        imapHost = "imap.example.com",
        imapPort = "993",
        smtpHost = "smtp.example.com",
        smtpPort = "465",
    )

    @Test
    fun `canTestConnection is true once every field is filled in, before any test has run`() {
        assertTrue(complete.copy(connectionStatus = ConnectionCheckStatus.IDLE).canTestConnection)
    }

    @Test
    fun `canTestConnection is false while any required field is blank`() {
        assertFalse(complete.copy(displayName = "").canTestConnection)
        assertFalse(complete.copy(imapHost = "").canTestConnection)
        assertFalse(complete.copy(imapPort = "not a number").canTestConnection)
        assertFalse(complete.copy(smtpPort = "").canTestConnection)
    }

    @Test
    fun `canSave is false until the connection test has actually passed`() {
        assertFalse(complete.copy(connectionStatus = ConnectionCheckStatus.IDLE).canSave)
        assertFalse(complete.copy(connectionStatus = ConnectionCheckStatus.TESTING).canSave)
        assertFalse(complete.copy(connectionStatus = ConnectionCheckStatus.FAILED).canSave)
    }

    @Test
    fun `canSave is true only once fields are complete AND the test succeeded`() {
        assertTrue(complete.copy(connectionStatus = ConnectionCheckStatus.SUCCESS).canSave)
    }

    @Test
    fun `a SUCCESS status alone isn't enough if a required field is missing`() {
        // Guards against a bug class in the opposite direction: a stale SUCCESS surviving a field
        // being cleared out shouldn't let Save through with incomplete data either.
        assertFalse(complete.copy(password = "", connectionStatus = ConnectionCheckStatus.SUCCESS).canSave)
    }

    private fun typed(text: String, start: AddAccountUiState = AddAccountUiState()): AddAccountUiState =
        (1..text.length).fold(start) { state, n -> state.withEmailAddress(text.take(n)) }

    @Test
    fun `typing an address keystroke by keystroke ends on its full domain`() {
        val state = typed("me@example.com")
        assertEquals("me@example.com", state.username)
        assertEquals("imap.example.com", state.imapHost)
        assertEquals("smtp.example.com", state.smtpHost)
    }

    @Test
    fun `no guess while the domain is still incomplete`() {
        assertEquals("", typed("me@example.").imapHost)
        assertEquals("", typed("me@example.c").imapHost)
    }

    @Test
    fun `servers and username edited by hand are left alone`() {
        val edited = typed("me@example.com").copy(imapHost = "mail.example.com", username = "me")
        val after = edited.withEmailAddress("me@example.org")
        assertEquals("mail.example.com", after.imapHost)
        assertEquals("smtp.example.com", after.smtpHost)
        assertEquals("me", after.username)
    }

    @Test
    fun `backspacing past the domain takes the stale guess back`() {
        val state = typed("me@example.com").withEmailAddress("me@")
        assertEquals("", state.imapHost)
        assertEquals("", state.smtpHost)
    }

    @Test
    fun `changing a guessed field resets a passed connection test`() {
        val passed = typed("me@example.com").copy(connectionStatus = ConnectionCheckStatus.SUCCESS)
        assertEquals(ConnectionCheckStatus.IDLE, passed.withEmailAddress("me@example.org").connectionStatus)
    }
}
