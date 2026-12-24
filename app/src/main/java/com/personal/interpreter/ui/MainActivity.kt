package com.personal.interpreter.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.personal.interpreter.data.AudioInputMode
import com.personal.interpreter.data.LiveCaptionState
import com.personal.interpreter.data.TranscriptStorage
import com.personal.interpreter.data.TranslationEngine
import com.personal.interpreter.data.TranslationItem
import com.personal.interpreter.overlay.FloatingCaptionService
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {

    private val viewModel: MainViewModel by viewModels()
    private var textToSpeech: TextToSpeech? = null
    private var isTtsReady = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true ||
            hasPermission(Manifest.permission.RECORD_AUDIO)

        if (micGranted) {
            if (viewModel.captionState.value.mode == AudioInputMode.MIC) {
                viewModel.startMicListening()
            } else {
                requestMediaProjection()
            }
        } else {
            Toast.makeText(this, "กรุณาอนุญาตสิทธิ์ไมโครโฟนเพื่อใช้งาน", Toast.LENGTH_LONG).show()
        }
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            viewModel.startSystemAudioListening(result.resultCode, result.data!!)
        } else {
            Toast.makeText(this, "ยกเลิกการดักจับเสียงระบบ", Toast.LENGTH_SHORT).show()
        }
    }

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Settings.canDrawOverlays(this)) {
            startFloatingPopupService()
        } else {
            Toast.makeText(this, "กรุณาอนุญาต 'แสดงทับแอปอื่น' เพื่อเปิดโหมด Popup", Toast.LENGTH_LONG).show()
        }
    }

    private val saveFileLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val content = viewModel.exportTranscriptForFile()
        if (content.isBlank()) {
            Toast.makeText(this, "ยังไม่มีข้อความให้บันทึก", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        runCatching {
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
            }
        }.onSuccess {
            Toast.makeText(this, "บันทึกไฟล์บทสนทนาเรียบร้อยแล้ว", Toast.LENGTH_LONG).show()
        }.onFailure { e ->
            Toast.makeText(this, "บันทึกไฟล์ไม่สำเร็จ: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Always keep screen awake while Live Interpreter is open
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        textToSpeech = TextToSpeech(this, this)

        setContent {
            MaterialTheme {
                val items by viewModel.items.collectAsState()
                val captionState by viewModel.captionState.collectAsState()
                val preferredEngine by viewModel.preferredEngine.collectAsState()
                val geminiApiKey by viewModel.geminiApiKey.collectAsState()
                val livePartialTranslate by viewModel.livePartialTranslate.collectAsState()
                val micBoostEnabled by viewModel.micBoostEnabled.collectAsState()

                var showSettingsDialog by remember { mutableStateOf(false) }

                InterpreterScreen(
                    items = items,
                    captionState = captionState,
                    onSelectMode = { mode ->
                        viewModel.selectInputMode(mode)
                    },
                    onPrimaryControlClick = {
                        handlePrimaryControlClick(captionState)
                    },
                    onStopClearClick = {
                        stopFloatingPopupService()
                        viewModel.stopAndClear(clearHistory = true)
                    },
                    onTogglePopupClick = {
                        toggleFloatingPopup(captionState.isPopupVisible)
                    },
                    onSaveFileClick = {
                        handleSaveTranscriptToFile()
                    },
                    onCopyTranscriptClick = {
                        copyTranscriptToClipboard()
                    },
                    onOpenSettingsClick = {
                        showSettingsDialog = true
                    },
                    onSpeakThai = { text ->
                        speakThai(text)
                    }
                )

                if (showSettingsDialog) {
                    SettingsDialog(
                        currentEngine = preferredEngine,
                        currentApiKey = geminiApiKey,
                        currentLivePartial = livePartialTranslate,
                        currentMicBoost = micBoostEnabled,
                        onDismiss = { showSettingsDialog = false },
                        onSave = { engine, key, livePartial, micBoost ->
                            viewModel.updateSettings(engine, key, livePartial, micBoost)
                            showSettingsDialog = false
                            Toast.makeText(this, "บันทึกการตั้งค่าแล้ว", Toast.LENGTH_SHORT).show()
                        }
                    )
                }
            }
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val res = textToSpeech?.setLanguage(Locale("th", "TH"))
            isTtsReady = res != TextToSpeech.LANG_MISSING_DATA &&
                res != TextToSpeech.LANG_NOT_SUPPORTED
        }
    }

    private fun handlePrimaryControlClick(state: LiveCaptionState) {
        if (state.isListening) {
            viewModel.togglePauseOrStart()
            return
        }

        val requiredPermissions = buildList {
            if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (requiredPermissions.isNotEmpty()) {
            permissionLauncher.launch(requiredPermissions.toTypedArray())
            return
        }

        if (state.mode == AudioInputMode.MIC) {
            viewModel.startMicListening()
        } else {
            requestMediaProjection()
        }
    }

    private fun requestMediaProjection() {
        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun toggleFloatingPopup(isCurrentlyVisible: Boolean) {
        if (isCurrentlyVisible) {
            stopFloatingPopupService()
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "กรุณาเปิดสิทธิ์ 'แสดงทับแอปอื่น' ให้ Live Interpreter",
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermissionLauncher.launch(intent)
            return
        }

        startFloatingPopupService()
    }

    private fun startFloatingPopupService() {
        val intent = Intent(this, FloatingCaptionService::class.java).apply {
            action = FloatingCaptionService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopFloatingPopupService() {
        val intent = Intent(this, FloatingCaptionService::class.java).apply {
            action = FloatingCaptionService.ACTION_STOP
        }
        runCatching { startService(intent) }
    }

    private fun handleSaveTranscriptToFile() {
        if (viewModel.items.value.isEmpty()) {
            Toast.makeText(this, "ยังไม่มีบทสนทนาให้บันทึกเป็นไฟล์", Toast.LENGTH_SHORT).show()
            return
        }
        saveFileLauncher.launch(TranscriptStorage.suggestFileName())
    }

    private fun copyTranscriptToClipboard() {
        val transcript = viewModel.exportTranscriptForClipboard()
        if (transcript.isBlank()) {
            Toast.makeText(this, "ยังไม่มีข้อความให้คัดลอก", Toast.LENGTH_SHORT).show()
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Live Interpreter Transcript", transcript))
        Toast.makeText(this, "คัดลอกบทสนทนาทั้งหมดแล้ว", Toast.LENGTH_SHORT).show()
    }

    private fun speakThai(text: String) {
        if (!isTtsReady) {
            Toast.makeText(this, "ระบบอ่านออกเสียงภาษาไทยยังไม่พร้อม", Toast.LENGTH_SHORT).show()
            return
        }
        textToSpeech?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "tts_${System.currentTimeMillis()}")
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    override fun onDestroy() {
        textToSpeech?.stop()
        textToSpeech?.shutdown()
        super.onDestroy()
    }
}

@Composable
private fun InterpreterScreen(
    items: List<TranslationItem>,
    captionState: LiveCaptionState,
    onSelectMode: (AudioInputMode) -> Unit,
    onPrimaryControlClick: () -> Unit,
    onStopClearClick: () -> Unit,
    onTogglePopupClick: () -> Unit,
    onSaveFileClick: () -> Unit,
    onCopyTranscriptClick: () -> Unit,
    onOpenSettingsClick: () -> Unit,
    onSpeakThai: (String) -> Unit
) {
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()

    val isNearBottom by remember {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val total = layoutInfo.totalItemsCount
            if (total <= 3) {
                true
            } else {
                val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                lastVisible >= total - 3
            }
        }
    }

    LaunchedEffect(items.size, captionState.partialEnglish) {
        if (items.isNotEmpty() && isNearBottom) {
            listState.animateScrollToItem(items.size)
        }
    }

    val backgroundBrush = Brush.verticalGradient(
        colorStops = arrayOf(
            0.0f to Color.White,
            0.70f to Color(0xFFF8FBFF),
            0.88f to Color(0xFFE0F2FE),
            1.0f to Color(0xFFD1FAE5)
        )
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(backgroundBrush)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            TopInterpreterHeader(
                captionState = captionState,
                onSelectMode = onSelectMode,
                onTogglePopupClick = onTogglePopupClick,
                onSaveFileClick = onSaveFileClick,
                onCopyTranscriptClick = onCopyTranscriptClick,
                onOpenSettingsClick = onOpenSettingsClick
            )

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (items.isEmpty() && captionState.partialEnglish.isBlank()) {
                    item(key = "empty_hint") {
                        EmptyWelcomeCard(mode = captionState.mode)
                    }
                }

                items(items, key = { it.id }) { item ->
                    TranslationCard(
                        item = item,
                        onSpeakClick = { onSpeakThai(item.translatedText) }
                    )
                }

                item(key = "live_partial_card") {
                    if (captionState.partialEnglish.isNotBlank() || captionState.isListening) {
                        LivePartialCard(captionState = captionState)
                    }
                }

                item(key = "bottom_spacer") {
                    Spacer(modifier = Modifier.height(108.dp))
                }
            }
        }

        if (!isNearBottom && items.isNotEmpty()) {
            Surface(
                onClick = {
                    coroutineScope.launch {
                        listState.animateScrollToItem(items.size)
                    }
                },
                shape = RoundedCornerShape(20.dp),
                color = Color(0xFF111827).copy(alpha = 0.88f),
                shadowElevation = 4.dp,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(bottom = 100.dp, end = 20.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ArrowDownward,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("ล่าสุด", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        BottomControlBar(
            captionState = captionState,
            onPrimaryControlClick = onPrimaryControlClick,
            onStopClearClick = onStopClearClick,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(bottom = 20.dp, start = 24.dp, end = 24.dp)
        )
    }
}

@Composable
private fun TopInterpreterHeader(
    captionState: LiveCaptionState,
    onSelectMode: (AudioInputMode) -> Unit,
    onTogglePopupClick: () -> Unit,
    onSaveFileClick: () -> Unit,
    onCopyTranscriptClick: () -> Unit,
    onOpenSettingsClick: () -> Unit
) {
    val animatedLevel by animateFloatAsState(
        targetValue = if (captionState.isListening && !captionState.isPaused) captionState.audioLevel else 0f,
        animationSpec = tween(durationMillis = 120),
        label = "audio_level"
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.White.copy(alpha = 0.95f))
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Live Interpreter",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF111827)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Color(0xFFECFDF5)
                    ) {
                        Text(
                            text = "v2.1 Neural",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF059669),
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                        )
                    }
                }
                Text(
                    text = captionState.statusMessage,
                    fontSize = 12.sp,
                    color = if (captionState.isListening && !captionState.isPaused) {
                        Color(0xFF1A56DB)
                    } else {
                        Color(0xFF6B7280)
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Surface(
                onClick = onTogglePopupClick,
                shape = RoundedCornerShape(20.dp),
                color = if (captionState.isPopupVisible) Color(0xFF1A56DB) else Color(0xFFEFF6FF)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PictureInPictureAlt,
                        contentDescription = "Popup Mode",
                        tint = if (captionState.isPopupVisible) Color.White else Color(0xFF1A56DB),
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (captionState.isPopupVisible) "ปิด Popup" else "Popup วิดีโอ",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (captionState.isPopupVisible) Color.White else Color(0xFF1A56DB)
                    )
                }
            }

            IconButton(onClick = onSaveFileClick) {
                Icon(
                    imageVector = Icons.Rounded.Save,
                    contentDescription = "บันทึกเป็นไฟล์ .txt",
                    tint = Color(0xFF4B5563)
                )
            }

            IconButton(onClick = onCopyTranscriptClick) {
                Icon(
                    imageVector = Icons.Rounded.ContentCopy,
                    contentDescription = "คัดลอกบทสนทนา",
                    tint = Color(0xFF4B5563)
                )
            }

            IconButton(onClick = onOpenSettingsClick) {
                Icon(
                    imageVector = Icons.Rounded.Settings,
                    contentDescription = "ตั้งค่า",
                    tint = Color(0xFF4B5563)
                )
            }
        }

        if (captionState.isListening && !captionState.isPaused) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "สัญญาณเสียง",
                    fontSize = 11.sp,
                    color = Color(0xFF6B7280)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(Color(0xFFE5E7EB))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(animatedLevel.coerceIn(0.03f, 1f))
                            .clip(RoundedCornerShape(3.dp))
                            .background(
                                Brush.horizontalGradient(
                                    listOf(Color(0xFF3B82F6), Color(0xFF10B981))
                                )
                            )
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xFFF3F4F6))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            ModeSegmentButton(
                label = "ไมค์ (ประชุม / ลำโพง)",
                icon = Icons.Rounded.Mic,
                selected = captionState.mode == AudioInputMode.MIC,
                onClick = { onSelectMode(AudioInputMode.MIC) },
                modifier = Modifier.weight(1f)
            )
            ModeSegmentButton(
                label = "เสียงระบบ (YouTube)",
                icon = Icons.Rounded.GraphicEq,
                selected = captionState.mode == AudioInputMode.SYSTEM_AUDIO,
                onClick = { onSelectMode(AudioInputMode.SYSTEM_AUDIO) },
                modifier = Modifier.weight(1f)
            )
        }
    }
    HorizontalDivider(color = Color(0xFFE5E7EB))
}

