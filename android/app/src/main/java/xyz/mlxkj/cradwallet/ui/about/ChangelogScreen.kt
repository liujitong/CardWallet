package xyz.mlxkj.cradwallet.ui.about

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import xyz.mlxkj.cradwallet.ui.component.RELEASE_NOTES
import xyz.mlxkj.cradwallet.ui.component.ReleaseNote
import xyz.mlxkj.cradwallet.ui.component.VISIBLE_RELEASE_COUNT
import xyz.mlxkj.cradwallet.util.AppVersion

/**
 * 更新日志页（「我的 → 关于 → 更新日志」）。
 *
 * 默认只展开最近 [VISIBLE_RELEASE_COUNT] 个版本，更早的折叠在一个按钮后面，
 * 点开才渲染——避免首屏被历史版本淹没，也让「这次到底改了什么」一眼可见。
 *
 * 与首启弹窗（`MainActivity`）读的是同一份 [RELEASE_NOTES]，两处不会各说各话。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChangelogScreen(onNavigateBack: () -> Unit = {}) {
    val context = LocalContext.current
    val currentVersion = AppVersion.name(context)
    var expanded by rememberSaveable { mutableStateOf(false) }

    val visibleCount = if (expanded) RELEASE_NOTES.size else minOf(VISIBLE_RELEASE_COUNT, RELEASE_NOTES.size)
    val shown = RELEASE_NOTES.take(visibleCount)
    val hiddenCount = RELEASE_NOTES.size - visibleCount
    val collapsible = RELEASE_NOTES.size > VISIBLE_RELEASE_COUNT

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("更新日志") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "当前版本 ${AppVersion.displayName(context)}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        if (collapsible) "默认只展开最近 $VISIBLE_RELEASE_COUNT 个版本，更早的可以点开查看。"
                        else "这里列出了全部版本的更新记录。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            items(shown, key = { it.version }) { note ->
                ReleaseNoteCard(note = note, isCurrent = note.version == currentVersion)
            }

            if (hiddenCount > 0) {
                item {
                    OutlinedButton(
                        onClick = { expanded = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("查看更早的 $hiddenCount 个版本")
                    }
                }
            } else if (collapsible) {
                item {
                    TextButton(
                        onClick = { expanded = false },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("收起更早的版本")
                    }
                }
            }
        }
    }
}

/** 单个版本的更新日志卡片；当前安装的版本会高亮并标注「当前版本」。 */
@Composable
private fun ReleaseNoteCard(note: ReleaseNote, isCurrent: Boolean) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isCurrent) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceContainer
        )
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "v${note.version}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                if (isCurrent) {
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.primary
                    ) {
                        Text(
                            "当前版本",
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    }
                }
            }
            note.items.forEach { item ->
                Row(verticalAlignment = Alignment.Top) {
                    Text("•", style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        item,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
