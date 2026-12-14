-- CardWallet 数据库变更脚本：v2 → v3
--
-- 由 `python tools/gen_room_baseline.py --write` 生成，**不要手改**。
-- 对交付库运行一次即可；Android 打开旧库时会自动执行等价迁移
-- （`data/database/AppDatabase.kt` 的 `MIGRATE_2_TO_3`），不需要手工跑这个脚本。
--
-- 做两件事：
--   1. 把 14 张「v2 时代由 PC 手写 DDL 建成」的表按 Room 期望的结构重建
--      （列默认值 / notNull 对齐）——不做这一步，Room 打开库时会报
--      「Migration didn't properly handle」，用户升级后直接进不去；
--   2. 账单主体显式化：`credit_card_statements` 新增 `subjectType`，
--      `cardId` 放开可空，账户级账单从此不再依赖某张卡是否还在。
--
-- 全部在**一个事务**里完成；外键在 SQLite 里默认不启用（Room 也不启用），
-- 因此重建时的 DROP TABLE 不会触发级联删除。

BEGIN IMMEDIATE;

-- ① 备份各表的自增游标：重建空表会丢掉 sqlite_sequence 里的行，
--    删过的最大 id 会被新行重新用上，而别处正是靠 id 指向这些行。
--    按表名取 MAX：有的库（一次性转换工具建的）在这张表里留下了同名的重复行，
--    而 SQLite 对重复行的行为是未定义的，顺手收敛成一行。
DROP TABLE IF EXISTS `_cardwallet_v3_seq`;
CREATE TABLE `_cardwallet_v3_seq` (`name` TEXT PRIMARY KEY NOT NULL, `seq` INTEGER NOT NULL);
INSERT OR REPLACE INTO `_cardwallet_v3_seq` (`name`, `seq`) SELECT `name`, MAX(`seq`) FROM `sqlite_sequence` GROUP BY `name`;

-- ② 重建 cards（拷贝 18 列）
CREATE TABLE `_cardwallet_v3_cards` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `institutionCode` TEXT NOT NULL DEFAULT '', `institution` TEXT NOT NULL, `cardType` TEXT NOT NULL, `baseCurrency` TEXT NOT NULL, `annualFeeMinor` INTEGER, `feeWaiverCondition` TEXT, `annualFeeCycleStartMonth` INTEGER NOT NULL DEFAULT 1, `annualFeeSpendThresholdMinor` INTEGER, `annualFeeTransactionThreshold` INTEGER, `annualFeeWaiverOperator` TEXT NOT NULL DEFAULT 'AND', `notes` TEXT, `lifecycleStatus` TEXT NOT NULL DEFAULT 'ACTIVE', `sortOrder` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `accountId` INTEGER DEFAULT NULL, `deletedAt` INTEGER, FOREIGN KEY(`accountId`) REFERENCES `financial_accounts`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL );
INSERT INTO `_cardwallet_v3_cards` (`id`, `institutionCode`, `institution`, `cardType`, `baseCurrency`, `annualFeeMinor`, `feeWaiverCondition`, `annualFeeCycleStartMonth`, `annualFeeSpendThresholdMinor`, `annualFeeTransactionThreshold`, `annualFeeWaiverOperator`, `notes`, `lifecycleStatus`, `sortOrder`, `createdAt`, `updatedAt`, `accountId`, `deletedAt`) SELECT `id`, `institutionCode`, `institution`, `cardType`, `baseCurrency`, `annualFeeMinor`, `feeWaiverCondition`, `annualFeeCycleStartMonth`, `annualFeeSpendThresholdMinor`, `annualFeeTransactionThreshold`, `annualFeeWaiverOperator`, `notes`, `lifecycleStatus`, `sortOrder`, `createdAt`, `updatedAt`, `accountId`, `deletedAt` FROM `cards`;
DROP TABLE `cards`;
ALTER TABLE `_cardwallet_v3_cards` RENAME TO `cards`;
CREATE INDEX IF NOT EXISTS `index_cards_accountId` ON `cards` (`accountId`);

