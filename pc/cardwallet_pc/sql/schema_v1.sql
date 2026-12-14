-- ============================================================================
-- CardWallet · schema v1
--
-- 这是**唯一权威**的建表脚本：Android 由 Room 实体生成同名同构的库（KSP 导出
-- `android/app/schemas/.../1.json`，`tools/check_schema_parity.py` 逐表逐列核对），
-- PC 端直接执行本文件建库/开库。任何一端改结构都必须改这里，否则守卫会红。
--
-- 三条硬规则
--   1. 金额只存在于 `account_positions`（以及贷款/投资/账单这类**各自语义不同**
--      的条款金额）。同一笔当前金额绝不在两处维护。
--   2. 所有金额列是 INTEGER **最小货币单位**，倍率 = 币种小数位（CNY/USD=2、
--      JPY/KRW=0、KWD=3）。NULL = 未知，绝不等于 0。
--   3. 卡片归属只有一个真相：`cards.accountId`。没有第二张「当前归属」表。
-- ============================================================================

-- ---------------------------------------------------------------- 机构与卡组织
CREATE TABLE IF NOT EXISTS `banks` (
    `code` TEXT NOT NULL,
    `displayName` TEXT NOT NULL,
    `horizontalLogoSvg` TEXT NOT NULL,
    `smallLogoSvg` TEXT NOT NULL,
    `brandColor` TEXT NOT NULL,
    `horizontalLogoData` BLOB,
    `horizontalLogoMimeType` TEXT,
    `smallLogoData` BLOB,
    `smallLogoMimeType` TEXT,
    `createdAt` INTEGER NOT NULL,
    `updatedAt` INTEGER NOT NULL,
    `creditAccountMode` TEXT NOT NULL DEFAULT 'PER_CARD',
    PRIMARY KEY(`code`)
);

CREATE TABLE IF NOT EXISTS `card_organization_logos` (
    `organization` TEXT NOT NULL,
    `displayName` TEXT NOT NULL,
    `svgData` TEXT NOT NULL,
    `imageData` BLOB,
    `mimeType` TEXT,
    `createdAt` INTEGER NOT NULL,
    `updatedAt` INTEGER NOT NULL,
    PRIMARY KEY(`organization`)
);

CREATE TABLE IF NOT EXISTS `card_organization_levels` (
    `organization` TEXT NOT NULL,
    `levelName` TEXT NOT NULL,
    `sortOrder` INTEGER NOT NULL,
    `createdAt` INTEGER NOT NULL,
    `updatedAt` INTEGER NOT NULL,
    PRIMARY KEY(`organization`, `levelName`)
);

-- ---------------------------------------------------------------- 卡片与卡面
-- 卡片 = 一份合同（年费、生命周期、归属账户）。它自己**不持有任何金额**。
CREATE TABLE IF NOT EXISTS `cards` (
    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    `institutionCode` TEXT NOT NULL DEFAULT '',
    `institution` TEXT NOT NULL,
    `cardType` TEXT NOT NULL,
    `baseCurrency` TEXT NOT NULL DEFAULT 'CNY',
    `annualFeeMinor` INTEGER,
    `feeWaiverCondition` TEXT,
    `annualFeeCycleStartMonth` INTEGER NOT NULL DEFAULT 1,
    `annualFeeSpendThresholdMinor` INTEGER,
    `annualFeeTransactionThreshold` INTEGER,
    `annualFeeWaiverOperator` TEXT NOT NULL DEFAULT 'AND',
    `notes` TEXT,
    `lifecycleStatus` TEXT NOT NULL DEFAULT 'ACTIVE',
    `sortOrder` INTEGER NOT NULL,
    `createdAt` INTEGER NOT NULL,
    `updatedAt` INTEGER NOT NULL,
    `accountId` INTEGER,
    `deletedAt` INTEGER,
    FOREIGN KEY(`accountId`) REFERENCES `financial_accounts`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL
);
CREATE INDEX IF NOT EXISTS `index_cards_accountId` ON `cards` (`accountId`);

