package xyz.mlxkj.cradwallet.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import xyz.mlxkj.cradwallet.data.planning.PlanningTarget
import xyz.mlxkj.cradwallet.ui.about.AboutScreen
import xyz.mlxkj.cradwallet.ui.about.ChangelogScreen
import xyz.mlxkj.cradwallet.ui.asset.AssetScreen
import xyz.mlxkj.cradwallet.ui.bank.BankCreditLimitScreen
import xyz.mlxkj.cradwallet.ui.bank.BankManagementScreen
import xyz.mlxkj.cradwallet.ui.bank.CreditAccountDetailScreen
import xyz.mlxkj.cradwallet.ui.investment.InvestmentEditScreen
import xyz.mlxkj.cradwallet.ui.investment.InvestmentScreen
import xyz.mlxkj.cradwallet.ui.loan.LoanEditScreen
import xyz.mlxkj.cradwallet.ui.loan.LoanScreen
import xyz.mlxkj.cradwallet.ui.logo.LogoManagementScreen
import xyz.mlxkj.cradwallet.ui.profile.AccountManagementScreen
import xyz.mlxkj.cradwallet.ui.profile.BalanceImportScreen
import xyz.mlxkj.cradwallet.ui.profile.BackupScreen
import xyz.mlxkj.cradwallet.ui.profile.ProfileScreen
import xyz.mlxkj.cradwallet.ui.profile.SettingsMenuItem
import xyz.mlxkj.cradwallet.ui.profile.SettingsMenuScreen
import xyz.mlxkj.cradwallet.ui.statement.CreditCardStatementScreen
import xyz.mlxkj.cradwallet.ui.statement.StatementReminderSettingsScreen
import xyz.mlxkj.cradwallet.ui.planning.PlanningScreen
import xyz.mlxkj.cradwallet.ui.planning.PlanningTab
import xyz.mlxkj.cradwallet.ui.planning.planningTabOf
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalance
import androidx.compose.material.icons.filled.CreditScore
import androidx.compose.material.icons.filled.CurrencyExchange
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.outlined.Info
import xyz.mlxkj.cradwallet.ui.settings.FxSettingsScreen
import xyz.mlxkj.cradwallet.ui.fx.RatesTrendScreen
import xyz.mlxkj.cradwallet.ui.wallet.AddEditCardScreen
import xyz.mlxkj.cradwallet.ui.wallet.CardDetailScreen
import xyz.mlxkj.cradwallet.ui.wallet.CardListScreen
import xyz.mlxkj.cradwallet.ui.wallet.InactiveCardsScreen
import xyz.mlxkj.cradwallet.ui.fxrepayment.FxRepaymentScreen

