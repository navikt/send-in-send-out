package no.nav.emottak.auth

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import no.nav.emottak.config.AppScope
import no.nav.emottak.config.AzureAuth
import no.nav.emottak.utils.serialization.LENIENT_JSON_PARSER
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI

@Serializable
private data class AzureTokenResponse(@SerialName("access_token") val accessToken: String)

internal suspend fun requestAzureAccessToken(azureAuth: AzureAuth, scope: AppScope): String =
    HttpClient(CIO) {
        followRedirects = false
        install(HttpTimeout) { requestTimeoutMillis = 10_000 }
        engine {
            if (azureAuth.azureHttpProxy.value.isNotBlank()) {
                val proxyUrl = URI.create(azureAuth.azureHttpProxy.value)
                proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(proxyUrl.host, proxyUrl.port))
            }
        }
    }.use { client ->
        val response = client.submitForm(
            url = azureAuth.azureTokenEndpoint.value,
            formParameters = parameters {
                append("client_id", azureAuth.azureAppClientId.value)
                append("client_secret", azureAuth.azureAppClientSecret.value)
                append("scope", scope.value)
                append("grant_type", azureAuth.azureGrantType.value)
            }
        )
        check(response.status == HttpStatusCode.OK) { "Entra ID token request failed with HTTP ${response.status.value}" }
        val accessToken = try {
            LENIENT_JSON_PARSER.decodeFromString<AzureTokenResponse>(response.bodyAsText()).accessToken
        } catch (_: SerializationException) {
            error("Entra ID returned an invalid token response")
        }
        check(accessToken.isNotBlank()) { "Entra ID returned an empty access token" }
        accessToken
    }
