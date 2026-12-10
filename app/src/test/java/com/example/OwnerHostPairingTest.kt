package com.example

import com.example.data.host.AttestationResult
import com.example.data.host.HostAttestationVerifier
import com.example.data.host.OwnerHostPairingManager
import com.example.data.host.OwnerHostPairingStore
import com.example.data.host.OwnerHostStatus
import com.example.data.host.PairingPayload
import com.example.data.host.PairingRecord
import com.example.data.broker.HostProfile
import com.example.data.broker.HostProfileTrustPolicy
import kotlinx.coroutines.runBlocking
import java.io.IOException
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Vectors below were produced by the real Bridge implementation (bridge/host_identity.py): a P-256 key,
 * ECDSA/SHA-256 DER signatures, canonical JSON statements. They prove Python-sign / Kotlin-verify interop.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OwnerHostPairingTest {
    private val t = 1800000000L
    private val hostId = "4a6fe1e1bf57aeabb7161cbc96a1282b"
    private val storageId = "476e6976f27c0f9fc6555e3b4b5929d7"
    private val key = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEW9zr0kWHfTXGQxm0bP0ZwrGLKOeqECVm8TyFMAfN1bOcPatXxuxbYtNIr4vGFSLwq60cXat6vYeNKCpD7vaJYA" // gitleaks:allow (public key test vector)
    private val fingerprint = "5112d8f9656c999a983391b8f4ca6807aa96fc9de5b3ed37b22fd523b1103586"
    private val challenge = "ecVGwVkm_HtfT86sWgMMjQ8VmZ_UdsxFZ9WJxO_ch1I"
    private val valid = "{\"statement_b64u\": \"eyJjaGFsbGVuZ2UiOiJlY1ZHd1ZrbV9IdGZUODZzV2dNTWpROFZtWl9VZHN4Rlo5V0p4T19jaDFJIiwiaG9zdF9pZCI6IjRhNmZlMWUxYmY1N2FlYWJiNzE2MWNiYzk2YTEyODJiIiwiaG9zdF9wcm9maWxlIjoiUEVSU0lTVEVOVCIsImlzc3VlZF9hdCI6MTgwMDAwMDAwMCwia2V5X2ZpbmdlcnByaW50IjoiNTExMmQ4Zjk2NTZjOTk5YTk4MzM5MWI4ZjRjYTY4MDdhYTk2ZmM5ZGU1YjNlZDM3YjIyZmQ1MjNiMTEwMzU4NiIsInN0b3JhZ2VfaWQiOiI0NzZlNjk3NmYyN2MwZjlmYzY1NTVlM2I0YjU5MjlkNyIsInZhbGlkX2Zvcl9zZWNvbmRzIjo2MCwidmVyc2lvbiI6ImRlc3RpbmVkZngtaG9zdC1hdHRlc3RhdGlvbi12MSJ9\", \"signature_b64u\": \"MEYCIQD5QENuDBnrEtZ4FVJ9rjqIByCEvk9xvqtZWxCBdqbF8QIhAOP81SBJQeUmBGuFomfMDCTYFIbrbl8WVKf068UoQxm9\"}"
    private val storageChanged = "{\"statement_b64u\": \"eyJjaGFsbGVuZ2UiOiJlY1ZHd1ZrbV9IdGZUODZzV2dNTWpROFZtWl9VZHN4Rlo5V0p4T19jaDFJIiwiaG9zdF9pZCI6IjRhNmZlMWUxYmY1N2FlYWJiNzE2MWNiYzk2YTEyODJiIiwiaG9zdF9wcm9maWxlIjoiUEVSU0lTVEVOVCIsImlzc3VlZF9hdCI6MTgwMDAwMDAwMCwia2V5X2ZpbmdlcnByaW50IjoiNTExMmQ4Zjk2NTZjOTk5YTk4MzM5MWI4ZjRjYTY4MDdhYTk2ZmM5ZGU1YjNlZDM3YjIyZmQ1MjNiMTEwMzU4NiIsInN0b3JhZ2VfaWQiOiJlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZSIsInZhbGlkX2Zvcl9zZWNvbmRzIjo2MCwidmVyc2lvbiI6ImRlc3RpbmVkZngtaG9zdC1hdHRlc3RhdGlvbi12MSJ9\", \"signature_b64u\": \"MEYCIQCF_aC-WpRcx0uqUpj9ZUDyR9m5qWcgogC9fIfHIvZwWwIhAN_ftvwQFtNqpUQY9pU0FM5e4BNgP4ArqQGB3NXhQje8\"}"
    private val otherHost = "{\"statement_b64u\": \"eyJjaGFsbGVuZ2UiOiIwWl9ST3dBRWVvSDhzcFZZcE9WRlZ2QWpsMW5Gb1ZWMkZ0d3FuUUJ1dGlrIiwiaG9zdF9pZCI6ImZhMTA2NTBiMDcyYTkyYTNlM2EwNjliZjU2OWE4NzcwIiwiaG9zdF9wcm9maWxlIjoiUEVSU0lTVEVOVCIsImlzc3VlZF9hdCI6MTgwMDAwMDAwMCwia2V5X2ZpbmdlcnByaW50IjoiYTQ4M2QxZmIyMDQ0MmI3OGIxNmYyMTZkYmYzMzY5MTI0MWZhOTRmMjE4ZTAxOWZlNTUxZTg0NmIwYjFhNzcyZiIsInN0b3JhZ2VfaWQiOiI3YjBhNWQxN2RjMDY5NWVmOWQ0MWNjYWYyYjJmYjY4ZSIsInZhbGlkX2Zvcl9zZWNvbmRzIjo2MCwidmVyc2lvbiI6ImRlc3RpbmVkZngtaG9zdC1hdHRlc3RhdGlvbi12MSJ9\", \"signature_b64u\": \"MEUCIBTTXYZ4GyvkhX0prn3Zn5nAggpj1ULFqolPkNLa2vitAiEA8pcqMa0Xu9FJxxQk46viUpWdRVcB4vgnoVEeVkPNh-0\"}"
    private val otherChallenge = "0Z_ROwAEeoH8spVYpOVFVvAjl1nFoVV2FtwqnQButik"
    private val uri = "destinedfx://pair?v=1&url=https%3A%2F%2Fbridge.myhost.net&host=4a6fe1e1bf57aeabb7161cbc96a1282b&storage=476e6976f27c0f9fc6555e3b4b5929d7&key=MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEW9zr0kWHfTXGQxm0bP0ZwrGLKOeqECVm8TyFMAfN1bOcPatXxuxbYtNIr4vGFSLwq60cXat6vYeNKCpD7vaJYA" // gitleaks:allow (public key test vector)

    private fun record(origin: String = "https://bridge.myhost.net", paired: Long = t * 1000) =
        PairingRecord(origin, hostId, storageId, key, paired)

    // ---- pairing link parsing ----
    @Test fun validLinkParsesAndExposesFingerprint() {
        val ok = PairingPayload.parse(uri) as PairingPayload.ParseResult.Ok
        assertEquals("https://bridge.myhost.net", ok.payload.origin)
        assertEquals(hostId, ok.payload.hostId); assertEquals(storageId, ok.payload.storageId)
        assertEquals(fingerprint, ok.payload.fingerprintHex)
    }

    @Test fun malformedOrUnsafeLinksAreRejected() {
        fun bad(text: String) = assertTrue(text, PairingPayload.parse(text) is PairingPayload.ParseResult.Invalid)
        bad("")
        bad("https://bridge.myhost.net")
        bad(uri.replace("https%3A%2F%2F", "http%3A%2F%2F"))                       // not https
        bad(uri.replace("bridge.myhost.net", "user%3Apw%40bridge.myhost.net"))     // userinfo
        bad(uri.replace("bridge.myhost.net", "bridge.myhost.net%2Fpath"))          // path
        bad(uri.replace("v=1", "v=2"))
        bad(uri + "&host=" + hostId)                                              // duplicate field
        bad(uri.replace("&host=" + hostId, "&host=short"))
        bad(uri.replace(Regex("&key=.*$"), "&key=AAAA"))                          // not a P-256 key
        bad(uri.replace(Regex("&key=.*$"), ""))
    }

    // ---- signed statement verification ----
    @Test fun validSignedStatementVerifiesAgainstPinnedKey() {
        val r = HostAttestationVerifier.verify(record(), challenge, valid, t)
        assertTrue(r.toString(), r is AttestationResult.Verified)
        r as AttestationResult.Verified
        assertEquals(hostId, r.hostId); assertEquals(storageId, r.storageId)
    }

    @Test fun replayWithDifferentChallengeIsRejected() {
        val r = HostAttestationVerifier.verify(record(), otherChallenge, valid, t)
        assertEquals(AttestationResult.Rejected("CHALLENGE_MISMATCH"), r)
    }

    @Test fun newOrUnknownHostKeyIsRejectedNotTrusted() {
        val r = HostAttestationVerifier.verify(record(), otherChallenge, otherHost, t)
        assertEquals(AttestationResult.Rejected("SIGNATURE_INVALID"), r)
    }

    @Test fun replacedStorageUnderSameKeyIsDetected() {
        val r = HostAttestationVerifier.verify(record(), challenge, storageChanged, t)
        assertEquals(AttestationResult.Rejected("STORAGE_IDENTITY_CHANGED"), r)
    }

    @Test fun staleAndFutureStatementsAreRejected() {
        assertEquals(AttestationResult.Rejected("STATEMENT_STALE"), HostAttestationVerifier.verify(record(), challenge, valid, t + 3600))
        assertEquals(AttestationResult.Rejected("STATEMENT_STALE"), HostAttestationVerifier.verify(record(), challenge, valid, t - 3600))
    }

    @Test fun tamperedOrMalformedResponsesAreRejected() {
        val tampered = valid.replace("\"statement_b64u\": \"", "\"statement_b64u\": \"A")
        assertTrue(HostAttestationVerifier.verify(record(), challenge, tampered, t) is AttestationResult.Rejected)
        assertEquals(AttestationResult.Rejected("RESPONSE_MALFORMED"), HostAttestationVerifier.verify(record(), challenge, "not json", t))
        assertEquals(AttestationResult.Rejected("RESPONSE_MALFORMED"), HostAttestationVerifier.verify(record(), challenge, "{}", t))
    }

    // ---- single fail-closed profile policy ----
    @Test fun onlyVerifiedPersistentIsPersistent() {
        assertEquals(HostProfile.PERSISTENT, HostProfileTrustPolicy.resolve("PERSISTENT", true))
        assertEquals(HostProfile.PERSISTENT, HostProfileTrustPolicy.resolve(" persistent ", true))
        assertEquals(HostProfile.EPHEMERAL, HostProfileTrustPolicy.resolve("PERSISTENT", false))
        for (reported in listOf<String?>(null, "", "  ", "UNKNOWN", "PERSIST", "PERSISTENT\u0000x", "EPHEMERAL", "1"))
            for (verified in listOf(true, false)) assertEquals(HostProfile.EPHEMERAL, HostProfileTrustPolicy.resolve(reported, verified))
    }

    // ---- manager (storage, restart restore, status mapping) over a local mock host ----
    private class MemoryStore(var value: String? = null) : OwnerHostPairingStore {
        override fun load() = value
        override fun save(json: String): Boolean { value = json; return true }
        override fun clear(): Boolean { value = null; return true }
    }

    /** In-process HTTPS host: answers through an interceptor, so no socket and no cleartext exception. */
    private class FakeHost(var respond: (Request) -> Pair<Int, String>) {
        var online = true
        val requests = mutableListOf<Request>()
        val client: OkHttpClient = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            if (!online) throw IOException("offline")
            requests += request
            val (code, body) = respond(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("fake")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }).build()
    }

    private val origin = "https://bridge.myhost.net"

    private fun challengeBody(value: String) = "{\"challenge\":\"" + value + "\",\"expires_in_seconds\":60}"

    private fun serve(challengeCode: Int = 200, attestCode: Int = 200, issuedChallenge: String = challenge, body: String = valid) =
        FakeHost { request ->
            if (request.url.encodedPath == "/v1/host/challenge") challengeCode to challengeBody(issuedChallenge)
            else attestCode to body
        }

    private fun manager(store: OwnerHostPairingStore, host: FakeHost = serve(), clockMs: Long = t * 1000) =
        OwnerHostPairingManager(store, host.client, clockMs = { clockMs })

    @Test fun verifiedHostSurvivesRestartAndIsReverified() = runBlocking {
        val host = serve()
        val store = MemoryStore(record(origin).toJson())
        val restarted = manager(store, host)                 // new manager instance == app restart
        val status = restarted.verify()
        assertTrue(status.toString(), status is OwnerHostStatus.Verified)
        assertTrue(restarted.verifiedOrigin(origin))
        assertEquals(hostId, restarted.record()!!.hostId)
    }

    @Test fun unenrolledOrEphemeralHostIsNeverVerified() = runBlocking {
        val host = serve(challengeCode = 404)
        val m = manager(MemoryStore(record(origin).toJson()), host)
        assertTrue(m.verify() is OwnerHostStatus.NotPersistent)
        assertFalse(m.verifiedOrigin(origin))
    }

    @Test fun hostRefusingBecauseStorageUnverifiedIsNotPersistent() = runBlocking {
        val host = serve(attestCode = 503, body = "{\"detail\":{\"code\":\"STORAGE_MARKER_MISSING\"}}")
        val status = manager(MemoryStore(record(origin).toJson()), host).verify()
        assertTrue(status is OwnerHostStatus.NotPersistent)
        assertTrue((status as OwnerHostStatus.NotPersistent).detail.contains("STORAGE_MARKER_MISSING"))
    }

    @Test fun hostPresentingNewKeyIsIdentityChangedAndPinIsKept() = runBlocking {
        val host = serve(issuedChallenge = otherChallenge, body = otherHost)
        val store = MemoryStore(record(origin).toJson())
        val m = manager(store, host)
        val status = m.verify()
        assertTrue(status.toString(), status is OwnerHostStatus.IdentityChanged)
        assertEquals(key, m.record()!!.publicKeySpkiB64u)      // never silently re-pinned
        assertFalse(m.verifiedOrigin(origin))
    }

    @Test fun replayedResponseForAnotherChallengeIsRejected() = runBlocking {
        val host = serve(issuedChallenge = otherChallenge)  // server hands out a new challenge, replays old signed statement
        val status = manager(MemoryStore(record(origin).toJson()), host).verify()
        assertTrue(status.toString(), status is OwnerHostStatus.Failed && (status as OwnerHostStatus.Failed).code == "CHALLENGE_MISMATCH")
    }

    @Test fun expiredPairingRequiresRepairingWithoutNetwork() = runBlocking {
        val old = record(paired = t * 1000)
        val m = manager(MemoryStore(old.toJson()), clockMs = t * 1000 + 91L * 86_400_000L)
        assertTrue(m.verify() is OwnerHostStatus.Expired)
        assertFalse(m.verifiedOrigin("https://bridge.myhost.net"))
    }

    @Test fun unreachableHostIsReportedActionablyNotReady() = runBlocking {
        val host = serve().apply { online = false }
        val status = manager(MemoryStore(record(origin).toJson()), host).verify()
        assertTrue(status is OwnerHostStatus.Unreachable)
        assertFalse(status.verifiedPersistent)
    }

    @Test fun forgetRemovesPairingAndTrust() = runBlocking {
        val host = serve()
        val store = MemoryStore(record(origin).toJson())
        val m = manager(store, host)
        assertTrue(m.verifiedOrigin(origin))
        assertTrue(m.forget())
        assertNull(store.value); assertFalse(m.verifiedOrigin(origin)); assertTrue(m.verify() is OwnerHostStatus.NotPaired)
    }

    @Test fun otherOriginIsNotTrustedEvenIfAnotherHostIsPaired() = runBlocking {
        val host = serve()
        val m = manager(MemoryStore(record(origin).toJson()), host)
        assertFalse(m.verifiedOrigin("https://some-other-host.net"))
    }

    @Test fun recordJsonRoundTripsAndRejectsCorruptStorage() {
        val r = record()
        assertEquals(r, PairingRecord.fromJson(r.toJson()))
        assertNull(PairingRecord.fromJson("{\"v\":1,\"origin\":\"x\"}"))
        assertNull(PairingRecord.fromJson("garbage"))
        assertNull(PairingRecord.fromJson(null))
        assertNull(PairingRecord.fromJson(r.toJson().replace(key, "AAAA")))
    }

    // ---- pin protection ----
    @Test fun existingPinIsNeverReplacedEvenByAValidLink() = runBlocking {
        val before = record("https://pinned.myhost.net").toJson()
        val store = MemoryStore(before)
        val status = manager(store).pair(uri)
        assertEquals("ALREADY_PAIRED", (status as OwnerHostStatus.Failed).code)
        assertEquals(before, store.value)
    }

    @Test fun corruptStoredPinStillBlocksPairingAndTrust() = runBlocking {
        val store = MemoryStore("garbage")
        val m = manager(store)
        assertEquals("ALREADY_PAIRED", (m.pair(uri) as OwnerHostStatus.Failed).code)
        assertEquals("PAIRING_RECORD_CORRUPT", (m.verify() as OwnerHostStatus.Failed).code)
        assertEquals("garbage", store.value)
    }

    @Test fun failedForgetIsReportedAndPinRemains() {
        val stored = record().toJson()
        val m = manager(object : OwnerHostPairingStore {
            override fun load(): String = stored
            override fun save(json: String) = false
            override fun clear() = false
        })
        assertFalse(m.forget())
        assertTrue(m.hasPairing())
    }

    @Test fun forgetDuringVerificationDoesNotRestoreTrust() = runBlocking {
        val store = MemoryStore(record(origin).toJson())
        val host = serve()
        val m = manager(store, host)
        host.respond = { request ->
            if (request.url.encodedPath == "/v1/host/challenge") 200 to challengeBody(challenge)
            else { m.forget(); 200 to valid }
        }
        assertFalse(m.verify().verifiedPersistent)
        assertNull(store.value)
        assertFalse(m.isVerifiedCached(origin))
    }

    @Test fun freshVerificationIgnoresTheReuseWindow() = runBlocking {
        val host = serve()
        val m = manager(MemoryStore(record(origin).toJson()), host)
        assertTrue(m.verifiedOrigin(origin))
        host.online = false
        assertTrue(m.verifiedOrigin(origin))
        assertFalse(m.verifiedOrigin(origin, fresh = true))
        assertFalse(m.verifiedOrigin(origin))
    }

    @Test fun pairingSavesThePinOnlyAfterTheHostProvesItsKey() = runBlocking {
        val refused = MemoryStore()
        assertFalse(manager(refused, serve(attestCode = 503, body = "{}")).pair(uri).verifiedPersistent)
        assertNull(refused.value)
        val accepted = MemoryStore()
        val status = manager(accepted, serve()).pair(uri)
        assertTrue(status.toString(), status is OwnerHostStatus.Verified)
        assertEquals(record(), PairingRecord.fromJson(accepted.value))
    }

    @Test fun configuredAccessHeadersAreSentWithBothAttestationRequests() = runBlocking {
        val host = serve()
        val m = OwnerHostPairingManager(MemoryStore(record(origin).toJson()), host.client,
            accessHeaders = { mapOf("CF-Access-Client-Id" to "id-value") }, clockMs = { t * 1000 })
        assertTrue(m.verify().verifiedPersistent)
        assertEquals(listOf("id-value", "id-value"), host.requests.map { it.header("CF-Access-Client-Id") })
    }
}
