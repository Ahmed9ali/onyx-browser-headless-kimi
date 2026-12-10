package com.onyx.browser.automation.email

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EmailExtractionTest {
    @Test fun `otp next to keyword`() {
        val r = OtpExtractor.extract("Welcome", "Your verification code is 483920. It expires in 10 minutes.")
        assertEquals("483920", (r as OtpResult.Found).code)
    }
    @Test fun `otp with spaces`() = assertEquals("123456", (OtpExtractor.extract("x", "Your code: 123 456") as OtpResult.Found).code)
    @Test fun `year is not an otp`() = assertTrue(OtpExtractor.extract("x", "Copyright 2025 Company") is OtpResult.None)
    @Test fun `two unrelated numbers are ambiguous`() = assertTrue(OtpExtractor.extract("x", "Order 123456 and ref 654321") is OtpResult.Ambiguous)
    @Test fun `phone number is ignored when a code is labelled`() =
        assertEquals("7391", (OtpExtractor.extract("x", "Call +1 800 555 0199 or enter code 7391") as OtpResult.Found).code)

    @Test fun `verification link preferred and unsubscribe dropped`() {
        val html = """<a href="https://x.test/unsubscribe?u=1">u</a><a href="https://app.test/verify?token=abc&amp;e=1">go</a>"""
        val links = VerificationLinkExtractor.extract("", html)
        assertEquals("https://app.test/verify?token=abc&e=1", links.first())
        assertTrue(links.none { it.contains("unsubscribe") })
    }

    @Test fun `allowlist accepts exact and sub domains only`() {
        val al = VerificationDomainAllowlist(listOf("example.com"))
        assertTrue(al.check("https://app.example.com/v") is VerificationDomainAllowlist.Decision.Allowed)
        assertTrue(al.check("https://example.com.evil.io/v") is VerificationDomainAllowlist.Decision.NeedsApproval)
        assertTrue(al.check("https://notexample.com/v") is VerificationDomainAllowlist.Decision.NeedsApproval)
        assertTrue(al.check("https://example.com@evil.io/v") is VerificationDomainAllowlist.Decision.NeedsApproval)
        assertTrue(al.check("javascript:alert(1)") is VerificationDomainAllowlist.Decision.NeedsApproval)
    }
    @Test fun `empty allowlist approves nothing`() =
        assertTrue(VerificationDomainAllowlist(emptyList()).check("https://example.com") is VerificationDomainAllowlist.Decision.NeedsApproval)

    @Test fun `inbox toString hides credentials`() {
        val s = TemporaryInbox("a@b.test", "id", "pw-secret", "tok-secret").toString()
        assertTrue(!s.contains("secret"))
    }
}
