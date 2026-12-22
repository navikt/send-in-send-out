package no.nav.emottak.ebms.plugin

import io.ktor.server.application.Application
import io.ktor.server.routing.routing
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import no.nav.emottak.ebms.route.fagmeldingRoutes
import no.nav.emottak.ebms.route.healthcheckRoutes
import no.nav.emottak.ebms.route.verifyMq
import no.nav.emottak.helsemelding.HelsemeldingClient
import no.nav.emottak.legemelding.LegeMeldingService
import no.nav.emottak.sykmelding.SyfoMeldingService
import no.nav.emottak.trekkopplysning.TrekkopplysningService
import no.nav.emottak.util.EventRegistrationService
import no.nav.emottak.utils.environment.isProdEnv

fun Application.configureRoutes(
    prometheusMeterRegistry: PrometheusMeterRegistry,
    eventRegistrationService: EventRegistrationService,
    trekkopplysningService: TrekkopplysningService,
    syfoMeldingService: SyfoMeldingService,
    legeMeldingService: LegeMeldingService,
    helsemeldingClient: HelsemeldingClient?
) {
    routing {
        if (!isProdEnv()) {
            verifyMq(trekkopplysningService, syfoMeldingService, legeMeldingService)
        }
        fagmeldingRoutes(prometheusMeterRegistry, eventRegistrationService, trekkopplysningService, syfoMeldingService, legeMeldingService, helsemeldingClient)
        healthcheckRoutes(prometheusMeterRegistry)
    }
}
