package xyz.mlxkj.cradwallet.data.database

/**
 * **自动生成，不要手改。**
 *
 * 来源：`android/app/schemas/xyz.mlxkj.cradwallet.data.database.AppDatabase/3.json` 的 `createSql`，
 * 生成命令 `python tools/gen_room_baseline.py --write`。
 *
 * ## 为什么需要这份拷贝
 *
 * v2 及更早的库有一部分表是 PC 端手写 DDL 建的，列默认值 / notNull 与 Room 期望不同。
 * Room 打开库后会逐表比对 `TableInfo`，任何差异都会让整库迁移失败（用户看到
 * 「无法完成数据升级」），所以 2→3 迁移要把这些表按规范 DDL 重建一次。
 *
 * `RoomBaselineTest` 会核对本文件与导出的 schema 是否同步——改实体后必须重新生成。
 */
internal object RoomBaseline {
    const val VERSION = 3

    /** 需要重建的表 → 规范建表语句（不含 `IF NOT EXISTS`）。 */
    val CREATE_TABLES: Map<String, String> = linkedMapOf(
        "cards" to DDL_CARDS,
        "financial_accounts" to DDL_FINANCIAL_ACCOUNTS,
        "account_positions" to DDL_ACCOUNT_POSITIONS,
        "bank_credit_limits" to DDL_BANK_CREDIT_LIMITS,
        "bank_reward_points" to DDL_BANK_REWARD_POINTS,
        "loans" to DDL_LOANS,
        "investments" to DDL_INVESTMENTS,
        "credit_card_statements" to DDL_CREDIT_CARD_STATEMENTS,
        "statement_payments" to DDL_STATEMENT_PAYMENTS,
        "financial_events" to DDL_FINANCIAL_EVENTS,
        "repayment_fx_profiles" to DDL_REPAYMENT_FX_PROFILES,
        "fx_purchase_records" to DDL_FX_PURCHASE_RECORDS,
        "fx_purchase_allocations" to DDL_FX_PURCHASE_ALLOCATIONS,
        "fx_alert_rules" to DDL_FX_ALERT_RULES,
    )

    /** 重建后要补回来的索引（原索引随旧表 DROP 一起消失）。 */
    val CREATE_INDICES: Map<String, List<String>> = linkedMapOf(
        "cards" to listOf(
            """CREATE INDEX IF NOT EXISTS `index_cards_accountId` ON `cards` (`accountId`)""",
        ),
        "financial_accounts" to listOf(
            """CREATE INDEX IF NOT EXISTS `index_financial_accounts_institutionCode` ON `financial_accounts` (`institutionCode`)""",
            """CREATE INDEX IF NOT EXISTS `index_financial_accounts_accountType` ON `financial_accounts` (`accountType`)""",
        ),
        "account_positions" to listOf(
            """CREATE INDEX IF NOT EXISTS `index_account_positions_accountId` ON `account_positions` (`accountId`)""",
        ),
        "bank_credit_limits" to emptyList(),
        "bank_reward_points" to listOf(
            """CREATE INDEX IF NOT EXISTS `index_bank_reward_points_bankCode` ON `bank_reward_points` (`bankCode`)""",
        ),
        "loans" to listOf(
            """CREATE INDEX IF NOT EXISTS `index_loans_bankCode` ON `loans` (`bankCode`)""",
            """CREATE INDEX IF NOT EXISTS `index_loans_currency` ON `loans` (`currency`)""",
            """CREATE INDEX IF NOT EXISTS `index_loans_accountId` ON `loans` (`accountId`)""",
        ),
        "investments" to listOf(
            """CREATE INDEX IF NOT EXISTS `index_investments_bankCode` ON `investments` (`bankCode`)""",
            """CREATE INDEX IF NOT EXISTS `index_investments_currency` ON `investments` (`currency`)""",
            """CREATE INDEX IF NOT EXISTS `index_investments_accountId` ON `investments` (`accountId`)""",
        ),
        "credit_card_statements" to listOf(
            """CREATE INDEX IF NOT EXISTS `index_credit_card_statements_cardId` ON `credit_card_statements` (`cardId`)""",
            """CREATE INDEX IF NOT EXISTS `index_credit_card_statements_accountId` ON `credit_card_statements` (`accountId`)""",
            """CREATE INDEX IF NOT EXISTS `index_credit_card_statements_subjectType` ON `credit_card_statements` (`subjectType`)""",
            """CREATE UNIQUE INDEX IF NOT EXISTS `index_credit_card_statements_cardId_billingMonth_currency` ON `credit_card_statements` (`cardId`, `billingMonth`, `currency`)""",
        ),
        "statement_payments" to listOf(
            """CREATE INDEX IF NOT EXISTS `index_statement_payments_statementId` ON `statement_payments` (`statementId`)""",
        ),
        "financial_events" to listOf(
            """CREATE INDEX IF NOT EXISTS `index_financial_events_eventDate` ON `financial_events` (`eventDate`)""",
        ),
        "repayment_fx_profiles" to listOf(
            """CREATE INDEX IF NOT EXISTS `index_repayment_fx_profiles_bankCode` ON `repayment_fx_profiles` (`bankCode`)""",
        ),
        "fx_purchase_records" to listOf(
            """CREATE INDEX IF NOT EXISTS `index_fx_purchase_records_statementId` ON `fx_purchase_records` (`statementId`)""",
            """CREATE INDEX IF NOT EXISTS `index_fx_purchase_records_bankCode` ON `fx_purchase_records` (`bankCode`)""",
            """CREATE INDEX IF NOT EXISTS `index_fx_purchase_records_reversalOfId` ON `fx_purchase_records` (`reversalOfId`)""",
        ),
        "fx_purchase_allocations" to listOf(
            """CREATE INDEX IF NOT EXISTS `index_fx_purchase_allocations_purchaseId` ON `fx_purchase_allocations` (`purchaseId`)""",
            """CREATE INDEX IF NOT EXISTS `index_fx_purchase_allocations_statementId` ON `fx_purchase_allocations` (`statementId`)""",
        ),
        "fx_alert_rules" to listOf(
            """CREATE UNIQUE INDEX IF NOT EXISTS `index_fx_alert_rules_statementId_ruleType` ON `fx_alert_rules` (`statementId`, `ruleType`)""",
        ),
    )
}

