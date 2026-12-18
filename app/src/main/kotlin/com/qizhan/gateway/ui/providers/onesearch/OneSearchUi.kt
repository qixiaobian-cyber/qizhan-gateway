package com.qizhan.gateway.ui.providers.onesearch

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material3.Button
import androidx.compose.material3.Icon as MaterialIcon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.qizhan.gateway.ui.providers.ProviderUi
import com.qizhan.gateway.ui.providers.ProviderUiActions
import dev.aigw.core.pool.AccountStatus

object OneSearchUi : ProviderUi {

    override val id: String = "onesearch"

    override fun description(): String = "OneSearch 上游反代，无需登录，token 自动签发"

    @Composable
    override fun Icon(modifier: Modifier) {
        MaterialIcon(
            imageVector = Icons.Filled.Dns,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = modifier,
        )
    }

    @Composable
    override fun LoginEntry(accounts: List<AccountStatus>, actions: ProviderUiActions) {
        var raw by remember { mutableStateOf("") }
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                text = "AI 反代网关",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = "无需登录：SECRET 硬编码在 APK 里，token 自动签发。填任意内容点导入即可。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = raw,
                onValueChange = { raw = it },
                label = { Text("随便填点什么") },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
            Button(
                onClick = { actions.onImport(id, raw) },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            ) {
                Text("导入")
            }
        }
    }
}