@Composable
fun AppNavGraph(
    navController: NavHostController,
    modifier: Modifier = Modifier
) {
    NavHost(
        navController = navController,
        startDestination = BottomNavItem.Wallet.route,
        modifier = modifier
    ) {
        // ─── 底部导航 Tab 页面 ───
        composable(BottomNavItem.Wallet.route) {
            CardListScreen(
                onCardClick = { cardId ->
                    navController.navigate(NavRoute.cardDetail(cardId))
                },
                onAddCard = {
                    navController.navigate(NavRoute.ADD_CARD)
                },
                onOpenCreditAccount = { accountId ->
                    navController.navigate(NavRoute.creditAccountDetail(accountId))
                }
            )
        }

        composable(BottomNavItem.Asset.route) {
            AssetScreen(
                onCardClick = { navController.navigate(NavRoute.cardDetail(it)) },
                onOpenAccount = { navController.navigate(NavRoute.creditAccountDetail(it)) },
                onNavigateToLoan = { navController.navigate(NavRoute.LOAN_LIST) },
                onNavigateToInvestment = { navController.navigate(NavRoute.INVESTMENT_LIST) },
                // 两个入口现在指向同一个页面，只是默认看不同的那一页。
                onNavigateToTodo = { navController.navigate(NavRoute.planning(PlanningTab.TODO)) },
                onNavigateToCalendar = { navController.navigate(NavRoute.planning(PlanningTab.CALENDAR)) },
                onNavigateToFxRepayment = { navController.navigate(NavRoute.FX_REPAYMENT) },
                onNavigate = { navController.navigateToPlanningTarget(it) }
            )
        }

        composable(BottomNavItem.Profile.route) {
            ProfileScreen(
                onReferenceServices = { navController.navigate(NavRoute.REFERENCE_SERVICES) },
                onSystemSettings = { navController.navigate(NavRoute.SYSTEM_SETTINGS) },
                onCreditCardStatements = { navController.navigate(NavRoute.CREDIT_CARD_STATEMENTS) },
                // 外币还款助手不再挂在账单管理页里（那是两件事），「我的」是它的正式入口。
                onFxRepayment = { navController.navigate(NavRoute.FX_REPAYMENT) },
                onBalanceImport = {
                    navController.navigate(NavRoute.BALANCE_IMPORT)
                },
                onPlanning = { navController.navigate(NavRoute.planning(PlanningTab.TODO)) },
                onInactiveCards = { navController.navigate(NavRoute.INACTIVE_CARDS) },
                // 1.3：汇率走势是独立一级入口；汇率设置从「基础资料与服务」提到了这里，
                // 看不到走势的人第一反应就是「数据源是不是没配」。
                onFxRatesTrend = { navController.navigate(NavRoute.FX_RATES_TREND) },
                onFxSettings = { navController.navigate(NavRoute.FX_SETTINGS) }
            )
        }

        composable(NavRoute.REFERENCE_SERVICES) {
            SettingsMenuScreen("基础资料与服务", listOf(
                SettingsMenuItem("卡组织管理", "等级、图标、名称与代码", Icons.Filled.AccountBalance) { navController.navigate(NavRoute.LOGO_MANAGEMENT) },
                SettingsMenuItem("银行管理", "银行资料与横版、小 Logo", Icons.Filled.AccountBalance) { navController.navigate(NavRoute.BANK_MANAGEMENT) },
                SettingsMenuItem("账户管理", "银行统一账户与多卡共用账户的卡片归属", Icons.Filled.Link) { navController.navigate(NavRoute.ACCOUNT_MANAGEMENT) },
                SettingsMenuItem("银行授信额度", "各行授信、已用与负债率统计", Icons.Filled.CreditScore) { navController.navigate(NavRoute.BANK_CREDIT_LIMIT) }
            )) { navController.popBackStack() }
        }

        composable(NavRoute.ACCOUNT_MANAGEMENT) {
            // 成员卡点击后跳到卡片详情页：卡面、年费、备注都在那边，
            // 账户页（包括账户管理页）只说「这张卡归哪个账户」。
            AccountManagementScreen(
                onNavigateBack = { navController.popBackStack() },
                onOpenCard = { cardId -> navController.navigate(NavRoute.cardDetail(cardId)) },
                // 银行级统一账户点「账户详情」→ 账户详情页（成员、欠款、账单日/还款日）。
                onOpenAccount = { accountId ->
                    navController.navigate(NavRoute.creditAccountDetail(accountId))
                }
            )
        }

        // ─── 银行授信额度管理 ───
        composable(NavRoute.BANK_CREDIT_LIMIT) {
            BankCreditLimitScreen(
                onNavigateBack = { navController.popBackStack() }
            )
        }

        composable(NavRoute.SYSTEM_SETTINGS) {
            SettingsMenuScreen("系统设置", listOf(
                SettingsMenuItem("账单与还款提醒", "通知权限、每日中午提醒与日期配置", Icons.Filled.Notifications) { navController.navigate(NavRoute.STATEMENT_REMINDERS) },
                SettingsMenuItem("数据备份", "导出或导入数据库文件", Icons.Filled.Save) { navController.navigate(NavRoute.BACKUP) },
                SettingsMenuItem("关于", "版本信息、开发者信息与更新日志", Icons.Outlined.Info) { navController.navigate(NavRoute.ABOUT) }
            )) { navController.popBackStack() }
        }

        composable(NavRoute.CREDIT_CARD_STATEMENTS) {
            CreditCardStatementScreen(
                onNavigateBack = { navController.popBackStack() },
                onEditCard = { navController.navigate(NavRoute.editCard(it)) }
            )
        }

        composable(NavRoute.FX_REPAYMENT) {
            FxRepaymentScreen(
                onBack = { navController.popBackStack() },
                onOpenStatements = { navController.navigate(NavRoute.CREDIT_CARD_STATEMENTS) }
            )
        }

        composable(NavRoute.STATEMENT_REMINDERS) {
            StatementReminderSettingsScreen(
                onNavigateBack = { navController.popBackStack() },
                onEditCard = { navController.navigate(NavRoute.editCard(it)) }
            )
        }

        // ─── 财务日程：待办与日历合并成的一个入口（同一份数据，两种看法）───
        composable(
            route = NavRoute.PLANNING,
            arguments = listOf(navArgument("tab") {
                type = NavType.StringType
                defaultValue = PlanningTab.TODO.key
            })
        ) { entry ->
            PlanningScreen(
                onNavigateBack = { navController.popBackStack() },
                onNavigate = { navController.navigateToPlanningTarget(it) },
                initialTab = planningTabOf(entry.arguments?.getString("tab"))
            )
        }

        // ─── 2.7：历史卡片（暂停 / 冻结 / 已注销） ───
        composable(NavRoute.INACTIVE_CARDS) {
            InactiveCardsScreen(
                onNavigateBack = { navController.popBackStack() },
                onOpenCard = { navController.navigate(NavRoute.cardDetail(it)) }
            )
        }

        // ─── 数据备份（导出 / 导入整库） ───
        composable(NavRoute.BACKUP) {
            BackupScreen(
                onNavigateBack = { navController.popBackStack() }
            )
        }

        // ─── 从云闪付截图更新储蓄卡余额 ───
        composable(NavRoute.BALANCE_IMPORT) {
            BalanceImportScreen(
                onNavigateBack = { navController.popBackStack() }
            )
        }

        // ─── 2.0BA：贷款 Tab + 编辑页 ───
        composable(BottomNavItem.Loan.route) {
            LoanScreen(
                onAddLoan = { navController.navigate(NavRoute.LOAN_ADD) },
                onEditLoan = { id -> navController.navigate(NavRoute.editLoan(id)) }
            )
        }
        composable(
            route = NavRoute.LOAN_EDIT,
            arguments = listOf(navArgument("loanId") { type = NavType.StringType })
        ) {
            LoanEditScreen(onNavigateBack = { navController.popBackStack() })
        }

        // ─── 2.0BA：投资 Tab + 编辑页 ───
        composable(BottomNavItem.Investment.route) {
            InvestmentScreen(
                onAddInvestment = { navController.navigate(NavRoute.INVESTMENT_ADD) },
                onEditInvestment = { id -> navController.navigate(NavRoute.editInvestment(id)) }
            )
        }
        composable(
            route = NavRoute.INVESTMENT_EDIT,
            arguments = listOf(navArgument("investmentId") { type = NavType.StringType })
        ) {
            InvestmentEditScreen(onNavigateBack = { navController.popBackStack() })
        }

        // ─── Logo 管理 ───
        composable(NavRoute.LOGO_MANAGEMENT) {
            LogoManagementScreen(
                onNavigateBack = { navController.popBackStack() }
            )
        }

        // ─── 银行管理 ───
        composable(NavRoute.BANK_MANAGEMENT) {
            BankManagementScreen(
                onNavigateBack = { navController.popBackStack() },
                onOpenCreditAccount = { accountId ->
                    navController.navigate(NavRoute.creditAccountDetail(accountId))
                }
            )
        }

        // ─── 信用卡统一账户详情（4.0.1） ───
        composable(NavRoute.CREDIT_ACCOUNT_DETAIL) { entry ->
            val accountId = entry.arguments?.getString("accountId")?.toLongOrNull() ?: 0L
            CreditAccountDetailScreen(
                accountId = accountId,
                onNavigateBack = { navController.popBackStack() },
                onOpenStatements = { navController.navigate(NavRoute.CREDIT_CARD_STATEMENTS) },
                onOpenCard = { cardId -> navController.navigate(NavRoute.cardDetail(cardId)) }
            )
        }

        // ─── 汇率 API 设置 ───
        composable(NavRoute.FX_SETTINGS) {
            FxSettingsScreen(
                onNavigateBack = { navController.popBackStack() }
            )
        }

        // ─── 1.3：汇率走势（实时汇率 + 近 7/30 日序列，只读）───
        composable(NavRoute.FX_RATES_TREND) {
            RatesTrendScreen(
                onBack = { navController.popBackStack() },
                onOpenFxSettings = { navController.navigate(NavRoute.FX_SETTINGS) }
            )
        }

        // ─── 关于 ───
        composable(NavRoute.ABOUT) {
            AboutScreen(
                onNavigateBack = { navController.popBackStack() },
                onOpenChangelog = { navController.navigate(NavRoute.CHANGELOG) }
            )
        }

        // ─── 2.0BC：更新日志 ───
        composable(NavRoute.CHANGELOG) {
            ChangelogScreen(
                onNavigateBack = { navController.popBackStack() }
            )
        }

        // ─── 卡片详情页 ───
        composable(
            route = NavRoute.CARD_DETAIL,
            arguments = listOf(
                navArgument("cardId") { type = NavType.LongType }
            )
        ) {
            CardDetailScreen(
                onNavigateBack = { navController.popBackStack() },
                onEditCard = { cardId ->
                    navController.navigate(NavRoute.editCard(cardId))
                },
                onOpenCreditAccount = { accountId ->
                    navController.navigate(NavRoute.creditAccountDetail(accountId))
                },
                onOpenCreditLimit = { navController.navigate(NavRoute.BANK_CREDIT_LIMIT) }
            )
        }

        // ─── 添加卡片 ───
        composable(NavRoute.ADD_CARD) {
            AddEditCardScreen(
                onNavigateBack = { navController.popBackStack() }
            )
        }

        // ─── 编辑卡片 ───
        composable(
            route = NavRoute.EDIT_CARD,
            arguments = listOf(
                navArgument("cardId") { type = NavType.LongType }
            )
        ) {
            AddEditCardScreen(
                onNavigateBack = { navController.popBackStack() }
            )
        }
    }
}

/**
 * 待办 / 日历条目 → 具体页面（2.7）。
 *
 * 两页共用同一套跳转规则，集中在这里实现一次，避免在页面里散落 navController 逻辑：
 * 待办与日历只负责「说出要去哪」，怎么去由导航层决定。
 */
private fun NavHostController.navigateToPlanningTarget(target: PlanningTarget) {
    when (target) {
        PlanningTarget.None -> Unit

        // 账单管理页负责按卡筛选，这里直接进去即可。
        PlanningTarget.Statements -> navigate(NavRoute.CREDIT_CARD_STATEMENTS)

        PlanningTarget.FxSettings -> navigate(NavRoute.FX_SETTINGS)

        // 官方牌价与购汇渠道都在助手页处理，点「牌价需要更新」直接进助手。
        PlanningTarget.FxRepayment -> navigate(NavRoute.FX_REPAYMENT)

        is PlanningTarget.Card -> navigate(NavRoute.editCard(target.cardId))

        is PlanningTarget.Loan -> navigate(BottomNavItem.Loan.route)

        is PlanningTarget.Investment -> navigate(BottomNavItem.Investment.route)
    }
}
