package xyz.mlxkj.cradwallet.ui.bank

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Image
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.*
import xyz.mlxkj.cradwallet.data.repository.EnableDecisions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import xyz.mlxkj.cradwallet.data.entity.Bank
import xyz.mlxkj.cradwallet.ui.component.AddActionButton

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BankManagementScreen(
    onNavigateBack: () -> Unit,
    onOpenCreditAccount: (Long) -> Unit = {},
    viewModel: BankManagementViewModel = hiltViewModel()
) {
    val banks by viewModel.banks.collectAsState()
    val isFormVisible by viewModel.isFormVisible.collectAsState()
    val formState by viewModel.formState.collectAsState()
    val creditVm: CreditAccountViewModel = hiltViewModel()
    // 必须 remember：否则每次重组都重新造 null，对话框刚弹出就被重置
    var creditBank by remember { mutableStateOf<Bank?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("银行管理") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    AddActionButton(
                        contentDescription = "新增银行",
                        onClick = { viewModel.showAddForm() },
                        modifier = Modifier.padding(end = 8.dp)
                    )
                }
            )
        }
    ) { paddingValues ->
        if (banks.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(paddingValues),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "暂无银行\n点击右上角 + 添加",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.outline
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(paddingValues),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(banks, key = { it.code }) { bank ->
                    BankCard(
                        bank = bank,
                        onEdit = { viewModel.showEditForm(bank) },
                        onDelete = { viewModel.delete(bank) },
                        onCreditAccount = { creditBank = bank }
                    )
                }
            }
        }

        // 添加/编辑全屏表单
        if (isFormVisible) {
            BankEditScreen(
                formState = formState,
                onCodeChange = viewModel::updateCode,
                onDisplayNameChange = viewModel::updateDisplayName,
                onHorizontalUrlInputChange = viewModel::updateHorizontalUrlInput,
                onDownloadHorizontalFromUrl = viewModel::downloadHorizontalFromUrl,
                onHorizontalFileLoaded = viewModel::loadHorizontalFromFile,
                onHorizontalLogoSvgChange = viewModel::updateHorizontalLogoSvg,
                onClearHorizontalLogo = viewModel::clearHorizontalLogo,
                onSmallUrlInputChange = viewModel::updateSmallUrlInput,
                onDownloadSmallFromUrl = viewModel::downloadSmallFromUrl,
                onSmallFileLoaded = viewModel::loadSmallFromFile,
                onSmallLogoSvgChange = viewModel::updateSmallLogoSvg,
                onClearSmallLogo = viewModel::clearSmallLogo,
                onSave = viewModel::save,
                onDismiss = viewModel::hideForm
            )
        }

        // 信用卡账务模式：开关 + 迁移预览 + 银行积分
        creditBank?.let { bank ->
            LaunchedEffect(bank.code) { creditVm.load(bank) }
            // banks 来自 Room 的 Flow，改完模式会自动回流，不需要手动刷新
            UnifiedAccountDialog(
                bank = bank,
                viewModel = creditVm,
                onOpenAccount = { accountId ->
                    creditBank = null
                    onOpenCreditAccount(accountId)
                }
            ) { creditBank = null }
        }
    }
}

