package com.onyx.browser.web.bridge

/**
 * Bot-check frames (Cloudflare Turnstile, hCaptcha, reCAPTCHA, DataDome, PerimeterX, Kasada, GeeTest, Arkose) measure the
 * browser itself. Every injected script that patches a native (Notification, form submit, user scripts...) is a signal that
 * fails the check ("Verification failed"). Scripts registered for all frames are wrapped so they do nothing there.
 */
object ChallengeFrameGuard {
    private const val IS_CHALLENGE_FRAME =
        "/challenges\\.cloudflare\\.com|turnstile|recaptcha|hcaptcha|datadome|perimeterx|kasada|geetest|arkose|funcaptcha/i" +
            ".test((location.hostname||'')+' '+(location.href||''))"

    /** [script] wrapped so that it runs everywhere except inside a bot-check frame. */
    fun wrap(script: String): String = "if(!($IS_CHALLENGE_FRAME)){\n$script\n}"
}
