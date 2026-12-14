-- CardWallet v3 权威结构
--
-- 由 `python tools/gen_room_baseline.py --write` 从 KSP 导出的
-- `android/app/schemas/.../3.json` 生成，**不要手改**。
--
-- Room 打开库时逐表比对列的默认值 / notNull / 索引，任何差异都会导致
-- 「Migration didn't properly handle」，所以这里的字面量必须与 `createSql` 逐字一致。
--
-- identityHash = ee416268651f5aa8a917775aaf9277af

PRAGMA user_version = 3;

-- cards
CREATE TABLE `cards` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `institutionCode` TEXT NOT NULL DEFAULT '', `institution` TEXT NOT NULL, `cardType` TEXT NOT NULL, `baseCurrency` TEXT NOT NULL, `annualFeeMinor` INTEGER, `feeWaiverCondition` TEXT, `annualFeeCycleStartMonth` INTEGER NOT NULL DEFAULT 1, `annualFeeSpendThresholdMinor` INTEGER, `annualFeeTransactionThreshold` INTEGER, `annualFeeWaiverOperator` TEXT NOT NULL DEFAULT 'AND', `notes` TEXT, `lifecycleStatus` TEXT NOT NULL DEFAULT 'ACTIVE', `sortOrder` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `accountId` INTEGER DEFAULT NULL, `deletedAt` INTEGER, FOREIGN KEY(`accountId`) REFERENCES `financial_accounts`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL );
CREATE INDEX IF NOT EXISTS `index_cards_accountId` ON `cards` (`accountId`);

-- card_faces
CREATE TABLE `card_faces` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `cardId` INTEGER NOT NULL, `cardNumber` TEXT NOT NULL, `cardName` TEXT NOT NULL, `cardOrganization` TEXT NOT NULL, `cardLevel` TEXT, `cardFaceType` TEXT NOT NULL, `cardFaceImage` BLOB, `isSupplementary` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER, FOREIGN KEY(`cardId`) REFERENCES `cards`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE );
CREATE INDEX IF NOT EXISTS `index_card_faces_cardId` ON `card_faces` (`cardId`);

-- financial_accounts
CREATE TABLE `financial_accounts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `institutionCode` TEXT NOT NULL DEFAULT '', `institutionName` TEXT NOT NULL DEFAULT '', `name` TEXT NOT NULL, `accountType` TEXT NOT NULL DEFAULT 'CREDIT', `baseCurrency` TEXT NOT NULL DEFAULT 'CNY', `billingDay` INTEGER, `repaymentDay` INTEGER, `status` TEXT NOT NULL DEFAULT 'ACTIVE', `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `disabledAt` INTEGER, `deletedAt` INTEGER DEFAULT NULL);
CREATE INDEX IF NOT EXISTS `index_financial_accounts_institutionCode` ON `financial_accounts` (`institutionCode`);
CREATE INDEX IF NOT EXISTS `index_financial_accounts_accountType` ON `financial_accounts` (`accountType`);

-- account_positions
CREATE TABLE `account_positions` (`accountId` INTEGER NOT NULL, `positionType` TEXT NOT NULL, `currency` TEXT NOT NULL, `amountMinor` INTEGER, `confirmed` INTEGER NOT NULL, `label` TEXT NOT NULL DEFAULT '', `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL, PRIMARY KEY(`accountId`, `positionType`, `currency`), FOREIGN KEY(`accountId`) REFERENCES `financial_accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE );
CREATE INDEX IF NOT EXISTS `index_account_positions_accountId` ON `account_positions` (`accountId`);

-- card_organization_logos
CREATE TABLE `card_organization_logos` (`organization` TEXT NOT NULL, `displayName` TEXT NOT NULL, `svgData` TEXT NOT NULL, `imageData` BLOB, `mimeType` TEXT, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`organization`));

-- card_organization_levels
CREATE TABLE `card_organization_levels` (`organization` TEXT NOT NULL, `levelName` TEXT NOT NULL, `sortOrder` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`organization`, `levelName`));

-- banks
CREATE TABLE `banks` (`code` TEXT NOT NULL, `displayName` TEXT NOT NULL, `horizontalLogoSvg` TEXT NOT NULL, `smallLogoSvg` TEXT NOT NULL, `brandColor` TEXT NOT NULL, `horizontalLogoData` BLOB, `horizontalLogoMimeType` TEXT, `smallLogoData` BLOB, `smallLogoMimeType` TEXT, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `creditAccountMode` TEXT NOT NULL DEFAULT 'PER_CARD', PRIMARY KEY(`code`));