// ---- 规范建表语句（逐字来自 Room 导出的 schema） ----

private const val DDL_CARDS =
    """CREATE TABLE `cards` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `institutionCode` TEXT NOT NULL DEFAULT '', `institution` TEXT NOT NULL, `cardType` TEXT NOT NULL, `baseCurrency` TEXT NOT NULL, `annualFeeMinor` INTEGER, `feeWaiverCondition` TEXT, `annualFeeCycleStartMonth` INTEGER NOT NULL DEFAULT 1, `annualFeeSpendThresholdMinor` INTEGER, `annualFeeTransactionThreshold` INTEGER, `annualFeeWaiverOperator` TEXT NOT NULL DEFAULT 'AND', `notes` TEXT, `lifecycleStatus` TEXT NOT NULL DEFAULT 'ACTIVE', `sortOrder` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `accountId` INTEGER DEFAULT NULL, `deletedAt` INTEGER, FOREIGN KEY(`accountId`) REFERENCES `financial_accounts`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL )"""

private const val DDL_FINANCIAL_ACCOUNTS =
    """CREATE TABLE `financial_accounts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `institutionCode` TEXT NOT NULL DEFAULT '', `institutionName` TEXT NOT NULL DEFAULT '', `name` TEXT NOT NULL, `accountType` TEXT NOT NULL DEFAULT 'CREDIT', `baseCurrency` TEXT NOT NULL DEFAULT 'CNY', `billingDay` INTEGER, `repaymentDay` INTEGER, `status` TEXT NOT NULL DEFAULT 'ACTIVE', `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `disabledAt` INTEGER, `deletedAt` INTEGER DEFAULT NULL)"""

private const val DDL_ACCOUNT_POSITIONS =
    """CREATE TABLE `account_positions` (`accountId` INTEGER NOT NULL, `positionType` TEXT NOT NULL, `currency` TEXT NOT NULL, `amountMinor` INTEGER, `confirmed` INTEGER NOT NULL, `label` TEXT NOT NULL DEFAULT '', `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL, PRIMARY KEY(`accountId`, `positionType`, `currency`), FOREIGN KEY(`accountId`) REFERENCES `financial_accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"""

private const val DDL_BANK_CREDIT_LIMITS =
    """CREATE TABLE `bank_credit_limits` (`bankCode` TEXT NOT NULL, `bankName` TEXT NOT NULL, `currency` TEXT NOT NULL, `amountMinor` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL, PRIMARY KEY(`bankCode`, `currency`))"""

private const val DDL_BANK_REWARD_POINTS =
    """CREATE TABLE `bank_reward_points` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `bankCode` TEXT NOT NULL, `bankName` TEXT NOT NULL, `name` TEXT NOT NULL, `amount` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL)"""

