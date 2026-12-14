package xyz.mlxkj.cradwallet.data.database

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import xyz.mlxkj.cradwallet.data.dao.AssetDao
import xyz.mlxkj.cradwallet.data.dao.BankDao
import xyz.mlxkj.cradwallet.data.dao.BankCreditLimitDao
import xyz.mlxkj.cradwallet.data.dao.CardDao
import xyz.mlxkj.cradwallet.data.dao.CardFaceDao
import xyz.mlxkj.cradwallet.data.dao.CardLevelDao
import xyz.mlxkj.cradwallet.data.dao.CreditAccountDao
import xyz.mlxkj.cradwallet.data.dao.CreditCardStatementDao
import xyz.mlxkj.cradwallet.data.dao.FinancialEventDao
import xyz.mlxkj.cradwallet.data.dao.FxRepaymentDao
import xyz.mlxkj.cradwallet.data.dao.InvestmentDao
import xyz.mlxkj.cradwallet.data.dao.LoanDao
import xyz.mlxkj.cradwallet.data.dao.LogoDao
import xyz.mlxkj.cradwallet.data.dao.StatementPaymentDao
import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.data.entity.Bank
import xyz.mlxkj.cradwallet.data.entity.BankCreditLimit
import xyz.mlxkj.cradwallet.data.entity.BankCreditLimitArchive
import xyz.mlxkj.cradwallet.data.entity.BankFxQuote
import xyz.mlxkj.cradwallet.data.entity.BankRewardPoint
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.entity.CardOrganizationLevel
import xyz.mlxkj.cradwallet.data.entity.CardOrganizationLogo
import xyz.mlxkj.cradwallet.data.entity.CreditCardStatement
import xyz.mlxkj.cradwallet.data.entity.FinancialAccount
import xyz.mlxkj.cradwallet.data.entity.FinancialEvent
import xyz.mlxkj.cradwallet.data.entity.FxAlertRule
import xyz.mlxkj.cradwallet.data.entity.FxPurchaseAllocation
import xyz.mlxkj.cradwallet.data.entity.FxPurchaseRecord
import xyz.mlxkj.cradwallet.data.entity.Investment
import xyz.mlxkj.cradwallet.data.entity.Loan
import xyz.mlxkj.cradwallet.data.entity.RepaymentFxProfile
import xyz.mlxkj.cradwallet.data.entity.StatementPayment

/**
 * CardWallet 的库。
 *
 * ## 为什么从 1 开始
 *
 * 更早结构的库停在 `user_version = 30`，带着 6→30 共 24 步迁移链。
 * CardWallet 是**新的库**：不继承那条链，也不在运行时把 1 代库原地升级——
 * 数据接续由一次性转换工具产出 `CardWallet.db` + 应用内显式导入完成。
 *
 * ## 版本号只有一个来源
 *
 * [APP_DATABASE_VERSION] 同时给 `@Database(version=)`、Room 导出的 schema 文件名
 * 和「导入备份时判断版本高低」用。导入时 `user_version` 高于它一律拒绝：
 * Room 不会为降级跑迁移，强行打开会损坏数据。
 *
 * ## v1 → v2（1.3）：汇率不再落库
 *
 * `fx_rates` / `fx_pair_states` 两张缓存表随 [MIGRATE_1_TO_2] 一起删除，汇率改为
 * exchangerate.dev 实时获取（`data/currency/ExchangeRateDevProvider.kt`），只在
 * 进程内内存里保留。删的两张表都是**可随时重建的派生数据**，不碰任何账目。
 *
 * ## v2 → v3（1.4）：账单主体显式化
 *
 * `credit_card_statements` 增加 `subjectType`（`ACCOUNT` / `CARD`），`cardId` 改为可空。
 * 账户级账单的主体是账户，出账卡只是留痕——卡注销、解绑、删除都不再影响历史账单的
 * 展示与统计。旧库里的行按「账户当前是否算统一账户」回填（判据与
 * `CreditAccountRepository.unifiedAccountsOf` 同一套，见 [MIGRATE_2_TO_3]）。
 *
 * PC 端同一步迁移在 `pc/cardwallet_pc/data/migrations.py`，两端**逐字同源**。
 */
const val APP_DATABASE_VERSION = 3

/** 支持打开并自动迁移的最低版本（v1 = CardWallet 1.2 及更早）。 */
const val MIN_DATABASE_VERSION = 1

/**
 * v1 → v2：删掉汇率缓存表。
 *
 * 只删表、不动任何业务行，因此**不需要**在迁移里搬数据。留着一个空表只会让人
 * 以为本机还在缓存汇率——而它已经不会再被写入。
 */
val MIGRATE_1_TO_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("DROP TABLE IF EXISTS fx_rates")
        db.execSQL("DROP TABLE IF EXISTS fx_pair_states")
    }
}