-- bank_credit_limits
CREATE TABLE `bank_credit_limits` (`bankCode` TEXT NOT NULL, `bankName` TEXT NOT NULL, `currency` TEXT NOT NULL, `amountMinor` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL, PRIMARY KEY(`bankCode`, `currency`));

-- bank_credit_limit_archive
CREATE TABLE `bank_credit_limit_archive` (`bankCode` TEXT NOT NULL, `bankName` TEXT NOT NULL, `currency` TEXT NOT NULL, `amountMinor` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `archivedAt` INTEGER NOT NULL, PRIMARY KEY(`bankCode`, `currency`, `updatedAt`));

-- bank_reward_points
CREATE TABLE `bank_reward_points` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `bankCode` TEXT NOT NULL, `bankName` TEXT NOT NULL, `name` TEXT NOT NULL, `amount` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL);
CREATE INDEX IF NOT EXISTS `index_bank_reward_points_bankCode` ON `bank_reward_points` (`bankCode`);

-- loans
CREATE TABLE `loans` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `bankCode` TEXT NOT NULL, `bankName` TEXT NOT NULL, `originalPrincipalMinor` INTEGER NOT NULL, `currency` TEXT NOT NULL, `purpose` TEXT NOT NULL, `dueDate` INTEGER, `notes` TEXT NOT NULL, `settled` INTEGER NOT NULL DEFAULT 0, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `accountId` INTEGER DEFAULT NULL, `deletedAt` INTEGER);
CREATE INDEX IF NOT EXISTS `index_loans_bankCode` ON `loans` (`bankCode`);
CREATE INDEX IF NOT EXISTS `index_loans_currency` ON `loans` (`currency`);
CREATE INDEX IF NOT EXISTS `index_loans_accountId` ON `loans` (`accountId`);

-- investments
CREATE TABLE `investments` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `bankCode` TEXT NOT NULL, `bankName` TEXT NOT NULL, `costMinor` INTEGER NOT NULL, `currency` TEXT NOT NULL, `notes` TEXT NOT NULL, `maturityDate` INTEGER, `settled` INTEGER NOT NULL DEFAULT 0, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `accountId` INTEGER DEFAULT NULL, `deletedAt` INTEGER);
CREATE INDEX IF NOT EXISTS `index_investments_bankCode` ON `investments` (`bankCode`);
CREATE INDEX IF NOT EXISTS `index_investments_currency` ON `investments` (`currency`);
CREATE INDEX IF NOT EXISTS `index_investments_accountId` ON `investments` (`accountId`);

-- credit_card_statements
CREATE TABLE `credit_card_statements` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `cardId` INTEGER, `accountId` INTEGER NOT NULL, `subjectType` TEXT NOT NULL DEFAULT 'CARD', `cardNameSnapshot` TEXT NOT NULL, `institutionSnapshot` TEXT NOT NULL, `cardTailSnapshot` TEXT NOT NULL, `billingMonth` TEXT NOT NULL, `statementDate` INTEGER NOT NULL, `currency` TEXT NOT NULL, `amountMinor` INTEGER NOT NULL, `notes` TEXT NOT NULL, `status` TEXT NOT NULL DEFAULT 'UNPAID', `dueDate` INTEGER NOT NULL DEFAULT 0, `paidAt` INTEGER, `debtAdjustmentStatus` TEXT NOT NULL DEFAULT 'NONE', `debtAdjustedAmountMinor` INTEGER NOT NULL DEFAULT 0, `paidAmountMinor` INTEGER NOT NULL DEFAULT 0, `minimumPaymentMinor` INTEGER, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER);
CREATE INDEX IF NOT EXISTS `index_credit_card_statements_cardId` ON `credit_card_statements` (`cardId`);
CREATE INDEX IF NOT EXISTS `index_credit_card_statements_accountId` ON `credit_card_statements` (`accountId`);
CREATE INDEX IF NOT EXISTS `index_credit_card_statements_subjectType` ON `credit_card_statements` (`subjectType`);
CREATE UNIQUE INDEX IF NOT EXISTS `index_credit_card_statements_cardId_billingMonth_currency` ON `credit_card_statements` (`cardId`, `billingMonth`, `currency`);

-- statement_payments
CREATE TABLE `statement_payments` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `statementId` INTEGER NOT NULL, `amountMinor` INTEGER NOT NULL, `currency` TEXT NOT NULL, `paidAt` INTEGER NOT NULL, `adjustedDebt` INTEGER NOT NULL, `adjustedAmountMinor` INTEGER NOT NULL, `notes` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL);
CREATE INDEX IF NOT EXISTS `index_statement_payments_statementId` ON `statement_payments` (`statementId`);

