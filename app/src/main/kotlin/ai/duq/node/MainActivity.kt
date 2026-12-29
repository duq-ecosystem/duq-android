package ai.duq.node

import ai.duq.node.bridge.Bridge
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {
    companion object {
        const val ACTION_ACCEPT_INCOMING_CALL = "ai.duq.node.ACCEPT_INCOMING_CALL"
        const val EXTRA_ACCEPT_INCOMING_CALL = "accept_incoming_call"
    }

    private val updater = ApkUpdater()

    private var credsState by mutableStateOf<NodeCredentials?>(null)
    private var inviteInput by mutableStateOf("")
    private var pairingBusy by mutableStateOf(false)
    private var updateBusy by mutableStateOf(false)
    private var availableUpdate by mutableStateOf<ReleaseManifest?>(null)
    private var pendingInstallApk: File? = null
    private var noticeText by mutableStateOf("")
    private var pendingCallAfterPermission = false
    private var pendingAcceptAfterPermission = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val micGranted = grants[Manifest.permission.RECORD_AUDIO] == true || hasRecordAudioPermission()
        if (pendingAcceptAfterPermission) {
            pendingAcceptAfterPermission = false
            if (micGranted && credsState != null) {
                NodeForegroundService.acceptCall(this)
            } else if (!micGranted) {
                noticeText = "Microphone permission is required for voice calls"
            }
        } else if (pendingCallAfterPermission) {
            pendingCallAfterPermission = false
            if (micGranted && credsState != null) {
                NodeForegroundService.pushToTalk(this)
            } else if (!micGranted) {
                noticeText = "Microphone permission is required for voice calls"
            }
        } else if (credsState != null) {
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
                KeepScreenAwakeDuringCall(callActive = runtime.callActive)
                DuqNodeScreen(
                    creds = credsState,
                    runtime = runtime,
                    availableUpdate = availableUpdate,
                    inviteInput = inviteInput,
                    onInviteChange = { inviteInput = it },
                    pairingBusy = pairingBusy,
                    updateBusy = updateBusy,
                    noticeText = noticeText,
                    onPair = { pairFromInput(inviteInput) },
                    onStart = { NodeForegroundService.start(this) },
                    onStop = { NodeForegroundService.stop(this) },
                    onCallDuq = { startVoiceCall() },
                    onHangUp = { NodeForegroundService.hangUp(this) },
                    onAcceptCall = { acceptIncomingCall() },
                    onDeclineCall = { NodeForegroundService.declineCall(this) },
                    onToggleMute = { NodeForegroundService.toggleMute(this) },
                    onToggleSpeaker = { NodeForegroundService.toggleSpeaker(this) },
                    onCheckUpdate = { checkUpdate() },
                    onUnpair = { unpair() },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val pendingApk = pendingInstallApk
        if (pendingApk != null && pendingApk.isFile && packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = null
            noticeText = "Installing update..."
            startActivity(updater.installIntent(this, pendingApk))
            return
        }
        refreshUpdateBannerSilently()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    @Composable
    private fun KeepScreenAwakeDuringCall(callActive: Boolean) {
        DisposableEffect(callActive) {
            if (callActive) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            onDispose {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == ACTION_ACCEPT_INCOMING_CALL ||
            intent.getBooleanExtra(EXTRA_ACCEPT_INCOMING_CALL, false)
        ) {
            intent.removeExtra(EXTRA_ACCEPT_INCOMING_CALL)
            acceptIncomingCall()
            return
        }
        val data = intent.data ?: return
        if (data.scheme == "duq" && data.host == "pair") {
            val raw = data.toString()
            inviteInput = raw
            pairFromInput(raw)
        }
    }

    private fun requestRuntimePermissions() {
        val needed = mutableListOf<String>()
        if (!hasRecordAudioPermission()) {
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

    private fun startVoiceCall() {
        if (credsState == null) return
        if (!hasRecordAudioPermission()) {
            pendingCallAfterPermission = true
            noticeText = "Grant microphone access to start voice call"
            permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            return
        }
        noticeText = ""
        NodeForegroundService.pushToTalk(this)
    }

    private fun acceptIncomingCall() {
        if (credsState == null) return
        if (!hasRecordAudioPermission()) {
            pendingAcceptAfterPermission = true
            noticeText = "Grant microphone access to accept voice call"
            permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            return
        }
        noticeText = ""
        NodeForegroundService.acceptCall(this)
    }

    private fun pairFromInput(raw: String) {
        if (raw.isBlank() || pairingBusy) return
        pairingBusy = true
        noticeText = "Pairing..."
        lifecycleScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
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
                    NodeConfigStore(this@MainActivity).save(saved)
                    saved
                }
            }
            pairingBusy = false
            result.onSuccess { saved ->
                credsState = saved
                inviteInput = ""
                noticeText = "Paired ${saved.name}"
                NodeForegroundService.start(this@MainActivity)
            }.onFailure { err ->
                noticeText = err.message ?: "Pairing failed"
            }
        }
    }

    private fun refreshUpdateBannerSilently() {
        if (updateBusy) return
        lifecycleScope.launch {
            val manifest = runCatching {
                withContext(Dispatchers.IO) { updater.fetchManifest() }
            }.getOrNull() ?: return@launch
            availableUpdate = manifest.takeIf {
                updater.isUpdateAvailable(it, BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME)
            }
        }
    }

    private fun checkUpdate() {
        if (updateBusy) return
        updateBusy = true
        noticeText = "Checking for updates..."
        lifecycleScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val manifest = updater.fetchManifest()
                    if (!updater.isUpdateAvailable(manifest, BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME)) {
                        null
                    } else {
                        updater.downloadAndVerify(cacheDir, manifest)
                    }
                }
            }
            updateBusy = false
            result.onSuccess { apkFile ->
                if (apkFile == null) {
                    availableUpdate = null
                    noticeText = "Already up to date"
                } else {
                    availableUpdate = null
                    installApkWithPreflight(apkFile)
                }
            }.onFailure { err ->
                val errMsg = err.message ?: "Update failed"
                noticeText = errMsg
                NodeForegroundService.reportClientError(this@MainActivity, "apk update: $errMsg")
            }
        }
    }

    private fun installApkWithPreflight(apkFile: File) {
        if (!packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = apkFile
            noticeText = "Allow installing updates from Duq Node"
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName"),
                ),
            )
            return
        }
        pendingInstallApk = null
        noticeText = "Installing update..."
        startActivity(updater.installIntent(this, apkFile))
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
    availableUpdate: ReleaseManifest?,
    inviteInput: String,
    onInviteChange: (String) -> Unit,
    pairingBusy: Boolean,
    updateBusy: Boolean,
    noticeText: String,
    onPair: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onCallDuq: () -> Unit,
    onHangUp: () -> Unit,
    onAcceptCall: () -> Unit,
    onDeclineCall: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    onCheckUpdate: () -> Unit,
    onUnpair: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DuqColors.Bg)
            .systemBarsPadding()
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

        if (availableUpdate != null) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = DuqColors.YellowSoft),
                border = BorderStroke(1.dp, DuqColors.Yellow),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Update available",
                            color = DuqColors.Text,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "build #${availableUpdate.versionCode} (${availableUpdate.versionName.take(8)})",
                            color = DuqColors.Muted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                        )
                    }
                    Button(
                        onClick = onCheckUpdate,
                        enabled = !updateBusy,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = DuqColors.Yellow,
                            contentColor = DuqColors.OnYellow,
                        ),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text(if (updateBusy) "Updating..." else "Update now", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        if (creds == null) {
            SurfaceCard {
                SectionLabel("PAIR THIS ANDROID DEVICE")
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
                    colors = ButtonDefaults.buttonColors(
                        containerColor = DuqColors.Yellow,
                        contentColor = DuqColors.OnYellow,
                    ),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text(if (pairingBusy) "Pairing..." else "Pair node", fontWeight = FontWeight.SemiBold)
                }
            }
        } else {
            VoiceCard(
                runtime = runtime,
                onCallDuq = onCallDuq,
                onHangUp = onHangUp,
                onAcceptCall = onAcceptCall,
                onDeclineCall = onDeclineCall,
                onToggleMute = onToggleMute,
                onToggleSpeaker = onToggleSpeaker,
            )

            SurfaceCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionLabel("NODE")
                    Text(
                        text = "android-${BuildConfig.VERSION_NAME.take(8)}",
                        color = DuqColors.Muted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text("id: ${creds.name}", color = DuqColors.Text, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                Text("core: ${creds.coreAddr}", color = DuqColors.Muted, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                if (runtime.error.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(runtime.error, color = DuqColors.Danger, fontSize = 13.sp)
                }
                Spacer(Modifier.height(12.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = if (runtime.running) onStop else onStart,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, DuqColors.BorderStrong),
                    ) {
                        Text(if (runtime.running) "Stop tunnel" else "Start tunnel", color = DuqColors.Text)
                    }
                    OutlinedButton(
                        onClick = onCheckUpdate,
                        enabled = !updateBusy,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, DuqColors.BorderStrong),
                    ) {
                        Text(if (updateBusy) "Updating..." else "Update APK", color = DuqColors.Text)
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onUnpair,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, DuqColors.DangerSoft),
                ) {
                    Text("Unpair device", color = DuqColors.Danger)
                }
            }
        }

        if (noticeText.isNotBlank()) {
            Text(noticeText, color = DuqColors.Muted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun VoiceCard(
    runtime: NodeRuntimeState,
    onCallDuq: () -> Unit,
    onHangUp: () -> Unit,
    onAcceptCall: () -> Unit,
    onDeclineCall: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
) {
    SurfaceCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionLabel("VOICE")
            PhaseBadge(
                phase = runtime.phase,
                callActive = runtime.callActive,
                muted = runtime.muted,
            )
        }

        if (runtime.statusText.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = runtime.statusText,
                color = DuqColors.Muted,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
            )
        }

        Spacer(Modifier.height(10.dp))
        MicLevelBar(
            rms = runtime.micLevel,
            callActive = runtime.callActive,
            muted = runtime.muted,
        )

        Spacer(Modifier.height(12.dp))
        val isRinging = runtime.phase.equals("ringing", ignoreCase = true) && !runtime.callActive
        if (isRinging) {
            val prompt = runtime.statusText.ifBlank {
                runtime.assistantText.ifBlank { "Incoming voice call from Duq" }
            }
            Text(
                text = prompt,
                color = DuqColors.Text,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onAcceptCall,
                    modifier = Modifier.weight(1f).height(48.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = DuqColors.Ok,
                        contentColor = DuqColors.OnYellow,
                    ),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text(
                        text = "Accept",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Button(
                    onClick = onDeclineCall,
                    modifier = Modifier.weight(1f).height(48.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = DuqColors.Danger,
                        contentColor = DuqColors.Text,
                    ),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text(
                        text = "Decline",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        } else {
            Button(
                onClick = if (runtime.callActive) onHangUp else onCallDuq,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (runtime.callActive) DuqColors.Danger else DuqColors.Yellow,
                    contentColor = if (runtime.callActive) DuqColors.Text else DuqColors.OnYellow,
                ),
                shape = RoundedCornerShape(10.dp),
            ) {
                Text(
                    text = if (runtime.callActive) "Hang up" else "Call Duq",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = onToggleMute,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(
                    1.dp,
                    if (runtime.muted) DuqColors.Danger else DuqColors.BorderStrong,
                ),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (runtime.muted) DuqColors.DangerSoft else DuqColors.Surface,
                ),
            ) {
                Text(
                    text = if (runtime.muted) "Muted" else "Mute",
                    color = if (runtime.muted) DuqColors.Danger else DuqColors.Text,
                    fontWeight = FontWeight.Medium,
                )
            }
            OutlinedButton(
                onClick = onToggleSpeaker,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(
                    1.dp,
                    if (runtime.speakerphone) DuqColors.Yellow else DuqColors.BorderStrong,
                ),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (runtime.speakerphone) DuqColors.YellowSoft else DuqColors.Surface,
                ),
            ) {
                Text(
                    text = if (runtime.speakerphone) "Speaker" else "Earpiece",
                    color = if (runtime.speakerphone) DuqColors.Yellow else DuqColors.Text,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        if (runtime.userText.isNotBlank() || runtime.assistantText.isNotBlank()) {
            Spacer(Modifier.height(12.dp))
            TranscriptBox(
                userText = runtime.userText,
                assistantText = runtime.assistantText,
            )
        }
    }
}

@Composable
private fun MicLevelBar(
    rms: Float,
    callActive: Boolean,
    muted: Boolean,
) {
    val target = normalizeMicMeter(rms = rms, callActive = callActive, muted = muted)
    val level by animateFloatAsState(
        targetValue = target,
        animationSpec = tween(durationMillis = 80),
        label = "micLevel",
    )
    val barColor = when {
        muted -> DuqColors.Danger
        level > 0.02f -> DuqColors.Ok
        callActive -> DuqColors.Yellow
        else -> DuqColors.Muted
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = when {
                    !callActive -> "mic standby"
                    muted -> "mic muted"
                    else -> "mic live"
                },
                color = DuqColors.Muted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
            Text(
                text = "${(level * 100).toInt()}%",
                color = DuqColors.Muted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(DuqColors.Elevated),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(fraction = level.coerceIn(0f, 1f))
                    .clip(RoundedCornerShape(999.dp))
                    .background(barColor),
            )
        }
    }
}

@Composable
private fun TranscriptBox(
    userText: String,
    assistantText: String,
) {
    val scrollState = rememberScrollState()
    LaunchedEffect(userText, assistantText) {
        scrollState.animateScrollTo(scrollState.maxValue)
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 220.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(DuqColors.Elevated)
            .border(1.dp, DuqColors.Border, RoundedCornerShape(10.dp))
            .verticalScroll(scrollState)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (userText.isNotBlank()) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "YOU",
                    color = DuqColors.Muted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                )
                Text(
                    text = userText,
                    color = DuqColors.Muted,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
            }
        }
        if (assistantText.isNotBlank()) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "DUQ",
                    color = DuqColors.Yellow,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                )
                Text(
                    text = assistantText,
                    color = DuqColors.Text,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                )
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        color = DuqColors.Muted,
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        letterSpacing = 0.8.sp,
    )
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
private fun PhaseBadge(
    phase: String,
    callActive: Boolean,
    muted: Boolean,
) {
    val lowerPhase = phase.lowercase()
    val normalized = when {
        lowerPhase == "ringing" -> "ringing"
        !callActive -> "idle"
        else -> lowerPhase.ifBlank { "listening" }
    }
    val (bgColor, dotColor, label) = when {
        callActive && muted && normalized == "listening" ->
            Triple(DuqColors.DangerSoft, DuqColors.Danger, "muted")
        normalized == "ringing" ->
            Triple(DuqColors.YellowSoft, DuqColors.Yellow, "ringing")
        normalized == "listening" ->
            Triple(DuqColors.OkSoft, DuqColors.Ok, "listening")
        normalized == "thinking" ->
            Triple(DuqColors.YellowSoft, DuqColors.Yellow, "thinking")
        normalized == "speaking" ->
            Triple(DuqColors.YellowSoft, DuqColors.Yellow, "speaking")
        else ->
            Triple(DuqColors.Elevated, DuqColors.Muted, "idle")
    }
    Row(
        modifier = Modifier
            .background(bgColor, RoundedCornerShape(8.dp))
            .border(1.dp, DuqColors.Border, RoundedCornerShape(8.dp))
            .padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(modifier = Modifier.size(7.dp).background(dotColor, CircleShape))
        Text(label, color = DuqColors.Text, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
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