-- ② 重建 financial_accounts（拷贝 13 列）
CREATE TABLE `_cardwallet_v3_financial_accounts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `institutionCode` TEXT NOT NULL DEFAULT '', `institutionName` TEXT NOT NULL DEFAULT '', `name` TEXT NOT NULL, `accountType` TEXT NOT NULL DEFAULT 'CREDIT', `baseCurrency` TEXT NOT NULL DEFAULT 'CNY', `billingDay` INTEGER, `repaymentDay` INTEGER, `status` TEXT NOT NULL DEFAULT 'ACTIVE', `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `disabledAt` INTEGER, `deletedAt` INTEGER DEFAULT NULL);
INSERT INTO `_cardwallet_v3_financial_accounts` (`id`, `institutionCode`, `institutionName`, `name`, `accountType`, `baseCurrency`, `billingDay`, `repaymentDay`, `status`, `createdAt`, `updatedAt`, `disabledAt`, `deletedAt`) SELECT `id`, `institutionCode`, `institutionName`, `name`, `accountType`, `baseCurrency`, `billingDay`, `repaymentDay`, `status`, `createdAt`, `updatedAt`, `disabledAt`, `deletedAt` FROM `financial_accounts`;
DROP TABLE `financial_accounts`;
ALTER TABLE `_cardwallet_v3_financial_accounts` RENAME TO `financial_accounts`;
CREATE INDEX IF NOT EXISTS `index_financial_accounts_institutionCode` ON `financial_accounts` (`institutionCode`);
CREATE INDEX IF NOT EXISTS `index_financial_accounts_accountType` ON `financial_accounts` (`accountType`);

-- ② 重建 account_positions（拷贝 8 列）
CREATE TABLE `_cardwallet_v3_account_positions` (`accountId` INTEGER NOT NULL, `positionType` TEXT NOT NULL, `currency` TEXT NOT NULL, `amountMinor` INTEGER, `confirmed` INTEGER NOT NULL, `label` TEXT NOT NULL DEFAULT '', `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL, PRIMARY KEY(`accountId`, `positionType`, `currency`), FOREIGN KEY(`accountId`) REFERENCES `financial_accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE );
INSERT INTO `_cardwallet_v3_account_positions` (`accountId`, `positionType`, `currency`, `amountMinor`, `confirmed`, `label`, `updatedAt`, `deletedAt`) SELECT `accountId`, `positionType`, `currency`, `amountMinor`, `confirmed`, `label`, `updatedAt`, `deletedAt` FROM `account_positions`;
DROP TABLE `account_positions`;
ALTER TABLE `_cardwallet_v3_account_positions` RENAME TO `account_positions`;
CREATE INDEX IF NOT EXISTS `index_account_positions_accountId` ON `account_positions` (`accountId`);

-- ② 重建 bank_credit_limits（拷贝 6 列）
CREATE TABLE `_cardwallet_v3_bank_credit_limits` (`bankCode` TEXT NOT NULL, `bankName` TEXT NOT NULL, `currency` TEXT NOT NULL, `amountMinor` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL, PRIMARY KEY(`bankCode`, `currency`));
INSERT INTO `_cardwallet_v3_bank_credit_limits` (`bankCode`, `bankName`, `currency`, `amountMinor`, `updatedAt`, `deletedAt`) SELECT `bankCode`, `bankName`, `currency`, `amountMinor`, `updatedAt`, `deletedAt` FROM `bank_credit_limits`;
DROP TABLE `bank_credit_limits`;
ALTER TABLE `_cardwallet_v3_bank_credit_limits` RENAME TO `bank_credit_limits`;

