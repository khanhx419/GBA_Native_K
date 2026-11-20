package com.gba.nativeemu.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.gba.nativeemu.core.GbaBridge
import com.gba.nativeemu.storage.EmulatorSettings

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsDialog(
    settings: EmulatorSettings,
    isFastForward: Boolean = false,
    onToggleFastForward: () -> Unit = {},
    onSettingsChanged: (EmulatorSettings) -> Unit,
    onOpenSaveStates: () -> Unit,
    onOpenCheats: () -> Unit,
    onOpenScanner: () -> Unit = {},
    onImportBootRom: () -> Unit = {},
    onConfigureController: () -> Unit = {},
    onOpenLayoutEditor: () -> Unit,
    onResetGame: () -> Unit,
    onCloseRom: () -> Unit,
    onDismiss: () -> Unit
) {
    var tab by remember { mutableIntStateOf(0) }
    var confirmReset by remember { mutableStateOf(false) }
    val height = (LocalConfiguration.current.screenHeightDp - 24).coerceAtLeast(200).dp
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.widthIn(max = 820.dp).fillMaxWidth(0.94f).heightIn(max = height),
            shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Cài đặt", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = onDismiss) { Text("Tiếp tục chơi", maxLines = 1) }
                }
                TabRow(selectedTabIndex = tab) {
                    listOf("Chơi game", "Hình & tiếng", "Điều khiển").forEachIndexed { index, title ->
                        Tab(selected = tab == index, onClick = { tab = index }, text = { Text(title, maxLines = 1) })
                    }
                }
                key(tab) {
                    Column(Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        when (tab) {
                            0 -> {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = onOpenSaveStates, modifier = Modifier.heightIn(min = 48.dp)) { Text("Lưu / Tải", maxLines = 1) }
                                    OutlinedButton(onClick = onOpenCheats, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cheat", maxLines = 1) }
                                    OutlinedButton(onClick = onOpenScanner, modifier = Modifier.heightIn(min = 48.dp)) { Text("Dò RAM", maxLines = 1) }
                                }
                                HorizontalDivider()
                                val speed = if (isFastForward) settings.fastForwardSpeed else 1f
                                val label = if (speed == 0f) "MAX" else if (speed == 1f) "1x" else "${speed}x"
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Tốc độ hiện tại: $label", modifier = Modifier.weight(1f), fontWeight = FontWeight.Bold)
                                    Switch(checked = isFastForward, onCheckedChange = {
                                        if (it && settings.fastForwardSpeed == 1f) {
                                            onSettingsChanged(settings.copy(fastForwardSpeed = 2f))
                                        }
                                        onToggleFastForward()
                                    })
                                }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf(1f, 1.5f, 2f, 4f, 8f, 0f).forEach { value ->
                                        FilterChip(selected = speed == value, onClick = {
                                            if (value != 1f) {
                                                onSettingsChanged(settings.copy(fastForwardSpeed = value))
                                            }
                                            if ((value != 1f) != isFastForward) onToggleFastForward()
                                        }, label = { Text(if (value == 0f) "MAX" else if (value == 1f) "1x" else "${value}x", maxLines = 1) })
                                    }
                                }
                                Text("Mỗi lần mở game bắt đầu ở tốc độ 1x.", style = MaterialTheme.typography.bodySmall)
                            }
                            1 -> {
                                Text("Tỉ lệ màn hình", fontWeight = FontWeight.Bold)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf("Tỉ lệ gốc" to GbaBridge.ASPECT_FIT, "Pixel 1x" to GbaBridge.ASPECT_1X, "Pixel 2x" to GbaBridge.ASPECT_2X).forEach { (title, value) ->
                                        FilterChip(selected = settings.aspectMode == value, onClick = { onSettingsChanged(settings.copy(aspectMode = value)) }, label = { Text(title, maxLines = 1) })
                                    }
                                }
                                Text("Bộ lọc", fontWeight = FontWeight.Bold)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf("Pixel", "Mượt", "LCD", "CRT", "GB xanh").forEachIndexed { index, title ->
                                        FilterChip(selected = settings.videoFilter == index, onClick = { onSettingsChanged(settings.copy(videoFilter = index)) }, label = { Text(title, maxLines = 1) })
                                    }
                                }
                                Text("Âm lượng: ${(settings.volume * 100).toInt()}%")
                                Slider(value = settings.volume, onValueChange = { onSettingsChanged(settings.copy(volume = it, isMuted = it <= 0.01f)) })
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Âm thanh khi tua nhanh", modifier = Modifier.weight(1f))
                                    Switch(settings.fastForwardAudio, { onSettingsChanged(settings.copy(fastForwardAudio = it)) })
                                }
                                OutlinedButton(onClick = onImportBootRom) { Text("Nạp boot ROM / BIOS", maxLines = 1) }
                                if (settings.bootRomPath.isNotBlank()) TextButton(onClick = { onSettingsChanged(settings.copy(bootRomPath = "")) }) { Text("Dùng boot mặc định ở lần mở sau") }
                            }
                            2 -> {
                                Button(onClick = onOpenLayoutEditor, modifier = Modifier.heightIn(min = 48.dp)) { Text("Chỉnh vị trí & cỡ phím", maxLines = 1) }
                                OutlinedButton(onClick = onConfigureController, modifier = Modifier.heightIn(min = 48.dp)) { Text("Ánh xạ tay cầm", maxLines = 1) }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf("D-Pad", "Joystick cố định", "Joystick động").forEachIndexed { index, title ->
                                        FilterChip(selected = settings.movementMode == index, onClick = { onSettingsChanged(settings.copy(movementMode = index)) }, label = { Text(title, maxLines = 1) })
                                    }
                                }
                                Text("Độ rõ phím: ${(settings.gamepadOpacity * 100).toInt()}%")
                                Slider(value = settings.gamepadOpacity, valueRange = 0.2f..1f, onValueChange = { onSettingsChanged(settings.copy(gamepadOpacity = it)) })
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Ẩn phím ảo", modifier = Modifier.weight(1f))
                                    Switch(settings.hideGamepad, { onSettingsChanged(settings.copy(hideGamepad = it)) })
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Cảm biến nghiêng / xoay", modifier = Modifier.weight(1f))
                                    Switch(settings.motionSensors, { onSettingsChanged(settings.copy(motionSensors = it)) })
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Rung cartridge", modifier = Modifier.weight(1f))
                                    Switch(settings.cartridgeRumble, { onSettingsChanged(settings.copy(cartridgeRumble = it)) })
                                }
                                Text("Ánh sáng Boktai: ${settings.solarLevel}/9")
                                Slider(value = settings.solarLevel.toFloat(), valueRange = 0f..9f, steps = 8, onValueChange = { onSettingsChanged(settings.copy(solarLevel = it.toInt())) })
                            }
                        }
                    }
                }
                HorizontalDivider()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = { confirmReset = true }) { Text("Khởi động lại", maxLines = 1) }
                    TextButton(onClick = onCloseRom) { Text("Về thư viện", maxLines = 1) }
                }
            }
        }
    }
    if (confirmReset) AlertDialog(onDismissRequest = { confirmReset = false }, title = { Text("Khởi động lại game?") },
        text = { Text("Tiến độ chưa lưu trong phiên hiện tại sẽ mất.") },
        confirmButton = { TextButton(onClick = { confirmReset = false; onResetGame() }) { Text("Khởi động lại") } },
        dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Huỷ") } })
}
