package xyz.mlxkj.cradwallet.ui.component

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * 各列表页右上角的「新增」入口：圆角方块 + 加号。
 *
 * 2.0BC 起全应用的新增入口统一放在 `TopAppBar` 的 `actions` 槽位，取代原先右下角的
 * 悬浮按钮——FAB 会盖住列表最后一条内容，而且各页形态不一（卡包/贷款/投资用带文字的
 * `ExtendedFloatingActionButton`，银行/卡组织用纯图标 `FloatingActionButton`）。
 *
 * 尺寸固定 40dp，保证在 `TopAppBar` 里与标题居中对齐；颜色走 `primaryContainer`，
 * 让「这里是主要的写操作」一眼可辨。
 */
@Composable
fun AddActionButton(
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        modifier = modifier.size(40.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                Icons.Filled.Add,
                contentDescription = contentDescription,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}
