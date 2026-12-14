package xyz.mlxkj.cradwallet.ui.navigation

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Assignment
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.automirrored.outlined.Assignment
import androidx.compose.material.icons.automirrored.outlined.TrendingUp
import androidx.compose.material.icons.filled.AccountBalance
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.Person
import xyz.mlxkj.cradwallet.ui.planning.PlanningTab
import androidx.compose.material.icons.outlined.CreditCard
import androidx.compose.material.icons.outlined.Person
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * 底部导航栏 Tab 定义
 */
sealed class BottomNavItem(
    val route: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
) {
    /** 2.0BA：贷款 Tab，放最左侧。 */
    data object Loan : BottomNavItem(
        route = "loan",
        label = "贷款",
        selectedIcon = Icons.AutoMirrored.Filled.Assignment,
        unselectedIcon = Icons.AutoMirrored.Outlined.Assignment
    )

    data object Wallet : BottomNavItem(
        route = "wallet",
        label = "卡包",
        selectedIcon = Icons.Filled.CreditCard,
        unselectedIcon = Icons.Outlined.CreditCard
    )

    data object Asset : BottomNavItem(
        route = "asset",
        label = "资产",
        selectedIcon = Icons.Filled.AccountBalance,
        unselectedIcon = Icons.Filled.AccountBalance
    )

    data object Profile : BottomNavItem(
        route = "profile",
        label = "我的",
        selectedIcon = Icons.Filled.Person,
        unselectedIcon = Icons.Outlined.Person
    )

    /** 2.0BA：投资 Tab，放最右侧。 */
    data object Investment : BottomNavItem(
        route = "investment",
        label = "投资",
        selectedIcon = Icons.AutoMirrored.Filled.TrendingUp,
        unselectedIcon = Icons.AutoMirrored.Outlined.TrendingUp
    )
}

/**
 * 所有底部导航 Tab。
 *
 * 顺序：卡包 → 贷款 → 资产 → 投资 → 我的。
 */
val bottomNavItems = listOf(
    BottomNavItem.Wallet,
    BottomNavItem.Loan,
    BottomNavItem.Asset,
    BottomNavItem.Investment,
    BottomNavItem.Profile
)

/** 导航路由常量 */
object NavRoute {
    const val CARD_DETAIL = "card_detail/{cardId}"
    const val ADD_CARD = "add_card"
    const val EDIT_CARD = "edit_card/{cardId}"
    const val LOGO_MANAGEMENT = "logo_management"
    const val BANK_MANAGEMENT = "bank_management"

    /** 信用卡统一账户详情（4.0.1）。 */
    const val CREDIT_ACCOUNT_DETAIL = "credit_account/{accountId}"
    const val FX_SETTINGS = "fx_settings"

    /** 1.3：实时汇率与近 7/30 日走势（从「我的」进入，只读）。 */
    const val FX_RATES_TREND = "fx_rates_trend"
    const val ABOUT = "about"
    const val REFERENCE_SERVICES = "reference_services"

    /** 账户管理：多张卡共用一个账户的关联与移出（从「基础资料与服务」进入）。 */
    const val ACCOUNT_MANAGEMENT = "account_management"

    /** 银行授信额度管理：各家银行的授信与负债率统计（从「基础资料与服务」进入）。 */
    const val BANK_CREDIT_LIMIT = "bank_credit_limit"
    const val SYSTEM_SETTINGS = "system_settings"
    const val CREDIT_CARD_STATEMENTS = "credit_card_statements"
    const val STATEMENT_REMINDERS = "statement_reminders"
    /** 2.8：按银行现汇卖出价规划外币账单购汇。 */
    const val FX_REPAYMENT = "fx_repayment"

    /**
     * 财务日程：`?tab=` 决定进来先看待办还是日历（[PlanningTab.key]）。
     *
     * 待办中心与财务日历原本是两个路由，但它们是同一份数据的两种看法，
     * 拆开只会让用户「同一件事要去两个地方看」。
     */
    const val PLANNING = "planning?tab={tab}"

    fun planning(tab: PlanningTab) = "planning?tab=${tab.key}"

    /** 2.7：历史卡片（暂停 / 冻结 / 已注销）。 */
    const val INACTIVE_CARDS = "inactive_cards"

    /** 2.0BC：更新日志页（从「关于」进入）。 */
    const val CHANGELOG = "changelog"

    /** 数据备份页：导出 / 导入整库（从「我的」进入）。 */
    const val BACKUP = "backup"

    /** 从云闪付截图更新储蓄卡余额（从「我的」进入）。 */
    const val BALANCE_IMPORT = "balance_import"

    /** 2.0BA：贷款列表/编辑页。 */
    const val LOAN_LIST = "loan"
    const val LOAN_EDIT = "loan_edit/{loanId}"
    const val LOAN_ADD = "loan_edit/new"

    /** 2.0BA：投资列表/编辑页。 */
    const val INVESTMENT_LIST = "investment"
    const val INVESTMENT_EDIT = "investment_edit/{investmentId}"
    const val INVESTMENT_ADD = "investment_edit/new"

    fun cardDetail(cardId: Long) = "card_detail/$cardId"
    fun creditAccountDetail(accountId: Long) = "credit_account/$accountId"
    fun editCard(cardId: Long) = "edit_card/$cardId"
    fun editLoan(loanId: Long) = "loan_edit/$loanId"
    fun editInvestment(investmentId: Long) = "investment_edit/$investmentId"
}
