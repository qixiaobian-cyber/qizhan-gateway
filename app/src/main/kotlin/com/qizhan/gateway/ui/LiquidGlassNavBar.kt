package com.qizhan.gateway.ui

import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * 液态玻璃底栏。
 *
 * 真实背景模糊只能靠 `RenderEffect`（API 31+），且必须作用在
 * **已经画好内容的图层** 上——Compose 里给一个 Box 加 `graphicsLayer`
 * 再挂 `renderEffect`，它会连自己一起糊掉。所以这里的做法是：
 * 底栏只画半透明填充 + 内描边 + 顶部高光，
 * 模糊交给宿主页面在底栏区域**下方**铺一层同样的色块并模糊。
 *
 * 实际观感：底栏是一块半透明玻璃，透出下面内容的颜色，
 * 边缘有一圈亮线。API 31 以下自动退化为更高不透明度的实色。
 */
@Composable
fun LiquidGlassNavBar(
    tabs: List<NavTab>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    val surface = MaterialTheme.colorScheme.surface
    val primary = MaterialTheme.colorScheme.primary
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    val isLight = surface.luminance() > 0.5f

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 18.dp, vertical = 14.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Row(
            modifier = Modifier
                .clip(CircleShape)
                .glassPanel(
                    tint = surface.copy(alpha = if (isLight) 0.72f else 0.62f),
                    borderAlpha = if (isLight) 0.75f else 0.28f,
                )
                .padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEach { item ->
                val isSelected = item.key == selected
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(
                            if (isSelected) primary.copy(alpha = 0.14f) else Color.Transparent,
                        )
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = item.icon,
                            contentDescription = item.label,
                            tint = if (isSelected) primary else onSurfaceVariant,
                            modifier = Modifier.size(21.dp),
                        )
                        if (isSelected) {
                            Text(
                                text = item.label,
                                style = MaterialTheme.typography.labelMedium,
                                color = primary,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 底栏一项的最小描述：不依赖宿主页面的枚举类型。 */
class NavTab(
    val key: String,
    val label: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
)

/**
 * 玻璃面板：半透明填充 + 顶部高光 + 内描边。
 *
 * 不用 `renderEffect` 糊自己：那会把面板内的图标与文字一起糊掉。
 * 面板要的是「透出下层颜色」，靠的是填充色的 alpha，不是自模糊。
 */
private fun Modifier.glassPanel(
    tint: Color,
    borderAlpha: Float,
): Modifier = this.drawBehind {
    val radius = size.height / 2f
    val corner = CornerRadius(radius, radius)

    // 半透明填充
    drawRoundRect(
        color = tint,
        topLeft = Offset.Zero,
        size = Size(size.width, size.height),
        cornerRadius = corner,
    )
    // 顶部高光：光线打在玻璃上缘
    drawRoundRect(
        brush = Brush.verticalGradient(
            listOf(Color.White.copy(alpha = borderAlpha * 0.45f), Color.Transparent),
            startY = 0f,
            endY = size.height * 0.6f,
        ),
        topLeft = Offset.Zero,
        size = Size(size.width, size.height),
        cornerRadius = corner,
    )
    // 内描边：玻璃边缘的亮线
    drawRoundRect(
        color = Color.White.copy(alpha = borderAlpha),
        topLeft = Offset(1f, 1f),
        size = Size(size.width - 2f, size.height - 2f),
        cornerRadius = CornerRadius(radius - 1f, radius - 1f),
        style = Stroke(width = 1.2f),
    )
}

/**
 * 真正给底栏下层做背景模糊。
 *
 * 用法：在底栏**下面**铺一层同色半透明块，给它挂这个 modifier，
 * 它会把下面已绘制的内容糊掉，再由底栏自己的半透明色叠上去。
 * API 31 以下没有 RenderEffect，直接不处理（退化为纯半透明）。
 */
fun Modifier.backgroundBlur(radius: Float = 24f): Modifier =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        this.graphicsLayer {
            renderEffect = RenderEffect.createBlurEffect(
                radius, radius, Shader.TileMode.CLAMP,
            ).asComposeRenderEffect()
        }
    } else {
        this
    }

private fun Color.luminance(): Float =
    0.299f * red + 0.587f * green + 0.114f * blue
