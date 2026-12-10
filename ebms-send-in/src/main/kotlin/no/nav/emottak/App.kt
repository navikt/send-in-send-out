package no.nav.emottak

import arrow.continuations.SuspendApp
import arrow.continuations.ktor.server
import arrow.core.raise.result
import arrow.fx.coroutines.ResourceScope
import arrow.fx.coroutines.resourceScope
import io.ktor.server.application.Application
import io.ktor.server.netty.Netty
import io.ktor.utils.io.CancellationException
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import no.nav.emottak.config.Configurator.config
import no.nav.emottak.ebms.kafka.EbmsOutPayloadProducer
import no.nav.emottak.ebms.kafka.launchEbmsInPayloadReceiver
import no.nav.emottak.ebms.kafka.launchEbmsOutFellesformatReceiver
import no.nav.emottak.ebms.plugin.configureAuthentication
import no.nav.emottak.ebms.plugin.configureContentNegotiation
import no.nav.emottak.ebms.plugin.configureMetrics
import no.nav.emottak.ebms.plugin.configureRoutes
import no.nav.emottak.helsemelding.HelsemeldingClient
import no.nav.emottak.helsemelding.helsemeldingHttpClient
import no.nav.emottak.legemelding.LegeMeldingService
import no.nav.emottak.sykmelding.SyfoMeldingService
import no.nav.emottak.trekkopplysning.TrekkopplysningService
import no.nav.emottak.util.EventRegistrationService
import no.nav.emottak.util.EventRegistrationServiceImpl
import no.nav.emottak.utils.coroutines.coroutineScope
import no.nav.emottak.utils.environment.getEnvVar
import no.nav.emottak.utils.kafka.client.EventPublisherClient
import no.nav.emottak.utils.kafka.service.EventLoggingService
import org.slf4j.LoggerFactory

// De fleste env-variablene hentes fra nais-yaml i dette prosjektet, så key i koden skal stemme med key i nais-yaml.
// For de følgende feature-flaggene hentes variabelverdien fra ekstern nais-config, med følgende keys.
// (Se https://console.nav.cloud.nais.io/team/team-emottak/dev-fss/config/ebms-send-in)
const val USE_ASYNC_IN_KEY = "USE_ASYNC_IN"
const val USE_ASYNC_OUT_KEY = "USE_ASYNC_OUT"
const val USE_DOMBUILDER_TREKKOPPLYSNING_KEY = "USE_DOMBUILDER"

internal val log = LoggerFactory.getLogger("no.nav.emottak.App")

fun main() = SuspendApp {
    result {
        resourceScope {
            setupServer()
            awaitCancellation()
        }
    }.onFailure { error ->
        if (error !is CancellationException) {
            log.error("Shutdown ebms-send-in due to: ${error.stackTraceToString()}")
        }
    }
}

suspend fun ResourceScope.setupServer() {
    val serverConfig = config().server

    val prometheusMeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)

    val kafkaPublisherClient = EventPublisherClient(config().kafka)
    val eventLoggingService = EventLoggingService(config().eventLogging, kafkaPublisherClient)

    val eventRegistrationScope = coroutineScope(Dispatchers.IO)

    val eventRegistrationService = EventRegistrationServiceImpl(eventLoggingService, eventRegistrationScope)

    val trekkOpplysningMq = config().trekkOpplysningMq
    val trekkopplysningService = TrekkopplysningService(
        trekkOpplysningMq,
        getEnvVar(USE_DOMBUILDER_TREKKOPPLYSNING_KEY, "false").fixEnvStringFromConfig().toBoolean().also {
            log.info("Set up Trekkopplysning to use DOM builder to generate XML: $it")
        },
        meterRegistry = prometheusMeterRegistry
    )
    log.info("Set up Trekkopplysning to use MQ config: $trekkOpplysningMq")
    val syfoMq = config().syfoMq
    val syfoMeldingService = SyfoMeldingService(syfoMq, meterRegistry = prometheusMeterRegistry)
    log.info("Set up Sykemeldinger to use MQ config: $syfoMq")
    val paleMq = config().paleMq
    val legeMeldingService = LegeMeldingService(paleMq, meterRegistry = prometheusMeterRegistry)
    log.info("Set up Legemeldinger to use MQ config: $paleMq")

    val helsemeldingConfig = config().helsemelding
    val helsemeldingClient = if (helsemeldingConfig.endpoint.value.isNotBlank()) {
        val httpClient = install(
            acquire = { helsemeldingHttpClient(config().azureAuth, helsemeldingConfig.scope) },
            release = { client, _ -> client.close() }
        )
        HelsemeldingClient(helsemeldingConfig.endpoint, httpClient)
    } else {
        null
    }

    val outPayloadProducer = EbmsOutPayloadProducer(
        config().ebmsOutPayloadProducer.topic,
        config().kafka
    )

    if (getEnvVar(USE_ASYNC_IN_KEY, "false").fixEnvStringFromConfig().toBoolean()) {
        log.info("Set up to read asynchronous inbound messages from EbmsInPayload topic")
        eventRegistrationScope.launchEbmsInPayloadReceiver(config(), eventRegistrationService, prometheusMeterRegistry, trekkopplysningService, syfoMeldingService, legeMeldingService, helsemeldingClient)
    } else {
        log.warn("Asynchronous inbound messages turned OFF, will only receive synchronous calls")
    }
    if (getEnvVar(USE_ASYNC_OUT_KEY, "false").fixEnvStringFromConfig().toBoolean()) {
        log.info("Set up to read asynchronous responses/outbound messages from Fellesformat topic")
        eventRegistrationScope.launchEbmsOutFellesformatReceiver(config(), eventRegistrationService, outPayloadProducer)
    } else {
        log.warn("Asynchronous outbound messages turned OFF, will not process responses/outbound messages")
    }

    server(
        Netty,
        port = serverConfig.port.value,
        preWait = serverConfig.preWait,
        module = { ebmsSendInModule(prometheusMeterRegistry, eventRegistrationService, trekkopplysningService, syfoMeldingService, legeMeldingService, helsemeldingClient) }
    )
}

internal fun Application.ebmsSendInModule(
    prometheusMeterRegistry: PrometheusMeterRegistry,
    eventRegistrationService: EventRegistrationService,
    trekkopplysningService: TrekkopplysningService,
    syfoMeldingService: SyfoMeldingService,
    legeMeldingService: LegeMeldingService,
    helsemeldingClient: HelsemeldingClient?
) {
    configureMetrics(prometheusMeterRegistry)
    configureContentNegotiation()
    configureAuthentication()
    configureRoutes(prometheusMeterRegistry, eventRegistrationService, trekkopplysningService, syfoMeldingService, legeMeldingService, helsemeldingClient)
}

// Boolske verdier i ekstern NAIS config må/bør være tekst-strenger, ellers kan de ikke redigeres
// De kommer da inn til applikasjonen med anførselstegnene i tekstverdien, som må fjernes for å kunne tolkes riktig.
internal fun String.fixEnvStringFromConfig() = removeSurrounding("\"")
