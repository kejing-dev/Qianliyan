package io.embodit.jieyan.debug

import io.embodit.jieyan.domain.LicenseBackend
import io.embodit.jieyan.domain.LicenseError
import io.embodit.jieyan.domain.LicenseReply
import io.embodit.jieyan.domain.LicenseRules

/**
 * A stand-in for the license server, debug builds only (`license` s=on). It speaks no wire format: the
 * answer is read off the start of the code, after a pause long enough to see "验证中".
 *
 * `OK…` accepted, no end date · `OK<n>…` accepted for n days (`OK7-…`) · `USED…` taken · `OLD…` past its
 * date · `NET…` server unreachable · `ERR…` server error · anything else: unknown code.
 */
internal class ScriptedLicense(private val pauseMs: Long = 1_200L) : LicenseBackend {
    override fun activate(code: String, deviceId: String): LicenseReply {
        Thread.sleep(pauseMs)
        val c = code.uppercase()
        return when {
            c.startsWith("OK") -> {
                val days = c.drop(2).takeWhile { it.isDigit() }.toLongOrNull()
                LicenseReply.Granted(days?.let { System.currentTimeMillis() + it * LicenseRules.DAY_MS })
            }
            c.startsWith("USED") -> LicenseReply.Refused(LicenseError.USED)
            c.startsWith("OLD") -> LicenseReply.Refused(LicenseError.EXPIRED)
            c.startsWith("NET") -> LicenseReply.Unreachable
            c.startsWith("ERR") -> LicenseReply.Refused(LicenseError.SERVER, "code 500")
            else -> LicenseReply.Refused(LicenseError.INVALID)
        }
    }
}
