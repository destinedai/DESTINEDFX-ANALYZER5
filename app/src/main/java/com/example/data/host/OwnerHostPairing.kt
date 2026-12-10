package com.example.data.host

import android.util.Base64
import com.example.data.trade.MT5RemoteBridgeClient
import java.math.BigInteger
import java.net.URLDecoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import org.json.JSONObject

private const val P256_ORDER_HEX = "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551"
private val HEX32 = Regex("^[0-9a-f]{32}$")

internal fun b64uDecode(text: String): ByteArray =
    Base64.decode(text, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

internal fun b64uEncode(bytes: ByteArray): String =
    Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/** Returns the parsed key only if the SPKI is an EC key on NIST P-256. */
internal fun parseP256PublicKey(spki: ByteArray): ECPublicKey? = runCatching {
    val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki)) as ECPublicKey
    key.takeIf { it.params.order == BigInteger(P256_ORDER_HEX, 16) && it.params.curve.field.fieldSize == 256 }
}.getOrNull()

/** Trust anchor delivered out of band by the owner (text or QR). Contains no secret. */
class PairingPayload private constructor(
    val origin: String,
    val hostId: String,
    val storageId: String,
    val publicKeySpki: ByteArray,
) {
    val fingerprintHex: String get() = sha256Hex(publicKeySpki)

    sealed class ParseResult {
        data class Ok(val payload: PairingPayload) : ParseResult()
        data class Invalid(val code: String, val message: String) : ParseResult()
    }

    companion object {
        fun parse(text: String): ParseResult {
            fun bad(code: String, msg: String) = ParseResult.Invalid(code, msg)
            val raw = text.trim()
            if (!raw.startsWith("destinedfx://pair?")) return bad("PAIRING_LINK_INVALID", "This is not a DestinedFX host pairing link.")
            val params = HashMap<String, String>()
            for (part in raw.substringAfter('?').split('&')) {
                val k = part.substringBefore('=', ""); val v = part.substringAfter('=', "")
                if (k.isEmpty() || params.put(k, runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault("\u0000")) != null)
                    return bad("PAIRING_LINK_INVALID", "The pairing link is malformed or has repeated fields.")
            }
            if (params["v"] != "1") return bad("PAIRING_VERSION_UNSUPPORTED", "Update the app or the host: unsupported pairing version.")
            val origin = MT5RemoteBridgeClient.validServiceOrigin(params["url"].orEmpty())
            if (origin == null || !origin.startsWith("https://"))
                return bad("PAIRING_URL_NOT_HTTPS", "The host address must be a plain https:// address (no path, login or query).")
            val host = params["host"].orEmpty(); val storage = params["storage"].orEmpty()
            if (!HEX32.matches(host) || !HEX32.matches(storage)) return bad("PAIRING_IDS_INVALID", "The host or storage identity in the link is malformed.")
            val spki = runCatching { b64uDecode(params["key"].orEmpty()) }.getOrNull()
            if (spki == null || parseP256PublicKey(spki) == null) return bad("PAIRING_KEY_INVALID", "The host public key is missing or is not an ECDSA P-256 key.")
            return ParseResult.Ok(PairingPayload(origin, host, storage, spki))
        }
    }
}

/** What the phone has pinned for one owner host. Persisted only in Keystore-backed encrypted storage. */
data class PairingRecord(
    val origin: String,
    val hostId: String,
    val storageId: String,
    val publicKeySpkiB64u: String,
    val pairedAtMs: Long,
) {
    val fingerprintHex: String get() = sha256Hex(b64uDecode(publicKeySpkiB64u))
    fun toJson(): String = JSONObject().put("v", 1).put("origin", origin).put("host_id", hostId)
        .put("storage_id", storageId).put("key", publicKeySpkiB64u).put("paired_at", pairedAtMs).toString()

    companion object {
        fun fromJson(text: String?): PairingRecord? = runCatching {
            val o = JSONObject(text ?: return null)
            if (o.optInt("v") != 1) return null
            PairingRecord(o.getString("origin"), o.getString("host_id"), o.getString("storage_id"),
                o.getString("key"), o.getLong("paired_at"))
                .takeIf { HEX32.matches(it.hostId) && HEX32.matches(it.storageId) && parseP256PublicKey(b64uDecode(it.publicKeySpkiB64u)) != null }
        }.getOrNull()
    }
}

sealed class AttestationResult {
    data class Verified(val hostId: String, val storageId: String, val fingerprintHex: String, val issuedAtSec: Long) : AttestationResult()
    data class Rejected(val code: String) : AttestationResult()
}

/** Kotlin mirror of bridge/host_identity.verify_statement, plus binding to the pinned host and storage ids. */
object HostAttestationVerifier {
    const val STATEMENT_VERSION = "destinedfx-host-attestation-v1"
    private const val MAX_VALID_FOR_SECONDS = 120L
    private const val CLOCK_SKEW_SECONDS = 30L

    fun verify(pinned: PairingRecord, challenge: String, responseJson: String, nowSec: Long): AttestationResult {
        val rejected = { code: String -> AttestationResult.Rejected(code) }
        val response = runCatching { JSONObject(responseJson) }.getOrNull() ?: return rejected("RESPONSE_MALFORMED")
        val statementBytes = runCatching { b64uDecode(response.getString("statement_b64u")) }.getOrNull() ?: return rejected("RESPONSE_MALFORMED")
        val signature = runCatching { b64uDecode(response.getString("signature_b64u")) }.getOrNull() ?: return rejected("RESPONSE_MALFORMED")
        val key = parseP256PublicKey(b64uDecode(pinned.publicKeySpkiB64u)) ?: return rejected("PINNED_KEY_INVALID")
        val signatureOk = runCatching {
            Signature.getInstance("SHA256withECDSA").run { initVerify(key); update(statementBytes); verify(signature) }
        }.getOrDefault(false)
        if (!signatureOk) return rejected("SIGNATURE_INVALID")          // new/unknown key or tampering
        val s = runCatching { JSONObject(String(statementBytes, Charsets.UTF_8)) }.getOrNull() ?: return rejected("STATEMENT_MALFORMED")
        if (s.optString("version") != STATEMENT_VERSION || s.optString("host_profile") != "PERSISTENT") return rejected("STATEMENT_INVALID")
        if (s.optString("challenge") != challenge) return rejected("CHALLENGE_MISMATCH")   // replay of an old response
        if (s.optString("key_fingerprint") != pinned.fingerprintHex) return rejected("KEY_FINGERPRINT_MISMATCH")
        if (s.optString("host_id") != pinned.hostId) return rejected("HOST_IDENTITY_CHANGED")
        if (s.optString("storage_id") != pinned.storageId) return rejected("STORAGE_IDENTITY_CHANGED")
        val validFor = s.optLong("valid_for_seconds", 0L)
        val issued = s.optLong("issued_at", 0L)
        if (validFor !in 1..MAX_VALID_FOR_SECONDS || issued - nowSec > CLOCK_SKEW_SECONDS || nowSec - issued > validFor) return rejected("STATEMENT_STALE")
        return AttestationResult.Verified(pinned.hostId, pinned.storageId, pinned.fingerprintHex, issued)
    }
}
