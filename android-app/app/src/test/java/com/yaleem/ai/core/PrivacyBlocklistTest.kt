package com.yaleem.ai.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyBlocklistTest {

    @Test
    fun `banking and wallet packages are blocked`() {
        assertTrue(PrivacyBlocklist.isBlockedPackage("com.chase.mobile"))
        assertTrue(PrivacyBlocklist.isBlockedPackage("com.binance.dev"))
        assertTrue(PrivacyBlocklist.isBlockedPackage("com.coinbase.android"))
        assertTrue(PrivacyBlocklist.isBlockedPackage("com.google.android.apps.walletnfcrel"))
        assertTrue(PrivacyBlocklist.isBlockedPackage("com.onepassword.android"))
    }

    @Test
    fun `messengers are not blocked`() {
        assertFalse(PrivacyBlocklist.isBlockedPackage("com.whatsapp"))
        assertFalse(PrivacyBlocklist.isBlockedPackage("org.telegram.messenger"))
        assertFalse(PrivacyBlocklist.isBlockedPackage("com.instagram.android"))
        assertFalse(PrivacyBlocklist.isBlockedPackage("com.google.android.gm"))
        assertFalse(PrivacyBlocklist.isBlockedPackage(""))
    }

    @Test
    fun `otp and card text is sensitive`() {
        assertTrue(PrivacyBlocklist.isSensitiveText("Your OTP is 482913"))
        assertTrue(PrivacyBlocklist.isSensitiveText("Card ending 4421 was charged"))
        assertTrue(PrivacyBlocklist.isSensitiveText("Your verification code: 9911"))
        assertTrue(PrivacyBlocklist.isSensitiveText("cvv 123"))
    }

    @Test
    fun `ordinary chat is not sensitive`() {
        assertFalse(PrivacyBlocklist.isSensitiveText("hey are we still on for dinner"))
        assertFalse(PrivacyBlocklist.isSensitiveText(""))
    }
}
