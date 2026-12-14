package xyz.mlxkj.cradwallet.ui.wallet

import xyz.mlxkj.cradwallet.data.amount.Amount
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.mlxkj.cradwallet.data.entity.Bank
import xyz.mlxkj.cradwallet.data.entity.CardFaceType
import xyz.mlxkj.cradwallet.data.entity.CardOrganization
import xyz.mlxkj.cradwallet.data.entity.CardOrganizationLogo
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.ui.component.BankPickerSheet
import coil3.compose.AsyncImage
import coil3.request.ImageRequest

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddEditCardScreen(
    onNavigateBack: () -> Unit,
    viewModel: AddEditCardViewModel = hiltViewModel()
) {
    val state by viewModel.formState.collectAsStateWithLifecycle()
    val banks by viewModel.banks.collectAsStateWithLifecycle()
    val logos by viewModel.logos.collectAsStateWithLifecycle()
    val availableLevels by viewModel.availableLevelNames.collectAsStateWithLifecycle()
    val levelsByOrg by viewModel.levelNamesByOrganization.collectAsStateWithLifecycle()
    val scrollState = rememberScrollState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showBankPicker by remember { mutableStateOf(false) }

    // 图片选择器
    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        uri?.let {
            scope.launch {
                val bytes = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(it)?.use { stream ->
                        val raw = stream.readBytes()
                        // 压缩降采样，避免 OOM 和 SQLite 溢出
                        xyz.mlxkj.cradwallet.util.ImageUtils.processCardFaceImage(raw)
                    }
                }
                bytes?.let { b ->
                    viewModel.updateCardFaceImage(b)
                    viewModel.updateCardFaceType(CardFaceType.CUSTOM)
                }
            }
        }
    }

    // 保存成功后返回
    LaunchedEffect(state.saveSuccess) {
        if (state.saveSuccess) onNavigateBack()
    }

    // 错误提示
    state.errorMessage?.let { error ->
        LaunchedEffect(error) {
            // 显示 SnackBar 后清除错误
            delay(3000)
            viewModel.clearError()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (state.isEditMode) "编辑卡片" else "添加卡片") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    TextButton(
                        onClick = { viewModel.save() },
                        enabled = !state.isSaving
                    ) {
                        Text(if (state.isSaving) "保存中..." else "保存")
                    }
                }
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(scrollState)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // ─── 错误提示 ───
            state.errorMessage?.let { error ->
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    )
                ) {
                    Text(
                        text = error,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }

            // ═══ 基本信息 ═══
            SectionTitle("基本信息")

            // ─── 发卡银行（下拉选择） ───
            BankPickerField(
                selectedBankName = state.institution,
                onClick = { showBankPicker = true }
            )

            OutlinedTextField(
                value = state.cardNumber,
                onValueChange = { viewModel.updateCardNumber(it) },
                label = { Text("卡号") },
                placeholder = { Text("请输入完整卡号") },
                modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true
            )

            OutlinedTextField(
                value = state.cardName,
                onValueChange = { viewModel.updateCardName(it) },
                label = { Text("卡种名称") },
                placeholder = { Text("如：哈尔滨第九届亚冬会联名卡") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            // ─── 卡片类型 ───
            Text("卡片类型", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CardType.entries.forEach { type ->
                    FilterChip(
                        selected = state.cardType == type,
                        onClick = { viewModel.updateCardType(type) },
                        label = { Text(type.displayName) }
                    )
                }
            }

            // ─── 卡组织（下拉选择） ───
            CardOrganizationDropdown(
                selectedOrganization = state.cardOrganization,
                logos = logos,
                onOrganizationSelected = { viewModel.updateCardOrganization(it) }
            )

            // ─── 卡片等级（下拉选择，选项来自所选卡组织的等级列表） ───
            CardLevelDropdown(
                selectedLevel = state.cardLevel,
                levels = availableLevels,
                onLevelSelected = { viewModel.updateCardLevel(it) }
            )

            // ─── 账户币种 / 本位币 ───
            xyz.mlxkj.cradwallet.ui.component.CurrencyPickerField(
                value = state.baseCurrency,
                onValueChange = { viewModel.updateBaseCurrency(it) },
                label = if (state.cardType == CardType.DEBIT) "账户币种" else "本位币",
                placeholder = "ISO 4217 代码，如 CNY / USD",
                modifier = Modifier.fillMaxWidth()
            )

            // ═══ 卡片外观 ═══
            HorizontalDivider()
            SectionTitle("卡片外观")

            Text("卡面类型", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = state.cardFaceType == CardFaceType.PRESET,
                    onClick = { viewModel.updateCardFaceType(CardFaceType.PRESET) },
                    label = { Text("默认白底") }
                )
                FilterChip(
                    selected = state.cardFaceType == CardFaceType.CUSTOM,
                    onClick = { viewModel.updateCardFaceType(CardFaceType.CUSTOM) },
                    label = { Text("自定义图片") }
                )
            }

            AnimatedVisibility(visible = state.cardFaceType == CardFaceType.CUSTOM) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.cardFaceImage != null) {
                        // 已选择图片：显示预览
                        val imageBytes = state.cardFaceImage!!
                        val previewBitmap = remember(imageBytes) {
                            xyz.mlxkj.cradwallet.util.ImageUtils.safeDecodeAsImageBitmap(imageBytes)
                        }
                        Box {
                            if (previewBitmap != null) {
                                androidx.compose.foundation.Image(
                                    bitmap = previewBitmap,
                                    contentDescription = "卡面预览",
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(180.dp)
                                        .clip(RoundedCornerShape(12.dp)),
                                    contentScale = ContentScale.Crop
                                )
                            } else {
                                // 解码失败：显示占位
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(180.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(Color(0xFFEEEEEE)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text("图片加载失败", color = Color.Gray)
                                }
                            }
                            // 移除按钮
                            IconButton(
                                onClick = {
                                    viewModel.updateCardFaceImage(null)
                                    viewModel.updateCardFaceType(CardFaceType.PRESET)
                                },
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(4.dp)
                            ) {
                                Icon(
                                    Icons.Filled.Close,
                                    contentDescription = "移除图片",
                                    tint = Color.White,
                                    modifier = Modifier
                                        .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                                        .padding(4.dp)
                                )
                            }
                        }
                    } else {
                        // 未选择：显示上传按钮
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    photoPickerLauncher.launch(
                                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                    )
                                },
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant
                            )
                        ) {
                            Row(
                                modifier = Modifier.padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(
                                    Icons.Outlined.CameraAlt,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Column {
                                    Text("选择卡面图片", style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        "从相册选择，图片将直接存入数据库",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.outline
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // ═══ 套卡（兼容展示已有的附加卡面）═══
            HorizontalDivider()
            ExtraFacesSection(
                faces = state.extraFaces,
                levelsByOrg = levelsByOrg,
                logos = logos,
                onRemove = { viewModel.removeExtraFace(it) },
                onCardNumber = { index, value -> viewModel.updateExtraCardNumber(index, value) },
                onCardName = { index, value -> viewModel.updateExtraCardName(index, value) },
                onOrganization = { index, value -> viewModel.updateExtraOrganization(index, value) },
                onLevel = { index, value -> viewModel.updateExtraLevel(index, value) },
            )

            // ═══ 信用卡专属字段 ═══
            AnimatedVisibility(visible = state.cardType == CardType.CREDIT) {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    HorizontalDivider()
                    SectionTitle("信用卡信息")

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        OutlinedTextField(
                            value = state.billingDay?.toString() ?: "",
                            onValueChange = { value ->
                                viewModel.updateBillingDay(value.toIntOrNull()?.coerceIn(1, 31))
                            },
                            label = { Text("账单日") },
                            placeholder = { Text("1-31") },
                            modifier = Modifier.weight(1f),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true
                        )
                        OutlinedTextField(
                            value = state.repaymentDay?.toString() ?: "",
                            onValueChange = { value ->
                                viewModel.updateRepaymentDay(value.toIntOrNull()?.coerceIn(1, 31))
                            },
                            label = { Text("还款日") },
                            placeholder = { Text("1-31") },
                            modifier = Modifier.weight(1f),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true
                        )
                    }

                    OutlinedTextField(
                        value = state.annualFeeMinor?.let { Amount.toPlainString(it, state.baseCurrency) } ?: "",
                        onValueChange = { value ->
                            viewModel.updateAnnualFee(Amount.parse(value, state.baseCurrency))
                        },
                        label = { Text("年费") },
                        placeholder = { Text("如：800") },
                        modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true
                    )

                    OutlinedTextField(
                        value = state.feeWaiverCondition ?: "",
                        onValueChange = { viewModel.updateFeeWaiverCondition(it) },
                        label = { Text("免年费条件") },
                        placeholder = { Text("如：刷满6次免次年年费") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )

                    Text("免年费规则（按本卡年费周期）", style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = state.annualFeeCycleStartMonth.toString(),
                            onValueChange = { viewModel.updateAnnualFeeCycleStartMonth(it.toIntOrNull() ?: 1) },
                            label = { Text("周期起始月") }, modifier = Modifier.weight(1f), singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                        OutlinedTextField(
                            value = state.annualFeeSpendThresholdMinor?.let { Amount.toPlainString(it, state.baseCurrency) } ?: "",
                            onValueChange = { viewModel.updateAnnualFeeSpendThreshold(Amount.parse(it, state.baseCurrency)) },
                            label = { Text("消费满额") }, modifier = Modifier.weight(1f), singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = state.annualFeeTransactionThreshold?.toString() ?: "",
                            onValueChange = { viewModel.updateAnnualFeeTransactionThreshold(it.toIntOrNull()) },
                            label = { Text("刷卡次数") }, modifier = Modifier.weight(1f), singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                        FilterChip(
                            selected = state.annualFeeWaiverOperator == xyz.mlxkj.cradwallet.data.entity.Card.ANNUAL_FEE_OPERATOR_AND,
                            onClick = { viewModel.updateAnnualFeeWaiverOperator(xyz.mlxkj.cradwallet.data.entity.Card.ANNUAL_FEE_OPERATOR_AND) },
                            label = { Text("满额且次数") }, modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = state.annualFeeWaiverOperator == xyz.mlxkj.cradwallet.data.entity.Card.ANNUAL_FEE_OPERATOR_OR,
                            onClick = { viewModel.updateAnnualFeeWaiverOperator(xyz.mlxkj.cradwallet.data.entity.Card.ANNUAL_FEE_OPERATOR_OR) },
                            label = { Text("满额或次数") }, modifier = Modifier.weight(1f)
                        )
                    }

                }
            }

            // ═══ 备注 ═══
            HorizontalDivider()
            OutlinedTextField(
                value = state.notes ?: "",
                onValueChange = { viewModel.updateNotes(it) },
                label = { Text("备注") },
                placeholder = { Text("可选备注信息") },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 80.dp),
                maxLines = 3
            )

            if (state.isEditMode) {
                SectionTitle("卡片状态")
                wrapChipRow(
                    items = listOf("ACTIVE", "PAUSED", "FROZEN", "CLOSED"),
                    selected = state.lifecycleStatus,
                    onSelected = viewModel::updateLifecycleStatus,
                    label = { mapOf("ACTIVE" to "正常使用", "PAUSED" to "暂停使用", "FROZEN" to "已冻结", "CLOSED" to "已注销")[it] ?: it }
                )
                if (state.lifecycleStatus == "CLOSED") Text("注销后不再出现在默认卡包和未来提醒中，历史账单与资产记录继续保留。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            // 底部间距
            Spacer(Modifier.height(32.dp))
        }
    }

    if (showBankPicker) {
        BankPickerSheet(
            banks = banks,
            selected = banks.firstOrNull { it.displayName == state.institution }?.code,
            allowNone = false,
            onPick = { bank ->
                showBankPicker = false
                if (bank != null) viewModel.updateInstitution(bank.displayName)
            },
            onDismiss = { showBankPicker = false }
        )
    }
}

/**
 * 「套卡」卡面区。
 *
 * ## 为什么两者共用一个入口
 *
 * 新建套卡应先新增另一张卡，再从详情页绑定；此处只保留历史卡面展示，
 * 不再暴露旧的附加卡入口或「直接新增卡面」的产品入口。
 *
 * ## 为什么主卡面不在这里
 *
 * 主卡面由上面的卡号 / 卡种 / 卡组织 / 等级 / 卡面图字段承载（绝大多数单卡用户
 * 看到的表单因此和以前一模一样）。所以这里也永远不会出现「把最后一张卡面删掉」
 * 的情况——逻辑卡永远至少有一张卡面。
 */
@Composable
private fun ExtraFacesSection(
    faces: List<FaceDraft>,
    levelsByOrg: Map<String, List<String>>,
    logos: List<CardOrganizationLogo>,
    onRemove: (Int) -> Unit,
    onCardNumber: (Int, String) -> Unit,
    onCardName: (Int, String) -> Unit,
    onOrganization: (Int, CardOrganization) -> Unit,
    onLevel: (Int, String?) -> Unit,
) {
    SectionTitle("套卡")
    Text(
        "套卡是同一账户的两张塑料卡，卡组织可以不同（如银联 + VISA），账务合成一份。" +
            "请先新增另一张卡，再在卡片详情页绑定。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    faces.forEachIndexed { index, face ->
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
            )
        ) {
            Column(
                Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "套卡卡面 ${index + 1}",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    IconButton(onClick = { onRemove(index) }) {
                        Icon(Icons.Outlined.Delete, contentDescription = "删除这张卡面")
                    }
                }

                OutlinedTextField(
                    value = face.cardNumber,
                    onValueChange = { onCardNumber(index, it) },
                    label = { Text("卡号") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = face.cardName,
                    onValueChange = { onCardName(index, it) },
                    label = { Text("卡种名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                // 等级选项按**这张卡面自己的**卡组织取，不沿用主卡面那份——
                // 否则银联的等级会出现在 VISA 的下拉里。
                CardOrganizationDropdown(
                    selectedOrganization = face.cardOrganization,
                    logos = logos,
                    onOrganizationSelected = { onOrganization(index, it) }
                )
                CardLevelDropdown(
                    selectedLevel = face.cardLevel,
                    levels = levelsByOrg[face.cardOrganization.name].orEmpty(),
                    onLevelSelected = { onLevel(index, it) }
                )
            }
        }
    }

}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary
    )
}

/**
 * 辅助函数：将列表元素排列为可水平滚动的 Chip 行
 */
@Composable
private fun <T> wrapChipRow(
    items: List<T>,
    selected: T,
    onSelected: (T) -> Unit,
    label: (T) -> String
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
    ) {
        items.forEach { item ->
            FilterChip(
                selected = selected == item,
                onClick = { onSelected(item) },
                label = { Text(label(item)) }
            )
        }
    }
}

/** 发卡银行入口；列表与贷款、投资共用 [BankPickerSheet]。 */
@Composable
private fun BankPickerField(selectedBankName: String, onClick: () -> Unit) {
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "发卡银行",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    selectedBankName.ifBlank { "点击选择银行" },
                    fontWeight = if (selectedBankName.isBlank()) FontWeight.Normal else FontWeight.Medium,
                    color = if (selectedBankName.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.onSurface
                )
            }
            Icon(
                Icons.Filled.ExpandMore,
                contentDescription = "选择银行",
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * 旧的内嵌银行选择器（保留源码仅供现有预览引用）。
 *
 * 每行显示：小 Logo + 银行名称
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BankDropdown(
    selectedBankName: String,
    banks: List<Bank>,
    onBankSelected: (Bank) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = !expanded }
    ) {
        OutlinedTextField(
            value = selectedBankName,
            onValueChange = {},
            readOnly = true,
            label = { Text("发卡银行") },
            placeholder = { Text("请选择银行") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                // 三个选择器都是 readOnly 的只读文本框，锚点类型用 PrimaryNotEditable
                // （原无参 menuAnchor() 已废弃，行为与 PrimaryNotEditable 一致）
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
            colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors()
        )
        @Suppress("DEPRECATION")
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            if (banks.isEmpty()) {
                DropdownMenuItem(
                    text = { Text("暂无数据，请先在银行管理中添加", color = MaterialTheme.colorScheme.error) },
                    onClick = {}
                )
            } else {
                banks.forEach { bank ->
                    DropdownMenuItem(
                        leadingIcon = {
                            BankSmallLogo(bank = bank, size = 24.dp)
                        },
                        text = { Text(bank.displayName) },
                        onClick = {
                            onBankSelected(bank)
                            expanded = false
                        }
                    )
                }
            }
        }
    }
}

