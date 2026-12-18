package com.qizhan.gateway.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.ViewAgenda
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.qizhan.gateway.ui.providers.ProviderUiRegistry
import dev.aigw.core.gateway.ProviderInfo

/**
 * 供应商分组。
 *
 * 判定依据是 id 而不是运行时能力：这些 id 是固定的内置集合，
 * 新加供应商时在这里补一行即可；自定义供应商与签到站点统一归云端。
 */
enum class ProviderGroup(val label: String) {
    All("全部"),
    Client("客户端"),
    Cloud("云端"),
    Disabled("停用"),
    ;

    companion object {
        /** 需要网页会话的客户端型供应商。 */
        private val CLIENT_IDS = setOf(
            "kimi", "ima", "capy", "mirai", "duckai", "zhipu", "marvis",
            "trae", "loomy", "antigravity", "chatgpt", "raccoon", "codebuddy",
        )

        /**
         * 免登录即可用的供应商：一个账号都没加也要留在列表里。
         *
         * 注意不能用 `AuthKind.NONE` 判断——Kimi / ima / Capy / 智谱这些
         * 「粘贴凭证」型供应商也是 NONE，但没账号时用不了，不该占着列表。
         */
        private val ALWAYS_VISIBLE_IDS = setOf(
            "zen-free",   // OpenCode Zen 免费层，无需凭证
            "duckai",     // Duck.ai 可匿名使用
            "mirai",      // Mirai 游客登录
            "onesearch",  // AI 反代网关，自签 JWT
        )

        /**
         * 「随便填就能用」的供应商：导入框接受任意非空文本，
         * 不校验内容就能建出一个可用账号（免费公开通道）。
         *
         * 这类也要默认展示，但界面上要给出提示，让用户知道不用真的去搞凭证。
         */
        private val FILL_ANYTHING_IDS = setOf(
            "zen-free",   // 凭证固定是 public
            "duckai",     // 匿名即可
            "mirai",      // 游客自动登录
            "onesearch",  // 自签 JWT，无需登录
        )

        fun isAlwaysVisible(id: String): Boolean = id in ALWAYS_VISIBLE_IDS

        fun isFillAnything(id: String): Boolean = id in FILL_ANYTHING_IDS

        /**
         * 分组判定。[enabled] 为 false 的一律归「停用」，不再按客户端/云端分——
         * 停用是用户主动关掉的，比类型更值得优先展示。
         */
        fun of(id: String, custom: Boolean, enabled: Boolean = true): ProviderGroup = when {
            !enabled -> Disabled
            custom -> Cloud
            id.startsWith("checkin:") -> Cloud
            id.startsWith("custom:") -> Cloud
            id in CLIENT_IDS -> Client
            else -> Cloud
        }
    }
}

/**
 * 供应商列表：分类筛选 + 列表/网格双视图。
 *
 * 分类按「客户端」与「云端」划分——客户端指需要登录网页版、靠网页会话对话的，
 * 云端指直接给 API Key 的。分类只影响展示，不影响路由。
 */