@Composable
private fun BankPlaceholderCircle(bank: Bank) {
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(Color(0xFF888888)),
        contentAlignment = Alignment.Center
    ) {
        val firstChar = bank.displayName.drop("中国".length).take(1)
            .ifEmpty { bank.displayName.take(1) }
        Text(
            text = firstChar,
            color = Color.White,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun BankCard(
    bank: Bank,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onCreditAccount: () -> Unit = {}
) {
    // 必须 remember：否则每次重组都重新造一个 false，删除确认框刚弹出就被重置，永远点不到「确认」。
    var showDeleteConfirm by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 小 Logo 预览
            val hasSmallData = bank.smallLogoData != null && bank.smallLogoData.isNotEmpty()
            val hasSmallSvg = bank.smallLogoSvg.isNotBlank()

            if (hasSmallData) {
                val bitmap = remember(bank.smallLogoData) {
                    BitmapFactory.decodeByteArray(bank.smallLogoData, 0, bank.smallLogoData.size)
                }
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = bank.displayName,
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(8.dp)),
                        contentScale = ContentScale.Crop
                    )
                } else {
                    BankPlaceholderCircle(bank)
                }
            } else if (hasSmallSvg) {
                val svgBytes = remember(bank.smallLogoSvg) { bank.smallLogoSvg.toByteArray() }
                AsyncImage(
                    model = ImageRequest.Builder(LocalContext.current)
                        .data(svgBytes)
                        .build(),
                    contentDescription = bank.displayName,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(8.dp)),
                    contentScale = ContentScale.Fit
                )
            } else {
                BankPlaceholderCircle(bank)
            }

            // 名称信息
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = bank.displayName,
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    text = bank.code,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }

            // 操作按钮
            IconButton(onClick = onCreditAccount) {
                Icon(
                    Icons.Default.CreditCard,
                    contentDescription = "信用卡账务模式",
                    tint = if (bank.creditAccountMode == Bank.CARD_MODE_UNIFIED)
                        MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.outline,
                    modifier = Modifier.size(20.dp)
                )
            }
            IconButton(onClick = onEdit) {
                Icon(
                    Icons.Default.Edit,
                    contentDescription = "编辑",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
            }
            IconButton(onClick = { showDeleteConfirm = true }) {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = "删除",
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("确认删除") },
            text = { Text("确定要删除「${bank.displayName}」吗？") },
            confirmButton = {
                TextButton(onClick = {
                    onDelete()
                    showDeleteConfirm = false
                }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text("取消")
                }
            }
        )
    }
}

