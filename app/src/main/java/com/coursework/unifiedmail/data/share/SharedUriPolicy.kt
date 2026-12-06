package com.coursework.unifiedmail.data.share

/**
 * Decides whether a Uri handed to us in an ACTION_SEND/ACTION_SEND_MULTIPLE intent may be read
 * and attached. MainActivity is exported, so any app can send it an intent, and the Uri is then
 * opened with *this* app's permissions — not the sender's. Without a check, another app could
 * point EXTRA_STREAM at `file:///data/data/<us>/databases/...` or at one of our own
 * `content://<us>.fileprovider/...` Uris and have our private data attached to an outgoing
 * message (with the "To" field pre-filled via EXTRA_SHORTCUT_ID, one tap from being sent).
 *
 * Only `content://` Uris served by some *other* app's provider are accepted: that provider then
 * enforces its own permission check against the grant the sending app actually holds. Takes
 * plain strings rather than android.net.Uri so it stays testable as a JVM unit test.
 */
internal fun isAcceptableSharedUri(scheme: String?, authority: String?, ownPackageName: String): Boolean {
    if (!scheme.equals("content", ignoreCase = true)) return false
    val auth = authority?.lowercase()?.trim().orEmpty()
    if (auth.isEmpty()) return false
    // Authorities may carry userinfo/port ("user@host:port"); compare only the host-like part.
    val host = auth.substringAfterLast('@').substringBefore(':')
    val own = ownPackageName.lowercase()
    return host != own && !host.startsWith("$own.")
}
