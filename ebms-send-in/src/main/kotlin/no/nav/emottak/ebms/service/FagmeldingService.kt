package no.nav.emottak.ebms.service

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import arrow.core.recover
import io.micrometer.core.instrument.MeterRegistry
import no.nav.emottak.ebms.utils.SupportedAsyncServiceType
import no.nav.emottak.ebms.utils.SupportedAsyncServiceType.Companion.toSupportedAsyncService
import no.nav.emottak.ebms.utils.SupportedSyncServiceType
import no.nav.emottak.ebms.utils.SupportedSyncServiceType.Companion.toSupportedService
import no.nav.emottak.ebms.utils.timed
import no.nav.emottak.fellesformat.asEIFellesFormat
import no.nav.emottak.fellesformat.asEIFellesFormatWithFrikort
import no.nav.emottak.fellesformat.asEIFellesFormat_Legemelding
import no.nav.emottak.fellesformat.asEIFellesFormat_LegemeldingWithoutPayload
import no.nav.emottak.fellesformat.asEIFellesFormat_Sykmelding
import no.nav.emottak.fellesformat.asEIFellesFormat_Trekkopplysning
import no.nav.emottak.frikort.egenandelMengdeForesporselXmlMarshaller
import no.nav.emottak.frikort.frikortsporringMengde
import no.nav.emottak.frikort.getMinimalContentXmlMarshaller
import no.nav.emottak.frikort.rest.postHarBorgerEgenandelfritak
import no.nav.emottak.frikort.rest.postHarBorgerFrikort
import no.nav.emottak.frikort.rest.toFrikortsporringRequest
import no.nav.emottak.frikort.rest.toMsgHead
import no.nav.emottak.helsemelding.HelsemeldingClient
import no.nav.emottak.legemelding.LegeMeldingService
import no.nav.emottak.sykmelding.SyfoMeldingService
import no.nav.emottak.trekkopplysning.TrekkopplysningService
import no.nav.emottak.utbetaling.UtbetalingClient
import no.nav.emottak.utbetaling.UtbetalingXmlMarshaller
import no.nav.emottak.util.EventRegistrationService
import no.nav.emottak.util.apprecMarshaller
import no.nav.emottak.util.createApprec
import no.nav.emottak.util.extractReferenceParameter
import no.nav.emottak.util.isRequestSoapFault
import no.nav.emottak.utils.common.model.SendInRequest
import no.nav.emottak.utils.common.model.SendInResponse
import no.nav.emottak.utils.common.parseOrGenerateUuid
import no.nav.emottak.utils.kafka.model.EventType
import org.apache.cxf.binding.soap.SoapFault
import org.slf4j.LoggerFactory
import javax.xml.ws.soap.SOAPFaultException
import kotlin.uuid.Uuid

internal class UnsupportedAsyncServiceException(message: String) : RuntimeException(message)

object FagmeldingService {
    private val log = LoggerFactory.getLogger("no.nav.emottak.ebms.service.FagmeldingService")

    suspend fun processRequestSynchronously(
        sendInRequest: SendInRequest,
        meterRegistry: MeterRegistry,
        eventRegistrationService: EventRegistrationService
    ): Either<Throwable, SendInResponse> = either {
        when (sendInRequest.addressing.service.toSupportedService()) {
            SupportedSyncServiceType.Inntektsforesporsel ->
                timed(meterRegistry, "Inntektsforesporsel") {
                    log.debug("Inntektsforesporsel is processed synchronously")
                    getInntektsforesporsel(sendInRequest, eventRegistrationService).also {
                        persistEventsAndMessageDetails(eventRegistrationService, sendInRequest, it)
                    }
                }

            SupportedSyncServiceType.HarBorgerEgenandelFritak -> {
                log.debug("HarBorgerEgenandelFritak is processed synchronously via REST")
                getHarBorgerEgenandelFritakREST(sendInRequest)
            }

            SupportedSyncServiceType.HarBorgerFrikort -> {
                log.debug("HarBorgerFrikort is processed synchronously via REST")
                getHarBorgerFrikortREST(sendInRequest)
            }

            SupportedSyncServiceType.HarBorgerFrikortMengde ->
                timed(meterRegistry, "frikortMengde-sporing") {
                    log.debug("HarBorgerFrikortMengde is processed synchronously")
                    getHarBorgerFrikortMengde(sendInRequest, eventRegistrationService).also {
                        persistEventsAndMessageDetails(eventRegistrationService, sendInRequest, it)
                    }
                }

            SupportedSyncServiceType.Unsupported ->
                raise(
                    NotImplementedError(
                        "Service: ${sendInRequest.addressing.service} is not implemented"
                    )
                )
        }
    }

