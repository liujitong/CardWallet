package xyz.mlxkj.cradwallet.ui.profile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.filled.Link
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.compose.foundation.text.KeyboardOptions
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import xyz.mlxkj.cradwallet.data.repository.ManagedCard
import xyz.mlxkj.cradwallet.data.repository.ShareCandidate
import xyz.mlxkj.cradwallet.data.repository.SharedAccountSummary
import xyz.mlxkj.cradwallet.ui.asset.moneyText

/**
 * 账户管理：看清「哪张卡归哪个账户」，并管理用户自己建立的卡片共享。
 *
 * 三类账户都在这里出现：
 * - **银行级统一账户**（如招商银行）：只读展示成员、欠款、币种与账单日/还款日，
 *   点进账户详情页；成员**不能**在这里逐张移出——那要改银行统一结算模式；
 * - **卡片共享账户**：用户把两张卡关联到同一个账户，可加入 / 移出；
 * - **还没放卡的账户**：把记错账户的卡放回去的落点。
 *
 * 未开启银行级统一结算的银行**不会**再出现遗留的「XX个人消费账户」空壳：
 * 展示层用 [legacyUnifiedAccountIds] 排除，库里也由转换工具清掉。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountManagementScreen(
    onNavigateBack: () -> Unit,
    /** 点成员卡时跳到那张卡的详情页：卡面、年费、备注都在那边，这里不重复。 */
    onOpenCard: (Long) -> Unit,
    /** 点「账户详情」时跳到账户详情页：成员、欠款、账单日/还款日在那里。 */
    onOpenAccount: (Long) -> Unit = {},
    viewModel: AccountManagementViewModel = hiltViewModel(),
) {
    val accounts by viewModel.accounts.collectAsStateWithLifecycle()
    val sourceCards by viewModel.sourceCards.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    // 对话框的两类目标：移出某张卡 / 往某个账户里加卡
    var detachTarget by remember { mutableStateOf<Pair<SharedAccountSummary, ManagedCard>?>(null) }
    var joinTarget by remember { mutableStateOf<SharedAccountSummary?>(null) }
    var joinCandidates by remember { mutableStateOf<List<ShareCandidate>>(emptyList()) }
    /** 账户共享：第一步选「要并出去的那张卡」，第二步选「并到哪张卡上」。 */
    var sharePickerOpen by remember { mutableStateOf(false) }
    var shareSecond by remember { mutableStateOf<Pair<ShareCandidate, List<ShareCandidate>>?>(null) }

    LaunchedEffect(message) {
        val text = message ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(text)
        viewModel.consumeMessage()
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text("账户管理") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.padding(padding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp)
        ) {
            item {
                Text(
                    text = "这里管理「卡片与账户的归属关系」：把卡放进某个账户、从共用账户里移出来、"
                        + "或新建共享。卡记得不对时，先在下面找到它该去的账户（可能就是那个"
                        + "「还没放卡」的），再把它放进去。银行级统一账户也在这里显示，"
                        + "成员由「银行管理」里的统一结算开关管理。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
            // 新建共享放在最前面：以前它躲在卡片详情页，和「归属的统一账户」
            // 并排出现，两个入口指向同一件事，用户分不清区别。
            item {
                NewShareCard(enabled = sourceCards.isNotEmpty(), onClick = { sharePickerOpen = true })
            }
            if (accounts.isEmpty()) {
                item {
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text("还没有需要管理的账户", style = MaterialTheme.typography.bodyLarge)
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "有卡共用一个账户、或有账户还没放卡时，会在这里出现。"
                                + "也可以先用上面的「新建共享」把两张同行的卡关联起来。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                }
            }
            items(accounts, key = { it.accountId }) { account ->
                SharedAccountCard(
                    account = account,
                    onDetach = { card -> detachTarget = account to card },
                    onOpenCard = onOpenCard,
                    onOpenAccount = { onOpenAccount(account.accountId) },
                    onJoin = {
                        viewModel.loadCandidates(account.accountId) { list ->
                            joinCandidates = list
                            joinTarget = account
                        }
                    }
                )
            }
        }
    }

    // 第一步：哪张卡要把账务并出去
    if (sharePickerOpen) {
        PickerDialog(
            title = "哪张卡要共享账户？",
            emptyText = "还没有在用的信用卡。",
            items = sourceCards,
            onDismiss = { sharePickerOpen = false },
            onPick = { source ->
                sharePickerOpen = false
                viewModel.loadShareCandidates(source.cardId) { list -> shareSecond = source to list }
            }
        )
    }

    // 第二步：并到哪张卡上（候选由仓储按「同一家银行」给出，界面不自己放宽）
    shareSecond?.let { (source, candidates) ->
        PickerDialog(
            title = "「${source.title}」与哪张卡共享？",
            emptyText = "这家银行没有其它可共享的信用卡。先新增一张这家银行的卡，再回来。",
            items = candidates,
            onDismiss = { shareSecond = null },
            onPick = { target ->
                shareSecond = null
                viewModel.shareAccounts(source, target)
            }
        )
    }

    detachTarget?.let { (account, card) ->
        DetachDialog(
            account = account,
            card = card,
            onDismiss = { detachTarget = null },
            onConfirm = { takeOver ->
                detachTarget = null
                viewModel.detach(card, takeOver)
            }
        )
    }

    joinTarget?.let { account ->
        JoinDialog(
            account = account,
            candidates = joinCandidates,
            onDismiss = { joinTarget = null },
            onPick = { candidate ->
                joinTarget = null
                viewModel.join(candidate, account)
            }
        )
    }
}

/**
 * 一个账户的成员卡与操作。
 *
 * 成员卡整行可点 → 跳到那张卡的详情页：卡面、年费、备注都在那边，
 * 这里只负责「这张卡归哪个账户」这件事，不把卡片信息重复一遍。
 *
 * **只列在用的卡**：[SharedAccountSummary.cards] 已经滤掉已注销的卡（注销的卡不再
 * 参与归属调整，移出会替它新建账户、把头寸搬走）。数量上仍要能区分「还没放卡」
 * 和「卡都注销了」——两种情况成员列表都是空的，但只有前者是「把卡放回去」的落点。
 *
 * **银行级统一账户只读**：成员、欠款、币种与账单日/还款日照常展示，但移出 / 加入
 * 这两个按钮不出现——统一结算下逐张增删成员会与模式开关的口径打架，
 * 要改请走「银行管理」里的统一结算开关。
 */
@Composable
private fun SharedAccountCard(
    account: SharedAccountSummary,
    onDetach: (ManagedCard) -> Unit,
    onOpenCard: (Long) -> Unit,
    onOpenAccount: () -> Unit,
    onJoin: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(
                text = account.accountName,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = buildList {
                    add(account.institution)
                    if (account.bankUnified) add("银行统一账户")
                    when {
                        // 统一账户不报卡数：它的成员由银行模式开关决定，不是这里的操作对象。
                        account.cards.isNotEmpty() ->
                            if (!account.bankUnified) add("${account.cards.size} 张卡共用此账户")
                        // 卡都注销了：成员列表是空的，但它不是「把卡放回去」的落点。
                        account.closedCardCount > 0 -> add("卡已注销")
                        // 空账户不能写成「0 张卡共用此账户」——听起来像出错了。
                        // 它本来就是「卡还没放进来（或放错了地方）」，
                        // 用户正是在这里把它放回去，所以要直说它的用途。
                        else -> add("还没放卡")
                    }
                    if (account.billingDay != null) add("账单日 ${account.billingDay}")
                    if (account.repaymentDay != null) add("还款日 ${account.repaymentDay}")
                }.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline
            )
            if (!account.bankUnified && account.cards.isEmpty() && account.closedCardCount == 0) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "这张账户上还没有卡。如果某张卡的账记得不对，用下面的按钮把它放进来。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
            if (account.debts.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "当前欠款 " + account.debts.joinToString(" / ") {
                        moneyText(it.currency, it.amount, liability = true)
                    },
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            Spacer(Modifier.height(8.dp))
            HorizontalDivider()
            account.cards.forEach { card ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clickable { onOpenCard(card.cardId) },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(card.title, style = MaterialTheme.typography.bodyLarge)
                        if (card.subtitle.isNotBlank()) {
                            Text(
                                card.subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.outline
                            )
                        }
                    }
                    Text("详情 ›", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    if (!account.bankUnified) {
                        TextButton(onClick = { onDetach(card) }) { Text("移出") }
                    }
                }
            }
            if (account.bankUnified) {
                // 统一账户的入口：成员、欠款、账单日/还款日与账单都在账户详情页，
                // 改动则回「银行管理」里的统一结算开关。
                TextButton(onClick = onOpenAccount) { Text("账户详情 ›") }
            } else {
                TextButton(onClick = onJoin) {
                    Icon(Icons.Filled.PersonAdd, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("添加卡片到这个账户")
                }
            }
        }
    }
}

/**
 * 「新建共享」入口卡。
 *
 * 以前这个能力藏在卡片详情页里，与「归属的统一账户」并排出现——两个入口指向
 * 同一件事，用户无从分辨。挪到账户管理页之后，建 / 拆都在同一个地方完成。
 */
@Composable
private fun NewShareCard(enabled: Boolean, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, onClick = onClick)
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "新建卡片共享",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    "两张卡共用一份账务：欠款与存款只记一次，年费各自独立",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
            Icon(Icons.Filled.Link, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        }
    }
}