-- ② 重建 bank_reward_points（拷贝 7 列）
CREATE TABLE `_cardwallet_v3_bank_reward_points` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `bankCode` TEXT NOT NULL, `bankName` TEXT NOT NULL, `name` TEXT NOT NULL, `amount` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL);
INSERT INTO `_cardwallet_v3_bank_reward_points` (`id`, `bankCode`, `bankName`, `name`, `amount`, `updatedAt`, `deletedAt`) SELECT `id`, `bankCode`, `bankName`, `name`, `amount`, `updatedAt`, `deletedAt` FROM `bank_reward_points`;
DROP TABLE `bank_reward_points`;
ALTER TABLE `_cardwallet_v3_bank_reward_points` RENAME TO `bank_reward_points`;
CREATE INDEX IF NOT EXISTS `index_bank_reward_points_bankCode` ON `bank_reward_points` (`bankCode`);

-- ② 重建 loans（拷贝 13 列）
CREATE TABLE `_cardwallet_v3_loans` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `bankCode` TEXT NOT NULL, `bankName` TEXT NOT NULL, `originalPrincipalMinor` INTEGER NOT NULL, `currency` TEXT NOT NULL, `purpose` TEXT NOT NULL, `dueDate` INTEGER, `notes` TEXT NOT NULL, `settled` INTEGER NOT NULL DEFAULT 0, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `accountId` INTEGER DEFAULT NULL, `deletedAt` INTEGER);
INSERT INTO `_cardwallet_v3_loans` (`id`, `bankCode`, `bankName`, `originalPrincipalMinor`, `currency`, `purpose`, `dueDate`, `notes`, `settled`, `createdAt`, `updatedAt`, `accountId`, `deletedAt`) SELECT `id`, `bankCode`, `bankName`, `originalPrincipalMinor`, `currency`, `purpose`, `dueDate`, `notes`, `settled`, `createdAt`, `updatedAt`, `accountId`, `deletedAt` FROM `loans`;
DROP TABLE `loans`;
ALTER TABLE `_cardwallet_v3_loans` RENAME TO `loans`;
CREATE INDEX IF NOT EXISTS `index_loans_bankCode` ON `loans` (`bankCode`);
CREATE INDEX IF NOT EXISTS `index_loans_currency` ON `loans` (`currency`);
CREATE INDEX IF NOT EXISTS `index_loans_accountId` ON `loans` (`accountId`);

-- ② 重建 investments（拷贝 12 列）
CREATE TABLE `_cardwallet_v3_investments` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `bankCode` TEXT NOT NULL, `bankName` TEXT NOT NULL, `costMinor` INTEGER NOT NULL, `currency` TEXT NOT NULL, `notes` TEXT NOT NULL, `maturityDate` INTEGER, `settled` INTEGER NOT NULL DEFAULT 0, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `accountId` INTEGER DEFAULT NULL, `deletedAt` INTEGER);
INSERT INTO `_cardwallet_v3_investments` (`id`, `bankCode`, `bankName`, `costMinor`, `currency`, `notes`, `maturityDate`, `settled`, `createdAt`, `updatedAt`, `accountId`, `deletedAt`) SELECT `id`, `bankCode`, `bankName`, `costMinor`, `currency`, `notes`, `maturityDate`, `settled`, `createdAt`, `updatedAt`, `accountId`, `deletedAt` FROM `investments`;
DROP TABLE `investments`;
ALTER TABLE `_cardwallet_v3_investments` RENAME TO `investments`;
CREATE INDEX IF NOT EXISTS `index_investments_bankCode` ON `investments` (`bankCode`);
CREATE INDEX IF NOT EXISTS `index_investments_currency` ON `investments` (`currency`);
CREATE INDEX IF NOT EXISTS `index_investments_accountId` ON `investments` (`accountId`);

