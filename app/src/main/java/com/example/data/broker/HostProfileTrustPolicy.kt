package com.example.data.broker

/**
 * A Bridge-reported host profile is metadata, not cryptographic proof of owner control
 * or persistent storage. Until the Android client completes and verifies the pinned
 * owner-host challenge-response flow, every unverified report must fail closed.
 */
object HostProfileTrustPolicy {
    @Suppress("UNUSED_PARAMETER")
    fun fromUnauthenticatedReport(reported: String?): HostProfile = HostProfile.EPHEMERAL
}
