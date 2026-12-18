package ren.onekb.openuu

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.util.Locale

private val ActionBlue = Color(0xFF407DFA)
private val IdleTile = Color(0xFF585A62)

@Composable
internal fun RemoteSideRail(
    onActions: () -> Unit,
    onKeyboard: () -> Unit,
    modifier: Modifier = Modifier
) {
    BoxWithConstraints(modifier.background(Color.Black)) {
        val top = (maxHeight * .055f).coerceAtMost(24.dp)
        val buttonHeight = (maxHeight * .20f).coerceIn(48.dp, 82.dp)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = top),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            @Composable
            fun Button(icon: ImageVector, text: String, onClick: () -> Unit) {
                Column(
                    Modifier.fillMaxWidth().height(buttonHeight).clickable(role = Role.Button, onClick = onClick),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)
                ) {
                    Icon(icon, null, Modifier.size(24.dp), tint = Color(0xFFC2C3C7))
                    Text(text, color = Color(0xFFC2C3C7), fontSize = 12.sp, lineHeight = 14.sp,
                        maxLines = 1, textAlign = TextAlign.Center)
                }
            }
            Button(Icons.Rounded.Tune, tr("rail.actions"), onActions)
            Spacer(Modifier.height(top))
            Button(Icons.Rounded.Keyboard, tr("dock.keyboard"), onKeyboard)
        }
    }
}

internal fun formatSessionBytes(bytes: Long): String {
    val value = bytes.coerceAtLeast(0L)
    val divisor = when {
        value >= 1_000_000_000L -> 1_000_000_000L
        value >= 1_000_000L -> 1_000_000L
        else -> 1_000L
    }
    val suffix = when (divisor) { 1_000_000_000L -> "GB"; 1_000_000L -> "MB"; else -> "KB" }
    return String.format(Locale.US, "%.2f %s", value.toDouble() / divisor, suffix)
}

internal fun privacyStatusKey(
    privacy: ControlEvent.HostScreenPowerState?,
    pending: Boolean,
    remembered: Boolean,
    unconfirmed: Boolean
): String? = when {
    pending -> "rail.privacy.pending"
    unconfirmed -> "rail.privacy.unconfirmed"
    privacy?.statusHint == "privacy.local" -> "rail.privacy.local"
    privacy?.statusHint == "privacy.failed" -> "rail.privacy.failed"
    privacy?.statusHint == "privacy.waiting" -> "rail.privacy.waiting"
    privacy?.screenOffActive == true -> if (remembered) "rail.privacy.remembered" else "rail.privacy.active"
    privacy?.supported != true -> "rail.privacy.unsupported"
    !privacy.allowedByHost -> "rail.privacy.off"
    else -> null
}

@Composable
internal fun SessionQuickControls(
    traffic: () -> Pair<Long, Boolean>,
    sound: Boolean,
    windows: Boolean,
    privacy: ControlEvent.HostScreenPowerState?,
    pending: Boolean,
    onSound: () -> Unit,
    onPrivacy: (Boolean) -> Unit,
    onDisconnect: () -> Unit,
    onMore: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    remembered: Boolean = false,
    canRemember: Boolean = false,
    onRemember: (Boolean) -> Unit = {},
    unconfirmed: Boolean = false
) {
    var usage by remember { mutableStateOf(traffic()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            usage = traffic()
        }
    }
    val waiting = privacy?.statusHint == "privacy.waiting"
    val requested = privacy?.screenOffActive == true || waiting
    val enabled = privacy?.supported == true && privacy.allowedByHost
    val status = privacyStatusKey(privacy, pending, remembered, unconfirmed)

    Box(modifier) {
        Box(Modifier.matchParentSize().background(Color(0x52000000)).clickable(
            interactionSource = remember { MutableInteractionSource() }, indication = null,
            onClick = onDismiss
        ))
        Surface(
            modifier = Modifier.align(Alignment.TopEnd).padding(12.dp).widthIn(max = 330.dp).fillMaxWidth(),
            shape = RoundedCornerShape(18.dp), color = Color(0xFA313239)
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.SwapVert, null, Modifier.size(19.dp), tint = Color.LightGray)
                    Spacer(Modifier.width(4.dp))
                    Text(tr(if (usage.second) "rail.traffic" else "rail.media"), Modifier.weight(1f),
                        color = Color.LightGray, fontSize = 13.sp)
                    Text(formatSessionBytes(usage.first), fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold, color = Color.White)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    @Composable
                    fun Tile(icon: ImageVector, title: String, selectedNow: Boolean,
                             available: Boolean = true, action: () -> Unit) {
                        Surface(
                            onClick = action, enabled = available, shape = RoundedCornerShape(15.dp),
                            modifier = Modifier.weight(1f).height(78.dp).semantics { selected = selectedNow },
                            color = if (selectedNow) ActionBlue else IdleTile,
                            contentColor = if (available) Color.White else Color(0xFFBCBDC2)
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically)) {
                                Icon(icon, null, Modifier.size(26.dp))
                                Text(title, fontSize = 13.sp, maxLines = 2, textAlign = TextAlign.Center)
                            }
                        }
                    }
                    Tile(Icons.Rounded.ExitToApp, tr("rail.exit"), false, action = onDisconnect)
                    Tile(if (sound) Icons.Rounded.VolumeUp else Icons.Rounded.VolumeOff,
                        tr("rail.sound"), sound, action = onSound)
                    if (windows) {
                        Tile(if (waiting) Icons.Rounded.Schedule else Icons.Rounded.VisibilityOff,
                            tr("rail.privacy"), requested, !pending && enabled) { onPrivacy(!requested) }
                    }
                }
                if (windows && canRemember && (enabled || remembered)) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 36.dp)
                        .toggleable(remembered, role = Role.Checkbox, onValueChange = onRemember),
                        verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = remembered, onCheckedChange = null,
                            colors = CheckboxDefaults.colors(checkedColor = ActionBlue,
                                uncheckedColor = Color.LightGray, checkmarkColor = Color.White))
                        Spacer(Modifier.width(9.dp))
                        Text(tr("rail.privacy.auto"), color = Color.White, fontSize = 13.sp, lineHeight = 17.sp)
                    }
                }
                if (windows && status != null) {
                    Text(tr(status), color = Color(0xFFD3D5DC), fontSize = 12.sp, lineHeight = 16.sp)
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).clickable(role = Role.Button, onClick = onMore),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("rail.more"), Modifier.weight(1f), color = Color.White, fontSize = 14.sp)
                    Icon(Icons.Rounded.ChevronRight, null, tint = Color.LightGray)
                }
            }
        }
    }
}
