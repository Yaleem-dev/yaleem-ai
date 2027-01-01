package com.yaleem.ai.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yaleem.ai.core.VoiceController
import com.yaleem.ai.ui.theme.YaleemGold
import com.yaleem.ai.ui.theme.MidnightNavy
import com.yaleem.ai.ui.theme.MidnightNavyDeep
import com.yaleem.ai.ui.theme.SurfaceNavy
import com.yaleem.ai.ui.theme.SurfaceNavyHigh
import com.yaleem.ai.ui.theme.TextMuted
import com.yaleem.ai.ui.theme.TextPrimary
import com.yaleem.ai.ui.theme.WarnAmber
import com.yaleem.ai.ui.theme.YaleemGold
import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class Tab(val label: String) { CHAT("Chat"), MEMORY("Memory"), KEYS("Keys") }

@Composable
fun YaleemRoot(vm: YaleemViewModel) {
    var tab by remember { mutableStateOf(Tab.CHAT) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MidnightNavy)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
    ) {
        Header(vm)
        TabBar(tab) { tab = it }
        Box(modifier = Modifier.fillMaxSize()) {
            when (tab) {
                Tab.CHAT -> ChatTab(vm)
                Tab.MEMORY -> MemoryTab(vm)
                Tab.KEYS -> KeysTab(vm)
            }
        }
    }
}

@Composable
private fun Header(vm: YaleemViewModel) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "YALEEM",
                color = YaleemGold,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 4.sp
            )
            Text(
                text = "personal AI OS",
                color = TextMuted,
                fontSize = 11.sp,
                letterSpacing = 1.sp
            )
        }
        Row(
            modifier = Modifier
                .border(1.dp, if (vm.online) YaleemGold else WarnAmber, CircleShape)
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(if (vm.online) YaleemGold else WarnAmber, CircleShape)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = if (vm.online) "online" else "offline",
                color = if (vm.online) YaleemGold else WarnAmber,
                fontSize = 11.sp
            )
        }
    }
}

@Composable
private fun TabBar(tab: Tab, onSelect: (Tab) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .background(SurfaceNavy, RoundedCornerShape(14.dp))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Tab.entries.forEach { entry ->
            val selected = entry == tab
            Box(
                modifier = Modifier
                    .weight(1f)
                    .background(
                        if (selected) YaleemGold else Color.Transparent,
                        RoundedCornerShape(11.dp)
                    )
                    .clickable { onSelect(entry) }
                    .padding(vertical = 9.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = entry.label,
                    color = if (selected) MidnightNavyDeep else TextMuted,
                    fontSize = 13.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                )
            }
        }
    }
}

// ------------------------------------------------------------------------- Chat