/**
 * 银行编辑全屏表单
 *
 * 支持三种 Logo 来源（横板/小 Logo 各自独立）：
 * 1. 从 URL 下载
 * 2. 从本地文件选择（SVG/PNG/JPG）
 * 3. 手动输入 SVG 代码
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BankEditScreen(
    formState: BankFormState,
    onCodeChange: (String) -> Unit,
    onDisplayNameChange: (String) -> Unit,
    onHorizontalUrlInputChange: (String) -> Unit,
    onDownloadHorizontalFromUrl: () -> Unit,
    onHorizontalFileLoaded: (Uri) -> Unit,
    onHorizontalLogoSvgChange: (String) -> Unit,
    onClearHorizontalLogo: () -> Unit,
    onSmallUrlInputChange: (String) -> Unit,
    onDownloadSmallFromUrl: () -> Unit,
    onSmallFileLoaded: (Uri) -> Unit,
    onSmallLogoSvgChange: (String) -> Unit,
    onClearSmallLogo: () -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit
) {
    // 横板 Logo 文件选择器
    val horizontalFilePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let { onHorizontalFileLoaded(it) }
    }

    // 小 Logo 文件选择器
    val smallFilePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let { onSmallFileLoaded(it) }
    }

    // 横板 Logo 宽高比提示
    val horizontalAspectHint = remember(formState.horizontalLogoData, formState.horizontalLogoSvg) {
        computeAspectHint(formState.horizontalLogoData, formState.horizontalLogoSvg, isHorizontal = true)
    }
    // 小 Logo 宽高比提示
    val smallAspectHint = remember(formState.smallLogoData, formState.smallLogoSvg) {
        computeAspectHint(formState.smallLogoData, formState.smallLogoSvg, isHorizontal = false)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(if (formState.isEditing) "编辑银行" else "新增银行") },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                        }
                    },
                    actions = {
                        TextButton(
                            onClick = onSave,
                            enabled = formState.code.isNotBlank() && formState.displayName.isNotBlank()
                        ) {
                            Text("保存")
                        }
                    }
                )
            }
        ) { paddingValues ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // ─── 基本信息 ───
                item {
                    OutlinedTextField(
                        value = formState.code,
                        onValueChange = onCodeChange,
                        label = { Text("银行代码") },
                        placeholder = { Text("如 ICBC, CMB") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !formState.isEditing
                    )
                }
                item {
                    OutlinedTextField(
                        value = formState.displayName,
                        onValueChange = onDisplayNameChange,
                        label = { Text("显示名称") },
                        placeholder = { Text("如 中国工商银行") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                // ─── 分隔线 ───
                item {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    Text("横板 Logo", style = MaterialTheme.typography.titleMedium)
                }

                // 横板 Logo — 预览
                item {
                    BankLogoPreviewArea(
                        imageData = formState.horizontalLogoData,
                        svgData = formState.horizontalLogoSvg,
                        displayName = formState.displayName,
                        label = "横板 Logo 预览"
                    )
                    horizontalAspectHint?.let { hint ->
                        Text(
                            text = hint,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                // 横板 Logo — URL 下载
                item {
                    Text("从网络下载", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.outline)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = formState.horizontalUrlInput,
                            onValueChange = onHorizontalUrlInputChange,
                            label = { Text("图片 URL") },
                            placeholder = { Text("https://example.com/logo.svg") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            leadingIcon = { Icon(Icons.Default.Link, contentDescription = null) },
                            enabled = !formState.isDownloadingHorizontal
                        )
                        IconButton(
                            onClick = onDownloadHorizontalFromUrl,
                            enabled = formState.horizontalUrlInput.isNotBlank() && !formState.isDownloadingHorizontal
                        ) {
                            if (formState.isDownloadingHorizontal) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                            } else {
                                Icon(Icons.Default.Link, contentDescription = "下载")
                            }
                        }
                    }
                    formState.horizontalDownloadError?.let { error ->
                        Text(
                            text = error,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                // 横板 Logo — 文件选择
                item {
                    OutlinedButton(
                        onClick = {
                            horizontalFilePickerLauncher.launch(
                                arrayOf("image/svg+xml", "image/png", "image/jpeg")
                            )
                        }
                    ) {
                        Icon(Icons.Default.Image, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("从文件选择")
                    }
                    Text(
                        text = "支持 PNG、JPG、SVG 格式 · 建议横板比例（如 3:1 或 4:1）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                }

                // 横板 Logo — 清除按钮
                if (formState.horizontalLogoData != null || formState.horizontalLogoSvg.isNotBlank()) {
                    item {
                        TextButton(onClick = onClearHorizontalLogo) {
                            Icon(Icons.Default.Close, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                            Spacer(Modifier.width(8.dp))
                            Text("清除横板 Logo", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }

                // 横板 Logo — 手动 SVG
                item {
                    Text("手动输入 SVG 代码", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.outline)
                    OutlinedTextField(
                        value = formState.horizontalLogoSvg,
                        onValueChange = onHorizontalLogoSvgChange,
                        label = { Text("横板 Logo SVG") },
                        placeholder = { Text("<svg>...</svg>") },
                        singleLine = false,
                        minLines = 2,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = formState.horizontalLogoData == null
                    )
                    if (formState.horizontalLogoSvg.isNotBlank()) {
                        Text(
                            text = "已加载 ${formState.horizontalLogoSvg.length} 字符",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                // ─── 分隔线 ───
                item {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    Text("小 Logo", style = MaterialTheme.typography.titleMedium)
                }

                // 小 Logo — 预览
                item {
                    BankLogoPreviewArea(
                        imageData = formState.smallLogoData,
                        svgData = formState.smallLogoSvg,
                        displayName = formState.displayName,
                        label = "小 Logo 预览"
                    )
                    smallAspectHint?.let { hint ->
                        Text(
                            text = hint,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                // 小 Logo — URL 下载
                item {
                    Text("从网络下载", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.outline)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = formState.smallUrlInput,
                            onValueChange = onSmallUrlInputChange,
                            label = { Text("图片 URL") },
                            placeholder = { Text("https://example.com/small-logo.svg") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            leadingIcon = { Icon(Icons.Default.Link, contentDescription = null) },
                            enabled = !formState.isDownloadingSmall
                        )
                        IconButton(
                            onClick = onDownloadSmallFromUrl,
                            enabled = formState.smallUrlInput.isNotBlank() && !formState.isDownloadingSmall
                        ) {
                            if (formState.isDownloadingSmall) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                            } else {
                                Icon(Icons.Default.Link, contentDescription = "下载")
                            }
                        }
                    }
                    formState.smallDownloadError?.let { error ->
                        Text(
                            text = error,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                // 小 Logo — 文件选择
                item {
                    OutlinedButton(
                        onClick = {
                            smallFilePickerLauncher.launch(
                                arrayOf("image/svg+xml", "image/png", "image/jpeg")
                            )
                        }
                    ) {
                        Icon(Icons.Default.Image, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("从文件选择")
                    }
                    Text(
                        text = "支持 PNG、JPG、SVG 格式 · 建议正方形或接近 1:1 比例",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                }

                // 小 Logo — 清除按钮
                if (formState.smallLogoData != null || formState.smallLogoSvg.isNotBlank()) {
                    item {
                        TextButton(onClick = onClearSmallLogo) {
                            Icon(Icons.Default.Close, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                            Spacer(Modifier.width(8.dp))
                            Text("清除小 Logo", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }

                // 小 Logo — 手动 SVG
                item {
                    Text("手动输入 SVG 代码", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.outline)
                    OutlinedTextField(
                        value = formState.smallLogoSvg,
                        onValueChange = onSmallLogoSvgChange,
                        label = { Text("小 Logo SVG") },
                        placeholder = { Text("<svg>...</svg>") },
                        singleLine = false,
                        minLines = 2,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = formState.smallLogoData == null
                    )
                    if (formState.smallLogoSvg.isNotBlank()) {
                        Text(
                            text = "已加载 ${formState.smallLogoSvg.length} 字符",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                // 底部间距
                item { Spacer(Modifier.height(32.dp)) }
            }
        }
    }
}

/**
 * 银行 Logo 预览区域
 */
