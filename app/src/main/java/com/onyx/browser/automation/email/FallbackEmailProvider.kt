package com.onyx.browser.automation.email

/** Tries each service in turn when creating the inbox, then stays with the one that made it. */
class FallbackEmailProvider(
    private val providers: List<TemporaryEmailProvider> = listOf(MailTmProvider(), GuerrillaMailProvider()),
) : TemporaryEmailProvider {
    private var chosen = providers.first()

    override val displayName: String get() = chosen.displayName
    override val attributionUrl: String get() = chosen.attributionUrl

    override suspend fun createInbox(): TemporaryInbox {
        val problems = ArrayList<String>()
        for (provider in providers) {
            try {
                return provider.createInbox().also { chosen = provider }
            } catch (e: EmailProviderException) {
                problems.add("${provider.displayName}: ${e.message}")
            }
        }
        throw EmailProviderException(EmailErrorKind.UNAVAILABLE, problems.joinToString(" | "))
    }

    override suspend fun listMessages(inbox: TemporaryInbox) = chosen.listMessages(inbox)
    override suspend fun readMessage(inbox: TemporaryInbox, id: String) = chosen.readMessage(inbox, id)
    override suspend fun deleteInbox(inbox: TemporaryInbox) = chosen.deleteInbox(inbox)
}