    private fun persistEventsAndMessageDetails(eventRegistrationService: EventRegistrationService, sendInRequest: SendInRequest, sendInResponse: SendInResponse) {
        eventRegistrationService.registerEventMessageDetails(sendInResponse)
        eventRegistrationService.registerEvent(
            EventType.MESSAGE_RECEIVED_FROM_FAGSYSTEM,
            requestId = sendInResponse.requestId.parseOrGenerateUuid(),
            messageId = "",
            conversationId = sendInResponse.conversationId
        )
    }

    suspend fun processRequestAsynchronously(
        sendInRequest: SendInRequest,
        meterRegistry: MeterRegistry,
        eventRegistrationService: EventRegistrationService,
        trekkopplysningService: TrekkopplysningService,
        syfoMeldingService: SyfoMeldingService,
        legeMeldingService: LegeMeldingService,
        helsemeldingClient: HelsemeldingClient?
    ): Either<Throwable, Unit> = either {
        when (sendInRequest.addressing.service.toSupportedAsyncService()) {
            SupportedAsyncServiceType.Trekkopplysning ->
                timed(meterRegistry, "Trekkopplysning") {
                    log.info("Trekkopplysning is processed asynchronously")
                    sendTrekkopplysning(sendInRequest, trekkopplysningService)
                    eventRegistrationService.registerMessageSentToFagsystem(sendInRequest, trekkopplysningService.queue)
                }
            SupportedAsyncServiceType.Sykmelding ->
                timed(meterRegistry, "Sykmelding") {
                    log.info("Sykmelding is processed asynchronously")
                    sendSykmelding(sendInRequest, syfoMeldingService, eventRegistrationService)
                    eventRegistrationService.registerMessageSentToFagsystem(sendInRequest, syfoMeldingService.queue)
                }
            SupportedAsyncServiceType.Legemelding ->
                timed(meterRegistry, "Legemelding") {
                    log.info("Legemelding is processed asynchronously")
                    sendLegemelding(sendInRequest, legeMeldingService, eventRegistrationService)
                    eventRegistrationService.registerMessageSentToFagsystem(sendInRequest, legeMeldingService.queue)
                }
            SupportedAsyncServiceType.DialogmoteInnkalling,
            SupportedAsyncServiceType.ForesporselFraSaksbehandler,
            SupportedAsyncServiceType.HenvendelseFraLege,
            SupportedAsyncServiceType.HenvendelseFraSaksbehandler,
            SupportedAsyncServiceType.Oppfolgingsplan -> {
                val client = helsemeldingClient ?: raise(
                    UnsupportedAsyncServiceException("Helsemelding forwarding is not configured")
                )
                timed(meterRegistry, sendInRequest.addressing.service) {
                    Either.catch { client.send(sendInRequest.payload) }.bind()
                    eventRegistrationService.registerMessageSentToFagsystem(sendInRequest, "helsemelding-inbound-message-service")
                }
            }
            SupportedAsyncServiceType.Unsupported ->
                raise(
                    UnsupportedAsyncServiceException(
                        "Service: ${sendInRequest.addressing.service} is not implemented"
                    )
                )
        }
        // Logging av eventer som krever respons ligger i Receiveren som mottar respons/fellesformat fra fagsystem
    }

