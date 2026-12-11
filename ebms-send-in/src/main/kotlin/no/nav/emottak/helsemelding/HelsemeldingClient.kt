package no.nav.emottak.helsemelding

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.auth.Auth
import io.ktor.client.plugins.auth.providers.BearerTokens
import io.ktor.client.plugins.auth.providers.bearer
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import no.nav.emottak.auth.requestAzureAccessToken
import no.nav.emottak.config.AppScope
import no.nav.emottak.config.AzureAuth
import no.nav.emottak.config.Url

class HelsemeldingClient(private val endpoint: Url, private val client: HttpClient) {
    suspend fun send(msgHeadXml: ByteArray) {
        val response = client.post(endpoint.value) {
            contentType(ContentType.Application.Xml)
            setBody(msgHeadXml)
        }
        check(response.status == HttpStatusCode.Accepted) {
            "Helsemelding did not accept the message: HTTP ${response.status.value}"
        }
    }
}

internal fun helsemeldingHttpClient(azureAuth: AzureAuth, scope: AppScope): HttpClient = HttpClient(CIO) {
    followRedirects = false
    install(HttpTimeout) { requestTimeoutMillis = 10_000 }
    install(Auth) {
        bearer {
            loadTokens { BearerTokens(requestAzureAccessToken(azureAuth, scope), "") }
            refreshTokens { BearerTokens(requestAzureAccessToken(azureAuth, scope), "") }
            sendWithoutRequest { true }
        }
    }
}