@Composable
private fun BankLogoPreviewArea(
    imageData: ByteArray?,
    svgData: String,
    displayName: String,
    label: String
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(100.dp)
                .padding(16.dp),
            contentAlignment = Alignment.Center
        ) {
            when {
                imageData != null && imageData.isNotEmpty() -> {
                    val bitmap = remember(imageData) {
                        BitmapFactory.decodeByteArray(imageData, 0, imageData.size)
                    }
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = label,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(68.dp)
                                .clip(RoundedCornerShape(8.dp)),
                            contentScale = ContentScale.Fit
                        )
                    } else {
                        Text("图片解码失败", color = MaterialTheme.colorScheme.error)
                    }
                }
                svgData.isNotBlank() -> {
                    val svgBytes = remember(svgData) { svgData.toByteArray() }
                    AsyncImage(
                        model = ImageRequest.Builder(LocalContext.current)
                            .data(svgBytes)
                            .build(),
                        contentDescription = label,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(68.dp)
                            .clip(RoundedCornerShape(8.dp)),
                        contentScale = ContentScale.Fit
                    )
                }
                else -> {
                    Text(
                        text = "暂无 Logo",
                        color = MaterialTheme.colorScheme.outline,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }
    }
}

/**
 * 计算宽高比提示
 *
 * 尺寸来源优先级：二进制图片按解码尺寸 → SVG 的 width/height 属性 → SVG 的 viewBox。
 * 很多图标站导出的 SVG 只有 viewBox、没有 width/height，若只看属性会漏判。
 *
 * - 横板 Logo：宽高比过小（接近正方形或纵向）时，按固定高度等比缩放会显示得很小，给出提示
 * - 小 Logo：过宽时给出提示
 */
