package xyz.mlxkj.cradwallet.data.currency

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 一次汇率报价：1 单位 [base] 折合 [rate] 单位 [quote]。
 *
 * [source] 用于界面标注数据来源（如 `identity` / `offline` / 未来的 `ecb`、`exchangerate.host`），
 * 便于排查「为什么这个数字这么奇怪」。
 */
data class RateQuote(
    val base: String,
    val quote: String,
    val rate: Double,
    val asOf: LocalDate,
    val source: String
) {
    /** 只有有限正数才算有效报价；0、负数、NaN、Infinity 一律视为无效。 */
    val valid: Boolean get() = rate.isFinite() && rate > 0.0
}

/**
 * 外币折算结果。**刻意做成密封类型**：拿不到汇率时必须显式表现为「未知」，
 * 而不是悄悄按 1:1 或某个默认值算出错误数字写进汇总。
 */
sealed interface ConversionResult {
    data class Success(val amount: BigDecimal, val quote: RateQuote) : ConversionResult

    /** 缺少 [from] → [to] 的汇率（1.0FK 阶段默认实现必定走这里，除非两币种相同）。 */
    data class MissingRate(val from: String, val to: String, val asOf: LocalDate) : ConversionResult

    /** 原始金额本身就是待配置或异常值，无从换算。 */
    data class InvalidAmount(val amount: Double?) : ConversionResult
}

/** 时间窗口，用于「近 N 日最佳汇率」。 */
enum class RateWindow(val days: Int) {
    LAST_7_DAYS(7),
    LAST_30_DAYS(30)
}

/**
 * 区间拉取的结果。
 *
 * **必须区分「失败」与「区间内没有数据」**：
 * - [Failure] 表示请求本身没成功（断网、超额、服务端错误），稍后应当重试；
 * - [Success] 且列表为空表示接口正常应答，但这段区间没有数据（外汇周末休市、
 *   该货币对不被支持）。这种情况重试多少次也不会有数据，覆盖进度应当直接推到今天，
 *   否则每个周末都会变成无限重试。
 */
sealed interface RateSeriesResult {
    data class Success(val quotes: List<RateQuote>) : RateSeriesResult

    /**
     * @param unsupported 该币种**永久**不被数据源支持（接口返回 `invalid_pair`）。
     *   实测 TWD / MOP / MNT / KZT 都是这种，而它们在 [CurrencyCatalog] 里是可选项。
     *
     *   这类失败必须与「这次网络不好」分开：重试多少次都一样，而且**不能计入失败**——
     *   否则用户只要有新台币账户，汇率页就会永远显示红色「同步失败」。
     */
    data class Failure(val reason: String, val unsupported: Boolean = false) : RateSeriesResult
}

/**
 * 汇率数据源抽象。**这是未来接真实汇率 API 的唯一入口**。
 *
 * 实现约定：
 * - 取不到数据返回 `null` / 空列表，不要抛异常、不要编造数值。
 * - [rateSeries] 必须按日期升序、按天去重，供窗口统计直接使用。
 * - 实现方自行负责缓存与限流；[ExchangeRateRepository] 只做薄薄一层进程内缓存。
 */
interface ExchangeRateProvider {
    /** 数据源标识，会写进 [RateQuote.source]。 */
    val id: String

    /**
     * 配置指纹：任何会改变请求结果的配置（开关、API Key、接口地址）变化时都应随之改变。
     * [ExchangeRateRepository] 把它并入缓存键，配置一变旧缓存自然失效，不需要额外的失效通知。
     * 默认等于 [id]，离线实现无需关心。
     */
    val configToken: String get() = id

    /** 取 [asOf] 当天 [from] → [to] 的汇率；无数据返回 null。 */
    suspend fun rate(from: String, to: String, asOf: LocalDate): RateQuote?

