package com.gba.nativeemu.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gba.nativeemu.core.GbaBridge
import com.gba.nativeemu.storage.EmulatorSettings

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
    var aspect by remember { mutableStateOf(settings.aspectMode) }
    var speed by remember { mutableStateOf(settings.fastForwardSpeed) }
    var vol by remember { mutableStateOf(settings.volume) }
    var opacity by remember { mutableStateOf(settings.gamepadOpacity) }
    var orientation by remember { mutableStateOf(settings.orientationMode) }
    var hideControls by remember { mutableStateOf(settings.hideGamepad) }
    var movement by remember { mutableStateOf(settings.movementMode) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Settings, contentDescription = null, tint = Color(0xFF7C4DFF))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Cài đặt & Tùy chọn", fontSize = 20.sp, fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // --- PHÍM TẮT NHANH TÍNH NĂNG ---
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Button(
                        onClick = onOpenSaveStates,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2C2C3E)),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Saves", fontSize = 11.sp)
                    }

                    Button(
                        onClick = onOpenCheats,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2C2C3E)),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Default.Bolt, contentDescription = null, modifier = Modifier.size(15.dp), tint = Color(0xFFFFD600))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Cheats", fontSize = 11.sp)
                    }

                    Button(
                        onClick = onOpenScanner,
                        modifier = Modifier.weight(1.1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E3A8A)),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(15.dp), tint = Color(0xFF00E5FF))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Dò RAM", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }

                // --- TÙY CHỈNH VỊ TRÍ PHÍM BẤM ---
                Button(
                    onClick = onOpenLayoutEditor,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E3A8A)),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Icon(Icons.Default.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("🎮 Chỉnh vị trí & kích thước phím", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                }

                // --- KIỂU DI CHUYỂN (D-PAD / JOYSTICK CỐ ĐỊNH / JOYSTICK ĐỘNG) ---
                Text("Kiểu phím di chuyển", style = MaterialTheme.typography.titleSmall, color = Color(0xFF00E5FF))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val movementModes = listOf(
                        "🎛️ D-Pad" to EmulatorSettings.MOVEMENT_DPAD,
                        "🕹️ Joy Cố định" to EmulatorSettings.MOVEMENT_JOYSTICK_FIXED,
                        "✨ Joy Động" to EmulatorSettings.MOVEMENT_JOYSTICK_FLOATING
                    )
                    movementModes.forEach { (name, value) ->
                        FilterChip(
                            selected = movement == value,
                            onClick = {
                                movement = value
                                onSettingsChanged(settings.copy(movementMode = value))
                            },
                            label = { Text(name, fontSize = 10.sp) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                // --- HƯỚNG MÀN HÌNH (XOAY TỰ DO / KHÓA DỌC / KHÓA NGANG) ---
                Text("Hướng màn hình", style = MaterialTheme.typography.titleSmall, color = Color(0xFF00E5FF))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val orientations = listOf(
                        "🔄 Tự do" to EmulatorSettings.ORIENTATION_AUTO,
                        "📱 Cố định Dọc" to EmulatorSettings.ORIENTATION_PORTRAIT,
                        "🖥️ Cố định Ngang" to EmulatorSettings.ORIENTATION_LANDSCAPE
                    )
                    orientations.forEach { (name, value) ->
                        FilterChip(
                            selected = orientation == value,
                            onClick = {
                                orientation = value
                                onSettingsChanged(settings.copy(orientationMode = value))
                            },
                            label = { Text(name, fontSize = 10.sp) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                // --- CHẾ ĐỘ TOÀN MÀN HÌNH (FULL SCREEN) ---
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Toàn màn hình (Thu hẹp 2 bên)", style = MaterialTheme.typography.titleSmall, color = Color(0xFF00E5FF))
                        Text("Tỉ lệ 16:9, chừa lề an toàn tránh tai thỏ & nốt ruồi", fontSize = 11.sp, color = Color(0xFFAAAAAA))
                    }
                    Switch(
                        checked = aspect == GbaBridge.ASPECT_STRETCH,
                        onCheckedChange = { isFull ->
                            val newAspect = if (isFull) GbaBridge.ASPECT_STRETCH else GbaBridge.ASPECT_FIT
                            aspect = newAspect
                            onSettingsChanged(settings.copy(aspectMode = newAspect))
                        }
                    )
                }

                // --- TỈ LỆ KHUNG HÌNH (ASPECT RATIO) ---
                Text("Tỉ lệ khung hình game", style = MaterialTheme.typography.titleSmall, color = Color(0xFF00E5FF))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val aspects = listOf(
                        "Tỉ lệ gốc" to GbaBridge.ASPECT_FIT,
                        "Thu hẹp 2 bên" to GbaBridge.ASPECT_STRETCH,
                        "Tràn 100%" to GbaBridge.ASPECT_FULL,
                        "1x" to GbaBridge.ASPECT_1X,
                        "2x" to GbaBridge.ASPECT_2X
                    )
                    aspects.forEach { (name, value) ->
                        FilterChip(
                            selected = aspect == value,
                            onClick = {
                                aspect = value
                                onSettingsChanged(settings.copy(aspectMode = value))
                            },
                            label = { Text(name, fontSize = 10.sp) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                // --- TỐC ĐỘ TUA NHANH ---
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Tua nhanh (${if (speed == 0f) "MAX" else "${speed}x"})", style = MaterialTheme.typography.titleSmall, color = Color(0xFFFF9100))
                    Switch(
                        checked = isFastForward,
                        onCheckedChange = { onToggleFastForward() }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    listOf(1.5f, 2.0f, 4.0f, 8.0f, 0f).forEach { s ->
                        FilterChip(
                            selected = speed == s,
                            onClick = {
                                speed = s
                                onSettingsChanged(settings.copy(fastForwardSpeed = s))
                            },
                            label = { Text(if (s == 0f) "MAX" else "${s}x", fontSize = 11.sp) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Tiếng khi tua (cao độ tăng, MAX tắt tiếng)", fontSize = 11.sp, modifier = Modifier.weight(1f))
                    Switch(checked = settings.fastForwardAudio,
                        onCheckedChange = { onSettingsChanged(settings.copy(fastForwardAudio = it)) })
                }
                Text("Màn hình", style = MaterialTheme.typography.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    listOf("Pixel", "Mượt", "LCD", "CRT", "GB xanh").forEachIndexed { index, title ->
                        FilterChip(selected = settings.videoFilter == index,
                            onClick = { onSettingsChanged(settings.copy(videoFilter = index)) }, label = { Text(title, fontSize = 10.sp) })
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Cảm biến nghiêng / xoay điện thoại", fontSize = 11.sp, modifier = Modifier.weight(1f))
                    Switch(settings.motionSensors, { onSettingsChanged(settings.copy(motionSensors = it)) })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Rung cartridge", fontSize = 11.sp, modifier = Modifier.weight(1f))
                    Switch(settings.cartridgeRumble, { onSettingsChanged(settings.copy(cartridgeRumble = it)) })
                }
                Text("Ánh sáng Boktai: ${settings.solarLevel}/9", fontSize = 12.sp)
                Slider(value = settings.solarLevel.toFloat(), valueRange = 0f..9f, steps = 8,
                    onValueChange = { onSettingsChanged(settings.copy(solarLevel = it.toInt())) })
                OutlinedButton(onClick = onImportBootRom, modifier = Modifier.fillMaxWidth()) {
                    Text(if (settings.bootRomPath.isBlank()) "Nạp boot ROM / BIOS" else "Thay boot ROM / BIOS", fontSize = 12.sp)
                }
                if (settings.bootRomPath.isNotBlank()) {
                    TextButton(onClick = { onSettingsChanged(settings.copy(bootRomPath = "")) }) {
                        Text("Dùng boot mặc định từ lần mở game tiếp theo", fontSize = 11.sp)
                    }
                }
                OutlinedButton(onClick = onConfigureController, modifier = Modifier.fillMaxWidth()) { Text("Ánh xạ tay cầm Bluetooth / USB") }
                // --- ÂM LƯỢNG ---
                Text("Âm lượng: ${(vol * 100).toInt()}%", style = MaterialTheme.typography.titleSmall, color = Color(0xFF00E5FF))
                Slider(
                    value = vol,
                    onValueChange = {
                        vol = it
                        onSettingsChanged(settings.copy(volume = it, isMuted = it <= 0.01f))
                    },
                    valueRange = 0f..1f
                )

                // --- ĐỘ MỜ PHÍM ẢO ---
                Text("Độ mờ phím ảo: ${(opacity * 100).toInt()}%", style = MaterialTheme.typography.titleSmall)
                Slider(
                    value = opacity,
                    onValueChange = {
                        opacity = it
                        onSettingsChanged(settings.copy(gamepadOpacity = it))
                    },
                    valueRange = 0.2f..1.0f
                )

                // --- ẨN PHÍM ẢO (TOÀN MÀN HÌNH GAME) ---
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Ẩn phím ảo (Toàn màn hình game)", style = MaterialTheme.typography.titleSmall)
                        Text("Dành cho tay cầm Bluetooth hoặc hiển thị 100% video", fontSize = 11.sp, color = Color(0xFFAAAAAA))
                    }
                    Switch(
                        checked = hideControls,
                        onCheckedChange = { checked ->
                            hideControls = checked
                            onSettingsChanged(settings.copy(hideGamepad = checked))
                        }
                    )
                }

                HorizontalDivider(color = Color(0x33FFFFFF))

                // --- NÚT HỆ THỐNG (RESET & THOÁT) ---
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onResetGame,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFFB74D)),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Reset Game", fontSize = 12.sp)
                    }

                    Button(
                        onClick = onCloseRom,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F)),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Đóng ROM", fontSize = 12.sp)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Xong", color = Color(0xFF00E5FF), fontWeight = FontWeight.Bold)
            }
        }
    )
}
