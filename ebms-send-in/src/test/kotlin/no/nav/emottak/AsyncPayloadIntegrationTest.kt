package no.nav.emottak

import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import no.nav.emottak.config.AppScope
import no.nav.emottak.config.AzureApplicationSecret
import no.nav.emottak.config.AzureHttpProxy
import no.nav.emottak.config.AzureTokenEndpoint
import no.nav.emottak.config.Configurator.config
import no.nav.emottak.config.Url
import no.nav.emottak.helsemelding.HelsemeldingClient
import no.nav.emottak.helsemelding.helsemeldingHttpClient
import no.nav.emottak.legemelding.LegeMeldingService
import no.nav.emottak.util.EventRegistrationService
import no.nav.emottak.utils.kafka.model.EventType
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AsyncPayloadIntegrationTest : PayloadIntegrationTestFelles() {

    @Test
    fun `Helsemelding services forward the original MsgHead XML and register success only on acceptance`() {
        val services = listOf(
            "DialogmoteInnkalling",
            "ForesporselFraSaksbehandler",
            "HenvendelseFraLege",
            "HenvendelseFraSaksbehandler",
            "Oppfolgingsplan"
        )
        val xml = """<?xml version="1.0" encoding="UTF-8"?><MsgHead xmlns="http://www.kith.no/xmlstds/msghead/2006-05-24"><Document>Forespørsel</Document></MsgHead>"""
        val payload = xml.toByteArray()
        val eventService = mockk<EventRegistrationService>(relaxed = true)
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"access_token":"test-access-token","expires_in":3600}"""))
            repeat(services.size) { server.enqueue(MockResponse().setResponseCode(202)) }
            server.enqueue(MockResponse().setResponseCode(503).setBody("private downstream response"))

            val scope = AppScope("api://dev-gcp.helsemelding.inbound-message-service/.default")
            val azure = config().azureAuth.copy(
                azureTokenEndpoint = AzureTokenEndpoint(server.url("/token").toString()),
                azureAppClientSecret = AzureApplicationSecret("test+secret"),
                azureHttpProxy = AzureHttpProxy("")
            )
            helsemeldingHttpClient(azure, scope).use { downstreamClient ->
                ebmsSendInTestApp(
                    eventRegistrationService = eventService,
                    helsemeldingClient = HelsemeldingClient(Url(server.url("/api/v1/messages").toString()), downstreamClient)
                ) {
                    val httpClient = createClient { install(ContentNegotiation) { json() } }
                    (services + "Oppfolgingsplan").forEachIndexed { index, service ->
                        val request = mockSendInRequest(service, "Registrering", payload)
                        val response = httpClient.post("/fagmelding/asynkron") {
                            header("Authorization", "Bearer ${getToken().serialize()}")
                            setBody(request)
                            contentType(ContentType.Application.Json)
                        }
                        if (index < services.size) {
                            assertEquals(HttpStatusCode.Accepted, response.status, service)
                            verify(exactly = 1) {
                                eventService.registerMessageSentToFagsystem(
                                    match { it.requestId == request.requestId },
                                    "helsemelding-inbound-message-service"
                                )
                            }
                        } else {
                            assertEquals(HttpStatusCode.InternalServerError, response.status)
                            assertEquals("Helsemelding did not accept the message: HTTP 503", response.bodyAsText())
                            verify(exactly = 1) { eventService.registerErrorOnHandoverToFagsystem(any(), any()) }
                            verify(exactly = services.size) { eventService.registerMessageSentToFagsystem(any(), any()) }
                        }
                    }
                }
            }

            assertEquals(services.size + 2, server.requestCount)
            val tokenRequest = server.takeRequest()
            assertEquals("/token", tokenRequest.path)
            val tokenForm = tokenRequest.body.readUtf8()
            assertTrue(tokenForm.contains("scope=api%3A%2F%2Fdev-gcp.helsemelding.inbound-message-service%2F.default"))
            assertTrue(tokenForm.contains("client_secret=test%2Bsecret"))
            repeat(services.size + 1) {
                val request = server.takeRequest()
                assertEquals("POST", request.method)
                assertEquals("/api/v1/messages", request.path)
                assertEquals("application/xml", request.getHeader("Content-Type"))
                assertEquals("Bearer test-access-token", request.getHeader("Authorization"))
                assertArrayEquals(payload, request.body.readByteArray())
            }
        }
    }

    @Test
    fun `Test Legemelding async forwarding succeeds and registers MESSAGE_SENT_TO_FAGSYSTEM`() {
        val legeMeldingService: LegeMeldingService = mockk()
        every { legeMeldingService.queue } returns "PALE_QUEUE"
        every { legeMeldingService.legemelding(any(), any()) } returns Unit
        val mockEventService: EventRegistrationService = mockk(relaxed = true)

        return ebmsSendInTestApp(
            eventRegistrationService = mockEventService,
            legeMeldingService = legeMeldingService
        ) {
            val capturedConversationId = setupEventMockingService(mockEventService)
            val httpClient = createClient {
                install(ContentNegotiation) { json() }
            }
            val sendInRequest = mockSendInRequest("Legemelding", "Legemelding", "<dummy/>".toByteArray())
            val httpResponse = httpClient.post("/fagmelding/asynkron") {
                header("Authorization", "Bearer ${getToken().serialize()}")
                setBody(sendInRequest)
                contentType(ContentType.Application.Json)
            }

            assertEquals(HttpStatusCode.Accepted, httpResponse.status)
            verify(exactly = 1) { legeMeldingService.legemelding(any(), any()) }
            verify(exactly = 1) {
                mockEventService.registerEvent(
                    EventType.MESSAGE_SENT_TO_FAGSYSTEM,
                    any(),
                    any(),
                    any(),
                    any()
                )
            }
            verify(exactly = 0) {
                mockEventService.registerEvent(
                    EventType.ERROR_WHILE_SENDING_MESSAGE_TO_FAGSYSTEM,
                    any(),
                    any(),
                    any(),
                    any()
                )
            }
            assertEquals(sendInRequest.conversationId, capturedConversationId.captured)
        }
    }

    @Test
    fun `Test Legemelding async forwarding failure registers ERROR_WHILE_SENDING_MESSAGE_TO_FAGSYSTEM`() {
        val legeMeldingService: LegeMeldingService = mockk()
        every { legeMeldingService.legemelding(any(), any()) } throws RuntimeException("MQ unavailable")
        val mockEventService: EventRegistrationService = mockk(relaxed = true)

        return ebmsSendInTestApp(
            eventRegistrationService = mockEventService,
            legeMeldingService = legeMeldingService
        ) {
            setupEventMockingService(mockEventService)
            val httpClient = createClient {
                install(ContentNegotiation) { json() }
            }
            val sendInRequest = mockSendInRequest("Legemelding", "Legemelding", "<dummy/>".toByteArray())
            val httpResponse = httpClient.post("/fagmelding/asynkron") {
                header("Authorization", "Bearer ${getToken().serialize()}")
                setBody(sendInRequest)
                contentType(ContentType.Application.Json)
            }

            assertEquals(HttpStatusCode.InternalServerError, httpResponse.status)
            assert(httpResponse.bodyAsText().contains("MQ unavailable"))
            verify(exactly = 1) {
                mockEventService.registerEvent(
                    EventType.ERROR_WHILE_SENDING_MESSAGE_TO_FAGSYSTEM,
                    any(),
                    any(),
                    any(),
                    any()
                )
            }
            verify(exactly = 0) {
                mockEventService.registerEvent(
                    EventType.MESSAGE_SENT_TO_FAGSYSTEM,
                    any(),
                    any(),
                    any(),
                    any()
                )
            }
        }
    }

    @Test
    fun `Test unsupported service on async route registers ERROR_WHILE_SENDING_MESSAGE_TO_FAGSYSTEM`() {
        val mockEventService: EventRegistrationService = mockk(relaxed = true)

        return ebmsSendInTestApp(eventRegistrationService = mockEventService) {
            setupEventMockingService(mockEventService)
            val httpClient = createClient {
                install(ContentNegotiation) { json() }
            }
            val sendInRequest = mockSendInRequest("HarBorgerFrikort", "HarBorgerFrikort", "<dummy/>".toByteArray())
            val httpResponse = httpClient.post("/fagmelding/asynkron") {
                header("Authorization", "Bearer ${getToken().serialize()}")
                setBody(sendInRequest)
                contentType(ContentType.Application.Json)
            }

            assertEquals(HttpStatusCode.BadRequest, httpResponse.status)
            assert(httpResponse.bodyAsText().contains("is not implemented"))
            verify(exactly = 1) {
                mockEventService.registerEvent(
                    EventType.ERROR_WHILE_SENDING_MESSAGE_TO_FAGSYSTEM,
                    any(),
                    any(),
                    any(),
                    any()
                )
            }
            verify(exactly = 0) {
                mockEventService.registerEvent(
                    EventType.MESSAGE_SENT_TO_FAGSYSTEM,
                    any(),
                    any(),
                    any(),
                    any()
                )
            }
        }
    }

    @Test
    fun `Test async route responds with BadRequest on malformed request body`() = ebmsSendInTestApp {
        val httpClient = createClient {
            install(ContentNegotiation) { json() }
        }
        val httpResponse = httpClient.post("/fagmelding/asynkron") {
            header("Authorization", "Bearer ${getToken().serialize()}")
            setBody("""{"invalid":"body"}""")
            contentType(ContentType.Application.Json)
        }

        assertEquals(HttpStatusCode.BadRequest, httpResponse.status)
    }
}
