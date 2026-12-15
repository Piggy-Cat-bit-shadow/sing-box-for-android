package io.nekohasekai.sfa.utils

import io.nekohasekai.libbox.newHTTPClient
import io.nekohasekai.libbox.version
import io.nekohasekai.sfa.Application
import java.io.Closeable

class HTTPClient : Closeable {
    companion object {
        /** The User-Agent subscription body requests send on first import and every refresh. */
        const val SUBSCRIPTION_USER_AGENT = "sing-box/1.15.0"

        private val coreVersion by lazy { version() }

        val userAgent: String
            get() {
                var userAgent = "SFA (sing-box "
                userAgent += coreVersion
                userAgent += "; language "
                userAgent += AppLanguage.primaryLocaleTag(Application.application).replace("-", "_")
                userAgent += ")"
                return userAgent
            }
    }

    private val client = checkNotNull(newHTTPClient())

    init {
        client.modernTLS()
    }

    fun getString(url: String, userAgent: String = HTTPClient.userAgent): String = checkNotNull(client.newRequest()).use { request ->
        request.setUserAgent(userAgent)
        request.setURL(url)
        checkNotNull(request.execute()).use { it.getContent() }
    }

    override fun close() {
        client.use { it.goClose() }
    }
}