@Composable
private fun ChatTab(vm: YaleemViewModel) {
    val listState = rememberLazyListState()
    var input by remember { mutableStateOf("") }
    val context = LocalContext.current
    val micPermission = rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) vm.toggleVoiceNote() }

    LaunchedEffect(vm.messages.size) {
        if (vm.messages.isNotEmpty()) {
            listState.animateScrollToItem(vm.messages.size - 1)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 16.dp)
        ) {
            items(vm.messages, key = { it.id }) { message ->
                MessageBubble(message)
            }
            if (vm.busy) {
                item {
                    Text(
                        text = "Yaleem is working…",
                        color = TextMuted,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(start = 8.dp)
                    )
                }
            }
        }

        vm.pendingRetry?.let {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .background(SurfaceNavyHigh, RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (vm.dataPromptBusy) "Switching data on…" else "Parked — needs data",
                    color = WarnAmber,
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = { vm.enableDataAndRetry() },
                    enabled = !vm.dataPromptBusy
                ) {
                    Text("Turn on data", color = YaleemGold, fontSize = 13.sp)
                }
                TextButton(onClick = { vm.clearParked() }) {
                    Text("Cancel", color = TextMuted, fontSize = 13.sp)
                }
            }
        }

        if (vm.recording || vm.voiceNotePath != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (vm.recording) {
                    Text(
                        text = "● REC " + "%d:%02d".format(vm.recordSeconds / 60, vm.recordSeconds % 60),
                        color = WarnAmber,
                        fontSize = 13.sp,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                    )
                    Spacer(Modifier.width(10.dp))
                    Box(
                        modifier = Modifier
                            .width((6 + 140 * vm.recordLevel).dp)
                            .height(6.dp)
                            .background(YaleemGold, RoundedCornerShape(3.dp))
                    )
                } else {
                    Text(
                        text = "Voice note saved",
                        color = TextMuted,
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { vm.playVoiceNote() }) {
                        Text("Play", color = YaleemGold, fontSize = 13.sp)
                    }
                    TextButton(onClick = { vm.stopPlayback() }) {
                        Text("Stop", color = TextMuted, fontSize = 13.sp)
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .background(SurfaceNavy, RoundedCornerShape(16.dp))
                .padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (granted) vm.toggleVoiceNote() else micPermission.launch(Manifest.permission.RECORD_AUDIO)
            }) {
                Text(
                    if (vm.recording) "■" else "🎙",
                    fontSize = 18.sp,
                    color = if (vm.recording) WarnAmber else YaleemGold
                )
            }
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("Type a command, or just talk to me", color = TextMuted, fontSize = 14.sp) },
                singleLine = true,
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 15.sp, color = TextPrimary),
                shape = RoundedCornerShape(12.dp)
            )
            Spacer(Modifier.width(8.dp))
            if (vm.busy) {
                Button(
                    onClick = { vm.stop() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = WarnAmber,
                        contentColor = MidnightNavyDeep
                    ),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Stop", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                }
            } else {
                Button(
                    onClick = {
                        vm.send(input)
                        input = ""
                    },
                    enabled = input.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = YaleemGold,
                        contentColor = MidnightNavyDeep,
                        disabledContainerColor = SurfaceNavyHigh,
                        disabledContentColor = TextMuted
                    ),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Send", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                }
            }
        }
    }
}

@Composable
private fun MessageBubble(message: ChatMessage) {
    val fromUser = message.role == "user"
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (fromUser) Arrangement.End else Arrangement.Start
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.86f)
                .background(
                    if (fromUser) SurfaceNavyHigh else SurfaceNavy,
                    RoundedCornerShape(16.dp)
                )
                .border(
                    1.dp,
                    if (fromUser) Color.Transparent else YaleemGold.copy(alpha = 0.25f),
                    RoundedCornerShape(16.dp)
                )
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Text(
                text = message.text,
                color = TextPrimary,
                fontSize = 15.sp,
                lineHeight = 21.sp
            )
            if (message.badge.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = message.badge,
                    color = TextMuted,
                    fontSize = 10.sp,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                )
            }
        }
    }
}

// ----------------------------------------------------------------------- Memory