-- 卡面 = 一张塑料卡的展示资料（卡号/卡组织/等级/图）。不承担任何账务职责。
CREATE TABLE IF NOT EXISTS `card_faces` (
    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    `cardId` INTEGER NOT NULL,
    `cardNumber` TEXT NOT NULL,
    `cardName` TEXT NOT NULL,
    `cardOrganization` TEXT NOT NULL,
    `cardLevel` TEXT,
    `cardFaceType` TEXT NOT NULL,
    `cardFaceImage` BLOB,
    `isSupplementary` INTEGER NOT NULL,
    `sortOrder` INTEGER NOT NULL,
    `createdAt` INTEGER NOT NULL,
    `updatedAt` INTEGER NOT NULL,
    `deletedAt` INTEGER,
    FOREIGN KEY(`cardId`) REFERENCES `cards`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS `index_card_faces_cardId` ON `card_faces` (`cardId`);

-- ---------------------------------------------------------------- 账户与金额
CREATE TABLE IF NOT EXISTS `financial_accounts` (
    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    `institutionCode` TEXT NOT NULL DEFAULT '',
    `institutionName` TEXT NOT NULL DEFAULT '',
    `name` TEXT NOT NULL,
    `accountType` TEXT NOT NULL DEFAULT 'CREDIT',
    `baseCurrency` TEXT NOT NULL DEFAULT 'CNY',
    `billingDay` INTEGER,
    `repaymentDay` INTEGER,
    `status` TEXT NOT NULL DEFAULT 'ACTIVE',
    `createdAt` INTEGER NOT NULL,
    `updatedAt` INTEGER NOT NULL,
    `disabledAt` INTEGER,
    `deletedAt` INTEGER
);
CREATE INDEX IF NOT EXISTS `index_financial_accounts_institutionCode` ON `financial_accounts` (`institutionCode`);
CREATE INDEX IF NOT EXISTS `index_financial_accounts_accountType` ON `financial_accounts` (`accountType`);

-- 所有**当前账面金额**的唯一来源。同一账户同一币种可以同时有存款与欠款，
-- 不用一个净额掩盖两者。
CREATE TABLE IF NOT EXISTS `account_positions` (
    `accountId` INTEGER NOT NULL,
    `positionType` TEXT NOT NULL,
    `currency` TEXT NOT NULL,
    `amountMinor` INTEGER,
    `confirmed` INTEGER NOT NULL,
    `label` TEXT NOT NULL DEFAULT '',
    `updatedAt` INTEGER NOT NULL,
    `deletedAt` INTEGER,
    PRIMARY KEY(`accountId`, `positionType`, `currency`),
    FOREIGN KEY(`accountId`) REFERENCES `financial_accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS `index_account_positions_accountId` ON `account_positions` (`accountId`);

-- ---------------------------------------------------------------- 贷款 / 投资
-- 只存条款。**原始本金 / 投入成本**与「当前剩余本金 / 当前估值」是不同的事实：
-- 后者在 `account_positions` 上。负债汇总只取头寸，这里的两列绝不参与相加。
CREATE TABLE IF NOT EXISTS `loans` (
    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    `bankCode` TEXT NOT NULL,
    `bankName` TEXT NOT NULL,
    `originalPrincipalMinor` INTEGER NOT NULL,
    `currency` TEXT NOT NULL,
    `purpose` TEXT NOT NULL,
    `dueDate` INTEGER,
    `notes` TEXT NOT NULL,
    `settled` INTEGER NOT NULL DEFAULT 0,
    `createdAt` INTEGER NOT NULL,
    `updatedAt` INTEGER NOT NULL,
    `accountId` INTEGER,
    `deletedAt` INTEGER
);
CREATE INDEX IF NOT EXISTS `index_loans_bankCode` ON `loans` (`bankCode`);
CREATE INDEX IF NOT EXISTS `index_loans_currency` ON `loans` (`currency`);
CREATE INDEX IF NOT EXISTS `index_loans_accountId` ON `loans` (`accountId`);

CREATE TABLE IF NOT EXISTS `investments` (
    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    `bankCode` TEXT NOT NULL,
    `bankName` TEXT NOT NULL,
    `costMinor` INTEGER NOT NULL DEFAULT 0,
    `currency` TEXT NOT NULL,
    `notes` TEXT NOT NULL,
    `maturityDate` INTEGER,
    `settled` INTEGER NOT NULL DEFAULT 0,
    `createdAt` INTEGER NOT NULL,
    `updatedAt` INTEGER NOT NULL,
    `accountId` INTEGER,
    `deletedAt` INTEGER
);
CREATE INDEX IF NOT EXISTS `index_investments_bankCode` ON `investments` (`bankCode`);
CREATE INDEX IF NOT EXISTS `index_investments_currency` ON `investments` (`currency`);
CREATE INDEX IF NOT EXISTS `index_investments_accountId` ON `investments` (`accountId`);

-- ---------------------------------------------------------------- 账单与还款
-- 账单的**财务归属是账户**（`accountId` NOT NULL）；`cardId` 与三个 snapshot 列
-- 只是历史留痕，换绑卡片不会改写账单的真实归属。
CREATE TABLE IF NOT EXISTS `credit_card_statements` (
    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    `cardId` INTEGER NOT NULL,
    `accountId` INTEGER NOT NULL,
    `cardNameSnapshot` TEXT NOT NULL,
    `institutionSnapshot` TEXT NOT NULL,
    `cardTailSnapshot` TEXT NOT NULL,
    `billingMonth` TEXT NOT NULL,
    `statementDate` INTEGER NOT NULL,
    `currency` TEXT NOT NULL,
    `amountMinor` INTEGER NOT NULL,
    `notes` TEXT NOT NULL,
    `status` TEXT NOT NULL DEFAULT 'UNPAID',
    `dueDate` INTEGER NOT NULL DEFAULT 0,
    `paidAt` INTEGER,
    `debtAdjustmentStatus` TEXT NOT NULL DEFAULT 'NONE',
    `debtAdjustedAmountMinor` INTEGER NOT NULL DEFAULT 0,
    `paidAmountMinor` INTEGER NOT NULL DEFAULT 0,
    `minimumPaymentMinor` INTEGER,
    `createdAt` INTEGER NOT NULL,
    `updatedAt` INTEGER NOT NULL,
    `deletedAt` INTEGER
);
CREATE INDEX IF NOT EXISTS `index_credit_card_statements_cardId` ON `credit_card_statements` (`cardId`);
CREATE INDEX IF NOT EXISTS `index_credit_card_statements_accountId` ON `credit_card_statements` (`accountId`);
CREATE UNIQUE INDEX IF NOT EXISTS `index_credit_card_statements_cardId_billingMonth_currency`
    ON `credit_card_statements` (`cardId`, `billingMonth`, `currency`);

CREATE TABLE IF NOT EXISTS `statement_payments` (
    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    `statementId` INTEGER NOT NULL,
    `amountMinor` INTEGER NOT NULL,
    `currency` TEXT NOT NULL,
    `paidAt` INTEGER NOT NULL,
    `adjustedDebt` INTEGER NOT NULL,
    `adjustedAmountMinor` INTEGER NOT NULL,
    `notes` TEXT NOT NULL,
    `createdAt` INTEGER NOT NULL,
    `deletedAt` INTEGER
);
CREATE INDEX IF NOT EXISTS `index_statement_payments_statementId` ON `statement_payments` (`statementId`);

-- ---------------------------------------------------------------- 日历 / 待办
CREATE TABLE IF NOT EXISTS `financial_events` (
    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    `title` TEXT NOT NULL,
    `eventDate` INTEGER NOT NULL,
    `amountMinor` INTEGER,
    `currency` TEXT NOT NULL DEFAULT 'CNY',
    `notes` TEXT NOT NULL,
    `completed` INTEGER NOT NULL,
    `createdAt` INTEGER NOT NULL,
    `updatedAt` INTEGER NOT NULL,
    `deletedAt` INTEGER
);
CREATE INDEX IF NOT EXISTS `index_financial_events_eventDate` ON `financial_events` (`eventDate`);

-- ---------------------------------------------------------------- 授信与积分
CREATE TABLE IF NOT EXISTS `bank_credit_limits` (
    `bankCode` TEXT NOT NULL,
    `currency` TEXT NOT NULL,
    `bankName` TEXT NOT NULL,
    `amountMinor` INTEGER NOT NULL,
    `updatedAt` INTEGER NOT NULL,
    `deletedAt` INTEGER,
    PRIMARY KEY(`bankCode`, `currency`)
);

CREATE TABLE IF NOT EXISTS `bank_credit_limit_archive` (
    `bankCode` TEXT NOT NULL,
    `currency` TEXT NOT NULL,
    `updatedAt` INTEGER NOT NULL,
    `bankName` TEXT NOT NULL,
    `amountMinor` INTEGER NOT NULL,
    `archivedAt` INTEGER NOT NULL,
    PRIMARY KEY(`bankCode`, `currency`, `updatedAt`)
);

CREATE TABLE IF NOT EXISTS `bank_reward_points` (
    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    `bankCode` TEXT NOT NULL,
    `bankName` TEXT NOT NULL,
    `name` TEXT NOT NULL,
    `amount` INTEGER NOT NULL,
    `updatedAt` INTEGER NOT NULL,
    `deletedAt` INTEGER
);
CREATE INDEX IF NOT EXISTS `index_bank_reward_points_bankCode` ON `bank_reward_points` (`bankCode`);

-- ---------------------------------------------------------------- 外币还款助手
-- 金额一律是十进制**文本**（如 "23.212"）：购汇价、手续费这些一旦经过二进制浮点
-- 就不再是用户填的那个数。
CREATE TABLE IF NOT EXISTS `repayment_fx_profiles` (
    `cardId` INTEGER NOT NULL,
    `mode` TEXT NOT NULL,
    `bankCode` TEXT,
    `fixedFeeCny` TEXT NOT NULL,
    `feeRate` TEXT NOT NULL,
    `discountCny` TEXT NOT NULL,
    `updatedAt` INTEGER NOT NULL,
    `deletedAt` INTEGER,
    PRIMARY KEY(`cardId`)
);
CREATE INDEX IF NOT EXISTS `index_repayment_fx_profiles_bankCode` ON `repayment_fx_profiles` (`bankCode`);

CREATE TABLE IF NOT EXISTS `bank_fx_quotes` (
    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    `bankCode` TEXT NOT NULL,
    `baseCurrency` TEXT NOT NULL,
    `foreignCurrency` TEXT NOT NULL,
    `rawRate` TEXT NOT NULL,
    `quoteUnit` INTEGER NOT NULL,
    `normalizedRate` TEXT NOT NULL,
    `quoteType` TEXT NOT NULL,
    `source` TEXT NOT NULL,
    `quotedAt` INTEGER NOT NULL,
    `fetchedAt` INTEGER NOT NULL,
    `manual` INTEGER NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS `index_bank_fx_quotes_bankCode_baseCurrency_foreignCurrency_quotedAt`
    ON `bank_fx_quotes` (`bankCode`, `baseCurrency`, `foreignCurrency`, `quotedAt`);
CREATE INDEX IF NOT EXISTS `index_bank_fx_quotes_quotedAt` ON `bank_fx_quotes` (`quotedAt`);

CREATE TABLE IF NOT EXISTS `fx_purchase_records` (
    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    `statementId` INTEGER NOT NULL,
    `bankCode` TEXT NOT NULL,
    `foreignCurrency` TEXT NOT NULL,
    `foreignAmount` TEXT NOT NULL,
    `cnyPaid` TEXT NOT NULL,
    `executedRate` TEXT NOT NULL,
    `feeCny` TEXT NOT NULL,
    `discountCny` TEXT NOT NULL,
    `purchasedAt` INTEGER NOT NULL,
    `notes` TEXT NOT NULL,
    `usedForRepayment` INTEGER NOT NULL,
    `reversalOfId` INTEGER,
    `createdAt` INTEGER NOT NULL,
    `deletedAt` INTEGER
);
CREATE INDEX IF NOT EXISTS `index_fx_purchase_records_statementId` ON `fx_purchase_records` (`statementId`);
CREATE INDEX IF NOT EXISTS `index_fx_purchase_records_bankCode` ON `fx_purchase_records` (`bankCode`);
CREATE INDEX IF NOT EXISTS `index_fx_purchase_records_reversalOfId` ON `fx_purchase_records` (`reversalOfId`);

CREATE TABLE IF NOT EXISTS `fx_purchase_allocations` (
    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    `purchaseId` INTEGER NOT NULL,
    `statementId` INTEGER NOT NULL,
    `foreignAmount` TEXT NOT NULL,
    `appliedAt` INTEGER NOT NULL,
    `reversedAt` INTEGER,
    `deletedAt` INTEGER
);
CREATE INDEX IF NOT EXISTS `index_fx_purchase_allocations_purchaseId` ON `fx_purchase_allocations` (`purchaseId`);
CREATE INDEX IF NOT EXISTS `index_fx_purchase_allocations_statementId` ON `fx_purchase_allocations` (`statementId`);

CREATE TABLE IF NOT EXISTS `fx_alert_rules` (
    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    `statementId` INTEGER NOT NULL,
    `ruleType` TEXT NOT NULL,
    `targetRate` TEXT,
    `enabled` INTEGER NOT NULL,
    `lastNotifiedDate` TEXT,
    `updatedAt` INTEGER NOT NULL,
    `deletedAt` INTEGER
);
CREATE UNIQUE INDEX IF NOT EXISTS `index_fx_alert_rules_statementId_ruleType`
    ON `fx_alert_rules` (`statementId`, `ruleType`);

-- ---------------------------------------------------------------- 汇率缓存
-- 可随时重建。`rate` 语义固定为「1 base = rate quote」。
CREATE TABLE IF NOT EXISTS `fx_rates` (
    `base` TEXT NOT NULL,
    `quote` TEXT NOT NULL,
    `date` TEXT NOT NULL,
    `rate` REAL NOT NULL,
    `source` TEXT NOT NULL,
    `fetchedAt` INTEGER NOT NULL,
    PRIMARY KEY(`base`, `quote`, `date`)
);
CREATE INDEX IF NOT EXISTS `index_fx_rates_date` ON `fx_rates` (`date`);

CREATE TABLE IF NOT EXISTS `fx_pair_states` (
    `base` TEXT NOT NULL,
    `quote` TEXT NOT NULL,
    `coveredUntil` TEXT NOT NULL,
    `lastAttemptAt` INTEGER NOT NULL,
    `lastSuccessAt` INTEGER NOT NULL,
    `updatedAt` INTEGER NOT NULL,
    PRIMARY KEY(`base`, `quote`)
);
