package xyz.mlxkj.cradwallet.ui.loan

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
import xyz.mlxkj.cradwallet.data.entity.Loan
import xyz.mlxkj.cradwallet.data.repository.BankRepository
import xyz.mlxkj.cradwallet.data.repository.LoanRepository
import javax.inject.Inject

/**
 * 贷款编辑表单 UI 状态。
 *
 * 设计原则：
 * - **「银行」「金额」「目的」「备注」「还款到期日」是重要字段**（用户明确指定），
 *   其余如「年利率」「已结清」本版本只存不展示不计算（利息字段先埋点）。
 * - 提交时再做基本非空校验，避免一边编辑一边打扰用户。
 */
data class LoanFormState(
    val id: Long = 0L,
    val bankCode: String = "",
    val bankName: String = "",
    val principal: String = "",
    val currency: String = "CNY",
    val purpose: String = "",
    val dueDateMillis: Long? = null,
    val notes: String = "",
    val settled: Boolean = false,
    val createdAt: Long = 0L,
    val isEditMode: Boolean = false,
    val isSaving: Boolean = false,
    val saveSuccess: Boolean = false,
    val errorMessage: String? = null,
)

@HiltViewModel
class LoanViewModel @Inject constructor(
    private val loanRepository: LoanRepository,
    private val bankRepository: BankRepository,
    savedStateHandle: SavedStateHandle
) : ViewModel() {

    /**
     * 当前编辑对象的 id。
     *
     * 导航路由 `loan_edit/{loanId}` 中 `{loanId}` 为 `"new"` 时表示新建，对应 0L。
     */
    private val loanId: Long =
        savedStateHandle.get<String>("loanId")?.takeIf { it != "new" }?.toLongOrNull() ?: 0L

    private val _formState = MutableStateFlow(LoanFormState())
    val formState: StateFlow<LoanFormState> = _formState.asStateFlow()

    /** 列表页用：所有贷款（含已结清）。 */
    val loans: StateFlow<List<Loan>> = loanRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 编辑页用：全部可选银行。 */
    val banks: StateFlow<List<Bank>> = bankRepository.getAllBanks()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    init {
        if (loanId > 0L) {
            loadLoan(loanId)
        }
    }

    private fun loadLoan(id: Long) {
        viewModelScope.launch {
            loanRepository.getById(id)?.let { loan ->
                _formState.value = LoanFormState(
                    id = loan.id,
                    bankCode = loan.bankCode,
                    bankName = loan.bankName,
                    principal = Amount.toPlainString(loan.originalPrincipalMinor, loan.currency),
                    currency = loan.currency,
                    purpose = loan.purpose,
                    dueDateMillis = loan.dueDate,
                    notes = loan.notes,
                    settled = loan.settled,
                    createdAt = loan.createdAt,
                    isEditMode = true
                )
            }
        }
    }

    // ─── 表单字段更新 ───

    fun updateBank(bank: Bank) = update {
        it.copy(bankCode = bank.code, bankName = bank.displayName)
    }

    fun updatePrincipal(value: String) = update {
        // 只允许数字 + 小数点，限制两位小数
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
        // 归一化为目录代码，避免后续汇总时因大小写分桶
        it.copy(currency = CurrencyCatalog.normalize(value))
    }

    fun updatePurpose(value: String) = update { it.copy(purpose = value.take(80)) }
    fun updateNotes(value: String) = update { it.copy(notes = value.take(500)) }

    fun updateDueDate(millis: Long?) = update { it.copy(dueDateMillis = millis) }

    fun updateSettled(settled: Boolean) = update { it.copy(settled = settled) }

    /** 保存当前表单到数据库。返回是否成功（由 saveSuccess 状态反映）。 */
    fun save() {
        val state = _formState.value
        if (state.bankCode.isBlank() || state.bankName.isBlank()) {
            _formState.value = state.copy(errorMessage = "请选择银行")
            return
        }
        val principalNum = Amount.parse(state.principal, state.currency)
        if (principalNum == null || principalNum <= 0L) {
            _formState.value = state.copy(errorMessage = "请输入大于 0 的金额")
            return
        }
        if (state.currency.isBlank()) {
            _formState.value = state.copy(errorMessage = "请选择币种")
            return
        }

        viewModelScope.launch {
            _formState.value = _formState.value.copy(isSaving = true, errorMessage = null)
            try {
                val loan = Loan(
                    id = if (state.isEditMode) state.id else 0L,
                    bankCode = state.bankCode,
                    bankName = state.bankName,
                    originalPrincipalMinor = principalNum,
                    currency = state.currency,
                    purpose = state.purpose.trim(),
                    dueDate = state.dueDateMillis,
                    notes = state.notes.trim(),
                    settled = state.settled,
                    createdAt = if (state.isEditMode && state.createdAt > 0) state.createdAt
                                else System.currentTimeMillis(),
                    updatedAt = System.currentTimeMillis()
                )
                loanRepository.upsert(loan)
                _formState.value = _formState.value.copy(isSaving = false, saveSuccess = true)
            } catch (e: Exception) {
                _formState.value = _formState.value.copy(
                    isSaving = false,
                    errorMessage = "保存失败：${e.message ?: "未知错误"}"
                )
            }
        }
    }

    /** 由编辑页调用，删除当前贷款。 */
    fun deleteCurrent(onDone: () -> Unit) {
        val current = _formState.value
        if (!current.isEditMode || current.id <= 0L) {
            onDone()
            return
        }
        viewModelScope.launch {
            try {
                loanRepository.deleteById(current.id)
                onDone()
            } catch (e: Exception) {
                _formState.value = current.copy(errorMessage = "删除失败：${e.message ?: "未知错误"}")
            }
        }
    }

    fun clearError() {
        _formState.value = _formState.value.copy(errorMessage = null)
    }

    private inline fun update(transform: (LoanFormState) -> LoanFormState) {
        _formState.value = transform(_formState.value)
    }
}
