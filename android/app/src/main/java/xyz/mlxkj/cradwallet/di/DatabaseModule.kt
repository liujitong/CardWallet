package xyz.mlxkj.cradwallet.di

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import xyz.mlxkj.cradwallet.data.DefaultBanks
import xyz.mlxkj.cradwallet.data.DefaultLogos
import xyz.mlxkj.cradwallet.data.dao.BankDao
import xyz.mlxkj.cradwallet.data.dao.CardDao
import xyz.mlxkj.cradwallet.data.dao.CardFaceDao
import xyz.mlxkj.cradwallet.data.dao.CardLevelDao
import xyz.mlxkj.cradwallet.data.dao.LogoDao
import xyz.mlxkj.cradwallet.data.dao.LoanDao
import xyz.mlxkj.cradwallet.data.dao.InvestmentDao
import xyz.mlxkj.cradwallet.data.dao.CreditCardStatementDao
import xyz.mlxkj.cradwallet.data.dao.FinancialEventDao
import xyz.mlxkj.cradwallet.data.dao.StatementPaymentDao
import xyz.mlxkj.cradwallet.data.currency.ExchangeRateDevProvider
import xyz.mlxkj.cradwallet.data.currency.ExchangeRateProvider
import xyz.mlxkj.cradwallet.data.currency.FxSettingsStore
import xyz.mlxkj.cradwallet.data.database.AppDatabase
import xyz.mlxkj.cradwallet.data.repository.BankRepository
import xyz.mlxkj.cradwallet.data.repository.CardLevelRepository
import xyz.mlxkj.cradwallet.data.repository.CardRepository
import xyz.mlxkj.cradwallet.data.repository.CreditAccountRepository
import xyz.mlxkj.cradwallet.data.repository.LogoRepository
import xyz.mlxkj.cradwallet.data.repository.LoanRepository
import xyz.mlxkj.cradwallet.data.repository.InvestmentRepository
import xyz.mlxkj.cradwallet.data.repository.CreditCardStatementRepository
import xyz.mlxkj.cradwallet.data.repository.FinancialEventRepository
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): AppDatabase {
        // 1.3 起同代内可以自动迁移：v1（1.2 及更早）→ v2 只删汇率缓存表。
        // 1 代的库（v6~v30）依然一律不碰——那是「我的 → 数据库」里显式导入的事，
        // 见 DatabaseStartup / DatabaseCompatibility。
        return Room.databaseBuilder(
            context,
            AppDatabase::class.java,
            AppDatabase.DATABASE_NAME
        )
            .addMigrations(*AppDatabase.MIGRATIONS.toTypedArray())
            .addCallback(object : RoomDatabase.Callback() {
                override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                    super.onCreate(db)
                    DefaultLogos.all().forEach { logo ->
                        db.execSQL(
                            "INSERT OR REPLACE INTO card_organization_logos (organization, displayName, svgData, createdAt, updatedAt) VALUES (?, ?, ?, ?, ?)",
                            arrayOf<Any>(
                                logo.organization,
                                logo.displayName,
                                logo.svgData,
                                logo.createdAt,
                                logo.updatedAt
                            )
                        )
                    }
                    val icbcHorizontalSvg = context.assets.open("icbc_horizontal.svg")
                        .bufferedReader().use { it.readText() }
                    val cdbHorizontalSvg = runCatching {
                        context.assets.open("cdb_horizontal.svg")
                            .bufferedReader().use { it.readText() }
                    }.getOrDefault("")
                    val cdbSmallSvg = runCatching {
                        context.assets.open("cdb_small.svg")
                            .bufferedReader().use { it.readText() }
                    }.getOrDefault("")
                    DefaultBanks.all(icbcHorizontalSvg, cdbHorizontalSvg, cdbSmallSvg).forEach { bank ->
                        db.execSQL(
                            "INSERT OR REPLACE INTO banks (code, displayName, horizontalLogoSvg, smallLogoSvg, brandColor, createdAt, updatedAt) VALUES (?, ?, ?, ?, ?, ?, ?)",
                            arrayOf<Any>(
                                bank.code,
                                bank.displayName,
                                bank.horizontalLogoSvg,
                                bank.smallLogoSvg,
                                bank.brandColor,
                                bank.createdAt,
                                bank.updatedAt
                            )
                        )
                    }
                    // 全新安装：预填充各卡组织默认卡等级（与 8→9 迁移写入的数据一致）
                    xyz.mlxkj.cradwallet.data.DefaultCardLevels.all().forEach { level ->
                        db.execSQL(
                            "INSERT OR IGNORE INTO card_organization_levels (organization, levelName, sortOrder, createdAt, updatedAt) VALUES (?, ?, ?, ?, ?)",
                            arrayOf<Any>(
                                level.organization,
                                level.levelName,
                                level.sortOrder,
                                level.createdAt,
                                level.updatedAt
                            )
                        )
                    }
                }
            })
            .build()
    }

    /**
     * 汇率数据源。1.0FL 起接入真实数据源 [xyz.mlxkj.cradwallet.data.currency.ExchangeRateDevProvider]
     * （exchangerate.dev，可在「我的 → 汇率 API 设置」里开关、填 Key、改地址）。
     *
     * **想整体换行情源时只改这一处**。离线兜底仍然保留：[xyz.mlxkj.cradwallet.data.currency.OfflineExchangeRateProvider]
     * 可用于测试或完全离线场景，替换本方法的返回值即可。
     */
    @Provides
    @Singleton
    fun provideExchangeRateProvider(
        settingsStore: xyz.mlxkj.cradwallet.data.currency.FxSettingsStore
    ): xyz.mlxkj.cradwallet.data.currency.ExchangeRateProvider =
        xyz.mlxkj.cradwallet.data.currency.ExchangeRateDevProvider(settingsStore)

    @Provides
    @Singleton
    fun provideCardDao(database: AppDatabase): CardDao {
        return database.cardDao()
    }

    @Provides
    @Singleton
    fun provideCardFaceDao(database: AppDatabase): CardFaceDao = database.cardFaceDao()

    @Provides
    @Singleton
    fun provideCardRepository(
        cardDao: CardDao,
        cardFaceDao: CardFaceDao,
        database: AppDatabase,
        writer: xyz.mlxkj.cradwallet.data.database.EntityWriter,
        creditAccountRepository: CreditAccountRepository
    ): CardRepository {
        return CardRepository(cardDao, cardFaceDao, database.assetDao(), database, writer, creditAccountRepository)
    }

    @Provides
    @Singleton
    fun provideLogoDao(database: AppDatabase): LogoDao {
        return database.logoDao()
    }

    @Provides
    @Singleton
    fun provideLogoRepository(logoDao: LogoDao): LogoRepository {
        return LogoRepository(logoDao)
    }

    @Provides
    @Singleton
    fun provideBankDao(database: AppDatabase): BankDao {
        return database.bankDao()
    }

    @Provides
    @Singleton
    fun provideBankRepository(bankDao: BankDao): BankRepository {
        return BankRepository(bankDao)
    }

    @Provides
    @Singleton
    fun provideCardLevelDao(database: AppDatabase): CardLevelDao {
        return database.cardLevelDao()
    }

    @Provides
    @Singleton
    fun provideCardLevelRepository(cardLevelDao: CardLevelDao): CardLevelRepository {
        return CardLevelRepository(cardLevelDao)
    }

    /** 2.0BA：贷款/投资读写接入。 */
    @Provides
    @Singleton
    fun provideLoanDao(database: AppDatabase): LoanDao = database.loanDao()

    /** 2.0BA：投资读写接入。 */
    @Provides
    @Singleton
    fun provideInvestmentDao(database: AppDatabase): InvestmentDao = database.investmentDao()

    @Provides
    fun provideBankCreditLimitDao(database: AppDatabase) = database.bankCreditLimitDao()

    /**
     * 界面**不要**直接注入 Dao——共享授信的删除必须走墓碑，绕过去会让
     * `(bankCode, currency)` 主键上的旧行与新行相撞。
     */
    @Provides
    @Singleton
    fun provideBankCreditLimitRepository(
        database: AppDatabase,
        writer: xyz.mlxkj.cradwallet.data.database.EntityWriter
    ): xyz.mlxkj.cradwallet.data.repository.BankCreditLimitRepository =
        xyz.mlxkj.cradwallet.data.repository.BankCreditLimitRepository(database, writer)

    /** 2.0BA：贷款仓库。 */
    @Provides
    @Singleton
    fun provideLoanRepository(
        loanDao: LoanDao,
        database: AppDatabase,
        writer: xyz.mlxkj.cradwallet.data.database.EntityWriter
    ): LoanRepository = LoanRepository(loanDao, database, writer)

    /** 2.0BA：投资仓库。 */
    @Provides
    @Singleton
    fun provideInvestmentRepository(
        investmentDao: InvestmentDao,
        database: AppDatabase,
        writer: xyz.mlxkj.cradwallet.data.database.EntityWriter
    ): InvestmentRepository = InvestmentRepository(investmentDao, database, writer)

    @Provides @Singleton
    fun provideCreditCardStatementDao(database: AppDatabase): CreditCardStatementDao =
        database.creditCardStatementDao()

    @Provides @Singleton
    fun provideCreditCardStatementRepository(
        dao: CreditCardStatementDao,
        database: AppDatabase,
        writer: xyz.mlxkj.cradwallet.data.database.EntityWriter,
        assets: xyz.mlxkj.cradwallet.data.repository.AssetRepository
    ) = CreditCardStatementRepository(dao, database, writer, assets)

    /** 2.7：财务日历的自定义资金事项。 */
    @Provides @Singleton
    fun provideFinancialEventDao(database: AppDatabase): FinancialEventDao =
        database.financialEventDao()

    @Provides @Singleton
    fun provideFinancialEventRepository(
        dao: FinancialEventDao,
        database: AppDatabase,
        writer: xyz.mlxkj.cradwallet.data.database.EntityWriter
    ): FinancialEventRepository = FinancialEventRepository(dao, database, writer)

    /** 2.7：信用卡还款流水。 */
    @Provides @Singleton
    fun provideStatementPaymentDao(database: AppDatabase): StatementPaymentDao =
        database.statementPaymentDao()

    @Provides @Singleton
    fun provideFxRepaymentDao(database: AppDatabase) = database.fxRepaymentDao()

    /**
     * 购汇/还款档案四张表必须走仓库写入，让每次删除都落成墓碑。
     */
    @Provides @Singleton
    fun provideFxRepaymentRepository(
        database: AppDatabase,
        writer: xyz.mlxkj.cradwallet.data.database.EntityWriter
    ): xyz.mlxkj.cradwallet.data.repository.FxRepaymentRepository =
        xyz.mlxkj.cradwallet.data.repository.FxRepaymentRepository(database, writer)
}