-- ② 重建 credit_card_statements（拷贝 21 列）
CREATE TABLE `_cardwallet_v3_credit_card_statements` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `cardId` INTEGER, `accountId` INTEGER NOT NULL, `subjectType` TEXT NOT NULL DEFAULT 'CARD', `cardNameSnapshot` TEXT NOT NULL, `institutionSnapshot` TEXT NOT NULL, `cardTailSnapshot` TEXT NOT NULL, `billingMonth` TEXT NOT NULL, `statementDate` INTEGER NOT NULL, `currency` TEXT NOT NULL, `amountMinor` INTEGER NOT NULL, `notes` TEXT NOT NULL, `status` TEXT NOT NULL DEFAULT 'UNPAID', `dueDate` INTEGER NOT NULL DEFAULT 0, `paidAt` INTEGER, `debtAdjustmentStatus` TEXT NOT NULL DEFAULT 'NONE', `debtAdjustedAmountMinor` INTEGER NOT NULL DEFAULT 0, `paidAmountMinor` INTEGER NOT NULL DEFAULT 0, `minimumPaymentMinor` INTEGER, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER);
INSERT INTO `_cardwallet_v3_credit_card_statements` (`id`, `cardId`, `accountId`, `cardNameSnapshot`, `institutionSnapshot`, `cardTailSnapshot`, `billingMonth`, `statementDate`, `currency`, `amountMinor`, `notes`, `status`, `dueDate`, `paidAt`, `debtAdjustmentStatus`, `debtAdjustedAmountMinor`, `paidAmountMinor`, `minimumPaymentMinor`, `createdAt`, `updatedAt`, `deletedAt`) SELECT `id`, `cardId`, `accountId`, `cardNameSnapshot`, `institutionSnapshot`, `cardTailSnapshot`, `billingMonth`, `statementDate`, `currency`, `amountMinor`, `notes`, `status`, `dueDate`, `paidAt`, `debtAdjustmentStatus`, `debtAdjustedAmountMinor`, `paidAmountMinor`, `minimumPaymentMinor`, `createdAt`, `updatedAt`, `deletedAt` FROM `credit_card_statements`;
DROP TABLE `credit_card_statements`;
ALTER TABLE `_cardwallet_v3_credit_card_statements` RENAME TO `credit_card_statements`;
CREATE INDEX IF NOT EXISTS `index_credit_card_statements_cardId` ON `credit_card_statements` (`cardId`);
CREATE INDEX IF NOT EXISTS `index_credit_card_statements_accountId` ON `credit_card_statements` (`accountId`);
CREATE INDEX IF NOT EXISTS `index_credit_card_statements_subjectType` ON `credit_card_statements` (`subjectType`);
CREATE UNIQUE INDEX IF NOT EXISTS `index_credit_card_statements_cardId_billingMonth_currency` ON `credit_card_statements` (`cardId`, `billingMonth`, `currency`);

-- ② 重建 statement_payments（拷贝 10 列）
CREATE TABLE `_cardwallet_v3_statement_payments` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `statementId` INTEGER NOT NULL, `amountMinor` INTEGER NOT NULL, `currency` TEXT NOT NULL, `paidAt` INTEGER NOT NULL, `adjustedDebt` INTEGER NOT NULL, `adjustedAmountMinor` INTEGER NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL);
INSERT INTO `_cardwallet_v3_statement_payments` (`id`, `statementId`, `amountMinor`, `currency`, `paidAt`, `adjustedDebt`, `adjustedAmountMinor`, `notes`, `createdAt`, `deletedAt`) SELECT `id`, `statementId`, `amountMinor`, `currency`, `paidAt`, `adjustedDebt`, `adjustedAmountMinor`, `notes`, `createdAt`, `deletedAt` FROM `statement_payments`;
DROP TABLE `statement_payments`;
ALTER TABLE `_cardwallet_v3_statement_payments` RENAME TO `statement_payments`;
CREATE INDEX IF NOT EXISTS `index_statement_payments_statementId` ON `statement_payments` (`statementId`);

