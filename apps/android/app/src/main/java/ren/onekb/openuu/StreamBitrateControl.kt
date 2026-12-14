package ren.onekb.openuu

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

@Composable
internal fun StreamBitrateControl(
    enabled: Boolean,
    bitrateKbps: Int,
    onEnabled: (Boolean) -> Unit,
    onBitrateKbps: (Int) -> Unit,
    textColor: Color,
    mutedColor: Color
) {
    val limit = OpenUUConstants.MAX_STREAM_MBPS
    var mbps by remember(bitrateKbps, enabled) { mutableIntStateOf(bitrateKbps / 1_000) }
    val title = tr("quality.custom_bitrate")
    fun commit(value: Int) {
        mbps = value.coerceIn(1, limit)
        onBitrateKbps(mbps * 1_000)
    }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 12.sp, color = textColor)
            Text(
                if (enabled) tr("quality.custom_bitrate.active", mbps) else tr("quality.preset_bitrate"),
                fontSize = 11.sp, color = mutedColor
            )
        }
        Switch(checked = enabled, onCheckedChange = onEnabled,
            modifier = Modifier.semantics { contentDescription = title })
    }
    if (!enabled) return
    // Keep drag feedback local so the host only reconfigures once per gesture.
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { commit(mbps - 1) }, enabled = mbps > 1) {
            Text("−", fontSize = 20.sp, color = if (mbps > 1) textColor else mutedColor)
        }
        Slider(
            value = mbps.toFloat(),
            onValueChange = { mbps = it.roundToInt() },
            onValueChangeFinished = { commit(mbps) },
            valueRange = 1f..limit.toFloat(),
            modifier = Modifier.weight(1f).semantics { contentDescription = "$mbps Mbps" }
        )
        IconButton(onClick = { commit(mbps + 1) }, enabled = mbps < limit) {
            Text("+", fontSize = 20.sp, color = if (mbps < limit) textColor else mutedColor)
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        listOf(8, 14, 30, 100, limit).forEach { rate ->
            Surface(
                onClick = { commit(rate) },
                color = textColor.copy(alpha = if (mbps == rate) 0.20f else 0.06f),
                shape = RoundedCornerShape(6.dp),
                modifier = Modifier.weight(1f).height(36.dp)
                    .semantics { contentDescription = "$rate Mbps" }
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(rate.toString(), color = textColor, fontSize = 12.sp)
                }
            }
        }
    }
    Text(tr("quality.custom_bitrate.detail", limit), fontSize = 11.sp, color = mutedColor)
}
