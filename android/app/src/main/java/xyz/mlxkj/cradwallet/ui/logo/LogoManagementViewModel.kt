package xyz.mlxkj.cradwallet.ui.logo

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.mlxkj.cradwallet.data.dao.LevelChangeResult
import xyz.mlxkj.cradwallet.data.entity.CardOrganizationLevel
import xyz.mlxkj.cradwallet.data.entity.CardOrganizationLogo
import xyz.mlxkj.cradwallet.data.repository.CardLevelRepository
import xyz.mlxkj.cradwallet.data.repository.LogoRepository
import javax.inject.Inject

data class LogoFormState(
    val organization: String = "",
    val displayName: String = "",
    val svgData: String = "",
    val imageData: ByteArray? = null,
    val mimeType: String? = null,
    val urlInput: String = "",
    val isDownloading: Boolean = false,
    val downloadError: String? = null,
    val isEditing: Boolean = false
)

@HiltViewModel
class LogoManagementViewModel @Inject constructor(
    private val logoRepository: LogoRepository,
    private val cardLevelRepository: CardLevelRepository,
    @param:ApplicationContext private val context: Context
) : ViewModel() {

    private val _logos = MutableStateFlow<List<CardOrganizationLogo>>(emptyList())
    val logos: StateFlow<List<CardOrganizationLogo>> = _logos.asStateFlow()

    private val _formState = MutableStateFlow(LogoFormState())
    val formState: StateFlow<LogoFormState> = _formState.asStateFlow()

    private val _isFormVisible = MutableStateFlow(false)
    val isFormVisible: StateFlow<Boolean> = _isFormVisible.asStateFlow()

    /** 各卡组织的等级列表（organization -> levels，等级从低到高） */
    val levelsByOrganization: StateFlow<Map<String, List<CardOrganizationLevel>>> =
        cardLevelRepository.observeAll()
            .map { list -> list.groupBy { it.organization } }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** 等级操作结果提示（显示在当前打开的等级管理弹窗中） */
    private val _levelMessage = MutableStateFlow<String?>(null)
    val levelMessage: StateFlow<String?> = _levelMessage.asStateFlow()

    init {
        viewModelScope.launch {
            logoRepository.getAllLogos().collect { list ->
                _logos.value = list
            }
        }
    }

    fun showAddForm() {
        _formState.value = LogoFormState()
        _isFormVisible.value = true
    }

    fun showEditForm(logo: CardOrganizationLogo) {
        _formState.value = LogoFormState(
            organization = logo.organization,
            displayName = logo.displayName,
            svgData = logo.svgData,
            imageData = logo.imageData,
            mimeType = logo.mimeType,
            isEditing = true
        )
        _isFormVisible.value = true
    }

    fun hideForm() {
        _isFormVisible.value = false
    }

    fun updateOrganization(value: String) {
        _formState.value = _formState.value.copy(organization = value.uppercase().replace(" ", "_"))
    }

    fun updateDisplayName(value: String) {
        _formState.value = _formState.value.copy(displayName = value)
    }

    fun updateSvgData(value: String) {
        _formState.value = _formState.value.copy(svgData = value)
    }

    fun updateUrlInput(value: String) {
        _formState.value = _formState.value.copy(urlInput = value, downloadError = null)
    }

    /** 从 URL 下载 Logo 图片 */
    fun downloadFromUrl() {
        val url = _formState.value.urlInput.trim()
        if (url.isBlank()) return

        viewModelScope.launch {
            _formState.value = _formState.value.copy(isDownloading = true, downloadError = null)
            try {
                val (data, mimeType) = withContext(Dispatchers.IO) {
                    val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                    conn.connectTimeout = 15_000
                    conn.readTimeout = 15_000
                    conn.connect()

                    val contentType = conn.contentType?.lowercase() ?: ""
                    val bytes = conn.inputStream.use { it.readBytes() }

                    // 判断是否为 SVG
                    val isSvg = contentType.contains("svg") ||
                            (bytes.size < 200 && String(bytes).trimStart().startsWith("<svg", ignoreCase = true))

                    if (isSvg) {
                        bytes to "image/svg+xml"
                    } else if (contentType.contains("png")) {
                        bytes to "image/png"
                    } else if (contentType.contains("jpeg") || contentType.contains("jpg")) {
                        bytes to "image/jpeg"
                    } else {
                        // 尝试通过文件头判断
                        when {
                            bytes.size > 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() -> bytes to "image/png"
                            bytes.size > 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> bytes to "image/jpeg"
                            else -> bytes to "application/octet-stream"
                        }
                    }
                }

                val state = _formState.value
                if (mimeType == "image/svg+xml") {
                    // SVG → 存入 svgData
                    _formState.value = state.copy(
                        svgData = String(data),
                        imageData = null,
                        mimeType = null,
                        isDownloading = false,
                        downloadError = null
                    )
                } else {
                    // PNG/JPG → 存入 imageData
                    _formState.value = state.copy(
                        imageData = data,
                        mimeType = mimeType,
                        svgData = "",
                        isDownloading = false,
                        downloadError = null
                    )
                }
            } catch (e: Exception) {
                _formState.value = _formState.value.copy(
                    isDownloading = false,
                    downloadError = "下载失败: ${e.message}"
                )
            }
        }
    }

    /** 从本地文件 URI 加载图片 */
    fun loadFromFile(uri: Uri) {
        viewModelScope.launch {
            try {
                val (data, mimeType) = withContext(Dispatchers.IO) {
                    val mimeType = context.contentResolver.getType(uri) ?: "application/octet-stream"
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalArgumentException("无法读取文件")
                    bytes to mimeType
                }

                val state = _formState.value
                if (mimeType.contains("svg")) {
                    _formState.value = state.copy(
                        svgData = String(data),
                        imageData = null,
                        mimeType = null
                    )
                } else {
                    _formState.value = state.copy(
                        imageData = data,
                        mimeType = mimeType,
                        svgData = ""
                    )
                }
            } catch (e: Exception) {
                _formState.value = _formState.value.copy(
                    downloadError = "文件加载失败: ${e.message}"
                )
            }
        }
    }

    /** 清除已下载的 Logo 图片 */
    fun clearLogoImage() {
        _formState.value = _formState.value.copy(
            imageData = null,
            mimeType = null,
            svgData = ""
        )
    }

    fun save() {
        val state = _formState.value
        if (state.organization.isBlank() || state.displayName.isBlank()) return

        viewModelScope.launch {
            val logo = CardOrganizationLogo(
                organization = state.organization.trim(),
                displayName = state.displayName.trim(),
                svgData = state.svgData.trim(),
                imageData = state.imageData,
                mimeType = state.mimeType
            )
            logoRepository.upsert(logo)
            _isFormVisible.value = false
        }
    }

    fun delete(logo: CardOrganizationLogo) {
        viewModelScope.launch {
            logoRepository.delete(logo)
        }
    }

    // ─── 卡组织卡等级管理 ───

    /** 新增等级（同名已存在时不写入并提示） */
    fun addLevel(organization: String, levelName: String) {
        val trimmed = levelName.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            val inserted = cardLevelRepository.addLevel(organization, trimmed)
            _levelMessage.value = if (inserted) null else "「$trimmed」已存在，未重复添加"
        }
    }

    /** 重命名等级，引用该等级的卡片在同一事务中级联更新 */
    fun renameLevel(organization: String, oldName: String, newName: String) {
        viewModelScope.launch {
            _levelMessage.value = when (cardLevelRepository.renameLevel(organization, oldName, newName)) {
                LevelChangeResult.Success -> null
                LevelChangeResult.NameConflict ->
                    "新名称「${newName.trim()}」为空、未变化或已存在，未修改"
                is LevelChangeResult.InUse -> null
            }
        }
    }

    /** 删除等级；仍有卡片使用时拒绝并提示数量 */
    fun deleteLevel(organization: String, levelName: String) {
        viewModelScope.launch {
            _levelMessage.value = when (val result = cardLevelRepository.deleteLevel(organization, levelName)) {
                LevelChangeResult.Success -> null
                is LevelChangeResult.InUse ->
                    "「$levelName」已被 ${result.cardCount} 张卡片使用，不能删除"
                LevelChangeResult.NameConflict -> null
            }
        }
    }

    /** 关闭等级弹窗时清除提示，避免串扰下一次操作 */
    fun clearLevelMessage() {
        _levelMessage.value = null
    }
}
