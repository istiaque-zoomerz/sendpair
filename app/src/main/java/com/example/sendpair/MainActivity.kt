package com.example.sendpair

import android.Manifest
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
            .launch(Manifest.permission.POST_NOTIFICATIONS)
        ContextCompat.startForegroundService(this, Intent(this, ShareService::class.java))
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { Home() } } }
    }
}

private fun qrBitmap(text: String, size: Int = 720): Bitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
    for (x in 0 until size) for (y in 0 until size) bmp.setPixel(x, y, if (m[x, y]) Color.BLACK else Color.WHITE)
    return bmp
}

@Composable
fun Home() {
    val peers by Hub.peers.collectAsState()
    val online by Hub.online.collectAsState()
    val status by Hub.status.collectAsState()
    val progress by Hub.progress.collectAsState()
    val qr by Pairing.payload.collectAsState()
    var target by remember { mutableStateOf<Peer?>(null) }

    val scan = rememberLauncherForActivityResult(ScanContract()) { r ->
        r.contents?.let { Hub.scope.launch { Net.pairFromQr(it) } }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val p = target
        if (p != null && uris.isNotEmpty()) Hub.scope.launch { Net.sendFiles(p, uris) }
    }

    Column(Modifier.fillMaxSize().padding(16.dp).statusBarsPadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("SendPair", style = MaterialTheme.typography.headlineMedium)
        Text("Ami: ${Hub.store.myName}", style = MaterialTheme.typography.bodySmall)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { Pairing.start() }) { Text("Amar QR dekhao") }
            OutlinedButton(onClick = {
                scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setPrompt("Onno phone-er QR scan koro").setBeepEnabled(false).setOrientationLocked(false))
            }) { Text("QR scan koro") }
        }

        Text(status, style = MaterialTheme.typography.bodyMedium)
        if (progress >= 0f) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())

        HorizontalDivider()
        Text("Paired device", style = MaterialTheme.typography.titleMedium)
        if (peers.isEmpty()) Text("Kono device pair kora nai. Ekta phone-e 'Amar QR dekhao', arektay 'QR scan koro'.")

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(peers, key = { it.id }) { p ->
                val isOn = online.containsKey(p.id)
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(10.dp).background(if (isOn) androidx.compose.ui.graphics.Color(0xFF2E7D32)
                            else androidx.compose.ui.graphics.Color.Gray, CircleShape))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(p.name, style = MaterialTheme.typography.titleSmall)
                            Text(if (isOn) "Same network-e (fast)" else "Internet diye pathabe", style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = { Hub.removePeer(p.id) }) { Text("Unpair") }
                        Button(onClick = { target = p; picker.launch(arrayOf("*/*")) }) { Text("Send") }
                    }
                }
            }
        }
    }

    qr?.let { payload ->
        AlertDialog(
            onDismissRequest = { Pairing.clear() },
            confirmButton = { TextButton(onClick = { Pairing.clear() }) { Text("Bondho") } },
            title = { Text("Ei QR arek phone diye scan koro") },
            text = {
                val bmp = remember(payload) { qrBitmap(payload) }
                Image(bmp.asImageBitmap(), contentDescription = "QR", modifier = Modifier.fillMaxWidth().aspectRatio(1f))
            }
        )
    }
}
