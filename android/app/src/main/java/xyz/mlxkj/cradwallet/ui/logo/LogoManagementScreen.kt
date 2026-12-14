package xyz.mlxkj.cradwallet.ui.logo

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Link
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import xyz.mlxkj.cradwallet.data.entity.CardOrganizationLevel
import xyz.mlxkj.cradwallet.data.entity.CardOrganizationLogo
import xyz.mlxkj.cradwallet.ui.component.AddActionButton

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogoManagementScreen(
    onNavigateBack: () -> Unit,
    viewModel: LogoManagementViewModel = hiltViewModel()
) {
    val logos by viewModel.logos.collectAsState()
    val isFormVisible by viewModel.isFormVisible.collectAsState()
    val formState by viewModel.formState.collectAsState()
    val levelsByOrganization by viewModel.levelsByOrganization.collectAsState()
    val levelMessage by viewModel.levelMessage.collectAsState()

    // 当前打开等级管理弹窗的卡组织代码（null 表示关闭）
    var levelDialogOrganization by remember { mutableStateOf<String?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("卡组织管理") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    AddActionButton(
                        contentDescription = "新增卡组织",
                        onClick = { viewModel.showAddForm() },
                        modifier = Modifier.padding(end = 8.dp)
                    )
                }
            )
        }
    ) { paddingValues ->
        if (logos.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(paddingValues),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "暂无卡组织\n点击右上角 + 添加",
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
                items(logos, key = { it.organization }) { logo ->
                    LogoCard(
                        logo = logo,
                        levels = levelsByOrganization[logo.organization].orEmpty(),
                        onEdit = { viewModel.showEditForm(logo) },
                        onDelete = { viewModel.delete(logo) },
                        onManageLevels = { levelDialogOrganization = logo.organization }
                    )
                }
            }
        }

        // 添加/编辑全屏表单
        if (isFormVisible) {
            LogoEditScreen(
                formState = formState,
                onOrganizationChange = viewModel::updateOrganization,
                onDisplayNameChange = viewModel::updateDisplayName,
                onSvgDataChange = viewModel::updateSvgData,
                onUrlInputChange = viewModel::updateUrlInput,
                onDownloadFromUrl = viewModel::downloadFromUrl,
                onFileLoaded = viewModel::loadFromFile,
                onClearImage = viewModel::clearLogoImage,
                onSave = viewModel::save,
                onDismiss = viewModel::hideForm
            )
        }

        // 卡等级管理弹窗（按组织打开）
        levelDialogOrganization?.let { organization ->
            OrganizationLevelDialog(
                organization = organization,
                organizationDisplayName = logos
                    .firstOrNull { it.organization == organization }?.displayName ?: organization,
                levels = levelsByOrganization[organization].orEmpty(),
                message = levelMessage,
                onAddLevel = { viewModel.addLevel(organization, it) },
                onRenameLevel = { oldName, newName ->
                    viewModel.renameLevel(organization, oldName, newName)
                },
                onDeleteLevel = { viewModel.deleteLevel(organization, it) },
                onDismiss = {
                    viewModel.clearLevelMessage()
                    levelDialogOrganization = null
                }
            )
        }
    }
}

