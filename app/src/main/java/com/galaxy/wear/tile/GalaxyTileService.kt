package com.galaxy.wear.tile

import android.content.Context
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.DimensionBuilders.wrap
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.protolayout.material.Text
import androidx.wear.protolayout.material.Typography
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.galaxy.wear.GalaxyWearApplication
import com.galaxy.wear.MainActivity
import com.galaxy.wear.R
import com.galaxy.wear.domain.HomeStatus
import com.galaxy.wear.domain.StatusTone
import com.galaxy.wear.ui.theme.StatusVisual
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * 表盘左右滑出来的那张卡片:一眼看到和智能体连着没有、有几件事在等,点话筒就开始说。
 *
 * 布局构建器全部来自 androidx.wear.protolayout,服务框架来自 androidx.wear.tiles;两套里同名的 builder 混着用会歧义。
 * 每 60 秒更新一次;连接状态变化时 Application 立刻调 [requestRefresh]。
 */
class GalaxyTileService : TileService() {

    companion object {
        private const val RESOURCES_VERSION = "2"
        private const val MIC = "mic"
        private const val WHITE = 0xFFF5F5F7
        private const val REFRESH_INTERVAL_MS = 60000L // P2-FIX: 60s to reduce battery drain

        // W16-FIX: Request tile refresh from external callers (e.g., on connection change)
        fun requestRefresh(context: Context) {
            try {
                getUpdater(context).requestUpdate(GalaxyTileService::class.java)
            } catch (e: Exception) {
                android.util.Log.w("GalaxyTileService", "Tile refresh request failed: ${e.message}")
            }
        }
    }

    override fun onTileRequest(
        requestParams: RequestBuilders.TileRequest
    ): ListenableFuture<TileBuilders.Tile> {
        val app = application as GalaxyWearApplication
        val status = HomeStatus.of(
            state = app.connectionState.value,
            needsRepair = app.needsRepair.value,
            pending = app.islandItems.value.size,
            paired = app.paired.value,
        )

        val tile = TileBuilders.Tile.Builder()
            .setResourcesVersion(RESOURCES_VERSION)
            .setFreshnessIntervalMillis(REFRESH_INTERVAL_MS)
            .setTileTimeline(
                TimelineBuilders.Timeline.fromLayoutElement(buildLayout(status))
            )
            .build()
        return Futures.immediateFuture(tile)
    }

    override fun onTileResourcesRequest(
        requestParams: RequestBuilders.ResourcesRequest
    ): ListenableFuture<ResourceBuilders.Resources> {
        val mic = ResourceBuilders.AndroidImageResourceByResId.Builder().setResourceId(R.drawable.ic_mic).build()
        return Futures.immediateFuture(
            ResourceBuilders.Resources.Builder()
                .setVersion(RESOURCES_VERSION)
                .addIdToImageMapping(MIC, ResourceBuilders.ImageResource.Builder().setAndroidResourceByResId(mic).build())
                .build()
        )
    }

    /** 上面一行是连着没有、有几件事在等;中间一颗话筒,点了就开始听。没配过对时话筒换成要做的那件事。 */
    private fun buildLayout(status: HomeStatus): LayoutElementBuilders.LayoutElement {
        val open = opens(MainActivity::class.java.name)
        val button = status.pair?.let { pillButton(it, open) } ?: micButton(opens(MainActivity.TALK_NOW))
        return LayoutElementBuilders.Box.Builder()
            .setWidth(expand())
            .setHeight(expand())
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder().setBackground(round(StatusVisual.BACKGROUND_ARGB, 0f)).setClickable(open).build()
            )
            .addContent(
                LayoutElementBuilders.Column.Builder()
                    .setWidth(wrap())
                    .setHeight(wrap())
                    .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                    // 文字和颜色都从 HomeStatus / StatusVisual 取 —— 对话页读的是同一份,两边不会各说各的
                    .addContent(line(status.line, StatusVisual.argb(status.tone)))
                    .addContent(gap())
                    .addContent(button)
                    .addContent(gap())
                    .apply { if (status.pair == null) addContent(line("点一下说话", StatusVisual.argb(StatusTone.CONNECTING))) }
                    .build()
            )
            .build()
    }

    private fun line(text: String, color: Int) =
        Text.Builder(this, text).setTypography(Typography.TYPOGRAPHY_CAPTION1).setColor(argb(color)).build()

    private fun gap() = LayoutElementBuilders.Spacer.Builder().setHeight(dp(10f)).build()

    private fun micButton(click: ModifiersBuilders.Clickable) = LayoutElementBuilders.Box.Builder()
        .setWidth(dp(64f))
        .setHeight(dp(64f))
        .setModifiers(
            ModifiersBuilders.Modifiers.Builder()
                .setBackground(round(WHITE, 32f))
                .setClickable(click)
                .setSemantics(ModifiersBuilders.Semantics.Builder().setContentDescription("说话").build())
                .build()
        )
        .addContent(
            LayoutElementBuilders.Image.Builder().setResourceId(MIC).setWidth(dp(30f)).setHeight(dp(30f)).build()
        )
        .build()

    private fun pillButton(text: String, click: ModifiersBuilders.Clickable) = LayoutElementBuilders.Box.Builder()
        .setWidth(wrap())
        .setHeight(wrap())
        .setModifiers(
            ModifiersBuilders.Modifiers.Builder()
                .setBackground(round(WHITE, 24f))
                .setClickable(click)
                .setPadding(ModifiersBuilders.Padding.Builder().setStart(dp(22f)).setEnd(dp(22f)).setTop(dp(11f)).setBottom(dp(11f)).build())
                .build()
        )
        .addContent(line(text, StatusVisual.BACKGROUND_ARGB.toInt()))
        .build()

    private fun round(color: Long, radius: Float) = ModifiersBuilders.Background.Builder()
        .setColor(argb(color.toInt()))
        .setCorner(ModifiersBuilders.Corner.Builder().setRadius(dp(radius)).build())
        .build()

    /** 点了打开本 App 的哪个入口。 */
    private fun opens(className: String) = ModifiersBuilders.Clickable.Builder()
        .setId(className)
        .setOnClick(
            ActionBuilders.LaunchAction.Builder()
                .setAndroidActivity(
                    ActionBuilders.AndroidActivity.Builder().setPackageName(packageName).setClassName(className).build()
                )
                .build()
        )
        .build()
}