/**
 * 「哪些账户算统一账户」的 SQL 版判据。**必须与
 * `CreditAccountRepository.unifiedAccountsOf` 逐条对应**：
 *
 * * 账户在用（`status = 'ACTIVE'` 且未删除）、类型是信用卡；
 * * 名下至少两张信用卡 → 多卡共用；
 * * 或者该行开了统一模式（`banks.creditAccountMode = 'UNIFIED'`）且名下还有卡。
 *
 * 后半句的「还有卡」不能省：开启统一模式时被摘空的老账户仍是 ACTIVE，
 * 少了它会把空壳账户的账单也标成账户级。
 */
private const val UNIFIED_CREDIT_ACCOUNT_IDS_SQL = """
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
"""

/**
 * v2 → v3：账单主体显式化 + 结构对齐 Room 期望。
 *
 * 两件事，缺一件用户都进不去：
 *
 * ### 1. 账单主体显式化
 *
 * 新增 `subjectType`：账户当前算统一账户的行标 `ACCOUNT`，其余标 `CARD`；
 * `cardId` 放开为可空（账户级账单可以没有出账卡）。SQLite 不能把 NOT NULL 列改成
 * 可空，所以整表重建。**数据一条不动**。
 *
 * ### 2. 结构对齐（否则一打开就「无法完成数据升级」）
 *
 * v2 及更早有一部分表是 PC 端手写 DDL 建的，列默认值与 Room 期望不同——最典型的是
 * `cards.baseCurrency`（库里 `DEFAULT 'CNY'`，Room 期望无默认值）和十张表的
 * `deletedAt`（Room 期望 `DEFAULT NULL`）。Room 打开库之后会逐表比对 `TableInfo`，
 * **任何一张表不符就整库迁移失败**，用户看到的是「无法完成数据升级」，而且连恢复页
 * 都走不下去。由于 SQLite 改不了列默认值，只能把这些表按规范 DDL 重建。
 * 规范 DDL 来自 KSP 导出的 schema（见 [RoomBaseline]），不手抄。
 *
 * ### 顺序与安全性
 *
 * 建新表（临时名）→ 拷两边都有的列 → 删旧表 → 改名 → 重建索引。
 * 整个迁移在 Room 的事务里跑，中途失败整体回滚；重建前后还会备份 `sqlite_sequence`，
 * 避免「删除过的最大 id」被回收——否则新行可能拿到旧墓碑行的 id，让别处指向它的
 * 引用凭空复活。Room 不开 `PRAGMA foreign_keys`（只有 `clearAllTables` 会临时关它），
 * 所以 `DROP TABLE` 不会触发级联删除。
 */
val MIGRATE_2_TO_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        backupAutoincrementCounters(db)
        RoomBaseline.CREATE_TABLES.keys.forEach { rebuildToRoomBaseline(db, it) }
        db.execSQL(
            """
            UPDATE `credit_card_statements`
            SET `subjectType` = CASE
                WHEN `accountId` IN ($UNIFIED_CREDIT_ACCOUNT_IDS_SQL) THEN 'ACCOUNT'
                ELSE 'CARD'
            END
            """.trimIndent()
        )
        restoreAutoincrementCounters(db)
    }
}

/** 迁移期间的临时表名前缀：一眼能看出是 1.4 的迁移产物。 */
private const val MIGRATION_TMP_PREFIX = "_cardwallet_v3_"

/**
 * 把 [table] 按 [RoomBaseline] 里的规范 DDL 重建一次，**只保留两边都有的列**。
 *
 * 用「临时表 → 拷 → 删 → 改名 → 建索引」而不是 `ALTER TABLE`：SQLite 不支持改列的
 * 默认值和可空性，而这两处正是 PC 手写 DDL 与 Room 期望的差异所在。
 * 拷贝列由 `PRAGMA table_info` 现场求交集，不写死列清单——将来实体加列时这里不用改。
 */
private fun rebuildToRoomBaseline(db: SupportSQLiteDatabase, table: String) {
    if (!tableExists(db, table)) return
    val buildSql = RoomBaseline.CREATE_TABLES[table] ?: return
    val tmp = MIGRATION_TMP_PREFIX + table
    db.execSQL("DROP TABLE IF EXISTS `$tmp`")
    db.execSQL(buildSql.replaceFirst("`$table`", "`$tmp`"))

    val oldColumns = columnNames(db, table)
    val newColumns = columnNames(db, tmp)
    val shared = newColumns.filter { it in oldColumns }
    check(shared.isNotEmpty()) { "重建 $table 时找不到可拷贝的列" }
    val columnList = shared.joinToString(", ") { "`$it`" }
    db.execSQL("INSERT INTO `$tmp` ($columnList) SELECT $columnList FROM `$table`")

    db.execSQL("DROP TABLE `$table`")
    db.execSQL("ALTER TABLE `$tmp` RENAME TO `$table`")
    RoomBaseline.CREATE_INDICES[table].orEmpty().forEach(db::execSQL)
}

