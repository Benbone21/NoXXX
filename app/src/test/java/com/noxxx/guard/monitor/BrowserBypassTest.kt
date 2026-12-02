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

class SemanticUrlTest {
    @Test fun addressIsTakenFromTheStartOfTheBar() {
        org.junit.Assert.assertEquals("fr.scribd.com", BrowserRegistry.urlFromSemanticText("fr.scribd.com"))
        org.junit.Assert.assertEquals("example.com", BrowserRegistry.urlFromSemanticText(" example.com. Secure connection"))
        org.junit.Assert.assertNull(BrowserRegistry.urlFromSemanticText("   "))
    }
}

class DohRowTest {
    @Test fun dohRowIsFoundInAnyLanguage() {
        listOf("DNS over HTTPS", "DNS via HTTPS", "DNS über HTTPS", "DNS sobre HTTPS").forEach {
            org.junit.Assert.assertTrue(it, BrowserBypass.isDohRow(it))
        }
    }

    @Test fun otherRowsAreLeftAlone() {
        org.junit.Assert.assertFalse(BrowserBypass.isDohRow("HTTPS-Only Mode"))
        org.junit.Assert.assertFalse(BrowserBypass.isDohRow("Private DNS"))
    }
}
