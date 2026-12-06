package com.coursework.unifiedmail.data.remote

import com.coursework.unifiedmail.data.local.AccountEntity
import com.coursework.unifiedmail.data.local.MailSecurity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SentCopyPolicyTest {

    private fun account(smtpHost: String, saveSentCopy: Boolean? = null) = AccountEntity(
        id = "a", displayName = "A", emailAddress = "a@example.com", username = "a",
        imapHost = "imap.example.com", imapPort = 993, imapSecurity = MailSecurity.SSL_TLS,
        smtpHost = smtpHost, smtpPort = 587, smtpSecurity = MailSecurity.STARTTLS,
        saveSentCopy = saveSentCopy, createdAtEpochMillis = 0L,
    )

    @Test fun `known auto-filing providers are recognized`() {
        assertTrue(providerSavesSentMailAutomatically("smtp.gmail.com"))
        assertTrue(providerSavesSentMailAutomatically("SMTP.Office365.com"))
        assertTrue(providerSavesSentMailAutomatically("smtp-mail.outlook.com"))
        assertTrue(providerSavesSentMailAutomatically("smtp.gmail.com."))
    }

    @Test fun `other hosts and lookalikes are not`() {
        assertFalse(providerSavesSentMailAutomatically("mail.example.com"))
        assertFalse(providerSavesSentMailAutomatically("smtp.fastmail.com"))
        assertFalse(providerSavesSentMailAutomatically("gmail.com.evil.example"))
        assertFalse(providerSavesSentMailAutomatically("notgmail.com"))
    }

    @Test fun `automatic default follows the provider`() {
        assertTrue(shouldSaveSentCopy(account("mail.example.com")))
        assertFalse(shouldSaveSentCopy(account("smtp.gmail.com")))
    }

    @Test fun `explicit choice overrides the provider`() {
        assertFalse(shouldSaveSentCopy(account("mail.example.com", saveSentCopy = false)))
        assertTrue(shouldSaveSentCopy(account("smtp.gmail.com", saveSentCopy = true)))
    }
}
