package com.galaxy.wear.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.galaxy.wear.ui.screens.DecisionScreen
import com.galaxy.wear.ui.theme.SpaceBlack

/** 在等人处理的一件事:一条决策、一条任务结果。 */
data class IslandItem(
    val id: String,
    val title: String,
    val summary: String,
    val source: String = "OpenClawd",
    val priority: String = "normal",   // "low" | "normal" | "high"
    val timestamp: Long = System.currentTimeMillis(),
    val options: List<com.galaxy.wear.domain.model.DecisionOption> = emptyList(),
    val onOptionSelected: ((String) -> Unit)? = null,
)

/**
 * 有事在等人时,屏幕顶上的一颗小胶囊;点一下铺满全屏,回答或关掉就收回。
 *
 * 必须和下面的列表并排叠着放,不能放进列表的 item 里:展开后里面又是一个纵向列表,
 * 在无限高的约束下测量会直接崩(真的崩过)。
 *
 * @param onDismiss 关掉最上面这一件(不回答)
 */
@Composable
fun DynamicIsland(items: List<IslandItem>, onVoiceReply: (IslandItem) -> Unit, onDismiss: (IslandItem) -> Unit) {
    val item = items.firstOrNull() ?: return
    var open by rememberSaveable { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        if (!open) {
            Pill(
                text = "${items.size} 件事等你",
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 16.dp),
            ) { open = true }
        } else {
            Box(Modifier.fillMaxSize().background(SpaceBlack)) {
                DecisionScreen(
                    title = item.title,
                    summary = item.summary,
                    options = item.options,
                    onOptionSelected = { id ->
                        item.onOptionSelected?.invoke(id)
                        if (items.size == 1) open = false
                    },
                    onVoiceReply = { onVoiceReply(item) },
                    onDismiss = { open = false; onDismiss(item) },
                )
            }
        }
    }
}
