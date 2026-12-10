package app.kiro.protocol

/**
 * The outcome of the setup screen's "Test connection" (0.10). The words come from the app; this only says what was found.
 *
 * The check is three steps, each one only if the one before worked: (1) `GET api/auth/providers` without any login: is a Hermes
 * dashboard with the gateway web app listening there at all, and does it take a password? (2) the login itself, (3) the one-time
 * ticket for the WebSocket: the door the whole app talks through. Nothing is created or changed on the server except the sign-in
 * session of the test, which is ended again.
 */
sealed interface ServerCheck {
    /** Reached, is Hermes, the login was accepted and the WebSocket door opens. */
    data object Ok : ServerCheck

    /** Reached and is Hermes with password sign-in; no login was given to try. */
    data object FoundNoLogin : ServerCheck

    /** Nothing answered (or the request was refused before it left the phone). [vpnRequired]: Tailscale has to be switched on. */
    data class Unreachable(val text: UiText, val vpnRequired: Boolean = false, val cleartextRefused: Boolean = false) : ServerCheck

    /** Something answered, but it is not a Hermes server (another service, a proxy error page, a wrong port). */
    data object NotHermes : ServerCheck

    /** A Hermes dashboard answered, but without the gateway web app: Hermes is too old (or the web app listener is not enabled). */
    data object TooOld : ServerCheck

    /** Hermes, but it offers no sign-in with a password (the app needs one). */
    data object NoPasswordLogin : ServerCheck

    /** Hermes refused the login ([text]: wrong username or password, or too many attempts). */
    data class BadLogin(val text: UiText) : ServerCheck

    /** Any other failure on the way, with a short typed reason. */
    data class Failed(val text: UiText) : ServerCheck
}