    private fun Raise<Throwable>.getHarBorgerFrikortMengde(
        sendInRequest: SendInRequest,
        eventRegistrationService: EventRegistrationService
    ): SendInResponse = Either.catch {
        with(sendInRequest.asEIFellesFormat()) {
            eventRegistrationService.registerReferenceParameter(
                sendInRequest,
                this.extractReferenceParameter(),
                this.msgHead?.msgInfo?.msgId ?: "Unknown"
            )
            frikortsporringMengde(this).also {
                eventRegistrationService.registerEvent(
                    EventType.MESSAGE_SENT_TO_FAGSYSTEM,
                    requestId = sendInRequest.requestId.parseOrGenerateUuid(),
                    messageId = sendInRequest.messageId,
                    conversationId = sendInRequest.conversationId
                )
            }
        }.let { response ->
            SendInResponse(
                messageId = Uuid.random().toString(),
                refToMessageId = sendInRequest.messageId,
                conversationId = sendInRequest.conversationId,
                cpaId = sendInRequest.cpaId,
                addressing = sendInRequest.addressing.replyTo(
                    response.eiFellesformat.mottakenhetBlokk.ebService,
                    response.eiFellesformat.mottakenhetBlokk.ebAction
                ),
                payload = egenandelMengdeForesporselXmlMarshaller.marshalToByteArray(
                    response.eiFellesformat.msgHead
                ).also {
                    if (log.isDebugEnabled) {
                        log.debug("HarBorgerFrikortMengde response payload: ${String(it, Charsets.UTF_8)}")
                    }
                },
                requestId = Uuid.random().toString()
            )
        }
    }.recover {
        when (it) {
            is SoapFault, is SOAPFaultException -> {
                if (!it.isRequestSoapFault()) { // TODO finne ut om HarBorgerFrikortMengde bruker denne distinksjonen
                    raise(it)
                }
                Either.catch {
                    log.warn("HarBorgerFrikortMengde request failed, sending negative apprec", it)
                    SendInResponse(
                        messageId = Uuid.random().toString(),
                        refToMessageId = sendInRequest.messageId,
                        conversationId = sendInRequest.conversationId,
                        cpaId = sendInRequest.cpaId,
                        addressing = sendInRequest.addressing.replyTo(
                            sendInRequest.addressing.service,
                            "Avvisning"
                        ),
                        payload = apprecMarshaller.marshalToByteArray(
                            createApprec(sendInRequest.asEIFellesFormatWithFrikort().msgHead, it)
                        ).also {
                            if (log.isDebugEnabled) {
                                log.debug("HarBorgerFrikortMengde response payload: ${String(it, Charsets.UTF_8)}")
                            }
                        },
                        requestId = Uuid.random().toString()
                    )
                }.bind()
            }
            else -> raise(it)
        }
    }.bind()

    private suspend fun Raise<Throwable>.getHarBorgerFrikortREST(
        sendInRequest: SendInRequest
    ): SendInResponse = Either.catch {
        with(sendInRequest.asEIFellesFormatWithFrikort()) {
            log.info("Refparam: ${this.extractReferenceParameter()}")
            postHarBorgerFrikort(this.toFrikortsporringRequest())
        }
    }.bind().let { response ->
        val xmlMarshaller = response.eiFellesformat.msgHead.getMinimalContentXmlMarshaller()
        SendInResponse(
            messageId = Uuid.random().toString(),
            refToMessageId = sendInRequest.messageId,
            conversationId = sendInRequest.conversationId,
            cpaId = sendInRequest.cpaId,
            addressing = sendInRequest.addressing.replyTo(
                response.eiFellesformat.mottakenhetBlokk.ebService!!.value,
                response.eiFellesformat.mottakenhetBlokk.ebAction!!
            ),
            payload = xmlMarshaller.marshalToByteArray(
                response.eiFellesformat.msgHead.toMsgHead()
            ),
            requestId = Uuid.random().toString()
        )
    }

