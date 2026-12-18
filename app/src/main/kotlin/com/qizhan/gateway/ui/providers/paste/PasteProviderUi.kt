package com.qizhan.gateway.ui.providers.paste

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material3.Button
import androidx.compose.material3.Icon as MaterialIcon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.qizhan.gateway.ui.providers.ProviderUi
import com.qizhan.gateway.ui.providers.ProviderUiActions
import dev.aigw.core.pool.AccountStatus

/**
 * 通用「粘贴凭证」型供应商界面。
 *
 * 覆盖那些只需要用户贴一段 token / cookie 的供应商；
 * 各家的差异全部收在 [blurb] / [hint] 两段文案里。
 */
class PasteProviderUi(
    override val id: String,
    private val title: String,
    private val blurb: String,
    private val hint: String,
    private val accent: Color,
    private val needsLogin: Boolean = false,
) : ProviderUi {

    override fun description(): String = blurb

    @Composable
    override fun Icon(modifier: Modifier) {
        MaterialIcon(
            imageVector = Icons.Filled.Cloud,
            contentDescription = null,
            tint = accent,
            modifier = modifier,
        )
    }

    @Composable
    override fun LoginEntry(accounts: List<AccountStatus>, actions: ProviderUiActions) {
        var raw by remember { mutableStateOf("") }

        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = raw,
                onValueChange = { raw = it },
                label = { Text("粘贴凭证") },
                minLines = 2,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(onClick = { actions.onImport(id, raw) }) { Text("导入") }
                if (needsLogin) {
                    OutlinedButton(onClick = { actions.onTokenLogin(id) }) { Text("应用内登录") }
                }
            }
            if (accounts.isNotEmpty()) {
                Text(
                    "已有 ${accounts.size} 个账号，可继续导入多个",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