@Composable
private fun ModeSegmentButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = if (selected) Color.White else Color.Transparent,
        shadowElevation = if (selected) 2.dp else 0.dp
    ) {
        Row(
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) Color(0xFF1A56DB) else Color(0xFF6B7280),
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = label,
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) Color(0xFF1A56DB) else Color(0xFF6B7280),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun EmptyWelcomeCard(mode: AudioInputMode) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White.copy(alpha = 0.92f)),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Text(
                text = "Live Interpreter v2.1 — รับเสียงชัด ไร้เสียงบี๊บ",
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFF111827)
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = if (mode == AudioInputMode.MIC) {
                    "ใช้โมเดล Neural Streaming ASR บนเครื่องโดยตรง + สายแปลสำรอง 4 ชั้น (Google ➔ Microsoft ➔ MyMemory) บันทึกเป็นไฟล์ .txt ได้ และเซฟอัตโนมัติกันข้อความหาย"
                } else {
                    "โหมดเสียงระบบสำหรับดู YouTube (ใส่หูฟังได้): กด ▶ แล้วเปิด 'Popup วิดีโอ' ลากมุมขวาล่าง (◢) ย่อ-ขยายเพื่อดูหลายข้อความและเลื่อนย้อนอ่านได้เลย"
                },
                fontSize = 14.sp,
                color = Color(0xFF6B7280),
                lineHeight = 20.sp
            )
        }
    }
}

