package dev.aigw.app.ui.providers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.unit.dp
import dev.aigw.app.ui.QuotaPackBar
import dev.aigw.app.ui.SectionLabel

/** 账号的额度包明细（首次展示自动拉一次；打上游，结果回到 state.creditPacks）。 */
@Composable
fun CreditPacksSection(
    providerId: String,
    uid: String,
    actions: ProviderUiActions,
    label: String = "额度包",
) {
    val packs = actions.creditPacksOf(providerId, uid)
    LaunchedEffect(providerId, uid) {
        if (packs.isEmpty()) actions.onLoadCreditPacks(providerId, uid)
    }
    if (packs.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SectionLabel(label)
        for (pack in packs) QuotaPackBar(pack)
    }
}