private fun columnNames(db: SupportSQLiteDatabase, table: String): List<String> =
    db.query("PRAGMA table_info(`$table`)").use { cursor ->
        val nameIndex = cursor.getColumnIndexOrThrow("name")
        val names = mutableListOf<String>()
        while (cursor.moveToNext()) names += cursor.getString(nameIndex)
        names
    }

private fun tableExists(db: SupportSQLiteDatabase, table: String): Boolean =
    db.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?", arrayOf(table))
        .use { it.moveToFirst() }

/**
 * 把各表的自增游标存到临时表里。
 *
 * 重建一个空表时 `sqlite_sequence` 里不会有它的行（要等第一次 INSERT 才建），于是
 * 删过行的表重建后游标会退回「当前最大 id + 1」——被删掉的 id 会被新行重新用上。
 * 账单的 `cardId`、头寸的 `accountId` 都是靠 id 指向别的表的，id 回收等于让旧引用指向新数据。
 */
private fun backupAutoincrementCounters(db: SupportSQLiteDatabase) {
    val backup = MIGRATION_TMP_PREFIX + "seq"
    db.execSQL("DROP TABLE IF EXISTS `$backup`")
    db.execSQL("CREATE TABLE `$backup` (`name` TEXT PRIMARY KEY NOT NULL, `seq` INTEGER NOT NULL)")
    if (tableExists(db, "sqlite_sequence")) {
        // 按表名取 MAX：一次性转换工具建的库里，这张表可能留着同名的重复行，
        // 而 SQLite 对重复行的行为是未定义的。
        db.execSQL(
            "INSERT OR REPLACE INTO `$backup` (`name`, `seq`) " +
                "SELECT `name`, MAX(`seq`) FROM `sqlite_sequence` GROUP BY `name`"
        )
    }
}

private fun restoreAutoincrementCounters(db: SupportSQLiteDatabase) {
    val backup = MIGRATION_TMP_PREFIX + "seq"
    if (tableExists(db, "sqlite_sequence")) {
        // 整表重写：重建后空掉的表原本连行都没有，靠 UPDATE 补不回来。
        db.execSQL("DELETE FROM `sqlite_sequence`")
        db.execSQL(
            "INSERT INTO `sqlite_sequence` (`name`, `seq`) " +
                "SELECT `name`, MAX(`seq`) FROM `$backup` GROUP BY `name`"
        )
    }
    db.execSQL("DROP TABLE IF EXISTS `$backup`")
}

@Database(
    entities = [
        Card::class,
        CardFace::class,
        FinancialAccount::class,
        AccountPosition::class,
        CardOrganizationLogo::class,
        CardOrganizationLevel::class,
        Bank::class,
        BankCreditLimit::class,
        BankCreditLimitArchive::class,
        BankRewardPoint::class,
        Loan::class,
        Investment::class,
        CreditCardStatement::class,
        StatementPayment::class,
        FinancialEvent::class,
        RepaymentFxProfile::class,
        BankFxQuote::class,
        FxPurchaseRecord::class,
        FxPurchaseAllocation::class,
        FxAlertRule::class
    ],
    version = APP_DATABASE_VERSION,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {

    /** 账户头寸：所有金额的唯一来源。 */
    abstract fun assetDao(): AssetDao

    abstract fun cardDao(): CardDao

    /** 实体卡面：一张逻辑卡下的主卡 / 副卡 / 套卡各一条。 */
    abstract fun cardFaceDao(): CardFaceDao

    abstract fun logoDao(): LogoDao

    abstract fun bankDao(): BankDao

    abstract fun cardLevelDao(): CardLevelDao

    abstract fun loanDao(): LoanDao

    abstract fun investmentDao(): InvestmentDao

    abstract fun bankCreditLimitDao(): BankCreditLimitDao

    abstract fun creditCardStatementDao(): CreditCardStatementDao

    abstract fun financialEventDao(): FinancialEventDao

    abstract fun statementPaymentDao(): StatementPaymentDao

    abstract fun fxRepaymentDao(): FxRepaymentDao

    /** 账户、账户头寸与银行积分。 */
    abstract fun creditAccountDao(): CreditAccountDao

    companion object {
        /**
         * 库文件名。**刻意与 1 代的 `card_wallet.db` 不同**：覆盖安装后 1 代的库
         * 还在（v30），如果沿用同一个文件名，Room 会发现版本高于本端且没有迁移路径，
         * 只能在「崩」和「破坏性重建」之间二选一。
         *
         * 换名之后 1 代的库原封不动留在磁盘上，等用户在「我的 → 数据库」里显式导入
         * CardWallet 的库；导入失败也不会碰到它。
         */
        const val DATABASE_NAME = "card_wallet2.db"

        /** 1 代留下的库文件名，仅用于「检测到旧库」的提示与清理入口。 */
        const val LEGACY_DATABASE_NAME = "card_wallet.db"

        /** 本端认识的全部同代迁移。加步骤时往这里补一行。 */
        val MIGRATIONS: List<Migration> = listOf(MIGRATE_1_TO_2, MIGRATE_2_TO_3)
    }
}