@Composable
fun ProviderListScreen(
    state: AppUiState,
    onOpen: (String) -> Unit,
    onAddCustom: () -> Unit,
) {
    // 筛选与视图模式都是「用户回来还想保持」的选择，用 rememberSaveable 跨页面切换保留
    var filter by rememberSaveable { mutableStateOf(ProviderGroup.All) }
    var grid by rememberSaveable { mutableStateOf(false) }
    val gridState = rememberLazyGridState()

    // 只列「已添加账号」的供应商；无需登录的供应商（免费/公开通道）始终展示。
    // 一个账号都没加的供应商留在列表里只是噪音，用户要加账号时点右上角「+」。
    val all = state.providers
    val grouped = remember(all) { all.groupBy { ProviderGroup.of(it.id, it.custom, it.enabled) } }
    val shown = when (filter) {
        ProviderGroup.All -> all
        else -> all.filter { ProviderGroup.of(it.id, it.custom, it.enabled) == filter }
    }

    // 网格模式不能塞进 PageScaffold：那个容器自己是 verticalScroll，
    // 里面再放 LazyVerticalGrid 是嵌套同向滚动，Compose 会直接抛异常。
    if (grid) {
        GridLayout(
            subtitle = "共 ${all.size} 个",
            all = all,
            shown = shown,
            filter = filter,
            grouped = grouped,
            gridState = gridState,
            onFilter = { filter = it },
            onToggleGrid = { grid = false },
            onOpen = onOpen,
            onAddCustom = onAddCustom,
        )
        return
    }

    PageScaffold(
        title = "供应商",
        subtitle = "共 ${all.size} 个",
        // 筛选条常驻：跟着内容滚走的话，划到下面就切不了分类了
        pinned = if (all.isEmpty()) null else {
            {
                FilterRow(
                    current = filter,
                    counts = grouped.mapValues { it.value.size },
                    total = all.size,
                    onSelect = { filter = it },
                )
            }
        },
        actions = {
            Icon(
                imageVector = Icons.Filled.GridView,
                contentDescription = "切换为网格",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clickable { grid = true }.padding(6.dp),
            )
            Icon(
                Icons.Filled.Add,
                contentDescription = "添加自定义供应商",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clickable(onClick = onAddCustom).padding(6.dp),
            )
        },
    ) {
        if (all.isEmpty()) {
            SectionCard {
                EmptyHint(
                    title = "还没有供应商",
                    message = "内置供应商会在启动时自动登记；自定义供应商可点右上角「+」添加。",
                    actionLabel = "添加自定义供应商",
                    onAction = onAddCustom,
                )
            }
            return@PageScaffold
        }

        if (shown.isEmpty()) {
            SectionCard {
                EmptyHint(
                    title = "这一组还没有供应商",
                    message = "换一个分类看看，或添加自定义供应商。",
                    actionLabel = "查看全部",
                    onAction = { filter = ProviderGroup.All },
                )
            }
            return@PageScaffold
        }

        // 图标底色渐变整页只建一次，不随每张卡片重建
        val primaryContainer = MaterialTheme.colorScheme.primaryContainer
        val secondaryContainer = MaterialTheme.colorScheme.secondaryContainer
        val iconBrush = remember(primaryContainer, secondaryContainer) {
            Brush.linearGradient(listOf(primaryContainer, secondaryContainer))
        }
        for ((index, provider) in shown.withIndex()) {
            val ui = remember(provider.id) { ProviderUiRegistry.of(provider.id) }
            SectionCard(
                enterIndex = index,
                pressable = true,
                modifier = Modifier.clickable { onOpen(provider.id) },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(MaterialTheme.shapes.medium)
                            .background(iconBrush),
                        contentAlignment = Alignment.Center,
                    ) {
                        ui?.Icon(Modifier.size(28.dp))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = provider.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = ui?.description() ?: provider.id,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            AccountBadge(
                                text = "账号 ${provider.accountCount}",
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (provider.usableCount > 0) {
                                AccountBadge(
                                    text = "可用 ${provider.usableCount}",
                                    color = MaterialTheme.colorScheme.tertiaryContainer,
                                    textColor = MaterialTheme.colorScheme.onTertiaryContainer,
                                )
                            } else if (provider.accountCount > 0) {
                                AccountBadge(
                                    text = "不可用",
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    textColor = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                        }
                    }
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}

/**
 * 网格视图的整页布局。
 *
 * 独立于 PageScaffold：那个容器是 verticalScroll，
 * 里面放 LazyVerticalGrid 属于同向嵌套滚动，Compose 会抛异常。
 */
@Composable
private fun GridLayout(
    subtitle: String,
    all: List<ProviderInfo>,
    shown: List<ProviderInfo>,
    filter: ProviderGroup,
    grouped: Map<ProviderGroup, List<ProviderInfo>>,
    gridState: LazyGridState,
    onFilter: (ProviderGroup) -> Unit,
    onToggleGrid: () -> Unit,
    onOpen: (String) -> Unit,
    onAddCustom: () -> Unit,
) {
    val bottomInset = LocalBottomContentPadding.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        PageHeader(
            title = "供应商",
            subtitle = subtitle,
            actions = {
                Icon(
                    Icons.Filled.ViewAgenda,
                    contentDescription = "切换为列表",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable(onClick = onToggleGrid).padding(6.dp),
                )
                Icon(
                    Icons.Filled.Add,
                    contentDescription = "添加自定义供应商",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable(onClick = onAddCustom).padding(6.dp),
                )
            },
        )
        FilterRow(
            current = filter,
            counts = grouped.mapValues { it.value.size },
            total = all.size,
            onSelect = onFilter,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
        )
        if (shown.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(16.dp),
                contentAlignment = Alignment.TopCenter,
            ) {
                SectionCard {
                    EmptyHint(
                        title = "这一组还没有供应商",
                        message = "换一个分类看看，或添加自定义供应商。",
                        actionLabel = "查看全部",
                        onAction = { onFilter(ProviderGroup.All) },
                    )
                }
            }
            return@Column
        }
        GridBody(
            providers = shown,
            onOpen = onOpen,
            state = gridState,
            bottomInset = bottomInset,
        )
    }
}

/** 网格视图：两列方形卡片，图标居中，名称与账号数在下方。 */
@Composable
private fun GridBody(
    providers: List<ProviderInfo>,
    onOpen: (String) -> Unit,
    state: LazyGridState,
    bottomInset: Dp = 0.dp,
) {
    val primaryContainer = MaterialTheme.colorScheme.primaryContainer
    val secondaryContainer = MaterialTheme.colorScheme.secondaryContainer
    val iconBrush = remember(primaryContainer, secondaryContainer) {
        Brush.linearGradient(listOf(primaryContainer, secondaryContainer))
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        state = state,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp + bottomInset,
        ),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(providers, key = { it.id }) { provider ->
            val ui = remember(provider.id) { ProviderUiRegistry.of(provider.id) }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .clickable { onOpen(provider.id) }
                    .padding(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1.6f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(iconBrush),
                    contentAlignment = Alignment.Center,
                ) {
                    ui?.Icon(Modifier.size(36.dp))
                }
                Text(
                    text = provider.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AccountBadge(
                        text = "账号 ${provider.accountCount}",
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (provider.usableCount > 0) {
                        AccountBadge(
                            text = "可用 ${provider.usableCount}",
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            textColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                    }
                }
            }
        }
    }
}

/** 分类胶囊行：全部 / 客户端 / 云端 / 停用，带各自数量；数量为 0 的不显示。 */
@Composable
private fun FilterRow(
    current: ProviderGroup,
    counts: Map<ProviderGroup, Int>,
    total: Int,
    onSelect: (ProviderGroup) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (group in ProviderGroup.entries) {
            val count = when (group) {
                ProviderGroup.All -> total
                else -> counts[group] ?: 0
            }
            // 数量为 0 的分类不占位（「停用」尤其常见：没有停用的供应商时不该出现）
            if (group != ProviderGroup.All && count == 0) continue
            val selected = group == current
            val bg by animateColorAsState(
                targetValue = if (selected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.surfaceVariant,
                label = "filterBg",
            )
            val fg by animateColorAsState(
                targetValue = if (selected) MaterialTheme.colorScheme.onPrimary
                else MaterialTheme.colorScheme.onSurfaceVariant,
                label = "filterFg",
            )
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(bg)
                    .clickable { onSelect(group) }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
            ) {
                Text(
                    text = "${group.label} $count",
                    style = MaterialTheme.typography.labelMedium,
                    color = fg,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
        }
    }
}

@Composable
private fun AccountBadge(text: String, color: Color, textColor: Color) {
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(color)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = textColor)
    }
}
