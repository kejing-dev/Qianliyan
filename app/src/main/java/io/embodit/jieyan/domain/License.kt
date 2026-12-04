package io.embodit.jieyan.domain

/**
 * The activation gate of the headset app (design/license.md). Pure rules, no Android.
 *
 * A build without a license server has no gate ([LicenseStatus.OFF]) and behaves as before. With one,
 * the lobby shows the activation card until a code has been accepted; pairing is refused meanwhile.
 */
enum class LicenseStatus(val wire: String) {
    /** This build has no license server: nothing to activate. */
    OFF("off"),

    /** No accepted code on this headset yet. */
    NEEDED("needed"),

    /** A code is on its way to the license server. */
    CHECKING("checking"),

    /** Activated and within its term. */
    ACTIVE("active"),

    /** The accepted code has run out; a new one is needed. */
    EXPIRED("expired");

    /** The lobby shows the activation card instead of the pairing card. */
    val blocksPairing: Boolean
        get() = this == NEEDED || this == CHECKING || this == EXPIRED
}

/** Why the last try did not activate. The server's own wording, when it sends one, goes beside it. */
enum class LicenseError(val wire: String) {
    NONE("none"),

    /** Nothing was typed. */
    EMPTY("empty"),

    /** The server does not know the code. */
    INVALID("invalid"),

    /** The code is taken (another device, or no seats left). */
    USED("used"),

    /** The code itself is past its date. */
    EXPIRED("expired"),

    /** The server could not be reached. */
    NETWORK("network"),

    /** The server answered with something else. */
    SERVER("server"),
}

/** What this headset keeps once a code was accepted. [expiresAtMs] is null for a code without an end date. */
data class LicenseGrant(val code: String, val expiresAtMs: Long?, val activatedAtMs: Long)

/** The license server's answer to one code, already reduced to what the app acts on. */
sealed class LicenseReply {
    data class Granted(val expiresAtMs: Long?) : LicenseReply()

    data class Refused(val error: LicenseError, val message: String? = null) : LicenseReply()

    data object Unreachable : LicenseReply()
}

/** The one call the app makes. Blocking; called off the main thread. */
fun interface LicenseBackend {
    fun activate(code: String, deviceId: String): LicenseReply
}

object LicenseRules {
    const val DAY_MS = 24L * 60 * 60 * 1000

    /** The badge on the pairing card turns to a warning this many days before the end. */
    const val WARN_DAYS = 14

    /** Longest code the field takes (the format belongs to the server; this only stops a runaway paste). */
    const val MAX_CODE = 64

    /** What was typed, as it is sent: no blanks, no line ends, no invisible characters. */
    fun normalise(raw: String): String = raw.filter { !it.isWhitespace() && !it.isISOControl() }.take(MAX_CODE)

    /** Status at rest (no request under way). */
    fun status(required: Boolean, grant: LicenseGrant?, nowMs: Long): LicenseStatus =
        when {
            !required -> LicenseStatus.OFF
            grant == null -> LicenseStatus.NEEDED
            grant.expiresAtMs != null && nowMs >= grant.expiresAtMs -> LicenseStatus.EXPIRED
            else -> LicenseStatus.ACTIVE
        }

    /** Whole days left, rounded up; null without an end date. Never negative. */
    fun daysLeft(grant: LicenseGrant?, nowMs: Long): Int? {
        val end = grant?.expiresAtMs ?: return null
        val left = end - nowMs
        return if (left <= 0) 0 else ((left + DAY_MS - 1) / DAY_MS).toInt()
    }

    /** `ABCD…WXYZ` for logs and the dump: enough to tell two codes apart, not enough to reuse one. */
    fun mask(code: String): String = if (code.length <= 8) "…" + code.takeLast(2) else code.take(4) + "…" + code.takeLast(4)
}