/**
 * 银行小 Logo（用于下拉列表）
 *
 * 渲染优先级：smallLogoData（二进制）→ smallLogoSvg（SVG）→ 品牌色圆形首字
 */
@Composable
private fun BankSmallLogo(
    bank: Bank,
    size: androidx.compose.ui.unit.Dp = 24.dp
) {
    val hasData = bank.smallLogoData != null && bank.smallLogoData.isNotEmpty()
    val hasSvg = bank.smallLogoSvg.isNotBlank()

    if (hasData) {
        val bitmap = remember(bank.smallLogoData) {
            BitmapFactory.decodeByteArray(bank.smallLogoData, 0, bank.smallLogoData.size)
        }
        if (bitmap != null) {
            androidx.compose.foundation.Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = bank.displayName,
                modifier = Modifier
                    .size(size)
                    .clip(RoundedCornerShape(4.dp)),
                contentScale = ContentScale.Fit
            )
            return
        }
    }

    if (hasSvg) {
        val svgBytes = remember(bank.smallLogoSvg) { bank.smallLogoSvg.toByteArray() }
        AsyncImage(
            model = ImageRequest.Builder(LocalContext.current)
                .data(svgBytes)
                .build(),
            contentDescription = bank.displayName,
            modifier = Modifier
                .size(size)
                .clip(RoundedCornerShape(4.dp)),
            contentScale = ContentScale.Fit
        )
        return
    }

    // 回退：品牌色圆形 + 首字
    val brandColor = try {
        Color(android.graphics.Color.parseColor(bank.brandColor))
    } catch (_: Exception) {
        Color(0xFF888888)
    }
    val firstChar = bank.displayName.take(1)
    Box(
        modifier = Modifier
            .size(size)
            .clip(androidx.compose.foundation.shape.CircleShape)
            .background(brandColor),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = firstChar,
            color = Color.White,
            fontSize = (size.value * 0.45).sp,
            fontWeight = FontWeight.Bold
        )
    }
}