    /** 取截止 [endOn]（含）的最近 [days] 天汇率序列；无数据返回空列表。 */
    suspend fun rateSeries(from: String, to: String, days: Int, endOn: LocalDate): List<RateQuote>

    /**
     * 拉取 `[start, end]` 闭区间的日汇率序列，供本地缓存按需补齐。
     *
     * 默认实现直接复用 [rateSeries]，因此老实现与测试替身无需改动；
     * 真实数据源应覆写它以区分「请求失败」与「区间无数据」（见 [RateSeriesResult]）。
     */
    suspend fun series(from: String, to: String, start: LocalDate, end: LocalDate): RateSeriesResult {
        val days = (ChronoUnit.DAYS.between(start, end) + 1).toInt().coerceAtLeast(1)
        return RateSeriesResult.Success(rateSeries(from, to, days, end))
    }
}

/**
 * 1.0FK 默认实现：**不联网**。
 *
 * 只承认「同币种 1:1」这一种平凡情况，其余一律返回 null，让上层显示「未知」。
 * 这样既不会因为猜汇率而算错钱，也把「换个实现类就接上真实行情」这件事留在了
 * `DatabaseModule.provideExchangeRateProvider()` 这一处。
 */
class OfflineExchangeRateProvider : ExchangeRateProvider {
    override val id: String = "offline"

    override suspend fun rate(from: String, to: String, asOf: LocalDate): RateQuote? {
        val f = CurrencyCatalog.normalize(from)
        val t = CurrencyCatalog.normalize(to)
        if (f.isEmpty() || t.isEmpty() || f != t) return null
        return RateQuote(f, t, 1.0, asOf, id)
    }

    override suspend fun rateSeries(from: String, to: String, days: Int, endOn: LocalDate): List<RateQuote> =
        emptyList()
}

/**
 * 某个窗口内的汇率统计，是「近 7 日最佳 / 近 30 日最佳」的落点。
 *
 * 「最佳」在不同业务下方向相反（还款省汇希望 [lowest]，入账多得希望 [highest]），
 * 所以这里两个极值都给，由调用方按场景选，避免把语义写死。
 */
data class RateWindowStats(
    val window: RateWindow,
    val from: String,
    val to: String,
    val samples: List<RateQuote>
) {
    val count: Int get() = samples.size
    val highest: RateQuote? get() = samples.filter { it.valid }.maxByOrNull { it.rate }
    val lowest: RateQuote? get() = samples.filter { it.valid }.minByOrNull { it.rate }
    val average: Double
        get() {
            val valid = samples.filter { it.valid }
            return if (valid.isEmpty()) Double.NaN else valid.sumOf { it.rate } / valid.size
        }

    fun extreme(preferHigherRate: Boolean): RateQuote? = if (preferHigherRate) highest else lowest
}

/** 纯换算工具：不依赖 Android、不联网，可单测。 */
object Fx {

    /** 按币种最小计价单位四舍五入（人民币 2 位、日元 0 位、第纳尔 3 位）。 */
    fun roundToCurrency(amount: BigDecimal, code: String): BigDecimal =
        amount.setScale(CurrencyCatalog.decimalsOf(code), RoundingMode.HALF_UP)

    /**
     * 把 [amount] 从 [from] 折算到 [to]。
     *
     * - 同币种直接返回原值（不依赖任何报价）。
     * - 报价缺失、币种不匹配、报价非法 → [ConversionResult.MissingRate]，**绝不猜**。
     * - [amount] 为 null / 非有限值 → [ConversionResult.InvalidAmount]。
     */
    fun convert(amount: Double?, from: String, to: String, quote: RateQuote?, asOf: LocalDate): ConversionResult {
        if (amount == null || !amount.isFinite()) return ConversionResult.InvalidAmount(amount)
        val f = CurrencyCatalog.normalize(from)
        val t = CurrencyCatalog.normalize(to)
        if (f.isEmpty() || t.isEmpty()) return ConversionResult.MissingRate(f, t, asOf)
        if (f == t) {
            return ConversionResult.Success(
                BigDecimal.valueOf(amount),
                RateQuote(f, t, 1.0, asOf, "identity")
            )
        }
        if (quote == null || !quote.valid || quote.base != f || quote.quote != t) {
            return ConversionResult.MissingRate(f, t, asOf)
        }
        return ConversionResult.Success(
            // 跨币种换算按目标币种法定最小单位入账式展示：人民币到分、日元到元等。
            roundToCurrency(BigDecimal.valueOf(amount).multiply(BigDecimal.valueOf(quote.rate)), t),
            quote
        )
    }
}

