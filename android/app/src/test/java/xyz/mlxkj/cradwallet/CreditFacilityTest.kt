package xyz.mlxkj.cradwallet

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.mlxkj.cradwallet.data.currency.ExchangeRateProvider
import xyz.mlxkj.cradwallet.data.currency.ExchangeRateRepository
import xyz.mlxkj.cradwallet.data.currency.RateQuote
import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.data.entity.BankCreditLimit
import xyz.mlxkj.cradwallet.data.entity.FinancialAccount
import xyz.mlxkj.cradwallet.ui.asset.AssetRow
import xyz.mlxkj.cradwallet.ui.asset.BankAssets
import xyz.mlxkj.cradwallet.ui.asset.buildCreditFacilities
import xyz.mlxkj.cradwallet.ui.asset.buildCreditFacilitiesByCode
import xyz.mlxkj.cradwallet.ui.asset.usedInCurrency
import java.math.BigDecimal
import java.time.LocalDate

/**
 * 银行授信 / 负债率的计算规则（「基础资料与服务 → 银行授信额度」用这套代码）。
 *
 * 这里锁死的关键不变量：
 * 1. **币种之间不折算、不合并**： `[buildCreditFacilities]` 按币种分组返回，
 *    没有任何一条路径把 CNY 与 JPY 加到一起。
 * 2. **汇率一律不许猜**：缺今日汇率时 `complete = false`，已用额度保持**已算出的
 *    部分**但界面必须标记算不全；绝不按 1:1 顶替。
 * 3. **负债率在「算不出来」时是 null，不是 0%**：额度为 0 / 没配额 / 缺汇率，
 *    三者都表示未知。
 * 4. **金额只从头寸来**，并且只认「已确认且非未知」的 [AccountPosition.TYPE_DEBT]
 *    与 [AccountPosition.TYPE_LOAN_PRINCIPAL]。
 */
class CreditFacilityTest {

    private val today = LocalDate.now()

    /** 元 → 分。金额一律最小货币单位整数。 */
    private fun yuan(v: Long): Long = v * 100

    private fun account(id: Long, code: String, name: String, base: String = "CNY") = FinancialAccount(
        id = id,
        institutionCode = code,
        institutionName = name,
        name = "${name}个人消费账户",
        accountType = FinancialAccount.TYPE_CREDIT,
        baseCurrency = base
    )

    private fun position(
        accountId: Long,
        currency: String,
        amountMinor: Long?,
        type: String = AccountPosition.TYPE_DEBT,
        confirmed: Boolean = true
    ) = AccountPosition(
        accountId = accountId,
        positionType = type,
        currency = currency,
        amountMinor = amountMinor,
        confirmed = confirmed
    )

    private fun row(
        fin: FinancialAccount,
        position: AccountPosition,
        cardId: Long = 1L
    ) = AssetRow(
        position = position,
        fin = fin,
        ownerCardId = cardId,
        cardIds = listOf(cardId),
        baseCurrency = fin.baseCurrency
    )

    /** 固定汇率数据源：`JPY→CNY = 0.05`、`USD→CNY = 7.0`。 */
    private fun rates(vararg pairs: Pair<String, Double>): ExchangeRateRepository {
        val map = pairs.toMap()
        val provider = object : ExchangeRateProvider {
            override val id = "test"
            override suspend fun rate(from: String, to: String, asOf: LocalDate): RateQuote? {
                if (from == to) return RateQuote(from, to, 1.0, asOf, id)
                val pair = map["$from->$to"]
                    ?: map["$to->$from"]?.let { 1.0 / it }
                    ?: return null
                return RateQuote(from, to, pair, asOf, id)
            }
            override suspend fun rateSeries(from: String, to: String, days: Int, endOn: LocalDate) =
                emptyList<RateQuote>()
        }
        return ExchangeRateRepository(provider)
    }