/**
 * 卡组织选择器 — ExposedDropdownMenuBox
 *
 * 每行显示：卡组织 Logo + 名称
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CardOrganizationDropdown(
    selectedOrganization: CardOrganization,
    logos: List<CardOrganizationLogo>,
    onOrganizationSelected: (CardOrganization) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }

    // 从数据库 Logo 列表映射到 CardOrganization 枚举
    val availableOrgs = logos.mapNotNull { logo ->
        CardOrganization.entries.find { it.name == logo.organization }
    }.ifEmpty { CardOrganization.entries }

    // 构建 organization -> logo 映射
    val logoMap = logos.associateBy { it.organization }

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = !expanded }
    ) {
        OutlinedTextField(
            value = selectedOrganization.displayName,
            onValueChange = {},
            readOnly = true,
            label = { Text("卡组织") },
            placeholder = { Text("请选择卡组织") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                // 三个选择器都是 readOnly 的只读文本框，锚点类型用 PrimaryNotEditable
                // （原无参 menuAnchor() 已废弃，行为与 PrimaryNotEditable 一致）
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
            colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors()
        )
        @Suppress("DEPRECATION")
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            availableOrgs.forEach { org ->
                val orgLogo = logoMap[org.name]
                DropdownMenuItem(
                    leadingIcon = {
                        CardOrgSmallLogo(organization = org, logo = orgLogo, size = 24.dp)
                    },
                    text = { Text(org.displayName) },
                    onClick = {
                        onOrganizationSelected(org)
                        expanded = false
                    }
                )
            }
        }
    }
}

/**
 * 卡组织小 Logo（用于下拉列表）
 *
 * 渲染优先级：imageData → svgData → 品牌色圆形首字
 */