@Composable
private fun MemoryTab(vm: YaleemViewModel) {
    val scroll = rememberScrollState()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        SectionHeader("Memory", "${vm.turns.size} turns · ${vm.notes.size} notes · ${vm.plans.size} plans")

        if (vm.turns.isEmpty() && vm.notes.isEmpty() && vm.plans.isEmpty() && vm.inbound.isEmpty()) {
            Text(
                text = "Nothing stored yet. Everything you type and every /note lands in a local SQLite file with a full-text index when the device supports one — searchable by /notes <query>, never uploaded.",
                color = TextMuted,
                fontSize = 14.sp,
                lineHeight = 20.sp
            )
            return@Column
        }

        if (vm.notes.isNotEmpty()) {
            SubHeader("Notes")
            vm.notes.forEach { note ->
                RowCard(primary = note.text, secondary = stamp(note.createdAt))
            }
        }

        if (vm.plans.isNotEmpty()) {
            SubHeader("Plans")
            vm.plans.forEach { plan ->
                RowCard(primary = "${plan.title} · ${plan.status}", secondary = plan.body)
            }
        }

        if (vm.inbound.isNotEmpty()) {
            SubHeader("Captured notifications")
            vm.inbound.forEach { item ->
                RowCard(primary = "${item.source} — ${item.title}", secondary = "${item.text} · ${stamp(item.createdAt)}")
            }
        }

        if (vm.turns.isNotEmpty()) {
            SubHeader("Chat turns")
            vm.turns.takeLast(20).reversed().forEach { turn ->
                RowCard(
                    primary = if (turn.role == "user") "you" else "yaleem",
                    secondary = turn.content.take(160)
                )
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String, subtitle: String) {
    Column(modifier = Modifier.padding(bottom = 12.dp)) {
        Text(text = title, color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        Text(text = subtitle, color = TextMuted, fontSize = 12.sp)
    }
}

@Composable
private fun SubHeader(title: String) {
    Text(
        text = title.uppercase(),
        color = YaleemGold,
        fontSize = 11.sp,
        letterSpacing = 1.5.sp,
        modifier = Modifier.padding(top = 14.dp, bottom = 6.dp)
    )
}

@Composable
private fun RowCard(primary: String, secondary: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .background(SurfaceNavy, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        Text(text = primary, color = TextPrimary, fontSize = 14.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        if (secondary.isNotBlank()) {
            Spacer(Modifier.height(3.dp))
            Text(text = secondary, color = TextMuted, fontSize = 12.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun stamp(millis: Long): String =
    SimpleDateFormat("dd MMM HH:mm", Locale.getDefault()).format(Date(millis))

// ------------------------------------------------------------------------- Keys

@Composable
private fun KeysTab(vm: YaleemViewModel) {
    val scroll = rememberScrollState()
    val context = LocalContext.current
    var gemini by remember { mutableStateOf(vm.geminiKey) }
    var groq by remember { mutableStateOf(vm.groqKey) }
    var hub by remember { mutableStateOf(vm.hubUrl) }

    val micPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) vm.toggleVoiceListener(context) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        SectionHeader("Keys", "Encrypted at rest with the Android Keystore — nothing is compiled into the APK")

        OutlinedTextField(
            value = gemini,
            onValueChange = { gemini = it },
            label = { Text("GEMINI_API_KEY") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            shape = RoundedCornerShape(12.dp)
        )
        Spacer(Modifier.height(10.dp))

        OutlinedTextField(
            value = groq,
            onValueChange = { groq = it },
            label = { Text("GROQ_API_KEY") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            shape = RoundedCornerShape(12.dp)
        )
        Spacer(Modifier.height(10.dp))

        OutlinedTextField(
            value = hub,
            onValueChange = { hub = it },
            label = { Text("HUB_WEBHOOK_URL") },
            placeholder = { Text("http://192.168.1.20:8787/inbound", color = TextMuted, fontSize = 13.sp) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            shape = RoundedCornerShape(12.dp)
        )
        Spacer(Modifier.height(14.dp))

        Button(
            onClick = { vm.saveKeys(gemini, groq, hub) },
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(
                containerColor = YaleemGold,
                contentColor = MidnightNavyDeep
            ),
            shape = RoundedCornerShape(12.dp)
        ) {
            Text("Save keys", fontWeight = FontWeight.SemiBold)
        }

        Spacer(Modifier.height(24.dp))
        SectionHeader("Voice", "Reads replies aloud, and listens for \"Yaleem <command>\" when you switch it on")

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (vm.voiceMuted) "Voice: muted" else "Voice: speaking",
                color = TextPrimary,
                fontSize = 14.sp,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = { vm.toggleVoiceMuted() }) {
                Text(
                    if (vm.voiceMuted) "Talk again" else "Mute",
                    color = YaleemGold,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Voice preset: " + VoiceController.labelFor(vm.voicePreset),
                color = TextPrimary,
                fontSize = 14.sp,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = { vm.toggleVoicePreset() }) {
                Text(
                    if (vm.voicePreset == VoiceController.PRESET_ROBOT) "Use Default" else "Use Robot Male",
                    color = YaleemGold,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (vm.voiceListening) "Listener: on" else "Listener: off",
                color = TextPrimary,
                fontSize = 14.sp,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (vm.voiceListening || granted) {
                    vm.toggleVoiceListener(context)
                } else {
                    micPermission.launch(Manifest.permission.RECORD_AUDIO)
                }
            }) {
                Text(
                    if (vm.voiceListening) "Stop listener" else "Start listener",
                    color = YaleemGold,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        Text(
            text = "Off by default. When on, the microphone stays open in a foreground service — say \"Yaleem set a timer for 10 minutes\". The notification has a Stop button.",
            color = TextMuted,
            fontSize = 11.sp,
            lineHeight = 15.sp
        )

        Spacer(Modifier.height(24.dp))
        SectionHeader("Memory", "One tap clears chat turns, notes, plans and captured notifications")
        TextButton(onClick = { vm.clearMemory() }) {
            Text("Clear memory", color = WarnAmber, fontWeight = FontWeight.SemiBold)
        }
    }
}