private const val DDL_LOANS =
    """CREATE TABLE `loans` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `bankCode` TEXT NOT NULL, `bankName` TEXT NOT NULL, `originalPrincipalMinor` INTEGER NOT NULL, `currency` TEXT NOT NULL, `purpose` TEXT NOT NULL, `dueDate` INTEGER, `notes` TEXT NOT NULL, `settled` INTEGER NOT NULL DEFAULT 0, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `accountId` INTEGER DEFAULT NULL, `deletedAt` INTEGER)"""

private const val DDL_INVESTMENTS =
    """CREATE TABLE `investments` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `bankCode` TEXT NOT NULL, `bankName` TEXT NOT NULL, `costMinor` INTEGER NOT NULL, `currency` TEXT NOT NULL, `notes` TEXT NOT NULL, `maturityDate` INTEGER, `settled` INTEGER NOT NULL DEFAULT 0, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `accountId` INTEGER DEFAULT NULL, `deletedAt` INTEGER)"""

private const val DDL_CREDIT_CARD_STATEMENTS =
    """CREATE TABLE `credit_card_statements` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `cardId` INTEGER, `accountId` INTEGER NOT NULL, `subjectType` TEXT NOT NULL DEFAULT 'CARD', `cardNameSnapshot` TEXT NOT NULL, `institutionSnapshot` TEXT NOT NULL, `cardTailSnapshot` TEXT NOT NULL, `billingMonth` TEXT NOT NULL, `statementDate` INTEGER NOT NULL, `currency` TEXT NOT NULL, `amountMinor` INTEGER NOT NULL, `notes` TEXT NOT NULL, `status` TEXT NOT NULL DEFAULT 'UNPAID', `dueDate` INTEGER NOT NULL DEFAULT 0, `paidAt` INTEGER, `debtAdjustmentStatus` TEXT NOT NULL DEFAULT 'NONE', `debtAdjustedAmountMinor` INTEGER NOT NULL DEFAULT 0, `paidAmountMinor` INTEGER NOT NULL DEFAULT 0, `minimumPaymentMinor` INTEGER, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER)"""

private const val DDL_STATEMENT_PAYMENTS =
    """CREATE TABLE `statement_payments` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `statementId` INTEGER NOT NULL, `amountMinor` INTEGER NOT NULL, `currency` TEXT NOT NULL, `paidAt` INTEGER NOT NULL, `adjustedDebt` INTEGER NOT NULL, `adjustedAmountMinor` INTEGER NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL)"""

private const val DDL_FINANCIAL_EVENTS =
    """CREATE TABLE `financial_events` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `eventDate` INTEGER NOT NULL, `amountMinor` INTEGER, `currency` TEXT NOT NULL, `notes` TEXT NOT NULL, `completed` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER)"""

private const val DDL_REPAYMENT_FX_PROFILES =
    """CREATE TABLE `repayment_fx_profiles` (`cardId` INTEGER NOT NULL, `mode` TEXT NOT NULL, `bankCode` TEXT, `fixedFeeCny` TEXT NOT NULL, `feeRate` TEXT NOT NULL, `discountCny` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL, PRIMARY KEY(`cardId`))"""

private const val DDL_FX_PURCHASE_RECORDS =
    """CREATE TABLE `fx_purchase_records` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `statementId` INTEGER NOT NULL, `bankCode` TEXT NOT NULL, `foreignCurrency` TEXT NOT NULL, `foreignAmount` TEXT NOT NULL, `cnyPaid` TEXT NOT NULL, `executedRate` TEXT NOT NULL, `feeCny` TEXT NOT NULL, `discountCny` TEXT NOT NULL, `purchasedAt` INTEGER NOT NULL, `notes` TEXT NOT NULL, `usedForRepayment` INTEGER NOT NULL, `reversalOfId` INTEGER, `createdAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL)"""

private const val DDL_FX_PURCHASE_ALLOCATIONS =
    """CREATE TABLE `fx_purchase_allocations` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `purchaseId` INTEGER NOT NULL, `statementId` INTEGER NOT NULL, `foreignAmount` TEXT NOT NULL, `appliedAt` INTEGER NOT NULL, `reversedAt` INTEGER, `deletedAt` INTEGER DEFAULT NULL)"""

private const val DDL_FX_ALERT_RULES =
    """CREATE TABLE `fx_alert_rules` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `statementId` INTEGER NOT NULL, `ruleType` TEXT NOT NULL, `targetRate` TEXT, `enabled` INTEGER NOT NULL, `lastNotifiedDate` TEXT, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL)"""
