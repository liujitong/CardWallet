package xyz.mlxkj.cradwallet.ui.wallet

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import xyz.mlxkj.cradwallet.data.entity.Bank
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.entity.CardOrganization
import xyz.mlxkj.cradwallet.data.entity.CardOrganizationLogo
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.data.entity.CardWithFaces
import xyz.mlxkj.cradwallet.data.repository.BankRepository
import xyz.mlxkj.cradwallet.data.repository.CardRepository
import xyz.mlxkj.cradwallet.data.repository.LogoRepository
import xyz.mlxkj.cradwallet.ui.component.BankCardItem
import xyz.mlxkj.cradwallet.ui.component.BankHorizontalLogo
import xyz.mlxkj.cradwallet.ui.component.BankSmallLogo
import xyz.mlxkj.cradwallet.ui.component.CardOrganizationBadge
import xyz.mlxkj.cradwallet.util.CardFormatter
import javax.inject.Inject

@HiltViewModel
class CardDetailViewModel @Inject constructor(
    private val repository: CardRepository,
    private val bankRepository: BankRepository,
    private val logoRepository: LogoRepository,
    savedStateHandle: SavedStateHandle
) : ViewModel() {

    private val cardId: Long = savedStateHandle.get<Long>("cardId") ?: 0L

    private val _card = MutableStateFlow<Card?>(null)
    val card: StateFlow<Card?> = _card.asStateFlow()

    private val _isDeleted = MutableStateFlow(false)
    val isDeleted: StateFlow<Boolean> = _isDeleted.asStateFlow()

    /** 这张卡下面的全部实体卡面：主卡、副卡、套卡的另一个卡组织版本。 */
    val faces: StateFlow<List<CardFace>> = repository.observeFacesOf(cardId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 银行映射表：displayName -> Bank */
    val bankMap: StateFlow<Map<String, Bank>> = bankRepository.getAllBanks()
        .map { list -> list.associateBy { it.displayName } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /** 卡组织 Logo 映射表：organization -> Logo */
    val logoMap: StateFlow<Map<String, CardOrganizationLogo>> = logoRepository.getAllLogos()
        .map { list -> list.associateBy { it.organization } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    init {
        loadCard()
    }

    private fun loadCard() {
        viewModelScope.launch {
            repository.getCardById(cardId).collect { card ->
                _card.value = card
            }
        }
    }

    /**
     * 注销卡片。
     *
     * 卡片详情页**不再提供永久删除**（那是「我的 → 历史卡片」里的高风险操作）：
     * 这里只把状态改成 [Card.LIFECYCLE_CLOSED]，卡片资料、历史账单、还款记录、
     * 资产调整记录全部保留，用户随时可以在历史卡片页恢复。
     * 注销后卡片回到卡包列表之外，且不再产生新的账单日提醒。
     */
    fun closeCard() {
        viewModelScope.launch {
            _card.value?.let {
                repository.update(it.copy(lifecycleStatus = Card.LIFECYCLE_CLOSED))
                _isDeleted.value = true
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CardDetailScreen(
    onNavigateBack: () -> Unit,
    onEditCard: (Long) -> Unit,
    /** 前往这张卡所属的信用卡统一账户（账单日/还款日/额度/欠款都在那里改）。 */
    onOpenCreditAccount: (Long) -> Unit = {},
    /** 前往银行授信额度管理：授信跨卡共享，管理入口不在单张卡上。 */
    onOpenCreditLimit: () -> Unit = {},
    viewModel: CardDetailViewModel = hiltViewModel(),
    assetViewModel: xyz.mlxkj.cradwallet.ui.asset.AssetViewModel = hiltViewModel(),
    creditAccountViewModel: xyz.mlxkj.cradwallet.ui.bank.CreditAccountViewModel = hiltViewModel()
) {
    val card by viewModel.card.collectAsStateWithLifecycle()
    val faces by viewModel.faces.collectAsStateWithLifecycle()

    // 这张卡是否属于某个统一账户（决定显示「归属」还是卡自己的账单日/还款日）。
    // 放在 card 之后：Compose 函数体按顺序执行，前向引用取不到值。
    val unifiedAccount by creditAccountViewModel.memberAccount.collectAsStateWithLifecycle()
    val memberCardId = card?.id
    LaunchedEffect(memberCardId) {
        memberCardId?.let { creditAccountViewModel.loadForCard(it) }
    }
    val isDeleted by viewModel.isDeleted.collectAsStateWithLifecycle()
    val bankMap by viewModel.bankMap.collectAsStateWithLifecycle()
    val logoMap by viewModel.logoMap.collectAsStateWithLifecycle()
    val notice by assetViewModel.notice.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var showCloseDialog by remember { mutableStateOf(false) }

    // 外币账户余额清零后会被自动移除，这里明确告知用户，不做静默处理
    LaunchedEffect(notice) {
        notice?.let {
            snackbarHostState.showSnackbar(it)
            assetViewModel.clearNotice()
        }
    }

    LaunchedEffect(isDeleted) {
        if (isDeleted) onNavigateBack()
    }

    if (card == null) {
        // 加载中
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            CircularProgressIndicator()
        }
        return
    }

    val c = card!!
    // 把逻辑卡和它的卡面绑成一个整体：标题、卡面、基本信息行都从卡面取，
    // 卡面为空（迁移失败/数据损坏）时由 CardWithFaces 兜底，不出现空白或 null。
    val cwf = remember(c, faces) { CardWithFaces(c, faces) }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(cwf.displayName) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { onEditCard(c.id) }) {
                        Icon(Icons.Filled.Edit, contentDescription = "编辑")
                    }
                        // 日常操作是「注销」，不是删除：删除只在「我的 → 历史卡片」里提供。
                        IconButton(onClick = { showCloseDialog = true }) {
                            Icon(Icons.Filled.Block, contentDescription = "注销卡片")
                        }
                }
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
        ) {
            // ─── 卡片展示 ───
            BankCardItem(
                face = cwf.primaryFace,
                modifier = Modifier.padding(16.dp),
                bank = bankMap[c.institution],
                logo = cwf.organization?.let { logoMap[it.name] }
            )

            Surface(
                modifier = Modifier.padding(horizontal = 16.dp).wrapContentWidth(Alignment.Start),
                shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
                color = Color(0xFFEFF1F8)
            ) {
                Box(Modifier.padding(horizontal = 12.dp, vertical = 7.dp)) {
                    BankHorizontalLogo(bank = bankMap[c.institution], compact = true)
                }
            }

            Spacer(Modifier.height(8.dp))

            // ─── 基本信息 ───
            val orgLogo = cwf.organization?.let { logoMap[it.name] }
            InfoSection("基本信息") {
                // 发卡机构行用紧凑的小 Logo；卡面下方的横版 Logo 承担“银行标识”角色
                InfoRowWithStartIcon("发卡机构") {
                    BankSmallLogo(bank = bankMap[c.institution], compact = true)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = c.institution,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                }
                InfoRowWithStartIcon("卡组织") {
                    CardOrganizationBadge(
                        organization = cwf.organization ?: CardOrganization.OTHER,
                        logo = orgLogo
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = (cwf.organization ?: CardOrganization.OTHER).displayName,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                }
                // 卡号来自卡面，没有卡面时显示破折号而不是空白
                InfoRow(
                    "卡号",
                    cwf.primaryFace?.cardNumber?.takeIf { it.isNotBlank() }
                        ?.let { CardFormatter.maskCardNumber(it) } ?: "—"
                )
                InfoRow("卡种名称", cwf.displayName)
                InfoRow("卡片类型", c.cardType.displayName)
                InfoRow(
                    "卡片等级",
                    CardFormatter.levelDisplayName(cwf.level).ifEmpty { "—" }
                )
                InfoRow(if (c.cardType == CardType.DEBIT) "账户币种" else "本位币", c.baseCurrency)
            }

            // ─── 实体卡面：已删除（6.0.0-9 用户要求）───
            // 29→30 之后「一张物理卡 = 一行 cards」，每张卡只有一个卡面，
            // 上面「基本信息」区展示的就是它——再列一遍「实体卡面」纯属重复，
            // 而且副卡/套卡的区分早就由卡包里的两张卡本身表达了。

            InfoSection("资产信息") {
                xyz.mlxkj.cradwallet.ui.asset.CardAssetSection(
                    cardId = c.id,
                    viewModel = assetViewModel,
                    // 统一账户的成员卡：欠款由账户统一记账，卡上的数字只读，
                    // 并且给一个直达账户页的入口，而不是留一个点了没用的「修改欠款」。
                    managedAccountName = unifiedAccount?.name,
                    onOpenManagedAccount = { unifiedAccount?.let { onOpenCreditAccount(it.id) } },
                    onOpenCreditLimit = onOpenCreditLimit
                )
            }


            // ─── 信用卡信息 ───
            if (c.cardType == CardType.CREDIT) {
                InfoSection("信用卡信息") {
                    val memberAccount = unifiedAccount
                    if (memberAccount != null) {
                        // 统一账户的成员卡：账务都归账户，卡上只显示归属与继承来的日期，
                        // 年费仍逐卡（年费是实体卡属性）。
                        // 归属一行可点：日期与额度都在账户里改，在卡片页改不了。
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onOpenCreditAccount(memberAccount.id) },
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("归属", style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.outline)
                            Text("${memberAccount.name} ›", style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary, maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                        }
                        InfoRow("账单日", memberAccount.billingDay?.let { "每月 $it 日（统一账户）" }
                            ?: "由统一账户设置")
                        InfoRow("还款日", memberAccount.repaymentDay?.let { "每月 $it 日（统一账户）" }
                            ?: "由统一账户设置")
                    } else {
                        c.billingDay?.let { InfoRow("账单日", "每月 $it 日") }
                        c.repaymentDay?.let { InfoRow("还款日", "每月 $it 日") }
                    }
                    c.annualFee?.let { InfoRow("年费", "¥ $it") }
                    val waiver = buildList {
                        c.annualFeeSpendThreshold?.let { add("消费满${it}") }
                        c.annualFeeTransactionThreshold?.let { add("刷${it}次") }
                    }
                    if (waiver.isNotEmpty()) {
                        val operator = if (c.annualFeeWaiverOperator == Card.ANNUAL_FEE_OPERATOR_OR) "或" else "且"
                        InfoRow("免年费", waiver.joinToString(" $operator ") + "（${c.annualFeeCycleStartMonth}月起算）")
                    }
                    c.feeWaiverCondition?.let { InfoRow("免年费条件", it) }
                    // 积分从 DB 28 起就是**银行级**数据（`bank_reward_points`），
                    // 迁移时已经累加过去了，卡上不再保留一份。
                    InfoRow("积分", "在银行页查看（银行级数据）")
                }
            }

            // ─── 备注 ───
            c.notes?.let {
                InfoSection("备注") {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
            }

            Spacer(Modifier.height(32.dp))
        }
    }

    // 2.7：注销 ≠ 删除。详情页只做注销；彻底删除（需输入卡号后四位）在「我的 → 历史卡片」。
    if (showCloseDialog) {
        AlertDialog(
            onDismissRequest = { showCloseDialog = false },
            title = { Text("注销这张卡片？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("注销后：")
                    Text("· 不再出现在卡包，也不再提醒新的账单日；", style = MaterialTheme.typography.bodySmall)
                    Text("· 历史账单、还款记录、资产调整记录和卡片资料全部保留；", style = MaterialTheme.typography.bodySmall)
                    Text("· 历史欠款仍会继续提醒还款，也仍然可以还款；", style = MaterialTheme.typography.bodySmall)
                    Text("· 可在「我的 → 历史卡片」里随时恢复使用。", style = MaterialTheme.typography.bodySmall)
                    Text("如果想彻底删除卡片，请到「我的 → 历史卡片」，那里需要输入卡号后四位确认。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showCloseDialog = false
                    viewModel.closeCard()
                }) { Text("确认注销") }
            },
            dismissButton = { TextButton(onClick = { showCloseDialog = false }) { Text("取消") } }
        )
    }
}

// ─── 信息展示组件 ───

@Composable
private fun InfoSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Spacer(Modifier.height(16.dp))
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
    )
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        )
    ) {
        Column(modifier = Modifier.padding(vertical = 8.dp)) {
            content()
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.outline,
            modifier = Modifier.weight(0.4f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(0.6f)
        )
    }
}

/**
 * 带左侧图标的信息行：左侧标签，右侧为自定义内容（logo、文字等）
 */
@Composable
private fun InfoRowWithStartIcon(
    label: String,
    content: @Composable RowScope.() -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.outline,
            modifier = Modifier.weight(0.35f)
        )
        Row(
            modifier = Modifier.weight(0.65f),
            verticalAlignment = Alignment.CenterVertically,
            content = content
        )
    }
}
