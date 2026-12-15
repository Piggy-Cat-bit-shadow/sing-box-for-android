package io.nekohasekai.sfa.utils

import io.nekohasekai.libbox.Libbox
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.ktx.unwrap
import java.io.Closeable

class HTTPClient : Closeable {
    companion object {
        /** The User-Agent subscription body requests send on first import and every refresh. */
        const val SUBSCRIPTION_USER_AGENT = "sing-box/1.15.0"

        private val coreVersion by lazy { Libbox.version() }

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

    private val client = Libbox.newHTTPClient()

    init {
        client.modernTLS()
    }

    fun getString(url: String, userAgent: String = HTTPClient.userAgent): String {
        val request = client.newRequest()
        request.setUserAgent(userAgent)
        request.setURL(url)
        val response = request.execute()
        return response.content.unwrap
    }

    override fun close() {
        client.close()
    }
}
