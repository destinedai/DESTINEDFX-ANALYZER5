package com.example.data.host

import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Holds a destinedfx://pair link received through the OS until the user reviews it. A deep link only
 * PREFILLS the pairing field; nothing is trusted until the user confirms the shown fingerprint and the
 * live signed challenge verifies against the key in that link.
 */
object PendingOwnerHostLink {
    private val state = MutableStateFlow<String?>(null)
    val pending: StateFlow<String?> get() = state
    fun offer(uri: Uri?) { if (uri?.scheme == "destinedfx" && uri.host == "pair") state.value = uri.toString() }
    fun consume() { state.value = null }
}