@Composable
private fun LogoCard(
    logo: CardOrganizationLogo,
    levels: List<CardOrganizationLevel>,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onManageLevels: () -> Unit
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
            // Logo 预览
            LogoPreview(
                logo = logo,
                modifier = Modifier.size(48.dp)
            )

            // 名称信息
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = logo.displayName,
                    style = MaterialTheme.typography.titleSmall
                )
                val formatInfo = when {
                    logo.imageData != null -> logo.mimeType ?: "binary"
                    logo.svgData.isNotBlank() -> "SVG"
                    else -> "无"
                }
                Text(
                    text = "${logo.organization} · $formatInfo",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )
                Text(
                    text = if (levels.isEmpty()) "卡等级：未配置"
                    else "卡等级：${levels.size} 个",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }

            // 操作按钮
            IconButton(onClick = onManageLevels) {
                Icon(
                    Icons.Default.Layers,
                    contentDescription = "管理卡等级",
                    tint = MaterialTheme.colorScheme.secondary,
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
            text = { Text("确定要删除「${logo.displayName}」的 Logo 吗？") },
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
 * 卡组织卡等级管理弹窗
 *
 * - 按等级从低到高（sortOrder）展示该组织的全部等级
 * - 内联改名：保存时在同一数据库事务中级联更新引用该等级的卡片
 * - 删除需二次确认；仍有卡片使用的等级会被拒绝并提示数量
 * - 底部输入行支持新增等级（重名会被忽略并提示）
 */
@Composable
private fun OrganizationLevelDialog(
    organization: String,
    organizationDisplayName: String,
    levels: List<CardOrganizationLevel>,
    message: String?,
    onAddLevel: (String) -> Unit,
    onRenameLevel: (oldName: String, newName: String) -> Unit,
    onDeleteLevel: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var newLevelName by remember { mutableStateOf("") }
    // 正在内联改名的等级名（null 表示无）
    var editingLevel by remember { mutableStateOf<String?>(null) }
    var editingValue by remember { mutableStateOf("") }
    // 待二次确认删除的等级名（null 表示无）
    var deletingLevel by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("卡等级 · $organizationDisplayName") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (levels.isEmpty()) {
                    Text(
                        text = "该卡组织暂无等级，可在下方添加。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 320.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        items(levels, key = { it.levelName }) { level ->
                            LevelRow(
                                level = level,
                                isEditing = editingLevel == level.levelName,
                                editingValue = editingValue,
                                onEditingValueChange = { editingValue = it },
                                onStartEdit = {
                                    editingLevel = level.levelName
                                    editingValue = level.levelName
                                },
                                onSaveEdit = {
                                    onRenameLevel(level.levelName, editingValue)
                                    editingLevel = null
                                },
                                onCancelEdit = { editingLevel = null },
                                onRequestDelete = { deletingLevel = level.levelName }
                            )
                        }
                    }
                }

                // 操作结果提示（重名 / 占用拒绝等）
                message?.let {
                    Text(
                        text = it,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                // 新增等级输入行
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = newLevelName,
                        onValueChange = { newLevelName = it },
                        label = { Text("新等级名称") },
                        placeholder = { Text("如 DIAMOND钻石卡") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = {
                            onAddLevel(newLevelName)
                            newLevelName = ""
                        },
                        enabled = newLevelName.isNotBlank()
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("添加")
                    }
                }

                Text(
                    text = "改名会同步更新使用该等级的卡片；有卡片使用的等级不能删除。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )

    // 删除二次确认（叠加在等级管理弹窗之上）
    deletingLevel?.let { levelName ->
        AlertDialog(
            onDismissRequest = { deletingLevel = null },
            title = { Text("确认删除") },
            text = { Text("确定要删除等级「$levelName」吗？") },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteLevel(levelName)
                    deletingLevel = null
                }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingLevel = null }) {
                    Text("取消")
                }
            }
        )
    }
}

/**
 * 等级管理弹窗中的单行等级：普通态显示名称 + 改名/删除按钮；编辑态显示输入框 + 保存/取消
 */