private fun computeAspectHint(imageData: ByteArray?, svgData: String, isHorizontal: Boolean): String? {
    var width = 0
    var height = 0

    if (imageData != null && imageData.isNotEmpty()) {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(imageData, 0, imageData.size, opts)
        width = opts.outWidth
        height = opts.outHeight
    } else if (svgData.isNotBlank()) {
        // 尝试从 SVG XML 中解析 width/height（只接受纯数值，可选 px，排除 100% 这类相对值）
        val wMatch = Regex("""\bwidth=["'](\d+(?:\.\d+)?)\s*(?:px)?["']""").find(svgData)
        val hMatch = Regex("""\bheight=["'](\d+(?:\.\d+)?)\s*(?:px)?["']""").find(svgData)
        if (wMatch != null && hMatch != null) {
            width = wMatch.groupValues[1].toFloatOrNull()?.toInt() ?: 0
            height = hMatch.groupValues[1].toFloatOrNull()?.toInt() ?: 0
        }
        // 回退：解析 viewBox 的四个数字（minX minY width height）
        if (width <= 0 || height <= 0) {
            val vb = Regex("""viewBox=["']([^"']+)["']""").find(svgData)
            val nums = vb?.groupValues?.get(1)
                ?.trim()
                ?.split(Regex("[\\s,]+"))
                ?.mapNotNull { it.toFloatOrNull() }
                .orEmpty()
            if (nums.size == 4 && nums[2] > 0f && nums[3] > 0f) {
                width = nums[2].toInt()
                height = nums[3].toInt()
            }
        }
    }

    if (width <= 0 || height <= 0) return null

    val ratio = width.toFloat() / height.toFloat()
    return if (isHorizontal && ratio < MIN_HORIZONTAL_LOGO_RATIO) {
        "提示：此图宽高比约 ${"%.1f".format(ratio)}:1，接近正方形或纵向。" +
            "横板 Logo 按固定高度等比缩放，画布留白越多显示得越小，建议使用 3:1 或 4:1 的横版图。"
    } else if (!isHorizontal && ratio > 2f) {
        "提示：此图片为横向比例(宽:高 ≈ ${"%.0f".format(ratio)}:1)，可能不适合小 Logo"
    } else {
        null
    }
}

/** 横板 Logo 宽高比低于该值时提示（3:1、4:1 为常见横板比例）。 */
private const val MIN_HORIZONTAL_LOGO_RATIO = 1.6f

