package xyz.mlxkj.cradwallet.ui.investment

import xyz.mlxkj.cradwallet.data.amount.Amount
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.entity.Bank
import xyz.mlxkj.cradwallet.data.entity.Investment
import xyz.mlxkj.cradwallet.data.repository.BankRepository
import xyz.mlxkj.cradwallet.data.repository.InvestmentRepository
import javax.inject.Inject

/**
 * 投资编辑表单 UI 状态。
 *
 * 字段精简为「银行」「金额」「币种」「备注」「已赎回」——
 * 「目的」「到期日」与贷款语义不符故不放进来。
 *
 * 「银行」允许为空（投资平台不一定是银行）；其余字段与贷款表单一致。
 */
data class InvestmentFormState(
    val id: Long = 0L,
    val bankCode: String = "",
    val bankName: String = "",
    val principal: String = "",
    val currency: String = "CNY",
    val notes: String = "",
    val maturityDate: String = "",
    val settled: Boolean = false,
    val createdAt: Long = 0L,
    val isEditMode: Boolean = false,
    val isSaving: Boolean = false,
    val saveSuccess: Boolean = false,
    val errorMessage: String? = null,
)

@HiltViewModel
class InvestmentViewModel @Inject constructor(
    private val investmentRepository: InvestmentRepository,
    private val bankRepository: BankRepository,
    savedStateHandle: SavedStateHandle
) : ViewModel() {

    private val investmentId: Long =
        savedStateHandle.get<String>("investmentId")?.takeIf { it != "new" }?.toLongOrNull() ?: 0L

    private val _formState = MutableStateFlow(InvestmentFormState())
    val formState: StateFlow<InvestmentFormState> = _formState.asStateFlow()

    /** 列表页用：所有投资记录。 */
    val investments: StateFlow<List<Investment>> = investmentRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 编辑页用：全部可选银行。 */
    val banks: StateFlow<List<Bank>> = bankRepository.getAllBanks()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    init {
        if (investmentId > 0L) {
            loadInvestment(investmentId)
        }
    }

    private fun loadInvestment(id: Long) {
        viewModelScope.launch {
            investmentRepository.getById(id)?.let { inv ->
                _formState.value = InvestmentFormState(
                    id = inv.id,
                    bankCode = inv.bankCode,
                    bankName = inv.bankName,
                    principal = Amount.toPlainString(inv.costMinor, inv.currency),
                    currency = inv.currency,
                    notes = inv.notes,
                    maturityDate = inv.maturityDate?.let { java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(it)) }.orEmpty(),
                    settled = inv.settled,
                    createdAt = inv.createdAt,
                    isEditMode = true
                )
            }
        }
    }

    // ─── 表单字段更新 ───

    fun updateBank(bank: Bank?) = update {
        if (bank == null) it.copy(bankCode = "", bankName = "")
        else it.copy(bankCode = bank.code, bankName = bank.displayName)
    }

    fun updatePrincipal(value: String) = update {
        val cleaned = value.filter { ch -> ch.isDigit() || ch == '.' }
            .let { raw ->
                val firstDot = raw.indexOf('.')
                if (firstDot < 0) raw
                else raw.substring(0, firstDot + 1) +
                        raw.substring(firstDot + 1).replace(".", "").take(2)
            }
        it.copy(principal = cleaned)
    }

    fun updateCurrency(value: String) = update {
        it.copy(currency = CurrencyCatalog.normalize(value))
    }

    fun updateNotes(value: String) = update { it.copy(notes = value.take(500)) }
    fun updateMaturityDate(value: String) = update { it.copy(maturityDate = value.take(10)) }
    fun updateSettled(settled: Boolean) = update { it.copy(settled = settled) }

    fun save() {
        val state = _formState.value
        val principalNum = Amount.parse(state.principal, state.currency)
        if (principalNum == null || principalNum <= 0L) {
            _formState.value = state.copy(errorMessage = "请输入大于 0 的金额")
            return
        }
        if (state.currency.isBlank()) {
            _formState.value = state.copy(errorMessage = "请选择币种")
            return
        }
        val maturity = if (state.maturityDate.isBlank()) null else runCatching {
            java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply { isLenient = false }.parse(state.maturityDate)?.time
        }.getOrNull()
        if (state.maturityDate.isNotBlank() && maturity == null) {
            _formState.value = state.copy(errorMessage = "请输入有效到期日期，如 2026-12-31")
            return
        }

        viewModelScope.launch {
            _formState.value = _formState.value.copy(isSaving = true, errorMessage = null)
            try {
                val inv = Investment(
                    id = if (state.isEditMode) state.id else 0L,
                    bankCode = state.bankCode,
                    bankName = state.bankName,
                    costMinor = principalNum,
                    currency = state.currency,
                    notes = state.notes.trim(),
                    maturityDate = maturity,
                    settled = state.settled,
                    createdAt = if (state.isEditMode && state.createdAt > 0) state.createdAt
                                else System.currentTimeMillis(),
                    updatedAt = System.currentTimeMillis()
                )
                investmentRepository.upsert(inv)
                _formState.value = _formState.value.copy(isSaving = false, saveSuccess = true)
            } catch (e: Exception) {
                _formState.value = _formState.value.copy(
                    isSaving = false,
                    errorMessage = "保存失败：${e.message ?: "未知错误"}"
                )
            }
        }
    }

    fun deleteCurrent(onDone: () -> Unit) {
        val current = _formState.value
        if (!current.isEditMode || current.id <= 0L) {
            onDone()
            return
        }
        viewModelScope.launch {
            try {
                investmentRepository.deleteById(current.id)
                onDone()
            } catch (e: Exception) {
                _formState.value = current.copy(errorMessage = "删除失败：${e.message ?: "未知错误"}")
            }
        }
    }

    fun clearError() {
        _formState.value = _formState.value.copy(errorMessage = null)
    }

    private inline fun update(transform: (InvestmentFormState) -> InvestmentFormState) {
        _formState.value = transform(_formState.value)
    }
}