@Composable
private fun CardOrgSmallLogo(
    organization: CardOrganization,
    logo: CardOrganizationLogo?,
    size: androidx.compose.ui.unit.Dp = 24.dp
) {
    val hasImageData = logo?.imageData != null && logo.imageData.isNotEmpty()
    if (hasImageData) {
        val bitmap = remember(logo!!.imageData) {
            BitmapFactory.decodeByteArray(logo.imageData, 0, logo.imageData.size)
        }
        if (bitmap != null) {
            androidx.compose.foundation.Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = logo.displayName,
                modifier = Modifier
                    .size(size)
                    .clip(RoundedCornerShape(4.dp)),
                contentScale = ContentScale.Fit
            )
            return
        }
    }

    val hasSvg = !logo?.svgData.isNullOrBlank()
    if (hasSvg) {
        val svgBytes = remember(logo!!.svgData) { logo.svgData.toByteArray() }
        AsyncImage(
            model = ImageRequest.Builder(LocalContext.current)
                .data(svgBytes)
                .build(),
            contentDescription = logo.displayName,
            modifier = Modifier
                .size(size)
                .clip(RoundedCornerShape(4.dp)),
            contentScale = ContentScale.Fit
        )
        return
    }

    // 回退：品牌色圆形 + 首字
    val bgColor = when (organization) {
        CardOrganization.UNIONPAY -> Color(0xFFD32F2F)
        CardOrganization.VISA -> Color(0xFF1A1F71)
        CardOrganization.MASTERCARD -> Color(0xFFEB001B)
        CardOrganization.AMEX -> Color(0xFF006FCF)
        CardOrganization.JCB -> Color(0xFF0E4C96)
        CardOrganization.OTHER -> Color(0xFF888888)
    }
    val firstChar = organization.displayName.take(1)
    Box(
        modifier = Modifier
            .size(size)
            .clip(androidx.compose.foundation.shape.CircleShape)
            .background(bgColor),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = firstChar,
            color = Color.White,
            fontSize = (size.value * 0.45).sp,
            fontWeight = FontWeight.Bold
        )
    }
}

