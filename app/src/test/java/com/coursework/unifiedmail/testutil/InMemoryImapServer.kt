package com.coursework.unifiedmail.testutil

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.Collections
import kotlin.concurrent.thread

/**
 * Just enough of an IMAP server, on localhost, to run the real ImapClientImpl (and JavaMail)
 * against — for behavior a fake ImapClient can't vouch for, like which messages an EXPUNGE
 * actually removes. Implements only the commands and search keys that client sends, and answers
 * BAD to anything else so a gap shows up as a failure rather than a wrong result.
 */
class InMemoryImapServer(private val uidPlus: Boolean = true) : Closeable {
    class Mail(val uid: Long, val messageId: String?, val flags: MutableSet<String>, val parts: List<MailPart> = emptyList())

    /** One part of a multipart/mixed message — an HTML body if [fileName] is null, otherwise a file. */
    class MailPart(val mimeType: String, val bytes: ByteArray, val fileName: String? = null, val contentId: String? = null) {
        val encoded: String = Base64.getMimeEncoder().encodeToString(bytes)

        val structure: String get() {
            val (type, subtype) = mimeType.split("/")
            val params = if (fileName == null) "(\"CHARSET\" \"utf-8\")" else "(\"NAME\" \"$fileName\")"
            val lines = if (type == "text") " 1" else ""
            val disposition = if (fileName == null) "NIL" else "(\"ATTACHMENT\" (\"FILENAME\" \"$fileName\"))"
            return "(\"$type\" \"$subtype\" $params ${contentId?.let { "\"$it\"" } ?: "NIL"} NIL \"BASE64\" ${encoded.length}$lines NIL $disposition NIL)"
        }
    }

    class Mailbox {
        val mails = mutableListOf<Mail>()
        var uidNext = 1L
    }

    val mailboxes = LinkedHashMap<String, Mailbox>()
    val commands: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Answer NO to COPY, to simulate a full or read-only Trash. */
    @Volatile var rejectCopy = false

    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = socket.localPort

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { client.use { serve(it) } } }
            }
        }
    }

    fun add(mailbox: String, messageId: String?, vararg flags: String): Long = synchronized(this) {
        val box = mailboxes.getOrPut(mailbox) { Mailbox() }
        box.uidNext++.also { box.mails += Mail(it, messageId, flags.toMutableSet()) }
    }

    fun addMultipart(mailbox: String, vararg parts: MailPart): Long = synchronized(this) {
        val box = mailboxes.getOrPut(mailbox) { Mailbox() }
        box.uidNext++.also { box.mails += Mail(it, "<m$it@x>", mutableSetOf(), parts.toList()) }
    }

    fun createMailbox(name: String) = synchronized(this) { mailboxes.getOrPut(name) { Mailbox() } }

    fun ids(mailbox: String): List<String?> = synchronized(this) { mailboxes.getValue(mailbox).mails.map { it.messageId } }

    fun flags(mailbox: String, messageId: String): Set<String> =
        synchronized(this) { mailboxes.getValue(mailbox).mails.first { it.messageId == messageId }.flags.toSet() }

    override fun close() = socket.close()

    private fun serve(client: Socket) {
        val input = BufferedInputStream(client.getInputStream())
        val out = client.getOutputStream()
        // A session's view: what its sequence numbers refer to, fixed until it's told otherwise.
        var view = mutableListOf<Mail>()
        var box: Mailbox? = null
        var readOnly = false

        out.line("* OK ready")
        while (true) {
            val line = input.readLine() ?: return
            commands += line
            val tag = line.substringBefore(' ')
            val rest = line.substringAfter(' ')
            val byUid = rest.startsWith("UID ", ignoreCase = true)
            val command = if (byUid) rest.substring(4) else rest
            val verb = command.substringBefore(' ').uppercase()
            val args = command.substringAfter(' ', "")

            fun select(set: String): List<Pair<Int, Mail>> = view.mapIndexed { i, mail -> i + 1 to mail }.filter { (seq, mail) ->
                val max = if (byUid) view.maxOfOrNull { it.uid } ?: 0L else view.size.toLong()
                val n = if (byUid) mail.uid else seq.toLong()
                set.split(",").any { part ->
                    val ends = part.split(":").map { if (it == "*") max else it.toLong() }
                    n in minOf(ends.first(), ends.last())..maxOf(ends.first(), ends.last())
                }
            }

            fun expunge(matching: (Mail) -> Boolean) {
                for (i in view.indices.reversed()) {
                    val mail = view[i]
                    if ("\\Deleted" in mail.flags && matching(mail)) {
                        box!!.mails.remove(mail)
                        view.removeAt(i)
                        out.line("* ${i + 1} EXPUNGE")
                    }
                }
            }

            synchronized(this) {
                when (verb) {
                    "CAPABILITY" -> out.line("* CAPABILITY IMAP4rev1" + if (uidPlus) " UIDPLUS" else "")
                    "LOGIN", "NOOP" -> Unit
                    "LOGOUT" -> {
                        out.line("* BYE")
                        out.line("$tag OK done")
                        return
                    }
                    "LIST" -> {
                        val pattern = args.substringAfter(' ').trim('"')
                        mailboxes.keys.filter { pattern == "*" || pattern == "%" || pattern == it }.forEach { out.line("* LIST () \"/\" \"$it\"") }
                    }
                    "SELECT", "EXAMINE" -> {
                        val found = mailboxes[args.trim('"')]
                        if (found == null) {
                            out.line("$tag NO no such mailbox")
                            return@synchronized
                        }
                        box = found
                        readOnly = verb == "EXAMINE"
                        view = found.mails.toMutableList()
                        out.line("* FLAGS (\\Seen \\Deleted \\Flagged \\Answered)")
                        out.line("* ${view.size} EXISTS")
                        out.line("* 0 RECENT")
                        out.line("* OK [UIDVALIDITY 1] ok")
                        out.line("* OK [UIDNEXT ${found.uidNext}] ok")
                        out.line("* OK [PERMANENTFLAGS (\\Seen \\Deleted \\Flagged \\Answered)] ok")
                        out.line("$tag OK [${if (verb == "SELECT") "READ-WRITE" else "READ-ONLY"}] done")
                        return@synchronized
                    }
                    "CLOSE" -> {
                        // Expunges silently unless opened with EXAMINE, per the RFC — so a client
                        // that closes this way by mistake loses mail here just as it would for real.
                        if (!readOnly) box?.mails?.removeAll { "\\Deleted" in it.flags }
                        box = null
                    }
                    "UNSELECT" -> box = null
                    "SEARCH" -> {
                        // A leading set ("1:5 UNDELETED" or "UNDELETED 1:5") limits it to those messages.
                        val set = args.split(" ").firstOrNull { it.matches(Regex("[\\d:,*]+")) } ?: "1:*"
                        val matches = select(set).filter { (_, mail) -> matchesSearch(args, mail) }
                        out.line("* SEARCH" + matches.joinToString("") { (seq, mail) -> " " + if (byUid) mail.uid else seq })
                    }
                    "STORE" -> {
                        val (set, op, flagList) = args.split(" ", limit = 3)
                        val flags = flagList.trim('(', ')').split(" ")
                        for ((seq, mail) in select(set)) {
                            if (op.startsWith("+")) mail.flags += flags else mail.flags -= flags.toSet()
                            out.line("* $seq FETCH (FLAGS (${mail.flags.joinToString(" ")}))")
                        }
                    }
                    "COPY" -> {
                        val target = mailboxes[args.substringAfter(' ').trim('"')]
                        if (rejectCopy || target == null) {
                            out.line("$tag NO copy refused")
                            return@synchronized
                        }
                        // Flags travel with the copy, \Deleted included — as real servers do.
                        for ((_, mail) in select(args.substringBefore(' '))) target.mails += Mail(target.uidNext++, mail.messageId, mail.flags.toMutableSet(), mail.parts)
                    }
                    "EXPUNGE" -> {
                        val named = if (byUid) select(args).map { it.second } else null
                        expunge { named == null || it in named }
                    }
                    "FETCH" -> for ((seq, mail) in select(args.substringBefore(' '))) out.fetch(seq, mail, args.substringAfter(' '))
                    else -> {
                        out.line("$tag BAD unsupported: $line")
                        return@synchronized
                    }
                }
                out.line("$tag OK done")
            }
        }
    }

    private fun matchesSearch(args: String, mail: Mail): Boolean {
        val header = Regex("HEADER Message-ID (\"[^\"]*\"|\\S+)", RegexOption.IGNORE_CASE).find(args)
        val words = args.replace(header?.value.orEmpty(), "").split(" ").filter { it.isNotBlank() }
        val wantedId = header?.groupValues?.get(1)?.trim('"')
        val wordsMatch = words.all { word ->
            when {
                word == "DELETED" -> "\\Deleted" in mail.flags
                word == "UNDELETED" -> "\\Deleted" !in mail.flags
                word == "ALL" || word.first().isDigit() -> true
                else -> error("unsupported search: $args")
            }
        }
        return wordsMatch && (wantedId == null || mail.messageId?.contains(wantedId) == true)
    }

    private fun OutputStream.fetch(seq: Int, mail: Mail, items: String) {
        val header = (mail.messageId?.let { "Message-ID: $it\r\n" } ?: "") + "Subject: Hi\r\n\r\n"
        val parts = mutableListOf("UID ${mail.uid}")
        if ("FLAGS" in items) parts += "FLAGS (${mail.flags.joinToString(" ")})"
        if ("INTERNALDATE" in items) parts += "INTERNALDATE \"01-Dec-2026 10:00:00 +0000\""
        if ("RFC822.SIZE" in items) parts += "RFC822.SIZE 100"
        if ("ENVELOPE" in items) {
            val who = "((\"S\" NIL \"s\" \"example.com\"))"
            val id = mail.messageId?.let { "\"$it\"" } ?: "NIL"
            parts += "ENVELOPE (\"Tue, 01 Dec 2026 10:00:00 +0000\" \"Hi\" $who $who $who NIL NIL NIL NIL $id)"
        }
        if ("BODYSTRUCTURE" in items && mail.parts.isNotEmpty()) {
            parts += "BODYSTRUCTURE (${mail.parts.joinToString("") { it.structure }} \"MIXED\" (\"BOUNDARY\" \"b\") NIL NIL)"
        } else if ("BODYSTRUCTURE" in items) parts += "BODYSTRUCTURE (\"TEXT\" \"PLAIN\" (\"CHARSET\" \"utf-8\") NIL NIL \"7BIT\" 5 1 NIL NIL NIL)"
        Regex("BODY(?:\\.PEEK)?\\[([^]]*)](?:<(\\d+)\\.(\\d+)>)?").find(items)?.let { match ->
            val section = match.groupValues[1]
            val offset = match.groupValues[2]
            val content = if (section.startsWith("HEADER")) header else {
                (section.toIntOrNull()?.let { mail.parts.getOrNull(it - 1) }?.encoded ?: "hello")
                    .drop(offset.toIntOrNull() ?: 0)
                    .take(match.groupValues[3].toIntOrNull() ?: Int.MAX_VALUE)
            }
            parts += "BODY[$section]${if (offset.isEmpty()) "" else "<$offset>"} {${content.length}}\r\n$content"
        }
        line("* $seq FETCH (${parts.joinToString(" ")})")
    }

    private fun OutputStream.line(text: String) {
        write("$text\r\n".toByteArray())
        flush()
    }

    private fun BufferedInputStream.readLine(): String? {
        val text = StringBuilder()
        while (true) {
            val c = read()
            if (c < 0) return null
            if (c == '\n'.code) return text.toString().trimEnd('\r')
            text.append(c.toChar())
        }
    }
}
