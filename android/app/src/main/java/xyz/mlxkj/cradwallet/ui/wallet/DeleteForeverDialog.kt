package xyz.mlxkj.cradwallet.ui.wallet

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * 「彻底删除卡片」的高风险确认框（2.7）。
 *
 * 2.7 起**注销不再等于删除**：正常做法是在编辑卡片里把状态改成「已注销」，
 * 卡片会从卡包与未来提醒中退出，但资料与历史账单全部保留、随时可以恢复。
 * 因此真正删除必须是一道明确的、需要停下来动手输入的门槛——只点一次「确定」不算确认。
 *
 * 本对话框**只在「我的 → 历史卡片」里使用**：卡包、卡片列表、卡片详情页都不提供永久删除，
 * 那三处只做暂停 / 冻结 / 注销。
 *
 * 卡号后四位从卡面（[CardFace]）取，由调用方算好通过 [tail] 传入，
 * 这里不再直接读 `Card` 上已经不存在的 `cardNumber`。
 */
@Composable
internal fun DeleteForeverDialog(
    tail: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    var input by remember { mutableStateOf("") }
    val matches = input.trim() == tail

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.WarningAmber, null, tint = MaterialTheme.colorScheme.error) },
        title = { Text("彻底删除卡片") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("此操作不可撤销，影响如下：", color = MaterialTheme.colorScheme.error)
                Text("· 套卡共享关系会被清理（被删除的卡与它的套卡成员都不再共享额度与资产；共享账户里的金额仍记在成员名下）；", style = MaterialTheme.typography.bodySmall)
                Text("· 卡片资料（卡面、卡号、账单日、还款日、额度等）会被删除，之后无法在应用里查到这张卡；", style = MaterialTheme.typography.bodySmall)
                Text("· 历史账单、还款流水与资产调整记录**仍然保留**，不会被一起删掉——卡片被删后这些记录依然不会参与未来的账单日提醒。", style = MaterialTheme.typography.bodySmall)
                Text(
                    "如果只是不再使用这张卡，请改为「已注销」：注销后卡片同样退出卡包、不再产生新的账单提醒，但资料与历史账单完整保留，历史欠款照常提醒还款，也可以随时恢复。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "请输入卡号后四位确认（$tail）：",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    input,
                    { value -> input = value.filter { it.isDigit() }.take(4) },
                    label = { Text("卡号后四位") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = matches) {
                Text("确认删除", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