-- ② 重建 financial_events（拷贝 10 列）
CREATE TABLE `_cardwallet_v3_financial_events` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `eventDate` INTEGER NOT NULL, `amountMinor` INTEGER, `currency` TEXT NOT NULL, `notes` TEXT NOT NULL, `completed` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER);
INSERT INTO `_cardwallet_v3_financial_events` (`id`, `title`, `eventDate`, `amountMinor`, `currency`, `notes`, `completed`, `createdAt`, `updatedAt`, `deletedAt`) SELECT `id`, `title`, `eventDate`, `amountMinor`, `currency`, `notes`, `completed`, `createdAt`, `updatedAt`, `deletedAt` FROM `financial_events`;
DROP TABLE `financial_events`;
ALTER TABLE `_cardwallet_v3_financial_events` RENAME TO `financial_events`;
CREATE INDEX IF NOT EXISTS `index_financial_events_eventDate` ON `financial_events` (`eventDate`);

-- ② 重建 repayment_fx_profiles（拷贝 8 列）
CREATE TABLE `_cardwallet_v3_repayment_fx_profiles` (`cardId` INTEGER NOT NULL, `mode` TEXT NOT NULL, `bankCode` TEXT, `fixedFeeCny` TEXT NOT NULL, `feeRate` TEXT NOT NULL, `discountCny` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL, PRIMARY KEY(`cardId`));
INSERT INTO `_cardwallet_v3_repayment_fx_profiles` (`cardId`, `mode`, `bankCode`, `fixedFeeCny`, `feeRate`, `discountCny`, `updatedAt`, `deletedAt`) SELECT `cardId`, `mode`, `bankCode`, `fixedFeeCny`, `feeRate`, `discountCny`, `updatedAt`, `deletedAt` FROM `repayment_fx_profiles`;
DROP TABLE `repayment_fx_profiles`;
ALTER TABLE `_cardwallet_v3_repayment_fx_profiles` RENAME TO `repayment_fx_profiles`;
CREATE INDEX IF NOT EXISTS `index_repayment_fx_profiles_bankCode` ON `repayment_fx_profiles` (`bankCode`);

