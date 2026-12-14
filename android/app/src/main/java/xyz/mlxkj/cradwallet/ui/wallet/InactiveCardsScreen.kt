package xyz.mlxkj.cradwallet.ui.wallet

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.data.entity.CardWithFaces

/**
 * 历史卡片（2.7）。
 *
 * 「注销」不再等于「删除」：注销后的卡片从默认卡包与未来提醒里消失，但资料、历史账单
 * 与资产调整记录全部保留在这里，随时可查。这样账单里引用的卡片快照永远有据可依，
 * 也不会因为一次误操作把几年的记录一笔勾销。
 *
 * 真正删除被单独放成高风险动作（[DeleteForeverDialog]）：必须手动输入卡号后四位才能确认。
 *
 * 卡面（卡种名称、尾号）已经拆到 [CardFace]，这里展示的是 [CardWithFaces]，
 * 卡面为空时由它兜底，不出现空白或「null」。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InactiveCardsScreen(
    onNavigateBack: () -> Unit,
    onOpenCard: (Long) -> Unit,
    viewModel: InactiveCardsViewModel = hiltViewModel()
) {
    val cards by viewModel.cards.collectAsStateWithLifecycle()
    var pendingDelete by remember { mutableStateOf<CardWithFaces?>(null) }
    var pendingRestore by remember { mutableStateOf<CardWithFaces?>(null) }

    val grouped = Card.LIFECYCLE_LABELS.keys
        .filter { it != Card.LIFECYCLE_ACTIVE }
        .mapNotNull { key -> cards.filter { it.card.lifecycleStatus == key }.takeIf { it.isNotEmpty() }?.let { key to it } }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("历史卡片", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (cards.isEmpty()) "暂无暂停、冻结或已注销的卡片" else "共 ${cards.size} 张非在用卡片",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        }
    ) { padding ->
        if (cards.isEmpty()) {
            EmptyHistory()
            return@Scaffold
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 6.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item { PolicyHint() }
            grouped.forEach { (status, list) ->
                item(key = "header-$status") {
                    Text(
                        "${Card.lifecycleLabel(status)}（${list.size}）",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 10.dp, bottom = 2.dp)
                    )
                }
                items(list, key = { it.card.id }) { card ->
                    HistoryCardRow(
                        card = card,
                        onClick = { onOpenCard(card.card.id) },
                        onRestore = { pendingRestore = card },
                        onDelete = { pendingDelete = card }
                    )
                }
            }
        }
    }

    pendingRestore?.let { card ->
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text("恢复使用") },
            text = { Text("「${card.card.institution} · ${card.displayName}」将回到默认卡包，并重新参与账单提醒与待办推导。") },
            confirmButton = {
                TextButton(onClick = { viewModel.restore(card.card); pendingRestore = null }) { Text("恢复") }
            },
            dismissButton = { TextButton(onClick = { pendingRestore = null }) { Text("取消") } }
        )
    }

    pendingDelete?.let { card ->
        DeleteForeverDialog(
            tail = card.tailNumber.orEmpty(),
            onDismiss = { pendingDelete = null },
            onConfirm = { viewModel.deleteForever(card.card); pendingDelete = null }
        )
    }
}

@Composable
private fun PolicyHint() {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.Top) {
            Icon(
                Icons.Filled.History, null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.width(10.dp))
            Text(
                "暂停、冻结、已注销的卡片不再出现在卡包和未来提醒中，也不会再新增账单；" +
                    "历史账单与卡片资料快照完整保留，随时可查。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun HistoryCardRow(
    card: CardWithFaces,
    onClick: () -> Unit,
    onRestore: () -> Unit,
    onDelete: () -> Unit
) {
    val accent = when (card.card.lifecycleStatus) {
        Card.LIFECYCLE_CLOSED -> MaterialTheme.colorScheme.error
        Card.LIFECYCLE_FROZEN -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("${card.card.institution} · ${card.displayName}", fontWeight = FontWeight.SemiBold)
                    Text(
                        buildString {
                            append(if (card.card.cardType == CardType.CREDIT) "信用卡" else "借记卡")
                            card.tailNumber?.takeIf { it.isNotBlank() }?.let { append(" · 尾号").append(it) }
                            append(" · ").append(card.card.baseCurrency)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Surface(shape = RoundedCornerShape(8.dp), color = accent.copy(alpha = 0.14f)) {
                    Text(
                        Card.lifecycleLabel(card.card.lifecycleStatus),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = accent,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = onRestore) {
                    Icon(Icons.Filled.Restore, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("恢复使用")
                }
                TextButton(onClick = onDelete) {
                    Icon(Icons.Filled.DeleteForever, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.width(6.dp))
                    Text("彻底删除", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun EmptyHistory() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(36.dp)
        ) {
            Icon(
                Icons.Filled.History, null,
                modifier = Modifier.size(56.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text("暂无历史卡片", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(
                "把不再使用的卡片设为「暂停」「冻结」或「已注销」后，\n它们会归档到这里，资料与历史记录都不会丢。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
