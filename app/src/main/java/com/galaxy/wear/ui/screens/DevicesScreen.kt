package com.galaxy.wear.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import com.galaxy.wear.GalaxyWearApplication
import com.galaxy.wear.data.DeviceInfo
import com.galaxy.wear.ui.components.Pill
import com.galaxy.wear.ui.theme.SpaceBlack
import com.galaxy.wear.ui.theme.SurfaceGlass
import com.galaxy.wear.ui.theme.WhitePrimary
import com.galaxy.wear.ui.theme.WhiteSecondary

/** 接在这台电脑上的设备。名单在电脑那边,这里打开时要一次;向右划回去。 */
@Composable
fun DevicesScreen() {
    val app = LocalContext.current.applicationContext as GalaxyWearApplication
    val listState = rememberScalingLazyListState(initialCenterItemIndex = 0)
    var round by remember { mutableIntStateOf(0) }
    var found by remember { mutableStateOf<Result<List<DeviceInfo>>?>(null) }
    LaunchedEffect(round) { found = null; found = app.devices() }

    val self = if (app.isAipClientReady()) app.aipClient.getDeviceId() else ""
    val devices = found?.getOrNull().orEmpty().sortedByDescending { it.online }
    Scaffold(positionIndicator = { PositionIndicator(scalingLazyListState = listState) }) {
        ScalingLazyColumn(
            state = listState,
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.fillMaxSize().background(SpaceBlack),
        ) {
            item { Text("设备", style = MaterialTheme.typography.title3, color = WhitePrimary, modifier = Modifier.padding(bottom = 4.dp)) }
            val why = found?.exceptionOrNull()?.message
            when {
                found == null -> item { Quiet("在问电脑…") }
                why != null -> {
                    item { Quiet(why) }
                    item { Pill("再试一次", quiet = true) { round++ } }
                }
                else -> items(devices, key = { it.deviceId }) { DeviceRow(it, mine = it.deviceId == self) }
            }
        }
    }
}

private val DeviceInfo.online get() = status == "online" || status == "busy" || status == "connected"

@Composable
private fun Quiet(text: String) = Text(text, style = MaterialTheme.typography.body2, color = WhiteSecondary)

@Composable
private fun DeviceRow(device: DeviceInfo, mine: Boolean) {
    Column(
        Modifier
            .fillMaxWidth(0.86f)
            .background(SurfaceGlass, RoundedCornerShape(20.dp))
            .padding(horizontal = 14.dp, vertical = 9.dp),
    ) {
        Text(
            if (mine) "这块表" else device.displayName,
            style = MaterialTheme.typography.body2,
            color = if (device.online) WhitePrimary else WhiteSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(if (device.online) "在线" else "离线", style = MaterialTheme.typography.caption3, color = WhiteSecondary)
    }
}
