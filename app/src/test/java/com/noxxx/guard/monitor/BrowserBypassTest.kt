package com.noxxx.guard.monitor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserBypassTest {
    @Test fun dohPageIsRecognisedByTitleAndOptions() {
        assertTrue(BrowserBypass.isDohPage(listOf("DNS over HTTPS", "Default Protection", "Increased Protection", "Max Protection", "Off")))
    }

    @Test fun settingsListRowAloneIsNotThePage() {
        assertFalse(BrowserBypass.isDohPage(listOf("Privacy and security", "DNS over HTTPS", "Private browsing", "HTTPS-Only Mode")))
    }

    @Test fun otherPagesAreNotMatched() {
        assertFalse(BrowserBypass.isDohPage(listOf("Enhanced Tracking Protection", "Standard", "Strict", "Custom")))
        assertFalse(BrowserBypass.isDohPage(emptyList()))
    }
}
