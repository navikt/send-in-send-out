package no.nav.emottak.ebms.utils

internal enum class SupportedAsyncServiceType(val service: String) {
    Trekkopplysning("Trekkopplysning"),
    Sykmelding("Sykmelding"),
    Legemelding("Legemelding"),
    DialogmoteInnkalling("DialogmoteInnkalling"),
    ForesporselFraSaksbehandler("ForesporselFraSaksbehandler"),
    HenvendelseFraLege("HenvendelseFraLege"),
    HenvendelseFraSaksbehandler("HenvendelseFraSaksbehandler"),
    Oppfolgingsplan("Oppfolgingsplan"),
    Unsupported("Unsupported");

    companion object {
        fun String.toSupportedAsyncService(): SupportedAsyncServiceType = try {
            SupportedAsyncServiceType.valueOf(this)
        } catch (e: IllegalArgumentException) {
            Unsupported
        }
        fun SupportedAsyncServiceType.isSupportedService(): Boolean = this != Unsupported
    }
}
