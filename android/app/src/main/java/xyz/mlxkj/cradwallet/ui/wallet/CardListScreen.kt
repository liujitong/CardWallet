package xyz.mlxkj.cradwallet.ui.wallet

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.CreditCard
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.data.entity.Bank
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardOrganizationLogo
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.data.entity.CardWithFaces
import xyz.mlxkj.cradwallet.ui.component.AddActionButton
import xyz.mlxkj.cradwallet.ui.component.BankCardItem
import xyz.mlxkj.cradwallet.ui.component.BankSmallLogo
import xyz.mlxkj.cradwallet.ui.asset.moneyText

private enum class CardFilter(val label: String) {
    ALL("全部"), DEBIT("储蓄卡"), CREDIT("信用卡")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CardListScreen(
    onCardClick: (Long) -> Unit,
    onAddCard: () -> Unit,
    /** 卡面板上的「归属」：统一账户的欠款与日期都在账户里，点击直达账户详情。 */
    onOpenCreditAccount: (Long) -> Unit = {},
    viewModel: CardListViewModel = hiltViewModel()
) {
    val allCards by viewModel.allCards.collectAsStateWithLifecycle()
    val debitCards by viewModel.debitCards.collectAsStateWithLifecycle()
    val creditCards by viewModel.creditCards.collectAsStateWithLifecycle()
    val logoMap by viewModel.logoMap.collectAsStateWithLifecycle()
    val bankMap by viewModel.bankMap.collectAsStateWithLifecycle()
    val assetSummaries by viewModel.assetSummaries.collectAsStateWithLifecycle()
    var isSearchMode by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var managingCardId by remember { mutableStateOf<Long?>(null) }
    var currentFilter by rememberSaveable { mutableStateOf(CardFilter.ALL) }
    var selectedCardId by rememberSaveable { mutableStateOf<Long?>(null) }

    // 列表展示的卡名/尾号/卡组织都来自卡面（CardWithFaces），卡面为空时这些字段为 null，
    // 用安全调用兜底，不会出现「null」字样。
    val filteredCards = remember(allCards, debitCards, creditCards, currentFilter, searchQuery) {
        val source = when (currentFilter) {
            CardFilter.ALL -> allCards
            CardFilter.DEBIT -> debitCards
            CardFilter.CREDIT -> creditCards
        }
        val query = searchQuery.trim()
        if (query.isEmpty()) source else source.filter {
            it.card.institution.contains(query, true) ||
                it.displayName.contains(query, true) ||
                (it.tailNumber?.contains(query) == true)
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            if (isSearchMode) {
                SearchBar(
                    inputField = {
                        SearchBarDefaults.InputField(
                            query = searchQuery,
                            onQueryChange = { searchQuery = it },
                            onSearch = {},
                            expanded = false,
                            onExpandedChange = {},
                            placeholder = { Text("搜索银行、卡种或尾号") },
                            leadingIcon = {
                                IconButton(onClick = { isSearchMode = false; searchQuery = "" }) {
                                    Icon(Icons.Filled.Search, contentDescription = "关闭搜索")
                                }
                            }
                        )
                    },
                    expanded = false,
                    onExpandedChange = {},
                    modifier = Modifier.fillMaxWidth()
                ) {}
            } else {
                TopAppBar(
                    title = {
                        Column {
                            Text("卡包")
                            Text("${filteredCards.size} 张卡片", style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    actions = {
                        IconButton(onClick = { isSearchMode = true }) {
                            Icon(Icons.Filled.Search, contentDescription = "搜索", tint = MaterialTheme.colorScheme.onSurface)
                        }
                        AddActionButton(
                            contentDescription = "添加卡片",
                            onClick = onAddCard,
                            modifier = Modifier.padding(end = 8.dp)
                        )
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
                )
            }
        }
    ) { paddingValues ->
        Column(Modifier.fillMaxSize().padding(paddingValues)) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CardFilter.entries.forEach { filter ->
                    FilterChip(
                        selected = currentFilter == filter,
                        onClick = { currentFilter = filter },
                        label = { Text(filter.label) }
                    )
                }
            }

            if (filteredCards.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                            Icon(Icons.Outlined.CreditCard, null, Modifier.padding(22.dp).size(52.dp),
                                tint = MaterialTheme.colorScheme.primary)
                        }
                        Text(if (searchQuery.isNotBlank()) "没有匹配的卡片" else "还没有卡片",
                            style = MaterialTheme.typography.titleMedium)
                        Text("添加卡片后，它们会像钱包一样叠放在这里",
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            } else {
                WalletCardStack(
                    cards = filteredCards,
                    bankFor = { bankMap[it.card.institution] },
                    logoFor = { it.organization?.let { org -> logoMap[org.name] } },
                    accountFor = { assetSummaries[it.card.id] },
                    selectedCardId = selectedCardId,
                    onOpenCreditAccount = onOpenCreditAccount,
                    onClick = {
                        if (selectedCardId == it.card.id) onCardClick(it.card.id) else selectedCardId = it.card.id
                    },
                    onLongClick = { managingCardId = it.card.id }
                )
            }
        }
    }

    // 长按卡片 = 改卡片状态（暂停 / 冻结 / 注销），**不是删除**。
    // 永久删除只放在「我的 → 历史卡片」里，并要求手动输入卡号后四位。
    val longPressedCard = managingCardId?.let { id -> filteredCards.find { it.card.id == id } }
    if (longPressedCard != null) {
        AlertDialog(
            onDismissRequest = { managingCardId = null },
            title = { Text("${longPressedCard.card.institution} ${longPressedCard.displayName}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("不用这张卡了？停用它而不是删除它——资料、历史账单和还款记录都会保留。", style = MaterialTheme.typography.bodySmall)
                    Text("· 暂停使用 / 已冻结：不在卡包展示，但账单与还款提醒照常。", style = MaterialTheme.typography.bodySmall)
                    Text("· 已注销：不再产生新账单提醒，历史欠款仍可继续还款。", style = MaterialTheme.typography.bodySmall)
                    Text("以上三种状态都可以在「我的 → 历史卡片」里恢复。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("永久删除只在「我的 → 历史卡片」中提供，需要输入卡号后四位确认。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.setLifecycle(longPressedCard.card, Card.LIFECYCLE_CLOSED)
                    managingCardId = null
                }) { Text("注销卡片") }
            },
            dismissButton = {
                Column {
                    Row {
                        TextButton(onClick = {
                            viewModel.setLifecycle(longPressedCard.card, Card.LIFECYCLE_PAUSED)
                            managingCardId = null
                        }) { Text("暂停使用") }
                        TextButton(onClick = {
                            viewModel.setLifecycle(longPressedCard.card, Card.LIFECYCLE_FROZEN)
                            managingCardId = null
                        }) { Text("冻结") }
                    }
                    TextButton(onClick = { managingCardId = null }) { Text("取消") }
                }
            }
        )
    }
}

/** Apple Wallet 风格纵向叠放：上方只露出卡头，最后一张完整显示，整体可上下滑动。 */
@Composable
private fun WalletCardStack(
    cards: List<CardWithFaces>,
    bankFor: (CardWithFaces) -> xyz.mlxkj.cradwallet.data.entity.Bank?,
    logoFor: (CardWithFaces) -> xyz.mlxkj.cradwallet.data.entity.CardOrganizationLogo?,
    accountFor: (CardWithFaces) -> CardAssetSummary?,
    selectedCardId: Long?,
    onOpenCreditAccount: (Long) -> Unit = {},
    onClick: (CardWithFaces) -> Unit,
    onLongClick: (CardWithFaces) -> Unit
) {
    val scroll = rememberScrollState()
    // 卡片一多就需要滚动。选中某张后它会动画移动到栈顶，而栈顶可能正好在当前视口之上，
    // 于是「选了卡却看不到卡」。这里在选中变化的瞬间平滑滚回顶部，保证选中的卡与详情面板立即入眼。
    LaunchedEffect(selectedCardId) {
        if (selectedCardId != null && scroll.value != 0) {
            scroll.animateScrollTo(0)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val horizontalPadding = 20.dp
        val cardWidth = maxWidth - horizontalPadding * 2
        val cardHeight = cardWidth / 1.586f
        val peek = 76.dp
        // 详情面板的行数随内容变化：一个币种一行欠款，套卡还会多一行共享说明。
        // 固定常量必然要么留太大空隙、要么压住下面的卡片，所以改成**实测**面板高度——
        // 量到之前先用一个保守初值，量到之后所有卡片按真实高度定位。
        var measuredPanelPx by remember { mutableStateOf(0) }
        val measuredPanel = with(LocalDensity.current) { measuredPanelPx.toDp() }
        val detailHeight = if (measuredPanelPx > 0) measuredPanel else 148.dp
        val selectedGap = 28.dp
        val hasSelection = cards.any { it.card.id == selectedCardId }
        val stackHeight = if (hasSelection) {
            cardHeight + detailHeight + selectedGap + peek * (cards.size - 1) + 88.dp
        } else cardHeight + peek * (cards.size - 1) + 88.dp
        val selectedIndex = cards.indexOfFirst { it.card.id == selectedCardId }
        val remainingCards = if (selectedIndex >= 0) cards.filter { it.card.id != selectedCardId } else emptyList()
        Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
            Box(Modifier.fillMaxWidth().height(stackHeight).padding(horizontal = horizontalPadding)) {
                cards.forEachIndexed { index, card ->
                    val depth = (cards.lastIndex - index).coerceAtMost(5)
                    val isSelected = card.card.id == selectedCardId
                    val targetY = if (selectedIndex < 0) {
                        peek * index
                    } else if (isSelected) {
                        0.dp
                    } else {
                        cardHeight + detailHeight + selectedGap + peek * remainingCards.indexOf(card)
                    }
                    val animatedY by animateDpAsState(
                        targetValue = targetY,
                        animationSpec = spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessLow),
                        label = "wallet-card-y-${card.card.id}"
                    )
                    val targetScale = if (selectedIndex >= 0) 1f else 1f - depth * 0.012f
                    val animatedScale by animateFloatAsState(
                        targetValue = targetScale,
                        animationSpec = spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow),
                        label = "wallet-card-scale-${card.card.id}"
                    )
                    Column(
                        modifier = Modifier
                            .offset(y = animatedY)
                            .zIndex(if (isSelected) (cards.size + 1).toFloat() else remainingCards.indexOf(card).toFloat())
                            .graphicsLayer {
                                scaleX = animatedScale
                                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 0f)
                            }
                            .shadow(12.dp, RoundedCornerShape(20.dp), clip = false)
                            .animateContentSize()
                    ) {
                        BankCardItem(
                            face = card.primaryFace,
                            bank = bankFor(card),
                            logo = logoFor(card),
                            modifier = Modifier.testTag("wallet-card-${card.card.id}")
                                .semantics { contentDescription = "选择${card.displayName}" }
                                .combinedClickable(
                                onClick = { onClick(card) },
                                onLongClick = { onLongClick(card) }
                            )
                        )
                        AnimatedVisibility(
                            visible = isSelected,
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut() + shrinkVertically()
                        ) {
                            val summary = accountFor(card)
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 8.dp)
                                    // 面板行数随币种数变化，实测高度交给上面的卡片定位使用
                                    .onSizeChanged { measuredPanelPx = it.height },
                                shape = RoundedCornerShape(18.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh
                            ) {
                                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    val currency = summary?.currency ?: card.card.baseCurrency
                                    val liability = card.card.cardType == CardType.CREDIT
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        BankSmallLogo(bankFor(card), compact = true)
                                        Spacer(Modifier.width(8.dp))
                                        Text(card.card.institution, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    Text(card.displayName, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    // 各币种的欠款/余额是**并列关系**，所以一个币种一行、上下排布，
                                    // 而不是把外币挤成一行、只把本位币挂在标题行上。
                                    // 顺序：本位币在前，其余按币种代码排序。
                                    val amounts = buildList {
                                        add(currency to (summary?.primary?.amount to liability))
                                        summary?.foreign.orEmpty()
                                            .filter { it.confirmed && it.amount != null }
                                            .sortedBy { it.currency }
                                            .forEach { add(it.currency to (it.amount to (it.positionType == AccountPosition.TYPE_DEBT))) }
                                    }
                                    amounts.forEach { (code, pair) ->
                                        val (amount, isDebt) = pair
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                "${CurrencyCatalog.label(code)}${if (isDebt) "欠款" else "余额"}",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            Spacer(Modifier.width(8.dp))
                                            Text(
                                                moneyText(code, amount, liability = isDebt),
                                                style = MaterialTheme.typography.bodyLarge,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                    // 套卡共享时只列「对方」：每张卡展示的是与哪几张卡共享，不重复写自己。
                                    // 2.4 起这一行**不再显示本位币**——本位币只在看汇率折算时才有意义，
                                    // 而每张子账户的币种已经在上面逐个写清了，再写一遍是重复。
                                    // 没有共享对象时整行不显示，而不是留一个孤零零的币种名。
                                    // 统一账户的成员卡：欠款与额度都在账户上，
                                    // 卡上写清「归属」即可，不再重复显示同一份数字。
                                    // 「归属」整行可点——用户点它的目的就是「看这个账户欠多少」，
                                    // 只显示名字却没有入口，等于把事实藏起来。
                                    summary?.unified?.let { unified ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(8.dp))
                                                .clickable { onOpenCreditAccount(unified.accountId) }
                                                .padding(vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Text(
                                                "归属：${unified.accountName}",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.primary,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            Text(
                                                "查看欠款 ›",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.primary,
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                        }
                                    }
                                    val sharedWithOthers = if (summary?.shared == true) {
                                        summary.memberLabels.zip(summary.memberIds)
                                            .filter { it.second != card.card.id }
                                            .map { it.first }
                                    } else emptyList()
                                    if (sharedWithOthers.isNotEmpty()) {
                                        Text(
                                            "与 ${sharedWithOthers.joinToString("、")} 共享",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            // 允许折两行：内容较长时单行截断会把末尾的「共享」裁掉，
                                            // 而那正是这句话的关键
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    // 提示本身也可点：不必再去点一次卡面
                                    Text(
                                        "查看详情",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .clickable { onClick(card) }
                                            .padding(horizontal = 4.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