-- ② 重建 fx_purchase_records（拷贝 15 列）
CREATE TABLE `_cardwallet_v3_fx_purchase_records` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `statementId` INTEGER NOT NULL, `bankCode` TEXT NOT NULL, `foreignCurrency` TEXT NOT NULL, `foreignAmount` TEXT NOT NULL, `cnyPaid` TEXT NOT NULL, `executedRate` TEXT NOT NULL, `feeCny` TEXT NOT NULL, `discountCny` TEXT NOT NULL, `purchasedAt` INTEGER NOT NULL, `notes` TEXT NOT NULL, `usedForRepayment` INTEGER NOT NULL, `reversalOfId` INTEGER, `createdAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL);
INSERT INTO `_cardwallet_v3_fx_purchase_records` (`id`, `statementId`, `bankCode`, `foreignCurrency`, `foreignAmount`, `cnyPaid`, `executedRate`, `feeCny`, `discountCny`, `purchasedAt`, `notes`, `usedForRepayment`, `reversalOfId`, `createdAt`, `deletedAt`) SELECT `id`, `statementId`, `bankCode`, `foreignCurrency`, `foreignAmount`, `cnyPaid`, `executedRate`, `feeCny`, `discountCny`, `purchasedAt`, `notes`, `usedForRepayment`, `reversalOfId`, `createdAt`, `deletedAt` FROM `fx_purchase_records`;
DROP TABLE `fx_purchase_records`;
ALTER TABLE `_cardwallet_v3_fx_purchase_records` RENAME TO `fx_purchase_records`;
CREATE INDEX IF NOT EXISTS `index_fx_purchase_records_statementId` ON `fx_purchase_records` (`statementId`);
CREATE INDEX IF NOT EXISTS `index_fx_purchase_records_bankCode` ON `fx_purchase_records` (`bankCode`);
CREATE INDEX IF NOT EXISTS `index_fx_purchase_records_reversalOfId` ON `fx_purchase_records` (`reversalOfId`);

-- ② 重建 fx_purchase_allocations（拷贝 7 列）
CREATE TABLE `_cardwallet_v3_fx_purchase_allocations` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `purchaseId` INTEGER NOT NULL, `statementId` INTEGER NOT NULL, `foreignAmount` TEXT NOT NULL, `appliedAt` INTEGER NOT NULL, `reversedAt` INTEGER, `deletedAt` INTEGER DEFAULT NULL);
INSERT INTO `_cardwallet_v3_fx_purchase_allocations` (`id`, `purchaseId`, `statementId`, `foreignAmount`, `appliedAt`, `reversedAt`, `deletedAt`) SELECT `id`, `purchaseId`, `statementId`, `foreignAmount`, `appliedAt`, `reversedAt`, `deletedAt` FROM `fx_purchase_allocations`;
DROP TABLE `fx_purchase_allocations`;
ALTER TABLE `_cardwallet_v3_fx_purchase_allocations` RENAME TO `fx_purchase_allocations`;
CREATE INDEX IF NOT EXISTS `index_fx_purchase_allocations_purchaseId` ON `fx_purchase_allocations` (`purchaseId`);
CREATE INDEX IF NOT EXISTS `index_fx_purchase_allocations_statementId` ON `fx_purchase_allocations` (`statementId`);

-- ② 重建 fx_alert_rules（拷贝 8 列）
CREATE TABLE `_cardwallet_v3_fx_alert_rules` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `statementId` INTEGER NOT NULL, `ruleType` TEXT NOT NULL, `targetRate` TEXT, `enabled` INTEGER NOT NULL, `lastNotifiedDate` TEXT, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL);
INSERT INTO `_cardwallet_v3_fx_alert_rules` (`id`, `statementId`, `ruleType`, `targetRate`, `enabled`, `lastNotifiedDate`, `updatedAt`, `deletedAt`) SELECT `id`, `statementId`, `ruleType`, `targetRate`, `enabled`, `lastNotifiedDate`, `updatedAt`, `deletedAt` FROM `fx_alert_rules`;
DROP TABLE `fx_alert_rules`;
ALTER TABLE `_cardwallet_v3_fx_alert_rules` RENAME TO `fx_alert_rules`;
CREATE UNIQUE INDEX IF NOT EXISTS `index_fx_alert_rules_statementId_ruleType` ON `fx_alert_rules` (`statementId`, `ruleType`);

-- ③ 账单主体：账户当前算统一账户的行标 ACCOUNT，其余标 CARD。
--    判据与 Android `UNIFIED_CREDIT_ACCOUNT_IDS_SQL`、仓储 `unifiedAccountsOf` 同一套。
UPDATE `credit_card_statements`
SET `subjectType` = CASE WHEN `accountId` IN (
    SELECT a.id FROM financial_accounts a
    WHERE a.deletedAt IS NULL AND a.status = 'ACTIVE' AND a.accountType = 'CREDIT'
      AND (
        (SELECT COUNT(*) FROM cards c
          WHERE c.accountId = a.id AND c.cardType = 'CREDIT' AND c.deletedAt IS NULL) >= 2
        OR (
          a.institutionCode IN (SELECT b.code FROM banks b WHERE b.creditAccountMode = 'UNIFIED')
          AND (SELECT COUNT(*) FROM cards c
                WHERE c.accountId = a.id AND c.cardType = 'CREDIT' AND c.deletedAt IS NULL) >= 1
        )
      )
) THEN 'ACCOUNT' ELSE 'CARD' END;

-- ④ 恢复自增游标：整表重写一遍（顺带把同名重复行收敛成一行）。
DELETE FROM `sqlite_sequence`;
INSERT INTO `sqlite_sequence` (`name`, `seq`)
SELECT `name`, MAX(`seq`) FROM `_cardwallet_v3_seq` GROUP BY `name`;
DROP TABLE `_cardwallet_v3_seq`;

PRAGMA user_version = 3;
INSERT OR REPLACE INTO `room_master_table` (`id`, `identity_hash`) VALUES (42, 'ee416268651f5aa8a917775aaf9277af');

COMMIT;
