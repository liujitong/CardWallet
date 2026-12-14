package xyz.mlxkj.cradwallet.ui.bank

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.mlxkj.cradwallet.data.entity.Bank
import xyz.mlxkj.cradwallet.data.repository.BankRepository
import javax.inject.Inject

data class BankFormState(
    val code: String = "",
    val displayName: String = "",
    val horizontalLogoSvg: String = "",
    val smallLogoSvg: String = "",
    val brandColor: String = "#FF888888",
    val isEditing: Boolean = false,
    // 横板 Logo 二进制数据
    val horizontalLogoData: ByteArray? = null,
    val horizontalLogoMimeType: String? = null,
    // 小 Logo 二进制数据
    val smallLogoData: ByteArray? = null,
    val smallLogoMimeType: String? = null,
    // 横板 Logo URL 下载
    val horizontalUrlInput: String = "",
    val isDownloadingHorizontal: Boolean = false,
    val horizontalDownloadError: String? = null,
    // 小 Logo URL 下载
    val smallUrlInput: String = "",
    val isDownloadingSmall: Boolean = false,
    val smallDownloadError: String? = null
)

@HiltViewModel
class BankManagementViewModel @Inject constructor(
    private val bankRepository: BankRepository,
    @param:ApplicationContext private val context: Context
) : ViewModel() {

    private val _banks = MutableStateFlow<List<Bank>>(emptyList())
    val banks: StateFlow<List<Bank>> = _banks.asStateFlow()

    private val _formState = MutableStateFlow(BankFormState())
    val formState: StateFlow<BankFormState> = _formState.asStateFlow()

    private val _isFormVisible = MutableStateFlow(false)
    val isFormVisible: StateFlow<Boolean> = _isFormVisible.asStateFlow()

    init {
        viewModelScope.launch {
            bankRepository.getAllBanks().collect { list ->
                _banks.value = list
            }
        }
    }

    fun showAddForm() {
        _formState.value = BankFormState()
        _isFormVisible.value = true
    }

    fun showEditForm(bank: Bank) {
        _formState.value = BankFormState(
            code = bank.code,
            displayName = bank.displayName,
            horizontalLogoSvg = bank.horizontalLogoSvg,
            smallLogoSvg = bank.smallLogoSvg,
            brandColor = bank.brandColor,
            isEditing = true,
            horizontalLogoData = bank.horizontalLogoData,
            horizontalLogoMimeType = bank.horizontalLogoMimeType,
            smallLogoData = bank.smallLogoData,
            smallLogoMimeType = bank.smallLogoMimeType
        )
        _isFormVisible.value = true
    }

    fun hideForm() {
        _isFormVisible.value = false
    }

    fun updateCode(value: String) {
        _formState.value = _formState.value.copy(code = value.uppercase().replace(" ", "_"))
    }

    fun updateDisplayName(value: String) {
        _formState.value = _formState.value.copy(displayName = value)
    }

    fun updateHorizontalLogoSvg(value: String) {
        _formState.value = _formState.value.copy(horizontalLogoSvg = value)
    }

    fun updateSmallLogoSvg(value: String) {
        _formState.value = _formState.value.copy(smallLogoSvg = value)
    }

    fun updateBrandColor(value: String) {
        _formState.value = _formState.value.copy(brandColor = value)
    }

    // ─── URL 下载：横板 Logo ───

    fun updateHorizontalUrlInput(value: String) {
        _formState.value = _formState.value.copy(horizontalUrlInput = value, horizontalDownloadError = null)
    }

    fun downloadHorizontalFromUrl() {
        val url = _formState.value.horizontalUrlInput.trim()
        if (url.isBlank()) return

        viewModelScope.launch {
            _formState.value = _formState.value.copy(isDownloadingHorizontal = true, horizontalDownloadError = null)
            try {
                val (data, mimeType) = withContext(Dispatchers.IO) {
                    val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                    conn.connectTimeout = 15_000
                    conn.readTimeout = 15_000
                    conn.connect()

                    val contentType = conn.contentType?.lowercase() ?: ""
                    val bytes = conn.inputStream.use { it.readBytes() }

                    val isSvg = contentType.contains("svg") ||
                            (bytes.size < 200 && String(bytes).trimStart().startsWith("<svg", ignoreCase = true))

                    if (isSvg) {
                        bytes to "image/svg+xml"
                    } else if (contentType.contains("png")) {
                        bytes to "image/png"
                    } else if (contentType.contains("jpeg") || contentType.contains("jpg")) {
                        bytes to "image/jpeg"
                    } else {
                        when {
                            bytes.size > 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() -> bytes to "image/png"
                            bytes.size > 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> bytes to "image/jpeg"
                            else -> bytes to "application/octet-stream"
                        }
                    }
                }

                val state = _formState.value
                if (mimeType == "image/svg+xml") {
                    _formState.value = state.copy(
                        horizontalLogoSvg = String(data),
                        horizontalLogoData = null,
                        horizontalLogoMimeType = null,
                        isDownloadingHorizontal = false,
                        horizontalDownloadError = null
                    )
                } else {
                    _formState.value = state.copy(
                        horizontalLogoData = data,
                        horizontalLogoMimeType = mimeType,
                        horizontalLogoSvg = "",
                        isDownloadingHorizontal = false,
                        horizontalDownloadError = null
                    )
                }
            } catch (e: Exception) {
                _formState.value = _formState.value.copy(
                    isDownloadingHorizontal = false,
                    horizontalDownloadError = "下载失败: ${e.message}"
                )
            }
        }
    }

    // ─── URL 下载：小 Logo ───

    fun updateSmallUrlInput(value: String) {
        _formState.value = _formState.value.copy(smallUrlInput = value, smallDownloadError = null)
    }

    fun downloadSmallFromUrl() {
        val url = _formState.value.smallUrlInput.trim()
        if (url.isBlank()) return

        viewModelScope.launch {
            _formState.value = _formState.value.copy(isDownloadingSmall = true, smallDownloadError = null)
            try {
                val (data, mimeType) = withContext(Dispatchers.IO) {
                    val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                    conn.connectTimeout = 15_000
                    conn.readTimeout = 15_000
                    conn.connect()

                    val contentType = conn.contentType?.lowercase() ?: ""
                    val bytes = conn.inputStream.use { it.readBytes() }

                    val isSvg = contentType.contains("svg") ||
                            (bytes.size < 200 && String(bytes).trimStart().startsWith("<svg", ignoreCase = true))

                    if (isSvg) {
                        bytes to "image/svg+xml"
                    } else if (contentType.contains("png")) {
                        bytes to "image/png"
                    } else if (contentType.contains("jpeg") || contentType.contains("jpg")) {
                        bytes to "image/jpeg"
                    } else {
                        when {
                            bytes.size > 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() -> bytes to "image/png"
                            bytes.size > 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> bytes to "image/jpeg"
                            else -> bytes to "application/octet-stream"
                        }
                    }
                }

                val state = _formState.value
                if (mimeType == "image/svg+xml") {
                    _formState.value = state.copy(
                        smallLogoSvg = String(data),
                        smallLogoData = null,
                        smallLogoMimeType = null,
                        isDownloadingSmall = false,
                        smallDownloadError = null
                    )
                } else {
                    _formState.value = state.copy(
                        smallLogoData = data,
                        smallLogoMimeType = mimeType,
                        smallLogoSvg = "",
                        isDownloadingSmall = false,
                        smallDownloadError = null
                    )
                }
            } catch (e: Exception) {
                _formState.value = _formState.value.copy(
                    isDownloadingSmall = false,
                    smallDownloadError = "下载失败: ${e.message}"
                )
            }
        }
    }

    // ─── 从本地文件加载 ───

    fun loadHorizontalFromFile(uri: Uri) {
        viewModelScope.launch {
            try {
                val (data, mimeType) = withContext(Dispatchers.IO) {
                    val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalArgumentException("无法读取文件")
                    bytes to mime
                }
                val state = _formState.value
                if (mimeType.contains("svg")) {
                    _formState.value = state.copy(
                        horizontalLogoSvg = String(data),
                        horizontalLogoData = null,
                        horizontalLogoMimeType = null
                    )
                } else {
                    _formState.value = state.copy(
                        horizontalLogoData = data,
                        horizontalLogoMimeType = mimeType,
                        horizontalLogoSvg = ""
                    )
                }
            } catch (e: Exception) {
                _formState.value = _formState.value.copy(
                    horizontalDownloadError = "文件加载失败: ${e.message}"
                )
            }
        }
    }

    fun loadSmallFromFile(uri: Uri) {
        viewModelScope.launch {
            try {
                val (data, mimeType) = withContext(Dispatchers.IO) {
                    val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalArgumentException("无法读取文件")
                    bytes to mime
                }
                val state = _formState.value
                if (mimeType.contains("svg")) {
                    _formState.value = state.copy(
                        smallLogoSvg = String(data),
                        smallLogoData = null,
                        smallLogoMimeType = null
                    )
                } else {
                    _formState.value = state.copy(
                        smallLogoData = data,
                        smallLogoMimeType = mimeType,
                        smallLogoSvg = ""
                    )
                }
            } catch (e: Exception) {
                _formState.value = _formState.value.copy(
                    smallDownloadError = "文件加载失败: ${e.message}"
                )
            }
        }
    }

    fun clearHorizontalLogo() {
        _formState.value = _formState.value.copy(
            horizontalLogoSvg = "",
            horizontalLogoData = null,
            horizontalLogoMimeType = null
        )
    }

    fun clearSmallLogo() {
        _formState.value = _formState.value.copy(
            smallLogoSvg = "",
            smallLogoData = null,
            smallLogoMimeType = null
        )
    }

    fun save() {
        val state = _formState.value
        if (state.code.isBlank() || state.displayName.isBlank()) return

        viewModelScope.launch {
            val bank = Bank(
                code = state.code.trim(),
                displayName = state.displayName.trim(),
                horizontalLogoSvg = state.horizontalLogoSvg.trim(),
                smallLogoSvg = state.smallLogoSvg.trim(),
                brandColor = state.brandColor.trim(),
                horizontalLogoData = state.horizontalLogoData,
                horizontalLogoMimeType = state.horizontalLogoMimeType,
                smallLogoData = state.smallLogoData,
                smallLogoMimeType = state.smallLogoMimeType
            )
            bankRepository.upsert(bank)
            _isFormVisible.value = false
        }
    }

    fun delete(bank: Bank) {
        viewModelScope.launch {
            bankRepository.delete(bank)
        }
    }
}
