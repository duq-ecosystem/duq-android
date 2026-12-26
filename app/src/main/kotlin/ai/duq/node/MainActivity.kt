package ai.duq.node

import ai.duq.node.bridge.Bridge
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val updater = ApkUpdater()

    private var credsState by mutableStateOf<NodeCredentials?>(null)
    private var inviteInput by mutableStateOf("")
    private var pairingBusy by mutableStateOf(false)
    private var updateBusy by mutableStateOf(false)
    private var noticeText by mutableStateOf("")

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        if (credsState != null) {
            NodeForegroundService.start(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        credsState = NodeConfigStore(this).load()
        handleIntent(intent)
        requestRuntimePermissions()
        if (credsState != null) {
            NodeForegroundService.start(this)
        }
        setContent {
            DuqTheme {
                val runtime by NodeForegroundService.state.collectAsState()
                DuqNodeScreen(
                    creds = credsState,
                    runtime = runtime,
                    inviteInput = inviteInput,
                    onInviteChange = { inviteInput = it },
                    pairingBusy = pairingBusy,
                    updateBusy = updateBusy,
                    noticeText = noticeText,
                    onPair = { pairFromInput(inviteInput) },
                    onStart = { NodeForegroundService.start(this) },
                    onStop = { NodeForegroundService.stop(this) },
                    onPushToTalk = { NodeForegroundService.pushToTalk(this) },
                    onHangUp = { NodeForegroundService.hangUp(this) },
                    onToggleMute = { NodeForegroundService.toggleMute(this) },
                    onCheckUpdate = { checkUpdate() },
                    onUnpair = { unpair() },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun handleIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "duq" && data.host == "pair") {
            val raw = data.toString()
            inviteInput = raw
            pairFromInput(raw)
        }
    }

    private fun requestRuntimePermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun pairFromInput(raw: String) {
        if (raw.isBlank() || pairingBusy) return
        pairingBusy = true
        noticeText = "Pairing..."
        ioExecutor.execute {
            runCatching {
                val target = Bridge.parseInvite(raw)
                val claimed = Bridge.claimInvite(target.origin, target.token)
                val saved = NodeCredentials(
                    id = claimed.id,
                    name = claimed.name,
                    title = claimed.title,
                    coreAddr = claimed.coreAddr,
                    nodeKey = claimed.key,
                    tlsPin = claimed.tlsPin,
                    clientOrigin = claimed.clientOrigin,
                )
                NodeConfigStore(this).save(saved)
                saved
            }.onSuccess { saved ->
                runOnUiThread {
                    credsState = saved
                    inviteInput = ""
                    pairingBusy = false
                    noticeText = "Paired ${saved.name}"
                    NodeForegroundService.start(this)
                }
            }.onFailure { err ->
                runOnUiThread {
                    pairingBusy = false
                    noticeText = err.message ?: "Pairing failed"
                }
            }
        }
    }

    private fun checkUpdate() {
        if (updateBusy) return
        updateBusy = true
        noticeText = "Checking for updates..."
        ioExecutor.execute {
            runCatching {
                val manifest = updater.fetchManifest()
                if (manifest.versionName == BuildConfig.VERSION_NAME && manifest.versionCode <= BuildConfig.VERSION_CODE) {
                    return@runCatching null
                }
                updater.downloadAndVerify(cacheDir, manifest)
            }.onSuccess { apkFile ->
                runOnUiThread {
                    updateBusy = false
                    if (apkFile == null) {
                        noticeText = "Already up to date"
                    } else {
                        noticeText = "Installing update..."
                        startActivity(updater.installIntent(this, apkFile))
                    }
                }
            }.onFailure { err ->
                runOnUiThread {
                    updateBusy = false
                    noticeText = err.message ?: "Update failed"
                }
            }
        }
    }

    private fun unpair() {
        NodeForegroundService.stop(this)
        NodeConfigStore(this).clear()
        credsState = null
        noticeText = "Unpaired"
    }
}

@Composable
private fun DuqNodeScreen(
    creds: NodeCredentials?,
    runtime: NodeRuntimeState,
    inviteInput: String,
    onInviteChange: (String) -> Unit,
    pairingBusy: Boolean,
    updateBusy: Boolean,
    noticeText: String,
    onPair: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onPushToTalk: () -> Unit,
    onHangUp: () -> Unit,
    onToggleMute: () -> Unit,
    onCheckUpdate: () -> Unit,
    onUnpair: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DuqColors.Bg)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = creds?.title?.ifBlank { creds.name } ?: "Duq Node",
                color = DuqColors.Text,
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold,
            )
            StatusBadge(connected = runtime.connected, running = runtime.running)
        }

        if (creds == null) {
            SurfaceCard {
                Text("PAIR THIS ANDROID DEVICE", color = DuqColors.Muted, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                Spacer(Modifier.height(8.dp))
                Text(
                    "Open your Duq invite link or paste the duq://pair or /node-install URL below.",
                    color = DuqColors.Muted,
                    fontSize = 14.sp,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = inviteInput,
                    onValueChange = onInviteChange,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Invite URL") },
                    singleLine = false,
                )
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = onPair,
                    enabled = !pairingBusy && inviteInput.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = DuqColors.Yellow, contentColor = DuqColors.OnYellow),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text(if (pairingBusy) "Pairing..." else "Pair node", fontWeight = FontWeight.SemiBold)
                }
            }
        } else {
            SurfaceCard {
                Text("NODE", color = DuqColors.Muted, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                Spacer(Modifier.height(6.dp))
                Text("id: ${creds.name}", color = DuqColors.Text, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                Text("core: ${creds.coreAddr}", color = DuqColors.Muted, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                Text("version: android-${BuildConfig.VERSION_NAME.take(8)}", color = DuqColors.Muted, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                Text("phase: ${runtime.phase}", color = DuqColors.Muted, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                if (runtime.error.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(runtime.error, color = DuqColors.Danger, fontSize = 13.sp)
                }
            }

            SurfaceCard {
                Text("VOICE", color = DuqColors.Muted, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = if (runtime.callActive) onHangUp else onPushToTalk,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (runtime.callActive) DuqColors.Danger else DuqColors.Yellow,
                        contentColor = if (runtime.callActive) DuqColors.Text else DuqColors.OnYellow,
                    ),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text(
                        if (runtime.callActive) "Hang up" else "Call Duq",
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onToggleMute, modifier = Modifier.weight(1f), shape = RoundedCornerShape(10.dp)) {
                        Text(if (runtime.muted) "Unmute mic" else "Mute mic", color = DuqColors.Text)
                    }
                    OutlinedButton(
                        onClick = if (runtime.running) onStop else onStart,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text(if (runtime.running) "Stop" else "Start", color = DuqColors.Text)
                    }
                }
                if (runtime.userText.isNotBlank() || runtime.assistantText.isNotBlank()) {
                    Spacer(Modifier.height(10.dp))
                    if (runtime.userText.isNotBlank()) {
                        Text("You: ${runtime.userText}", color = DuqColors.Muted, fontSize = 13.sp)
                    }
                    if (runtime.assistantText.isNotBlank()) {
                        Text("Duq: ${runtime.assistantText}", color = DuqColors.Text, fontSize = 14.sp)
                    }
                }
            }

            SurfaceCard {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onCheckUpdate,
                        enabled = !updateBusy,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text(if (updateBusy) "Updating..." else "Update APK", color = DuqColors.Text)
                    }
                    OutlinedButton(onClick = onUnpair, modifier = Modifier.weight(1f), shape = RoundedCornerShape(10.dp)) {
                        Text("Unpair", color = DuqColors.Danger)
                    }
                }
            }
        }

        if (noticeText.isNotBlank()) {
            Text(noticeText, color = DuqColors.Muted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun SurfaceCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = DuqColors.Surface),
        border = BorderStroke(1.dp, DuqColors.Border),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            content()
        }
    }
}

@Composable
private fun StatusBadge(connected: Boolean, running: Boolean) {
    val dotColor = when {
        connected -> DuqColors.Ok
        running -> DuqColors.Yellow
        else -> DuqColors.Muted
    }
    val label = when {
        connected -> "online"
        running -> "connecting"
        else -> "offline"
    }
    Row(
        modifier = Modifier
            .background(DuqColors.Elevated, RoundedCornerShape(999.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(modifier = Modifier.size(8.dp).background(dotColor, CircleShape))
        Text(label, color = DuqColors.Text, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
    }
}
