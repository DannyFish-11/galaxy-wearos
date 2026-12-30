package com.galaxy.wear.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.AutoCenteringParams
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import com.galaxy.wear.domain.model.DecisionOption
import com.galaxy.wear.ui.components.Pill
import com.galaxy.wear.ui.components.RoundButton
import com.galaxy.wear.ui.theme.SpaceBlack
import com.galaxy.wear.ui.theme.WhitePrimary
import com.galaxy.wear.ui.theme.WhiteSecondary

/** 智能体停下来问的一件事:问题、可选的答案;也可以直接说一句,或者先关掉。 */
@Composable
fun DecisionScreen(
    title: String,
    summary: String,
    options: List<DecisionOption>,
    onOptionSelected: (String) -> Unit,
    onVoiceReply: () -> Unit,
    onDismiss: () -> Unit,
) {
    val listState = rememberScalingLazyListState(initialCenterItemIndex = 1)
    Scaffold(positionIndicator = { PositionIndicator(scalingLazyListState = listState) }) {
        ScalingLazyColumn(
            state = listState,
            autoCentering = AutoCenteringParams(itemIndex = 1),
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.fillMaxSize().background(SpaceBlack),
        ) {
            item { Words(title, main = true) }
            if (summary.isNotBlank() && summary != title) item { Words(summary, main = false) }
            items(options, key = { it.id }) { option -> Pill(option.label) { onOptionSelected(option.id) } }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 4.dp)) {
                    RoundButton(Icons.Default.Mic, "说一句", 34.dp, onClick = onVoiceReply)
                    RoundButton(Icons.Default.Close, "先关掉", 34.dp, onClick = onDismiss)
                }
            }
        }
    }
}

@Composable
private fun Words(text: String, main: Boolean) = Text(
    text,
    style = if (main) MaterialTheme.typography.body1 else MaterialTheme.typography.body2,
    color = if (main) WhitePrimary else WhiteSecondary,
    textAlign = TextAlign.Center,
    modifier = Modifier.fillMaxWidth(0.78f).padding(bottom = 4.dp),
)
