package com.coursework.unifiedmail.data.files

import java.io.File

/**
 * Attachment file names come from untrusted sources — an incoming message's MIME headers (a
 * remote sender), or a sharing app's OpenableColumns.DISPLAY_NAME — and RFC 2047 decoding can
 * even smuggle path separators in. Used raw as a [File] child name, "../../x" or "/abs/path"
 * would write outside the intended directory (into this app's databases or shared_prefs, say).
 *
 * Reduces [name] to a single, safe path segment: only the part after the last `/` or `\`,
 * control characters and characters Android/FAT filesystems reject replaced with `_`, no
 * leading dots (so never `.` or `..`, nor a hidden file), and capped well below the 255-byte
 * filename limit with the extension kept. Falls back to [fallback] when nothing usable remains.
 */
internal fun safeFileName(name: String?, fallback: String = "attachment"): String {
    if (name == null) return fallback
    val lastSegment = name.substringAfterLast('/').substringAfterLast('\\')
    val cleaned = lastSegment
        .map { c -> if (c.isISOControl() || c in UNSAFE_CHARS) '_' else c }
        .joinToString("")
        .trim()
        .trimStart('.')
        .trim()
    if (cleaned.isEmpty()) return fallback
    return truncatePreservingExtension(cleaned)
}

/**
 * Defense in depth for [safeFileName]: resolves [fileName] inside [dir] and throws if the
 * canonical result would land anywhere other than directly inside [dir].
 */
internal fun childFileWithin(dir: File, fileName: String): File {
    val child = File(dir, fileName)
    val canonicalDir = dir.canonicalFile
    require(child.canonicalFile.parentFile == canonicalDir) { "Refusing to write outside ${dir.name}: $fileName" }
    return child
}

private const val MAX_FILE_NAME_BYTES = 200
private const val MAX_EXTENSION_CHARS = 16
private val UNSAFE_CHARS = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')

private fun truncatePreservingExtension(name: String): String {
    if (name.toByteArray(Charsets.UTF_8).size <= MAX_FILE_NAME_BYTES) return name
    val dot = name.lastIndexOf('.')
    val extension = if (dot > 0 && name.length - dot <= MAX_EXTENSION_CHARS) name.substring(dot) else ""
    val base = name.substring(0, name.length - extension.length)
    val budget = MAX_FILE_NAME_BYTES - extension.toByteArray(Charsets.UTF_8).size
    val sb = StringBuilder()
    var used = 0
    var i = 0
    while (i < base.length) {
        val cp = base.codePointAt(i)
        val chars = Character.charCount(cp)
        val bytes = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8).size
        if (used + bytes > budget) break
        sb.append(base, i, i + chars)
        used += bytes
        i += chars
    }
    return sb.toString() + extension
}
