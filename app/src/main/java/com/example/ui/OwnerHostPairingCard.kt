package com.example.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.window.Dialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.host.OwnerHostPairingManager
import com.example.data.host.OwnerHostStatus
import com.example.data.host.PairingPayload
import com.example.data.host.PendingOwnerHostLink
import com.example.security.SecretsManager
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningAmber
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** Real pairing flow: pin the owner's key from the link, prove it live, store it Keystore-encrypted, re-verify on demand. */
@Composable
fun OwnerHostPairingCard(secrets: SecretsManager, prefill: String = "") {
    val scope = rememberCoroutineScope()
    val manager = remember {
        OwnerHostPairingManager.forSecrets(
            secrets,
            OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS)
                .callTimeout(10, TimeUnit.SECONDS).build()
        )
    }
    var link by remember(prefill) { mutableStateOf(prefill) }
    var confirmed by remember(link) { mutableStateOf(false) }
    var paired by remember { mutableStateOf(manager.hasPairing()) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<OwnerHostStatus?>(null) }

    LaunchedEffect(Unit) { status = if (manager.hasPairing()) manager.verify() else OwnerHostStatus.NotPaired }  // restart restores + re-verifies

    val parsed = (PairingPayload.parse(link) as? PairingPayload.ParseResult.Ok)?.payload
    val current = status
    val ok = current?.verifiedPersistent == true
    val color = if (ok) ProfitGreen else WarningAmber
    Column(
        Modifier.fillMaxWidth().border(1.dp, color, RoundedCornerShape(10.dp)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text("OWNER HOST (PERSISTENT)", color = color, fontSize = 11.sp, fontWeight = FontWeight.Black)
        Text(current?.title ?: "Checking…", color = color, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Text(current?.action.orEmpty(), color = TextSecondary, fontSize = 10.sp)
        (current as? OwnerHostStatus.Verified)?.record?.let {
            Text("Host ${it.origin}", color = TextSecondary, fontSize = 9.sp)
            Text("Key fingerprint ${it.fingerprintHex.chunked(8).joinToString(" ")}", color = TextSecondary, fontSize = 9.sp)
            Text("Host id ${it.hostId} · Storage id ${it.storageId}", color = TextSecondary, fontSize = 9.sp)
        }
        OutlinedTextField(
            value = link, onValueChange = { link = it }, singleLine = false, enabled = !busy,
            label = { Text("destinedfx://pair?… link from your host") }, modifier = Modifier.fillMaxWidth()
        )
        parsed?.let {
            Text("Compare with the fingerprint shown on your host:\n${it.fingerprintHex.chunked(8).joinToString(" ")}\n${it.origin}",
                color = WarningAmber, fontSize = 10.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = confirmed, onCheckedChange = { value -> confirmed = value }, enabled = !busy && !paired)
                Text("The fingerprint and address match my host", color = TextSecondary, fontSize = 10.sp)
            }
        }
        if (paired) Text("A host is pinned. Forget it before pairing another, or to use a Codespaces test host.",
            color = TextSecondary, fontSize = 9.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !busy && !paired && parsed != null && confirmed, onClick = {
                busy = true
                scope.launch {
                    val result = manager.pair(link)
                    status = result
                    paired = manager.hasPairing()
                    if (result.verifiedPersistent) link = ""
                    busy = false
                }
            }) { Text("Pair & verify") }
            OutlinedButton(enabled = !busy && paired, onClick = {
                busy = true
                scope.launch { status = manager.verify(); busy = false }
            }) { Text("Re-verify") }
            OutlinedButton(enabled = paired, onClick = {
                status = if (manager.forget()) OwnerHostStatus.NotPaired
                else OwnerHostStatus.Failed("FORGET_FAILED", "Secure storage could not remove the pairing. It is still stored.")
                paired = manager.hasPairing()
            }) { Text("Forget") }
        }
    }
}

/** A destinedfx://pair link only opens this review dialog with the field filled in. */
@Composable
fun OwnerHostPairingLinkDialog(secrets: SecretsManager) {
    val pending by PendingOwnerHostLink.pending.collectAsState()
    val link = pending ?: return
    Dialog(onDismissRequest = { PendingOwnerHostLink.consume() }) {
        Surface(shape = RoundedCornerShape(12.dp)) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
                OwnerHostPairingCard(secrets, prefill = link)
                TextButton(onClick = { PendingOwnerHostLink.consume() }) { Text("Close") }
            }
        }
    }
}