    /** 一个什么都不给的数据源，用来验证「缺汇率就说缺」而不是 1:1。 */
    private val offline: ExchangeRateRepository = ExchangeRateRepository(object : ExchangeRateProvider {
        override val id = "offline"
        override suspend fun rate(from: String, to: String, asOf: LocalDate): RateQuote? = null
        override suspend fun rateSeries(from: String, to: String, days: Int, endOn: LocalDate) =
            emptyList<RateQuote>()
    })

    private fun limit(
        code: String,
        name: String,
        currency: String,
        yuanValue: Long
    ) = BankCreditLimit(
        bankCode = code,
        bankName = name,
        currency = currency,
        amountMinor = xyz.mlxkj.cradwallet.data.amount.Amount.fromMajor(
            BigDecimal.valueOf(yuanValue), currency
        )
    )

    // ─── 已用额度 ───

    @Test fun usedAmountSumsConfirmedDebtsInSameCurrency() = runBlocking {
        val fin = account(1, "CMB", "招商银行")
        val rows = listOf(
            row(fin, position(1, "CNY", yuan(1200))),
            row(fin, position(1, "CNY", yuan(800), type = AccountPosition.TYPE_LOAN_PRINCIPAL))
        )
        val (used, complete) = usedInCurrency("CNY", rows, offline)
        assertTrue("同币种不需要汇率", complete)
        assertEquals(0, BigDecimal("2000.00").compareTo(used))
    }

    @Test fun unknownAndUnconfirmedAmountsAreNotCountedAsZero() = runBlocking {
        val fin = account(1, "CMB", "招商银行")
        val rows = listOf(
            row(fin, position(1, "CNY", yuan(500))),
            row(fin, position(1, "CNY", null)),
            row(fin, position(1, "CNY", yuan(700), confirmed = false)),
            row(fin, position(1, "CNY", yuan(300), type = AccountPosition.TYPE_DEPOSIT))
        )
        val (used, complete) = usedInCurrency("CNY", rows, offline)
        assertEquals("未知与未确认都不许当 0 计入，存款也不是欠款",
            0, BigDecimal("500.00").compareTo(used))
        assertTrue(complete)
    }

    @Test fun foreignDebtIsConvertedWithTodayRate() = runBlocking {
        val fin = account(1, "BOC", "中国银行")
        val rows = listOf(row(fin, position(1, "JPY", 2900L)))
        val repo = rates("JPY->CNY" to 0.05)
        val (used, complete) = usedInCurrency("CNY", rows, repo)
        assertTrue(complete)
        assertEquals(0, BigDecimal("145.00").compareTo(used))
    }

    @Test fun missingRateMarksUsageIncompleteInsteadOfGuessing() = runBlocking {
        val fin = account(1, "BOC", "中国银行")
        val rows = listOf(
            row(fin, position(1, "CNY", yuan(100))),
            row(fin, position(1, "JPY", 2900L))
        )
        val (used, complete) = usedInCurrency("CNY", rows, offline)
        assertFalse("缺今日汇率必须标记为算不全", complete)
        assertEquals("缺的那部分不许按 1:1 顶替（2900 JPY 不能算成 ¥2900）",
            0, BigDecimal("100.00").compareTo(used))
    }

    // ─── 按币种分组 / 负债率 ───

    @Test fun eachCurrencyStaysItsOwnGroup() = runBlocking {
        val cmb = limit("CMB", "招商银行", "CNY", 50_000)
        val boc = limit("BOC", "中国银行", "USD", 10_000)
        val groups = buildCreditFacilitiesByCode(
            listOf(cmb, boc),
            mapOf("CMB" to emptyList(), "BOC" to emptyList()),
            offline
        )
        assertEquals("CNY 与 USD 必须各自成组，不许合并", listOf("CNY", "USD"), groups.map { it.currency })
        val cny = groups.first()
        assertEquals(0, BigDecimal("50000.00").compareTo(cny.limit))
    }

