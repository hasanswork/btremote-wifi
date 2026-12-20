package com.atharok.btremote.ui.views

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.atharok.btremote.data.wifi.WifiRemoteCore
import org.koin.compose.koinInject

/** Asks once for the code the TV shows when a new phone connects. */
@Composable
fun WifiPairDialog(core: WifiRemoteCore = koinInject()) {
    val request by core.pairRequest.collectAsStateWithLifecycle()
    val current = request ?: return
    var code by remember(current) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { core.disconnect() },
        title = { Text(current.deviceName) },
        text = {
            OutlinedTextField(
                value = code,
                onValueChange = { v -> code = v.filter { it.isDigit() }.take(6) },
                label = { Text(if (current.wrongCode) "Wrong code. Code shown on the TV" else "Code shown on the TV") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
            )
        },
        confirmButton = { TextButton(onClick = { core.submitPairingCode(code) }, enabled = code.length >= 4) { Text("OK") } },
        dismissButton = { TextButton(onClick = { core.disconnect() }) { Text("Cancel") } }
    )
}

/** Small mark for the top bar: green while the TV answers, grey while the link is reconnecting. */
@Composable
fun WifiLinkDot(core: WifiRemoteCore = koinInject()) {
    val online by core.online.collectAsStateWithLifecycle()
    Box(
        modifier = Modifier
            .padding(horizontal = 12.dp)
            .size(12.dp)
            .background(color = if (online) Color(0xFF34C759) else Color(0xFF8A8F98), shape = CircleShape)
            .semantics { contentDescription = if (online) "Connected" else "Connecting" }
    )
}