@Composable
private fun TranslationCard(
    item: TranslationItem,
    onSpeakClick: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.originalText,
                    fontSize = 14.sp,
                    color = Color(0xFF4B5563),
                    lineHeight = 20.sp
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = item.translatedText,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (item.isTranslating) Color(0xFF93C5FD) else Color(0xFF1A56DB),
                    lineHeight = 26.sp
                )
                if (item.engineUsed.isNotBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = item.engineUsed,
                        fontSize = 11.sp,
                        color = Color(0xFF9CA3AF)
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            IconButton(
                onClick = onSpeakClick,
                enabled = !item.isTranslating && item.translatedText.isNotBlank(),
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(Color(0xFFEFF6FF))
            ) {
                Icon(
                    imageVector = Icons.Rounded.VolumeUp,
                    contentDescription = "ฟังเสียงอ่านภาษาไทย",
                    tint = Color(0xFF1A56DB)
                )
            }
        }
    }
}

@Composable
private fun LivePartialCard(captionState: LiveCaptionState) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFFF3F8FF)),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 14.dp)
        ) {
            Text(
                text = when {
                    captionState.isModelLoading -> "กำลังโหลดโมเดลเสียง Neural ASR..."
                    captionState.partialEnglish.isNotBlank() -> captionState.partialEnglish
                    captionState.isPaused -> "หยุดฟังชั่วคราว"
                    else -> "กำลังฟังเสียงพูดภาษาอังกฤษ (ไร้เสียงบี๊บ)..."
                },
                fontSize = 15.sp,
                color = Color(0xFF4B5563),
                lineHeight = 22.sp
            )
            if (captionState.partialThai.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = captionState.partialThai,
                    fontSize = 17.sp,
                    color = Color(0xFF2563EB),
                    lineHeight = 24.sp
                )
            }
        }
    }
}