    private suspend fun Raise<Throwable>.getHarBorgerEgenandelFritakREST(
        sendInRequest: SendInRequest
    ): SendInResponse = Either.catch {
        with(sendInRequest.asEIFellesFormatWithFrikort()) {
            log.info("Refparam: ${this.extractReferenceParameter()}")
            postHarBorgerEgenandelfritak(this.toFrikortsporringRequest())
        }
    }.bind().let { response ->
        val xmlMarshaller = response.eiFellesformat.msgHead.getMinimalContentXmlMarshaller()
        SendInResponse(
            messageId = Uuid.random().toString(),
            refToMessageId = sendInRequest.messageId,
            conversationId = sendInRequest.conversationId,
            cpaId = sendInRequest.cpaId,
            addressing = sendInRequest.addressing.replyTo(
                response.eiFellesformat.mottakenhetBlokk.ebService!!.value,
                response.eiFellesformat.mottakenhetBlokk.ebAction!!
            ),
            payload = xmlMarshaller.marshalToByteArray(
                response.eiFellesformat.msgHead.toMsgHead()
            ),
            requestId = Uuid.random().toString()
        )
    }

    private fun Raise<Throwable>.getInntektsforesporsel(
        sendInRequest: SendInRequest,
        eventRegistrationService: EventRegistrationService
    ): SendInResponse = Either.catch {
        UtbetalingClient.behandleInntektsforesporsel(
            sendInRequest.payload
        ).also {
            eventRegistrationService.registerEvent(
                EventType.MESSAGE_SENT_TO_FAGSYSTEM,
                requestId = sendInRequest.requestId.parseOrGenerateUuid(),
                messageId = sendInRequest.messageId,
                conversationId = sendInRequest.conversationId
            )
        }
    }.bind().let { msgHeadResponse ->
        SendInResponse(
            messageId = Uuid.random().toString(),
            refToMessageId = sendInRequest.messageId,
            conversationId = sendInRequest.conversationId,
            cpaId = sendInRequest.cpaId,
            addressing = sendInRequest.addressing.replyTo(
                sendInRequest.addressing.service,
                msgHeadResponse.msgInfo.type.v
            ),
            payload = UtbetalingXmlMarshaller.marshalToByteArray(msgHeadResponse),
            requestId = Uuid.random().toString()
        )
    }

    private fun Raise<Throwable>.sendTrekkopplysning(
        sendInRequest: SendInRequest,
        trekkopplysningService: TrekkopplysningService
    ) = Either.catch {
        trekkopplysningService.trekkopplysning(
            fellesformat = sendInRequest.asEIFellesFormat_Trekkopplysning(),
            payload = sendInRequest.payload
        )
    }.bind()

    private fun Raise<Throwable>.sendSykmelding(
        sendInRequest: SendInRequest,
        syfoMeldingService: SyfoMeldingService,
        eventRegistrationService: EventRegistrationService
    ) = Either.catch {
        val fellesformat = sendInRequest.asEIFellesFormat_Sykmelding()
        Either.catch {
            eventRegistrationService.registerReferenceParameter(
                sendInRequest,
                fellesformat.extractReferenceParameter(),
                fellesformat.msgHead?.msgInfo?.msgId ?: "Unknown"
            )
        }.onLeft {
            log.warn("Failed to extract or register reference parameter for Sykmelding; continuing message processing", it)
        }
        syfoMeldingService.sykmelding(
            fellesformat = fellesformat,
            payload = sendInRequest.payload
        )
    }.bind()

    private fun Raise<Throwable>.sendLegemelding(
        sendInRequest: SendInRequest,
        legeMeldingService: LegeMeldingService,
        eventRegistrationService: EventRegistrationService
    ) = Either.catch {
        Either.catch {
            val fullFellesformat = sendInRequest.asEIFellesFormat_Legemelding()
            eventRegistrationService.registerReferenceParameter(
                sendInRequest,
                fullFellesformat.extractReferenceParameter(),
                fullFellesformat.msgHead?.msgInfo?.msgId ?: "Unknown"
            )
        }.onLeft {
            log.warn("Failed to extract or register reference parameter for Legemelding; continuing message processing", it)
        }
        legeMeldingService.legemelding(
            fellesformat = sendInRequest.asEIFellesFormat_LegemeldingWithoutPayload(),
            payload = sendInRequest.payload
        )
    }.bind()
}
