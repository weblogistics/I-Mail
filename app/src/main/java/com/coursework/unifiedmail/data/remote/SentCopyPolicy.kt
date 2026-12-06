package com.coursework.unifiedmail.data.remote

import com.coursework.unifiedmail.data.local.AccountEntity

/**
 * SMTP itself never files anything in a mailbox — a client that wants a copy of what it sent in
 * the Sent folder has to IMAP-APPEND one. A few big providers do it server-side instead for
 * anything submitted through their SMTP (Gmail; Microsoft's Outlook.com/Hotmail/Live/Office 365),
 * so appending there too would leave every sent message in Sent twice.
 */
fun providerSavesSentMailAutomatically(smtpHost: String): Boolean {
    val host = smtpHost.trim().lowercase().trimEnd('.')
    return AUTO_SAVING_SMTP_DOMAINS.any { domain -> host == domain || host.endsWith(".$domain") }
}

/** An explicit per-account choice wins; otherwise save a copy unless the provider already does. */
fun shouldSaveSentCopy(account: AccountEntity): Boolean =
    account.saveSentCopy ?: !providerSavesSentMailAutomatically(account.smtpHost)

private val AUTO_SAVING_SMTP_DOMAINS = listOf(
    "gmail.com",
    "googlemail.com",
    "office365.com",
    "outlook.com",
    "hotmail.com",
    "live.com",
)
