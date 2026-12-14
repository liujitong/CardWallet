package xyz.mlxkj.cradwallet.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import xyz.mlxkj.cradwallet.data.entity.Bank

/**
 * 银行选择器——资产页 / 贷款页 / 投资页 / 卡包 / 外币还款助手 / 授信额度共用。
 *
 * - **列表呈现方式与卡包一致**：每行使用 [BankLogoLockup]（白底圆角 + 横版 Logo + 品牌名）。
 * - 可选允许「不指定银行」（投资场景用）。贷款一般要求指定所以传 false。
 * - 选中后通过 [onPick] 回调返回 `Bank?`。
 * - Modal Bottom Sheet：点击空白处或返回键关闭。
 *
 * [subtitle] 由调用方给：标题下那行小字决定了用户知不知道自己在选什么
 * （选贷款银行和选购汇银行不是一回事）。留空则不显示那一行。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BankPickerSheet(
    banks: List<Bank>,
    selected: String?,
    allowNone: Boolean,
    onPick: (Bank?) -> Unit,
    onDismiss: () -> Unit,
    subtitle: String = "选择贷款或投资所属的银行",
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, bottom = 28.dp)
        ) {
            Text(
                "选择银行",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
            if (subtitle.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(14.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Spacer(Modifier.height(6.dp))
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 6.dp)
            ) {
                if (allowNone) {
                    item(key = "__none__") {
                        BankPickerRow(
                            selected = selected == null,
                            title = "不指定银行",
                            bank = null,
                            onClick = { onPick(null) }
                        )
                    }
                }
                items(banks, key = { it.code }) { bank ->
                    BankPickerRow(
                        selected = bank.code == selected,
                        title = bank.displayName,
                        bank = bank,
                        onClick = { onPick(bank) }
                    )
                }
                // 给最后一项预留底部空间，避免被系统手势区压住
                item { Spacer(Modifier.height(40.dp)) }
            }
        }
    }
}

@Composable
private fun BankPickerRow(
    selected: Boolean,
    title: String,
    bank: Bank?,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 68.dp, max = 68.dp),
        shape = RoundedCornerShape(18.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        onClick = onClick
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (bank == null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Box(
                        modifier = Modifier
                            .height(28.dp)
                            .padding(horizontal = 18.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "无",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            } else {
                BankLogoLockup(
                    bank = bank,
                    modifier = Modifier
                        .width(168.dp)
                        .height(44.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (bank != null) {
                    Text(
                        text = "代码 ${bank.code}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
            }
            if (selected) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}
