package xyz.mlxkj.cradwallet.ui.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog

/**
 * 币种选择器：默认从全球主流币种里挑（带中文名），也允许手输目录外的 ISO 4217 代码。
 *
 * 手输不被限制，是因为该 App 的钱只按「代码 + 金额」存储与统计，
 * 认不出中文名只影响展示文案，不会影响数据正确性。
 */
@Composable
fun CurrencyPickerField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    enabled: Boolean = true,
    modifier: Modifier = Modifier
) {
    var showPicker by remember { mutableStateOf(false) }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedTextField(
            value = value,
            onValueChange = { onValueChange(CurrencyCatalog.normalize(it).take(3)) },
            label = { Text(label) },
            placeholder = { Text(placeholder) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            enabled = enabled,
            trailingIcon = {
                IconButton(enabled = enabled, onClick = { showPicker = true }) {
                    Icon(Icons.Filled.ArrowDropDown, contentDescription = "选择币种")
                }
            }
        )
        val trimmed = CurrencyCatalog.normalize(value)
        val hint = when {
            trimmed.isEmpty() -> "未选择币种"
            CurrencyCatalog.contains(trimmed) -> CurrencyCatalog.label(trimmed)
            CurrencyCatalog.isCodeShaped(trimmed) -> "$trimmed（未收录的币种，按原代码展示）"
            else -> "币种代码需要三位字母，如 CNY / USD / JPY"
        }
        Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }

    if (showPicker) {
        CurrencyPickerDialog(
            selected = value,
            onDismiss = { showPicker = false },
            onPicked = { onValueChange(it); showPicker = false }
        )
    }
}

/** 主流币种列表；选中项打勾，未收录的币种单独放在顶部以便确认。 */
@Composable
private fun CurrencyPickerDialog(
    selected: String,
    onDismiss: () -> Unit,
    onPicked: (String) -> Unit
) {
    val current = CurrencyCatalog.normalize(selected)
    var query by rememberSaveable { mutableStateOf("") }
    val filtered = CurrencyCatalog.MAJOR.filter { info ->
        val q = query.trim()
        q.isEmpty() || info.code.contains(q.uppercase()) || info.chineseName.contains(q)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择币种") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (current.isNotEmpty() && !CurrencyCatalog.contains(current)) {
                    Text(
                        "当前：$current（未收录，保留原代码）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("搜索币种名称或代码") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (filtered.isEmpty()) {
                    Text("没有匹配的币种，可直接在输入框里填写 ISO 4217 代码。")
                } else {
                    LazyColumn(Modifier.heightIn(max = 320.dp)) {
                        items(filtered, key = { it.code }) { info ->
                            val supporting: (@Composable () -> Unit)? = if (info.code == current) {
                                { Text("当前选择", color = MaterialTheme.colorScheme.primary) }
                            } else null
                            ListItem(
                                headlineContent = { Text(CurrencyCatalog.pickerLabel(info)) },
                                supportingContent = supporting,
                                trailingContent = {
                                    Text(info.symbol, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                },
                                modifier = Modifier.clickable { onPicked(info.code) }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

