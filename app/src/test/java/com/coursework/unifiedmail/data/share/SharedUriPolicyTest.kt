package com.coursework.unifiedmail.data.share

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedUriPolicyTest {
    private val own = "com.coursework.unifiedmail"

    @Test fun `other apps' content uris are accepted`() {
        assertTrue(isAcceptableSharedUri("content", "com.android.providers.media.documents", own))
        assertTrue(isAcceptableSharedUri("content", "media", own))
        assertTrue(isAcceptableSharedUri("CONTENT", "com.google.android.apps.photos.contentprovider", own))
    }

    @Test fun `file uris are rejected`() {
        assertFalse(isAcceptableSharedUri("file", null, own))
        assertFalse(isAcceptableSharedUri("file", "", own))
    }

    @Test fun `other schemes and missing parts are rejected`() {
        assertFalse(isAcceptableSharedUri(null, "media", own))
        assertFalse(isAcceptableSharedUri("https", "example.com", own))
        assertFalse(isAcceptableSharedUri("content", null, own))
        assertFalse(isAcceptableSharedUri("content", "  ", own))
    }

    @Test fun `our own providers are rejected`() {
        assertFalse(isAcceptableSharedUri("content", "com.coursework.unifiedmail.fileprovider", own))
        assertFalse(isAcceptableSharedUri("content", "com.coursework.unifiedmail.androidx-startup", own))
        assertFalse(isAcceptableSharedUri("content", "COM.Coursework.UnifiedMail.FileProvider", own))
        assertFalse(isAcceptableSharedUri("content", "user@com.coursework.unifiedmail.fileprovider:1", own))
        assertFalse(isAcceptableSharedUri("content", own, own))
    }

    @Test fun `a lookalike package prefix is still someone else's`() {
        assertTrue(isAcceptableSharedUri("content", "com.coursework.unifiedmailx.provider", own))
    }
}