/**
 * 汇率仓库：进程内内存 + 统一换算入口。
 *
 * 1.3 起汇率**不落库**：读取顺序只有「内存 → 真实数据源」。原来的本地持久化历史层
 * （`FxRateHistory` / `FxRateCache`，落 `fx_rates` / `fx_pair_states`）随 schema v2
 * 一起删除，理由很直接——那两份表是缓存，而缓存的代价是「用户会把三天前的汇率
 * 当成今天的用」。现在拿不到就是拿不到，界面明说缺汇率，绝不拿旧值冒充。
 *
 * 这一切都**不参与任何金额写入**：外币折算只影响展示，换数据源不会改变已保存的
 * 欠款/余额，也不会影响套卡合并的取最高规则。
 *
 * 内存层按「币种对 + 日期 + 配置指纹」缓存，因此同一配置下同一天只问一次数据源，
 * 配置一变旧缓存自然失效，不需要额外的失效通知。
 */
@Singleton
class ExchangeRateRepository @Inject constructor(
    private val provider: ExchangeRateProvider
) {
    private val cache = ConcurrentHashMap<String, RateQuote>()

    val providerId: String get() = provider.id

    private fun key(from: String, to: String, asOf: LocalDate) =
        "$from->$to@$asOf#${provider.configToken}"

    suspend fun rate(from: String, to: String, asOf: LocalDate = LocalDate.now()): RateQuote? {
        val f = CurrencyCatalog.normalize(from)
        val t = CurrencyCatalog.normalize(to)
        if (f.isEmpty() || t.isEmpty()) return null
        if (f == t) return RateQuote(f, t, 1.0, asOf, "identity")

        val k = key(f, t, asOf)
        cache[k]?.let { return it }
        return provider.rate(f, t, asOf)?.also { cache[k] = it }
    }

    /** 折算到本位币；拿不到汇率时返回 [ConversionResult.MissingRate]。 */
    suspend fun convertToBase(
        amount: Double?,
        from: String,
        base: String,
        asOf: LocalDate = LocalDate.now()
    ): ConversionResult = Fx.convert(amount, from, base, rate(from, base, asOf), asOf)

    /**
     * 近 N 日汇率统计；**每次都实时拉**，不再有本地历史兜底。
     *
     * 数据源确实没有历史序列时 [RateWindowStats.samples] 为空——界面据此显示
     * 「暂无历史数据」，而不是编一个数出来。样本不足时由界面用样本数门槛把关
     * （见 `FxRepaymentViewModel` 的近 7/30 日结论），绝不拿几天冒充一个月。
     */
    suspend fun windowStats(
        from: String,
        to: String,
        window: RateWindow,
        endOn: LocalDate = LocalDate.now()
    ): RateWindowStats {
        val f = CurrencyCatalog.normalize(from)
        val t = CurrencyCatalog.normalize(to)
        if (f.isEmpty() || t.isEmpty() || f == t) return RateWindowStats(window, f, t, emptyList())

        val list = provider.rateSeries(f, t, window.days, endOn)
            .filter { it.valid && it.base == f && it.quote == t }
        return RateWindowStats(
            window,
            f,
            t,
            list.distinctBy { it.asOf }.sortedBy { it.asOf }
        )
    }
}