    @Test fun limitAmountComesFromMinorUnitsNotADoubleRoundTrip() = runBlocking {
        val rows = buildCreditFacilitiesByCode(
            listOf(limit("CMB", "招商银行", "CNY", 1_200)),
            emptyMap(),
            offline
        )
        val stored = rows.single().rows.single()
        // Amount.toMajor 必须 movePointLeft：120000 分 = ¥1200，不是 ¥120000。
        assertEquals(0, BigDecimal("1200.00").compareTo(stored.limit))
    }

    @Test fun rowsAreMatchedByInstitutionCodeEvenWhenNamesDrift() = runBlocking {
        val fin = account(7, "CMB", "招商银行")
        val row = row(fin, position(7, "CNY", yuan(3_200)))
        // 额度行上的名字是建档时的快照，改成别的也不该失配。
        val l = limit("CMB", "招行（旧名）", "CNY", 50_000)
        val groups = buildCreditFacilitiesByCode(listOf(l), mapOf("CMB" to listOf(row)), offline)
        val usage = groups.single().rows.single()
        assertEquals(0, BigDecimal("3200.00").compareTo(usage.used))
        assertEquals(0.064f, usage.ratio!!, 1e-6f)
    }

    @Test fun ratioIsNullWhenLimitIsZeroOrUsageIncomplete() = runBlocking {
        val fin = account(7, "CMB", "招商银行")
        val withDebt = listOf(row(fin, position(7, "CNY", yuan(500))))

        val zero = buildCreditFacilitiesByCode(
            listOf(limit("CMB", "招商银行", "CNY", 0)), withDebt.let { mapOf("CMB" to it) }, offline
        ).single().rows.single()
        assertNull("授信为 0 时负债率是未知，不是 0%", zero.ratio)

        val incomplete = buildCreditFacilitiesByCode(
            listOf(limit("CMB", "招商银行", "CNY", 10_000)),
            mapOf("CMB" to withDebt + row(fin, position(7, "JPY", 29_000L))),
            offline
        ).single()
        assertNull("缺汇率时整体也算不出来", incomplete.rows.single().ratio)
        assertNull(incomplete.ratio)
    }

    @Test fun currencyGroupRatioUsesSumsOfAllBanks() = runBlocking {
        val cmb = account(7, "CMB", "招商银行")
        val boc = account(9, "BOC", "中国银行")
        val groups = buildCreditFacilitiesByCode(
            listOf(
                limit("CMB", "招商银行", "CNY", 50_000),
                limit("BOC", "中国银行", "CNY", 50_000)
            ),
            mapOf(
                "CMB" to listOf(row(cmb, position(7, "CNY", yuan(5_000)))),
                "BOC" to listOf(row(boc, position(9, "CNY", yuan(15_000))))
            ),
            offline
        )
        val group = groups.single()
        assertEquals(0, BigDecimal("100000.00").compareTo(group.limit))
        assertEquals(0, BigDecimal("20000.00").compareTo(group.used))
        assertEquals(0.2f, group.ratio!!, 1e-6f)
        assertTrue(group.complete)
    }

    /** 资产页那一条路径按**银行名**匹配，行为必须与按代码匹配的那条一致。 */
    @Test fun namedVariantMatchesByBankName() = runBlocking {
        val fin = account(7, "CMB", "招商银行")
        val banks = listOf(
            BankAssets("招商银行", emptyList())
        )
        val groups = buildCreditFacilities(
            listOf(limit("CMB", "招商银行", "CNY", 20_000)),
            banks,
            offline
        )
        assertEquals(1, groups.size)
        assertEquals("CNY", groups.single().currency)
        // BankAssets 自带的行优先用于算已用：这里没有行，used 为 0 且算得完整。
        assertEquals(0, BigDecimal.ZERO.compareTo(groups.single().used))
        assertTrue(groups.single().complete)

        val withRows = buildCreditFacilities(
            listOf(limit("CMB", "招商银行", "CNY", 20_000)),
            listOf(BankAssets("招商银行", emptyList()).copy(groups = emptyList())),
            offline
        )
        assertEquals("换成空组也照样出一块，只是没有明细行", 1, withRows.size)
    }
}