/**
 * 卡片等级选择器 — ExposedDropdownMenuBox
 *
 * 选项来自数据库中当前所选卡组织的等级列表（用户可在「我的 → 卡组织管理」中维护），
 * 等级名称为「英文代码+中文名」混排（如 "DIAMOND钻石卡"）。
 *
 * 当前值若不在该组织等级列表中（如 8→9 迁移未映射的旧代码或历史自定义文本），
 * 仍按 CardFormatter 的旧代码映射显示并原样保存，不强制用户改动。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CardLevelDropdown(
    selectedLevel: String?,
    levels: List<String>,
    onLevelSelected: (String?) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }

    val displayText = when {
        selectedLevel == null -> ""
        levels.contains(selectedLevel) -> selectedLevel
        else -> xyz.mlxkj.cradwallet.util.CardFormatter.levelDisplayName(selectedLevel)
    }

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = !expanded }
    ) {
        OutlinedTextField(
            value = displayText,
            onValueChange = {},
            readOnly = true,
            label = { Text("卡片等级") },
            placeholder = { Text("请选择等级") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                // 三个选择器都是 readOnly 的只读文本框，锚点类型用 PrimaryNotEditable
                // （原无参 menuAnchor() 已废弃，行为与 PrimaryNotEditable 一致）
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
            colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors()
        )
        @Suppress("DEPRECATION")
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            DropdownMenuItem(
                text = { Text("不设置等级") },
                onClick = {
                    onLevelSelected(null)
                    expanded = false
                }
            )
            levels.forEach { levelName ->
                DropdownMenuItem(
                    text = { Text(levelName) },
                    onClick = {
                        onLevelSelected(levelName)
                        expanded = false
                    }
                )
            }
            // 当前值不在列表中时提供保留选项，避免用户误以为必须更换
            if (selectedLevel != null && !levels.contains(selectedLevel)) {
                DropdownMenuItem(
                    text = { Text("保留当前（$displayText）") },
                    onClick = { expanded = false }
                )
            }
        }
    }
}