@Composable
private fun UnifiedAccountDialog(
    bank: Bank,
    viewModel: CreditAccountViewModel,
    onOpenAccount: (Long) -> Unit = {},
    onDismiss: () -> Unit
) {
    val preview by viewModel.preview.collectAsState()
    val disablePreview by viewModel.disablePreview.collectAsState()
    var disableTargetIndexes by remember(disablePreview) { mutableStateOf(emptyMap<String, Int>()) }
    var disableAmounts by remember(disablePreview) { mutableStateOf(emptyMap<String, String>()) }
    val account by viewModel.account.collectAsState()
    val points by viewModel.points.collectAsState()
    val busy by viewModel.busy.collectAsState()
    val message by viewModel.message.collectAsState()
    val unified = bank.creditAccountMode == Bank.CARD_MODE_UNIFIED

    // 各卡账单日/还款日不一致时，按设计**不能替用户选**，必须让用户填。
    // 之前这里没有输入框，用户只能点开启 → 账户留下空日期 → 待办天天催
    // 「个人消费账户未配置账单日和还款日」。
    var billingInput by remember { mutableStateOf("") }
    var repaymentInput by remember { mutableStateOf("") }
    val billingDay = billingInput.toIntOrNull()?.takeIf { it in 1..31 } ?: preview?.billingDay
    val repaymentDay = repaymentInput.toIntOrNull()?.takeIf { it in 1..31 } ?: preview?.repaymentDay
    val datesReady = billingDay != null && repaymentDay != null

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Card(
            modifier = Modifier.fillMaxWidth(0.94f).padding(16.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier.padding(20.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("${bank.displayName} · 信用卡账务模式", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (unified) "当前：该行信用卡统一账户" else "当前：按卡片分别管理",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.outline
                )

                account?.let {
                    Text("账户名称：${it.name}", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "账单日 ${it.billingDay ?: "未设置"}　还款日 ${it.repaymentDay ?: "未设置"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                }

                if (!unified && preview != null) {
                    val plan = preview!!
                    Text("迁移预览", style = MaterialTheme.typography.titleSmall)
                    Text("将加入 ${plan.joiningCards.size} 张信用卡", style = MaterialTheme.typography.bodyMedium)
                    if (plan.sharedGroups.isNotEmpty()) {
                        Text(
                            "含套卡组：${plan.sharedGroups.joinToString("、")}（统一后套卡只用于归组展示，不参与欠款计算）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                    plan.debts.forEach { debt ->
                        Text(
                            "${debt.currency} 当前欠款：${debt.amount?.let { "%.2f".format(it) } ?: "待配置"}",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    Text("历史账单合并为 ${plan.statements.size} 张", style = MaterialTheme.typography.bodyMedium)
                    if (plan.creditLimits.isNotEmpty()) {
                        Text(
                            "共享额度沿用原值：" + plan.creditLimits.joinToString("、") { "${it.currency} ${"%.2f".format(it.amount)}" },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                    plan.conflicts.forEach { conflict ->
                        Text("· ${conflict.message}", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                    }
                }

                if (points.isNotEmpty()) {
                    Text("银行积分", style = MaterialTheme.typography.titleSmall)
                    points.forEach { point ->
                        Text("${point.name}：${point.amount}", style = MaterialTheme.typography.bodyMedium)
                    }
                }

                disablePreview?.let { plan ->
                    Text("关闭前确认欠款承接", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "请选择承接卡后关闭；历史账单与还款不会移动或删除。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                    plan.debts.forEach { debt ->
                        val index = disableTargetIndexes[debt.currency] ?: 0
                        val target = plan.members.getOrNull(index)
                        Text("${debt.currency} 欠款", style = MaterialTheme.typography.bodyMedium)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = {
                                if (plan.members.isNotEmpty()) disableTargetIndexes = disableTargetIndexes +
                                    (debt.currency to ((index + 1) % plan.members.size))
                            }) { Text("承接卡：${target?.institution ?: "未选择"}") }
                            OutlinedTextField(
                                value = disableAmounts[debt.currency] ?: debt.amount?.toString().orEmpty(),
                                onValueChange = { value -> disableAmounts = disableAmounts + (debt.currency to value) },
                                label = { Text("确认金额") }, singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    Button(
                        enabled = !busy && plan.members.isNotEmpty(),
                        onClick = {
                            viewModel.disable(
                                bank,
                                xyz.mlxkj.cradwallet.data.repository.DisableDecisions(
                                    plan.debts.associate { debt ->
                                        val target = plan.members[disableTargetIndexes[debt.currency] ?: 0]
                                        debt.currency to xyz.mlxkj.cradwallet.data.repository.DisableDecision(
                                            target.id,
                                            (disableAmounts[debt.currency] ?: debt.amount?.toString()).orEmpty().toDoubleOrNull()
                                        )
                                    }
                                )
                            )
                        }
                    ) { Text("确认转移并关闭") }
                }

                // 日期不一致（或缺失）时必须由用户拍板：填 1–31 的数字。
                if (!unified && !datesReady) {
                    Text(
                        "请确认统一账单日与还款日",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        "各卡日期不一致，或还没设置过。统一账户要用同一套日期出账与还款，这里不会替你选。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = billingInput,
                            onValueChange = { input ->
                                billingInput = input.filter { it.isDigit() }.take(2)
                            },
                            label = { Text("账单日") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = repaymentInput,
                            onValueChange = { input ->
                                repaymentInput = input.filter { it.isDigit() }.take(2)
                            },
                            label = { Text("还款日") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (billingInput.isNotBlank() || repaymentInput.isNotBlank()) {
                        Text(
                            if (datesReady) "将使用：每月 $billingDay 日出账、每月 $repaymentDay 日还款"
                            else "请填 1–31 之间的日期。",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (datesReady) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.error
                        )
                    }
                }

                message?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }

                // 按钮分两行放：主操作单独占一行、次要操作一行。
                // 三个按钮挤在一行时，窄屏上文字会折成两行，看起来很难看。
                if (unified) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(enabled = !busy && disablePreview == null, onClick = { viewModel.previewDisable(bank) }) {
                            Text("关闭统一账户", maxLines = 1, softWrap = false)
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            // 日期没确认好就不给开，避免开出一个没有账单日的空账户
                            enabled = !busy && datesReady,
                            onClick = {
                                viewModel.enable(
                                    bank,
                                    EnableDecisions(
                                        billingDay = billingDay,
                                        repaymentDay = repaymentDay
                                    )
                                )
                            }
                        ) { Text("开启统一账户", maxLines = 1, softWrap = false) }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    account?.let { current ->
                        TextButton(onClick = { onOpenAccount(current.id) }) {
                            Text("账户详情", maxLines = 1, softWrap = false)
                        }
                    }
                    TextButton(onClick = onDismiss) {
                        Text("关闭", maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}
