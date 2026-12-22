package app.lanscreenshare

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.lanscreenshare.signal.Viewer
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

class MainActivity : ComponentActivity() {

    private val projection = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val consent = result.data
        if (result.resultCode == Activity.RESULT_OK && consent != null) {
            ShareService.start(this, result.resultCode, consent)
        } else {
            Toast.makeText(this, "Screen sharing was not allowed", Toast.LENGTH_SHORT).show()
        }
    }

    // Refusing is fine: requests can still be answered inside the app.
    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { askForScreen() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    val ui by ShareState.ui.collectAsState()
                    ShareScreen(ui, onStart = ::start)
                }
            }
        }
    }

    private fun start() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            askForScreen()
        }
    }

    private fun askForScreen() =
        projection.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
}

@Composable
private fun ShareScreen(ui: ShareUi, onStart: () -> Unit) {
    val context = LocalContext.current
    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("LAN Screen Share", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)

        // Requests come first so they cannot be scrolled out of sight.
        ui.viewers.filter { !it.approved }.forEach { RequestCard(it) }

        when (ui.phase) {
            ShareUi.Phase.IDLE -> {
                ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Panel {
                    Text("Show this phone's screen in a browser on the same Wi-Fi.")
                    Text("1. Start sharing and allow screen capture.\n2. Open the link on your PC.\n3. Allow the PC here.")
                }
                Button(onStart, Modifier.fillMaxWidth()) { Text("Start sharing") }
            }

            ShareUi.Phase.STARTING -> Text("Starting…")

            ShareUi.Phase.SHARING -> {
                if (ui.url.isEmpty()) {
                    Panel { Text("Waiting for Wi-Fi. Connect to a network or turn on the hotspot.") }
                } else {
                    LinkCard(ui)
                }
                val watching = ui.viewers.filter { it.approved }
                Panel {
                    Text(if (watching.isEmpty()) "Nobody is watching" else "Watching now", fontWeight = FontWeight.Bold)
                    watching.forEach { ViewerRow(it) }
                }
            }
        }

        if (ui.phase != ShareUi.Phase.IDLE) {
            Button(
                onClick = { ShareService.stop(context) },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
            ) { Text("Stop sharing") }
        }
        Text(
            "Viewers see everything on the shared screen, including notifications and passwords as you type them.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), Arrangement.spacedBy(10.dp), content = content)
}

@Composable
private fun RequestCard(viewer: Viewer) {
    val context = LocalContext.current
    Panel {
        Text("A PC wants to watch", style = MaterialTheme.typography.titleMedium)
        Text("Address ${viewer.address}. Allow only if your PC shows this number:")
        Text(viewer.pin, style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton({ ShareService.deny(context, viewer.id) }, Modifier.weight(1f)) { Text("Deny") }
            Button({ ShareService.approve(context, viewer.id) }, Modifier.weight(1f)) { Text("Allow") }
        }
    }
}

@Composable
private fun ViewerRow(viewer: Viewer) {
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        Text("${viewer.address} (${viewer.pin})")
        OutlinedButton({ ShareService.disconnect(context, viewer.id) }) { Text("Disconnect") }
    }
}

@Composable
private fun LinkCard(ui: ShareUi) {
    val context = LocalContext.current
    val qr = remember(ui.url) { qrCode(ui.url).asImageBitmap() }
    Panel {
        Text("Open this on your PC", fontWeight = FontWeight.Bold)
        Text(ui.url, style = MaterialTheme.typography.titleMedium)
        Image(qr, "QR code of the link", Modifier.size(200.dp).align(Alignment.CenterHorizontally))
        OutlinedButton(
            onClick = {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, ui.url)
                context.startActivity(Intent.createChooser(send, "Send link"))
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Send link") }
    }
}

private fun qrCode(text: String): Bitmap {
    val size = 512
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 2))
    val pixels = IntArray(size * size) { if (matrix.get(it % size, it / size)) Color.BLACK else Color.WHITE }
    return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
}