-- financial_events
CREATE TABLE `financial_events` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `eventDate` INTEGER NOT NULL, `amountMinor` INTEGER, `currency` TEXT NOT NULL, `notes` TEXT NOT NULL, `completed` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER);
CREATE INDEX IF NOT EXISTS `index_financial_events_eventDate` ON `financial_events` (`eventDate`);

-- repayment_fx_profiles
CREATE TABLE `repayment_fx_profiles` (`cardId` INTEGER NOT NULL, `mode` TEXT NOT NULL, `bankCode` TEXT, `fixedFeeCny` TEXT NOT NULL, `feeRate` TEXT NOT NULL, `discountCny` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL, PRIMARY KEY(`cardId`));
CREATE INDEX IF NOT EXISTS `index_repayment_fx_profiles_bankCode` ON `repayment_fx_profiles` (`bankCode`);

-- bank_fx_quotes
CREATE TABLE `bank_fx_quotes` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `bankCode` TEXT NOT NULL, `baseCurrency` TEXT NOT NULL, `foreignCurrency` TEXT NOT NULL, `rawRate` TEXT NOT NULL, `quoteUnit` INTEGER NOT NULL, `normalizedRate` TEXT NOT NULL, `quoteType` TEXT NOT NULL, `source` TEXT NOT NULL, `quotedAt` INTEGER NOT NULL, `fetchedAt` INTEGER NOT NULL, `manual` INTEGER NOT NULL);
CREATE UNIQUE INDEX IF NOT EXISTS `index_bank_fx_quotes_bankCode_baseCurrency_foreignCurrency_quotedAt` ON `bank_fx_quotes` (`bankCode`, `baseCurrency`, `foreignCurrency`, `quotedAt`);
CREATE INDEX IF NOT EXISTS `index_bank_fx_quotes_quotedAt` ON `bank_fx_quotes` (`quotedAt`);

-- fx_purchase_records
CREATE TABLE `fx_purchase_records` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `statementId` INTEGER NOT NULL, `bankCode` TEXT NOT NULL, `foreignCurrency` TEXT NOT NULL, `foreignAmount` TEXT NOT NULL, `cnyPaid` TEXT NOT NULL, `executedRate` TEXT NOT NULL, `feeCny` TEXT NOT NULL, `discountCny` TEXT NOT NULL, `purchasedAt` INTEGER NOT NULL, `notes` TEXT NOT NULL, `usedForRepayment` INTEGER NOT NULL, `reversalOfId` INTEGER, `createdAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL);
CREATE INDEX IF NOT EXISTS `index_fx_purchase_records_statementId` ON `fx_purchase_records` (`statementId`);
CREATE INDEX IF NOT EXISTS `index_fx_purchase_records_bankCode` ON `fx_purchase_records` (`bankCode`);
CREATE INDEX IF NOT EXISTS `index_fx_purchase_records_reversalOfId` ON `fx_purchase_records` (`reversalOfId`);

-- fx_purchase_allocations
CREATE TABLE `fx_purchase_allocations` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `purchaseId` INTEGER NOT NULL, `statementId` INTEGER NOT NULL, `foreignAmount` TEXT NOT NULL, `appliedAt` INTEGER NOT NULL, `reversedAt` INTEGER, `deletedAt` INTEGER DEFAULT NULL);
CREATE INDEX IF NOT EXISTS `index_fx_purchase_allocations_purchaseId` ON `fx_purchase_allocations` (`purchaseId`);
CREATE INDEX IF NOT EXISTS `index_fx_purchase_allocations_statementId` ON `fx_purchase_allocations` (`statementId`);

-- fx_alert_rules
CREATE TABLE `fx_alert_rules` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `statementId` INTEGER NOT NULL, `ruleType` TEXT NOT NULL, `targetRate` TEXT, `enabled` INTEGER NOT NULL, `lastNotifiedDate` TEXT, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER DEFAULT NULL);
CREATE UNIQUE INDEX IF NOT EXISTS `index_fx_alert_rules_statementId_ruleType` ON `fx_alert_rules` (`statementId`, `ruleType`);

-- `room_master_table` 不写在这里：PC 建库由 db.create_schema() 调
-- apply_room_identity_hash() 写入，值同样来自 IDENTITY_HASHES，避免两处重复。
