package com.example.data.host

import com.example.data.trade.MT5RemoteBridgeClient
import com.example.security.SecretsManager
import java.io.IOException
import javax.net.ssl.SSLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** Keystore-backed persistence boundary (implemented by SecretsManager's EncryptedSharedPreferences). */
interface OwnerHostPairingStore {
    fun load(): String?
    fun save(json: String): Boolean
    fun clear(): Boolean
}

class SecretsOwnerHostPairingStore(private val secrets: SecretsManager) : OwnerHostPairingStore {
    override fun load(): String? = secrets.getOwnerHostPairingJson()
    override fun save(json: String): Boolean = secrets.saveOwnerHostPairingJson(json)
    override fun clear(): Boolean = secrets.clearOwnerHostPairing()
}

sealed class OwnerHostStatus(val verifiedPersistent: Boolean, val title: String, val action: String) {
    object NotPaired : OwnerHostStatus(false, "No owner host paired", "Scan or paste the pairing link shown by enrol_host.py on your host.")
    data class Verified(val record: PairingRecord) : OwnerHostStatus(true, "Verified owner host · PERSISTENT",
        "Host and storage identity match the pairing made on this phone.")
    data class Expired(val record: PairingRecord) : OwnerHostStatus(false, "Pairing expired",
        "Pairings expire after ${OwnerHostPairingManager.PAIRING_MAX_AGE_DAYS} days. Forget the host and pair again with a fresh link from the owner.")
    data class IdentityChanged(val code: String) : OwnerHostStatus(false, "HOST IDENTITY CHANGED — not trusted",
        "The host answered with a different key or storage identity ($code). If you replaced the host or its disk, forget this pairing and pair again using a new link you obtain from the owner. Otherwise treat the address as compromised.")
    data class Unreachable(val detail: String) : OwnerHostStatus(false, "Host unreachable", detail)
    data class NotPersistent(val detail: String) : OwnerHostStatus(false, "Host is not a verified PERSISTENT host", detail)
    data class Failed(val code: String, val detail: String) : OwnerHostStatus(false, "Verification failed ($code)", detail)
}

/** Process-wide trust shared by every manager over the same secure store. */
class OwnerHostTrustState {
    internal var generation = 0L
    internal var verifiedPin: String? = null
    internal var verifiedAtMs = 0L
}

/** Pairs with, re-verifies and forgets one owner-operated Bridge host. HTTPS is verified by the platform trust store only. */
class OwnerHostPairingManager(
    private val store: OwnerHostPairingStore,
    client: OkHttpClient,
    private val originSink: (String) -> Boolean = { true },
    private val accessHeaders: (String) -> Map<String, String> = { emptyMap() },
    private val trust: OwnerHostTrustState = OwnerHostTrustState(),
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    // A redirect must never carry Access credentials or an attestation to another origin.
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false).build()

    companion object {
        const val PAIRING_MAX_AGE_DAYS = 90L
        private const val CACHE_MS = 30_000L
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val sharedTrust = OwnerHostTrustState()
        fun forSecrets(secrets: SecretsManager, client: OkHttpClient) = OwnerHostPairingManager(
            SecretsOwnerHostPairingStore(secrets), client,
            originSink = { secrets.saveManagedMT5ServiceUrl(it) },
            // Access service tokens go only to the service origin the owner configured them for.
            accessHeaders = { origin ->
                val id = secrets.getCloudflareAccessClientId()
                val secret = secrets.getCloudflareAccessClientSecret()
                if (id.isNotBlank() && secret.isNotBlank() &&
                    secrets.getManagedMT5ServiceUrl().trimEnd('/').equals(origin, ignoreCase = true))
                    mapOf("CF-Access-Client-Id" to id, "CF-Access-Client-Secret" to secret)
                else emptyMap()
            },
            trust = sharedTrust,
        )
    }

    fun record(): PairingRecord? = PairingRecord.fromJson(store.load())
    /** True even for an unreadable record: it still has to be forgotten explicitly. */
    fun hasPairing(): Boolean = store.load() != null

    /** Pins the key from the owner's link, then proves possession with a live signed challenge before saving anything. */
    suspend fun pair(linkText: String): OwnerHostStatus {
        if (hasPairing()) return alreadyPaired()
        val parsed = PairingPayload.parse(linkText)
        if (parsed is PairingPayload.ParseResult.Invalid) return OwnerHostStatus.Failed(parsed.code, parsed.message)
        val payload = (parsed as PairingPayload.ParseResult.Ok).payload
        val candidate = PairingRecord(payload.origin, payload.hostId, payload.storageId, b64uEncode(payload.publicKeySpki), clockMs())
        val generation = synchronized(trust) { trust.generation }
        val status = attest(candidate)
        if (status !is OwnerHostStatus.Verified) return status
        return synchronized(trust) { commit(candidate, generation, status) }
    }

    private fun commit(candidate: PairingRecord, generation: Long, verified: OwnerHostStatus): OwnerHostStatus {
        if (hasPairing()) return alreadyPaired()
        if (trust.generation != generation) return OwnerHostStatus.Failed("PAIRING_CANCELLED", "The pairing was cancelled. Nothing was saved.")
        if (!store.save(candidate.toJson())) return OwnerHostStatus.Failed("SECURE_STORAGE_UNAVAILABLE",
            "Android secure storage is unavailable, so the pairing was not saved. Nothing was trusted.")
        if (!originSink(candidate.origin)) return OwnerHostStatus.Failed("ORIGIN_NOT_SAVED",
            if (store.clear()) "The host address could not be saved securely; the pairing was removed."
            else "The host address could not be saved and the pairing could not be removed. Forget the host before retrying.")
        remember(candidate)
        return verified
    }

    private fun alreadyPaired(): OwnerHostStatus = OwnerHostStatus.Failed("ALREADY_PAIRED",
        "This phone already has a pinned owner host. Forget it first; a pin is never replaced silently.")

    /** Fresh challenge-response against the stored pin. Never writes the pin, never accepts a changed key. */
    suspend fun verify(): OwnerHostStatus {
        if (!hasPairing()) return OwnerHostStatus.NotPaired
        val rec = record() ?: return OwnerHostStatus.Failed("PAIRING_RECORD_CORRUPT",
            "The stored pairing is unreadable. Forget it and pair again.")
        if (clockMs() - rec.pairedAtMs > PAIRING_MAX_AGE_DAYS * 86_400_000L) {
            invalidate()
            return OwnerHostStatus.Expired(rec)
        }
        val generation = synchronized(trust) { trust.generation }
        val status = attest(rec)
        return synchronized(trust) {
            if (trust.generation != generation || record() != rec) {
                OwnerHostStatus.NotPaired
            } else {
                if (status is OwnerHostStatus.Verified) remember(rec) else invalidate()
                status
            }
        }
    }

    /** True only for the paired origin with a passed attestation. [fresh] skips the 30-second reuse window. */
    suspend fun verifiedOrigin(origin: String, fresh: Boolean = false): Boolean {
        val rec = record() ?: return false
        if (!rec.origin.equals(origin.trimEnd('/'), ignoreCase = true)) return false
        if (!fresh && isVerifiedCached(origin)) return true
        return verify().verifiedPersistent
    }

    fun isVerifiedCached(origin: String): Boolean {
        val rec = record() ?: return false
        if (!rec.origin.equals(origin.trimEnd('/'), ignoreCase = true)) return false
        return synchronized(trust) {
            trust.verifiedPin == rec.toJson() && clockMs() - trust.verifiedAtMs in 0L until CACHE_MS
        }
    }

    /** False means secure storage could not clear the pin; it is still stored. */
    fun forget(): Boolean = synchronized(trust) {
        trust.generation++
        invalidate()
        store.clear()
    }

    private fun remember(rec: PairingRecord) {
        synchronized(trust) { trust.verifiedPin = rec.toJson(); trust.verifiedAtMs = clockMs() }
    }

    private fun invalidate() {
        synchronized(trust) { trust.verifiedPin = null; trust.verifiedAtMs = 0L }
    }

    private fun post(origin: String, path: String, body: String): Request =
        Request.Builder().url(origin + path).header("Accept", "application/json")
            .apply { accessHeaders(origin).forEach { (name, value) -> header(name, value) } }
            .post(body.toRequestBody(JSON)).build()

    private suspend fun attest(rec: PairingRecord): OwnerHostStatus = withContext(Dispatchers.IO) {
        val origin = MT5RemoteBridgeClient.validServiceOrigin(rec.origin)
            ?: return@withContext OwnerHostStatus.Failed("ORIGIN_INVALID", "The stored host address is not a valid HTTPS origin.")
        try {
            val challengeCall = http.newCall(post(origin, "/v1/host/challenge", ""))
            val challengeBody = challengeCall.execute().use { r ->
                if (r.code == 404) return@withContext OwnerHostStatus.NotPersistent(
                    "This address is not an enrolled owner host (it may be a Codespaces DEMO host). It will be treated as EPHEMERAL.")
                if (!r.isSuccessful) return@withContext OwnerHostStatus.Failed("HTTP_${r.code}", "The host refused the identity challenge.")
                r.body?.string().orEmpty()
            }
            val challenge = runCatching { JSONObject(challengeBody).getString("challenge") }.getOrNull()
                ?: return@withContext OwnerHostStatus.Failed("CHALLENGE_MALFORMED", "The host returned an invalid challenge.")
            val attestCall = http.newCall(post(origin, "/v1/host/attest", JSONObject().put("challenge", challenge).toString()))
            val (code, body) = attestCall.execute().use { it.code to it.body?.string().orEmpty() }
            if (code == 503) {
                val reason = runCatching { JSONObject(body).getJSONObject("detail").getString("code") }.getOrDefault("UNKNOWN")
                return@withContext OwnerHostStatus.NotPersistent("The host refused to attest: $reason. Its storage identity is not currently verified, so it is EPHEMERAL.")
            }
            if (code != 200) return@withContext OwnerHostStatus.Failed("HTTP_$code", "The host refused the attestation request.")
            when (val result = HostAttestationVerifier.verify(rec, challenge, body, clockMs() / 1000)) {
                is AttestationResult.Verified -> OwnerHostStatus.Verified(rec)
                is AttestationResult.Rejected -> when (result.code) {
                    "SIGNATURE_INVALID", "KEY_FINGERPRINT_MISMATCH", "HOST_IDENTITY_CHANGED", "STORAGE_IDENTITY_CHANGED" -> OwnerHostStatus.IdentityChanged(result.code)
                    else -> OwnerHostStatus.Failed(result.code, "The signed host statement was rejected.")
                }
            }
        } catch (e: SSLException) {
            OwnerHostStatus.Unreachable("HTTPS certificate verification failed. Fix the host's certificate (for example Caddy/Let's Encrypt); the app never bypasses it.")
        } catch (e: IOException) {
            OwnerHostStatus.Unreachable("Could not reach the host. Check the phone's connection, the host's address and that the Bridge is running.")
        }
    }
}