@Composable
private fun BottomControlBar(
    captionState: LiveCaptionState,
    onPrimaryControlClick: () -> Unit,
    onStopClearClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            onClick = onPrimaryControlClick,
            enabled = !captionState.isModelLoading,
            shape = CircleShape,
            color = when {
                !captionState.isListening -> Color(0xFF1A56DB)
                captionState.isPaused -> Color(0xFF059669)
                else -> Color(0xFF1A56DB)
            },
            shadowElevation = 6.dp,
            modifier = Modifier.size(68.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                if (captionState.isModelLoading) {
                    CircularProgressIndicator(
                        color = Color.White,
                        strokeWidth = 3.dp,
                        modifier = Modifier.size(28.dp)
                    )
                } else {
                    Icon(
                        imageVector = if (captionState.isListening && !captionState.isPaused) {
                            Icons.Rounded.Pause
                        } else {
                            Icons.Rounded.PlayArrow
                        },
                        contentDescription = "Start / Pause / Resume",
                        tint = Color.White,
                        modifier = Modifier.size(34.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.width(24.dp))

        Surface(
            onClick = onStopClearClick,
            shape = CircleShape,
            color = Color.White,
            shadowElevation = 4.dp,
            modifier = Modifier.size(60.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = if (captionState.isListening) Icons.Rounded.Stop else Icons.Rounded.Close,
                    contentDescription = "Stop / Clear",
                    tint = Color(0xFFDC2626),
                    modifier = Modifier.size(28.dp)
                )
            }
        }
    }
}

@Composable
private fun SettingsDialog(
    currentEngine: TranslationEngine,
    currentApiKey: String,
    currentLivePartial: Boolean,
    currentMicBoost: Boolean,
    onDismiss: () -> Unit,
    onSave: (TranslationEngine, String, Boolean, Boolean) -> Unit
) {
    var selectedEngine by remember { mutableStateOf(currentEngine) }
    var apiKeyText by remember { mutableStateOf(currentApiKey) }
    var livePartial by remember { mutableStateOf(currentLivePartial) }
    var micBoost by remember { mutableStateOf(currentMicBoost) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(text = "ตั้งค่าระบบแปลและรับเสียง (v2.1)", fontWeight = FontWeight.Bold)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "ตัวแปลภาษาหลัก (มีสำรองอัตโนมัติ 4 ชั้น)",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selectedEngine = TranslationEngine.GOOGLE_TRANSLATE }
                ) {
                    RadioButton(
                        selected = selectedEngine == TranslationEngine.GOOGLE_TRANSLATE,
                        onClick = { selectedEngine = TranslationEngine.GOOGLE_TRANSLATE }
                    )
                    Column {
                        Text("Google Translate ➔ Microsoft (แนะนำ)", fontWeight = FontWeight.Medium)
                        Text("ฟรี ไม่ต้องใส่คีย์ สำรองต่อด้วย Microsoft & MyMemory", fontSize = 12.sp, color = Color.Gray)
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selectedEngine = TranslationEngine.MICROSOFT_TRANSLATOR }
                ) {
                    RadioButton(
                        selected = selectedEngine == TranslationEngine.MICROSOFT_TRANSLATOR,
                        onClick = { selectedEngine = TranslationEngine.MICROSOFT_TRANSLATOR }
                    )
                    Column {
                        Text("Microsoft Translator เป็นหลัก", fontWeight = FontWeight.Medium)
                        Text("ฟรี ไม่ต้องใส่คีย์ สำรองต่อด้วย Google & MyMemory", fontSize = 12.sp, color = Color.Gray)
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selectedEngine = TranslationEngine.GEMINI_FLASH }
                ) {
                    RadioButton(
                        selected = selectedEngine == TranslationEngine.GEMINI_FLASH,
                        onClick = { selectedEngine = TranslationEngine.GEMINI_FLASH }
                    )
                    Column {
                        Text("Gemini 2.5 Flash (+ Fallback 4 ชั้น)", fontWeight = FontWeight.Medium)
                        Text("แปลศัพท์ IT สละสลวย พร้อมบริบท 1 ประโยค", fontSize = 12.sp, color = Color.Gray)
                    }
                }

                OutlinedTextField(
                    value = apiKeyText,
                    onValueChange = { apiKeyText = it },
                    label = { Text("Gemini API Key (ไม่บังคับ)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("ขยายเสียงไมค์อัตโนมัติ (AGC)", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        Text("ช่วยให้จับเสียงลำโพง/คนพูดไกลๆ ได้ชัดขึ้น", fontSize = 12.sp, color = Color.Gray)
                    }
                    Switch(checked = micBoost, onCheckedChange = { micBoost = it })
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("แปลสดระหว่างพูด", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        Text("แสดงคำแปลไทยไหลตามทีละคำ", fontSize = 12.sp, color = Color.Gray)
                    }
                    Switch(checked = livePartial, onCheckedChange = { livePartial = it })
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(selectedEngine, apiKeyText, livePartial, micBoost)
            }) {
                Text("บันทึก")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("ยกเลิก")
            }
        }
    )
}
