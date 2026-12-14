package com.coursework.unifiedmail.data.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Date
import java.util.UUID
import javax.activation.DataHandler
import javax.inject.Inject
import javax.mail.Message
import javax.mail.Part
import javax.mail.Session
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeMultipart
import javax.mail.util.ByteArrayDataSource

data class OutgoingAttachment(
    val fileName: String,
    val mimeType: String?,
    val bytes: ByteArray,
)

data class OutgoingMessage(
    val fromAddress: String,
    val fromPersonal: String?,
    val to: List<String>,
    val cc: List<String> = emptyList(),
    val bcc: List<String> = emptyList(),
    val subject: String,
    val body: String,
    // The rich-text HTML sibling of `body` — when present, sent as multipart/alternative with
    // `body` as the required plain-text fallback part. Null sends plain-text-only.
    val bodyHtml: String? = null,
    val inReplyTo: String? = null,
    val references: String? = null,
    val attachments: List<OutgoingAttachment> = emptyList(),
)

/**
 * Behind an interface so MailRepository can be unit-tested against a fake instead of real SMTP.
 * [send] returns the exact RFC 822 bytes that went out (Message-ID, Date and Bcc included), so a
 * copy can be filed in the Sent folder that is the same message the recipients got.
 */
interface SmtpSender {
    suspend fun send(config: SmtpConfig, message: OutgoingMessage): Result<ByteArray>
}

class SmtpSenderImpl @Inject constructor() : SmtpSender {

    override suspend fun send(config: SmtpConfig, message: OutgoingMessage): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            val session = Session.getInstance(MailSessionFactory.smtpProperties(config.security))
            val mimeMessage = MimeMessage(session).apply {
                setFrom(InternetAddress(message.fromAddress, message.fromPersonal))
                message.to.forEach { addRecipient(Message.RecipientType.TO, InternetAddress(it)) }
                message.cc.forEach { addRecipient(Message.RecipientType.CC, InternetAddress(it)) }
                message.bcc.forEach { addRecipient(Message.RecipientType.BCC, InternetAddress(it)) }
                subject = message.subject
                if (message.attachments.isEmpty()) {
                    val textPart = buildTextPart(message.body, message.bodyHtml)
                    setContent(textPart.content, textPart.contentType)
                } else {
                    val mixed = MimeMultipart("mixed")
                    mixed.addBodyPart(buildTextPart(message.body, message.bodyHtml))
                    for (attachment in message.attachments) {
                        mixed.addBodyPart(
                            MimeBodyPart().apply {
                                dataHandler = DataHandler(
                                    ByteArrayDataSource(attachment.bytes, attachment.mimeType ?: "application/octet-stream"),
                                )
                                fileName = attachment.fileName
                                disposition = Part.ATTACHMENT
                            },
                        )
                    }
                    setContent(mixed)
                }
                sentDate = Date()
                message.inReplyTo?.let { setHeader("In-Reply-To", it) }
                message.references?.let { setHeader("References", it) }
            }

            val transport = session.getTransport(MailSessionFactory.smtpProtocol(config.security))
            transport.connect(config.host, config.port, config.username, config.password)
            try {
                transport.sendMessage(mimeMessage, mimeMessage.allRecipients)
            } finally {
                transport.close()
            }
            // sendMessage has already run saveChanges (Message-ID, MIME headers), so this is
            // byte-for-byte what was sent. Unlike the SMTP transfer, this keeps the Bcc header —
            // the sender's own Sent copy should still show who was Bcc'd, as every client does.
            ByteArrayOutputStream().also { mimeMessage.writeTo(it) }.toByteArray()
        }
    }

    /** multipart/alternative(plain, html) when [html] is present, otherwise a plain text/plain part — the required plain-text fallback either way. Internal (not private) so SmtpSenderImplTest can verify the MIME structure directly, without needing a live SMTP server. */
    internal fun buildTextPart(body: String, html: String?): MimeBodyPart = MimeBodyPart().apply {
        if (html != null) {
            val alternative = MimeMultipart("alternative")
            alternative.addBodyPart(MimeBodyPart().apply { setText(body, "UTF-8") })
            alternative.addBodyPart(buildHtmlPart(html))
            setContent(alternative)
        } else {
            setText(body, "UTF-8")
        }
    }

    /**
     * Pictures in a forwarded email are held as `data:` URIs (see ImapClientImpl.parseBody), which
     * Outlook and Gmail refuse to display. They're sent the way every mail client understands
     * instead: as multipart/related parts the HTML refers to by Content-ID.
     */
    private fun buildHtmlPart(html: String): MimeBodyPart {
        val images = LinkedHashMap<String, MimeBodyPart>()
        val linkedHtml = DATA_IMAGE.replace(html) { match ->
            val (mimeType, base64) = match.destructured
            val image = images[match.value] ?: runCatching {
                val extension = if (mimeType == "image/jpeg") "jpg" else mimeType.substringAfter('/').substringBefore('+')
                MimeBodyPart().apply {
                    dataHandler = DataHandler(ByteArrayDataSource(Base64.getDecoder().decode(base64), mimeType))
                    contentID = "<${UUID.randomUUID()}@i-mail>"
                    fileName = "image${images.size + 1}.$extension"
                    disposition = Part.INLINE
                }
            }.getOrNull()?.also { images[match.value] = it }
            if (image == null) match.value else "cid:" + image.contentID.trim('<', '>')
        }
        val htmlPart = MimeBodyPart().apply { setContent(linkedHtml, "text/html; charset=UTF-8") }
        if (images.isEmpty()) return htmlPart
        val related = MimeMultipart("related")
        related.addBodyPart(htmlPart)
        images.values.forEach(related::addBodyPart)
        return MimeBodyPart().apply { setContent(related) }
    }

    private companion object {
        // Only where it's an attribute or CSS url() value, not if the text happens to mention one.
        val DATA_IMAGE = Regex("(?<=[\"'(=])data:(image/[A-Za-z0-9.+-]+);base64,([A-Za-z0-9+/=]+)")
    }
}