@Composable
private fun LevelRow(
    level: CardOrganizationLevel,
    isEditing: Boolean,
    editingValue: String,
    onEditingValueChange: (String) -> Unit,
    onStartEdit: () -> Unit,
    onSaveEdit: () -> Unit,
    onCancelEdit: () -> Unit,
    onRequestDelete: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (isEditing) {
            OutlinedTextField(
                value = editingValue,
                onValueChange = onEditingValueChange,
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onSaveEdit) {
                Icon(
                    Icons.Default.Check,
                    contentDescription = "保存",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
            }
            IconButton(onClick = onCancelEdit) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = "取消",
                    modifier = Modifier.size(18.dp)
                )
            }
        } else {
            Text(
                text = level.levelName,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onStartEdit) {
                Icon(
                    Icons.Default.Edit,
                    contentDescription = "重命名",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
            }
            IconButton(onClick = onRequestDelete) {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = "删除",
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

/**
 * Logo 预览组件（小尺寸，用于列表卡片）
 *
 * 显示优先级：imageData (PNG/JPG) > 占位色块
 * SVG 无法在原生 Compose 中直接渲染，显示为占位色块
 */
@Composable
private fun LogoPreview(
    logo: CardOrganizationLogo,
    modifier: Modifier = Modifier
) {
    when {
        // 二进制图片（PNG/JPG）
        logo.imageData != null && logo.imageData.isNotEmpty() -> {
            val bitmap = remember(logo.imageData) {
                BitmapFactory.decodeByteArray(logo.imageData, 0, logo.imageData.size)
            }
            if (bitmap != null) {
                androidx.compose.foundation.Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = logo.displayName,
                    modifier = modifier.clip(RoundedCornerShape(8.dp)),
                    contentScale = ContentScale.Crop
                )
            } else {
                PlaceholderPreview(logo, modifier)
            }
        }
        // SVG 数据 — 使用 Coil 渲染
        logo.svgData.isNotBlank() -> {
            val svgBytes = remember(logo.svgData) { logo.svgData.toByteArray() }
            AsyncImage(
                model = ImageRequest.Builder(LocalContext.current)
                    .data(svgBytes)
                    .build(),
                contentDescription = logo.displayName,
                modifier = modifier.clip(RoundedCornerShape(8.dp)),
                contentScale = ContentScale.Fit
            )
        }
        // 占位
        else -> PlaceholderPreview(logo, modifier)
    }
}

@Composable
private fun PlaceholderPreview(
    logo: CardOrganizationLogo,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF888888)),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = logo.displayName.take(2).ifEmpty { logo.organization.take(3) },
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

/**
 * Logo 编辑全屏表单
 *
 * 支持三种 Logo 来源：
 * 1. 从 URL 下载
 * 2. 从本地文件选择（PNG/JPG/SVG）
 * 3. 手动输入 SVG 代码
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LogoEditScreen(
    formState: LogoFormState,
    onOrganizationChange: (String) -> Unit,
    onDisplayNameChange: (String) -> Unit,
    onSvgDataChange: (String) -> Unit,
    onUrlInputChange: (String) -> Unit,
    onDownloadFromUrl: () -> Unit,
    onFileLoaded: (android.net.Uri) -> Unit,
    onClearImage: () -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit
) {
    // 文件选择器（支持 PNG/JPG/SVG）
    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let { onFileLoaded(it) }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(if (formState.isEditing) "编辑卡组织" else "新增卡组织") },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                        }
                    },
                    actions = {
                        TextButton(
                            onClick = onSave,
                            enabled = formState.organization.isNotBlank() && formState.displayName.isNotBlank()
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
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // ─── 基本信息 ───
                item {
                    OutlinedTextField(
                        value = formState.organization,
                        onValueChange = onOrganizationChange,
                        label = { Text("卡组织代码") },
                        placeholder = { Text("如 VISA, MASTERCARD") },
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
                        placeholder = { Text("如 银联、万事达") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                // ─── Logo 预览 ───
                item {
                    Text("卡组织预览", style = MaterialTheme.typography.titleSmall)
                    LogoPreviewArea(formState = formState)
                }

                // ─── 来源 1：从 URL 下载 ───
                item {
                    Text("从网络下载", style = MaterialTheme.typography.titleSmall)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = formState.urlInput,
                            onValueChange = onUrlInputChange,
                            label = { Text("图片 URL") },
                            placeholder = { Text("https://example.com/logo.png") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            leadingIcon = { Icon(Icons.Default.Link, contentDescription = null) },
                            enabled = !formState.isDownloading
                        )
                        IconButton(
                            onClick = onDownloadFromUrl,
                            enabled = formState.urlInput.isNotBlank() && !formState.isDownloading
                        ) {
                            if (formState.isDownloading) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                            } else {
                                Icon(Icons.Default.Download, contentDescription = "下载")
                            }
                        }
                    }
                    formState.downloadError?.let { error ->
                        Text(
                            text = error,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                // ─── 来源 2：从文件选择 ───
                item {
                    Text("从文件选择", style = MaterialTheme.typography.titleSmall)
                    OutlinedButton(
                        onClick = {
                            filePickerLauncher.launch(
                                arrayOf("image/png", "image/jpeg", "image/svg+xml")
                            )
                        }
                    ) {
                        Icon(Icons.Default.Image, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("选择 PNG / JPG / SVG 文件")
                    }
                }

                // ─── 清除按钮 ───
                if (formState.imageData != null || formState.svgData.isNotBlank()) {
                    item {
                        TextButton(onClick = onClearImage) {
                            Icon(Icons.Default.Close, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                            Spacer(Modifier.width(8.dp))
                            Text("清除卡组织图片", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }

                // ─── 来源 3：手动 SVG 代码 ───
                item {
                    Text("手动输入 SVG 代码", style = MaterialTheme.typography.titleSmall)
                    OutlinedTextField(
                        value = formState.svgData,
                        onValueChange = onSvgDataChange,
                        label = { Text("SVG XML") },
                        placeholder = { Text("<svg>...</svg>") },
                        singleLine = false,
                        minLines = 3,
                        maxLines = 8,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = formState.imageData == null  // 有二进制图片时禁用 SVG 编辑
                    )
                }

                // 底部间距
                item { Spacer(Modifier.height(32.dp)) }
            }
        }
    }
}

/**
 * Logo 编辑表单中的预览区域（大尺寸）
 */
@Composable
private fun LogoPreviewArea(formState: LogoFormState) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(120.dp)
                .padding(16.dp),
            contentAlignment = Alignment.Center
        ) {
            when {
                // 二进制图片预览（PNG/JPG）
                formState.imageData != null && formState.imageData.isNotEmpty() -> {
                    val bitmap = remember(formState.imageData) {
                        BitmapFactory.decodeByteArray(
                            formState.imageData, 0, formState.imageData.size
                        )
                    }
                    if (bitmap != null) {
                        androidx.compose.foundation.Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "Logo 预览",
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(88.dp)
                                .clip(RoundedCornerShape(8.dp)),
                            contentScale = ContentScale.Fit
                        )
                    } else {
                        Text("图片解码失败", color = MaterialTheme.colorScheme.error)
                    }
                }
                // SVG 数据 — 使用 Coil 渲染
                formState.svgData.isNotBlank() -> {
                    val svgBytes = remember(formState.svgData) { formState.svgData.toByteArray() }
                    AsyncImage(
                        model = ImageRequest.Builder(LocalContext.current)
                            .data(svgBytes)
                            .build(),
                        contentDescription = "Logo 预览",
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(88.dp)
                            .clip(RoundedCornerShape(8.dp)),
                        contentScale = ContentScale.Fit
                    )
                }
                // 占位
                else -> {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF888888)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = formState.displayName.take(2)
                                    .ifEmpty { formState.organization.take(3) }
                                    .ifEmpty { "LOGO" },
                                color = Color.White,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
    }
}