/** 卡片选择框：候选由仓储给（能不能共享是银行约束，界面不自己放宽）。 */
@Composable
private fun PickerDialog(
    title: String,
    emptyText: String,
    items: List<ShareCandidate>,
    onDismiss: () -> Unit,
    onPick: (ShareCandidate) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            if (items.isEmpty()) {
                Text(emptyText, style = MaterialTheme.typography.bodyMedium)
            } else {
                LazyColumn {
                    items(items, key = { it.cardId }) { candidate ->
                        ListItem(
                            headlineContent = { Text(candidate.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = {
                                Text(candidate.subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            },
                            modifier = Modifier.clickable { onPick(candidate) }
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

/**
 * 移出确认：让用户填「这张卡带走多少欠款」。
 *
 * 不替用户决定——欠款是账户级的，系统不知道该按什么比例拆，填 0 就是全部留在
 * 共用账户上。
 */
@Composable
private fun DetachDialog(
    account: SharedAccountSummary,
    card: ManagedCard,
    onDismiss: () -> Unit,
    onConfirm: (Map<String, Double>) -> Unit,
) {
    var amounts by remember {
        mutableStateOf(account.debts.associate { it.currency to "0" })
    }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("移出「${card.title}」") },
        text = {
            Column {
                Text(
                    text = "移出后它会用自己的账户记账，账单日与还款日沿用现在的设置。",
                    style = MaterialTheme.typography.bodyMedium
                )
                if (account.debts.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "账户当前的欠款，你可以决定让这张卡带走多少：",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Spacer(Modifier.height(8.dp))
                    account.debts.forEach { debt ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(debt.currency, fontWeight = FontWeight.Bold)
                                Text(
                                    text = "当前 ${moneyText(debt.currency, debt.amount, liability = true)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.outline
                                )
                            }
                            OutlinedTextField(
                                value = amounts[debt.currency] ?: "0",
                                onValueChange = { raw ->
                                    amounts = amounts + (debt.currency to raw)
                                    error = null
                                },
                                label = { Text("带走") },
                                singleLine = true,
                                modifier = Modifier.width(130.dp),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                isError = error != null
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                    if (error != null) {
                        Text(
                            text = error.orEmpty(),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        Text(
                            text = "填 0 表示欠款全部留在共用账户上",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val parsed = linkedMapOf<String, Double>()
                var bad: String? = null
                for (debt in account.debts) {
                    val raw = amounts[debt.currency]?.trim().orEmpty()
                    if (raw.isEmpty()) continue
                    val value = raw.toDoubleOrNull()
                    if (value == null || value < 0.0) {
                        bad = "「$raw」不是有效的金额"
                        break
                    }
                    if (value == 0.0) continue
                    val current = debt.amount
                    if (current == null) {
                        bad = "${debt.currency} 的欠款还没登记，不能转移金额"
                        break
                    }
                    if (value > current + 0.005) {
                        bad = "${debt.currency} 最多能带走 $current"
                        break
                    }
                    parsed[debt.currency] = value
                }
                if (bad != null) error = bad else onConfirm(parsed)
            }) { Text("移出") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
private fun JoinDialog(
    account: SharedAccountSummary,
    candidates: List<ShareCandidate>,
    onDismiss: () -> Unit,
    onPick: (ShareCandidate) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("把卡片加入「${account.accountName}」") },
        text = {
            if (candidates.isEmpty()) {
                Text(
                    text = "没有可加入的卡片：只有同一家银行、当前又不在这个账户上的信用卡才能加进来。",
                    style = MaterialTheme.typography.bodyMedium
                )
            } else {
                LazyColumn {
                    items(candidates, key = { it.cardId }) { candidate ->
                        ListItem(
                            headlineContent = { Text(candidate.title) },
                            supportingContent = { Text(candidate.subtitle) },
                            modifier = Modifier.clickable { onPick(candidate) }
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}
