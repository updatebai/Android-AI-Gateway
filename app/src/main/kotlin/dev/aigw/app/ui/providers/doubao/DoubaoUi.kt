package dev.aigw.app.ui.providers.doubao

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Face
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.aigw.app.DoubaoLoginActivity
import dev.aigw.app.ui.OutlineActionButton
import dev.aigw.app.ui.SectionCard
import dev.aigw.app.ui.SectionLabel
import dev.aigw.app.ui.providers.ProviderUi
import dev.aigw.app.ui.providers.ProviderUiActions
import dev.aigw.core.pool.AccountStatus

/** 豆包（www.doubao.com）：应用内网页登录（手机号验证码 / 扫码）回传 Cookie，也支持粘贴 Cookie 导入。 */
class DoubaoUi : ProviderUi {

    override val id: String = "doubao"

    override fun description(): String = "豆包（应用内网页登录）"

    @Composable
    override fun Icon(modifier: Modifier) {
        Icon(
            Icons.Filled.Face,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = modifier,
        )
    }

    @Composable
    override fun LoginEntry(accounts: List<AccountStatus>, actions: ProviderUiActions) {
        val context = LocalContext.current
        val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val cookies = res.data?.getStringExtra(DoubaoLoginActivity.EXTRA_COOKIES).orEmpty()
            if (res.resultCode == Activity.RESULT_OK && cookies.isNotBlank()) {
                actions.onImport(id, cookies)
            }
        }
        var expanded by remember { mutableStateOf(false) }
        var raw by remember { mutableStateOf("") }
        SectionCard(enterIndex = 0) {
            SectionLabel("登录 · 豆包网页版")
            Button(
                onClick = { launcher.launch(Intent(context, DoubaoLoginActivity::class.java)) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("打开豆包登录页")
            }
            Text(
                text = "在应用内打开 www.doubao.com，用手机号验证码或豆包 App 扫码登录，登录成功后自动添加账号。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlineActionButton(
                text = if (expanded) "收起粘贴导入" else "粘贴 Cookie 导入",
            ) { expanded = !expanded }
            if (expanded) {
                OutlinedTextField(
                    value = raw,
                    onValueChange = { raw = it },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                    maxLines = 6,
                    label = { Text("Cookie（含 sessionid）") },
                )
                Button(
                    onClick = {
                        actions.onImport(id, raw.trim())
                        raw = ""
                    },
                    enabled = raw.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("导入")
                }
            }
        }
    }

    @Composable
    override fun AccountExtra(status: AccountStatus, actions: ProviderUiActions) {
        if (status.detail.isNotEmpty()) {
            Text(
                text = status.detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
