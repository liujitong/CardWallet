package xyz.mlxkj.cradwallet.data.amount

import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * CardWallet 的**金额口径**。唯一的钱怎么算的出口，两端共用同一套规则。
 *
 * ## 存储：定点整数（最小货币单位）
 *
 * 数据库里所有金额列都是 `INTEGER`，单位是「该币种的最小计价单位」（分、日元、
 * 科威特第纳尔的千分之一……）。换算倍率是币种代码的纯函数 [scale]：
 *
 * * `CNY / USD / EUR` → 2（1 元 = 100 分）
 * * `JPY / KRW / VND / IDR / LAK / CLP` → 0（没有小数）
 * * `KWD / BHD / JOD / OMR / TND` → 3
 *
 * 为什么不用 `REAL`：二进制浮点存不了 0.1，`22.01 + 167.82`
 * 这类加法在浮点下是「碰巧对」的，攒够几十笔就开始差 1 分。定点整数把误差从
 * 算术里彻底拿掉——**累加在整数上做，永远精确**。
 *
 * ## 未知：null
 *
 * `null` 表示**金额未知**，绝不等于 0。任何汇总只要含一个未知分量，结果就是未知
 * （[sumOrNull] 返回 `null`），不允许用 0 顶上冒充已确认。
 *
 * ## 折算：显式汇率 + HALF_UP
 *
 * 不同币种**永不相加**。要合并必须显式给出汇率，折算在 `BigDecimal` 上做，
 * 最后按目标币种精度 [HALF_UP] 舍入。缺汇率就是缺，不猜、不回退 1:1、不用旧价。
 *
 * ## 信用卡欠款
 *
 * 沿用既有口径：**正数存储、负数展示**。数据库里的 1234.56 表示「欠 1234.56」。
 */
object Amount {

    /** 三位小数币种的例外表；其余一律 2 位。 */
    private val SCALE_3 = setOf("KWD", "BHD", "JOD", "OMR", "TND")

    /**
     * 该币种的最小计价单位倍率：`minor = major * 10^scale`。
     *
     * 目录里没有的币种按 2 位处理（ISO 4217 的绝大多数），并保留原样代码不猜测。
     */
    fun scale(currency: String): Int {
        val code = CurrencyCatalog.normalize(currency)
        if (code in SCALE_3) return 3
        return CurrencyCatalog.decimalsOf(code)
    }

    /**
     * 最小单位 → 主单位（`1234` CNY → `12.34`）。只用于展示与表单回填。
     *
     * **必须 `movePointLeft` 而不是只 `setScale`**：`setScale` 只改小数位数、不移动
     * 小数点，`120000.setScale(2)` 是 `120000.00` 而不是 `1200.00`——
     * 漏掉这一步会让界面把 ¥1200 显示成 ¥120000（写这个的时候真的漏了，
     * 是 `AmountTest` 抓出来的）。
     */
    fun toMajor(minor: Long, currency: String): BigDecimal =
        BigDecimal.valueOf(minor).movePointLeft(scale(currency)).setScale(scale(currency))

    /**
     * 主单位 → 最小单位，按 [scale] 做 HALF_UP。表单输入走这一条。
     *
     * 溢出不返回 0、也不静默截断，而是抛 [IllegalArgumentException]：金额列是 64 位
     * 整数，`Long.MAX_VALUE` 在两位小数币种上只到约 9.2e16 元。用户手滑多打十几个 0
     * 时，`longValueExact()` 原本会抛 `ArithmeticException`（英文栈信息），
     * 界面上就成了一句看不懂的崩溃提示；这里换成一句能读懂的话，且与「输入非法」
     * 同一个异常类型，调用方的 `runCatching` 不用区分两种情况。
     */
    fun fromMajor(major: BigDecimal, currency: String): Long {
        val scale = scale(currency)
        return try {
            major.setScale(scale, RoundingMode.HALF_UP)
                .movePointRight(scale)
                .longValueExact()
        } catch (e: ArithmeticException) {
            throw IllegalArgumentException("金额超出可记录范围，请检查输入", e)
        }
    }

    /** 主单位字符串 → 最小单位。空串与非法值返回 `null`（= 未知），不抛。 */
    fun parse(text: String?, currency: String): Long? {
        val t = text?.trim()?.replace(",", "").orEmpty()
        if (t.isEmpty()) return null
        return runCatching { fromMajor(BigDecimal(t), currency) }.getOrNull()
    }

    /** 最小单位 → 主单位字符串（不带币种符号），未知返回空串。 */
    fun toPlainString(minor: Long?, currency: String): String =
        if (minor == null) "" else toMajor(minor, currency).toPlainString()

    /**
     * 展示用格式化：`￥12.34` / `¥2,860`（日元无小数、带千分位）。
     * 未知金额返回 [unknownLabel]，绝不显示成 0。
     */
    fun format(minor: Long?, currency: String, unknownLabel: String = "未知"): String {
        if (minor == null) return unknownLabel
        val sign = if (minor < 0) "-" else ""
        val v = toMajor(kotlin.math.abs(minor), currency)
        val grouped = buildString {
            val plain = v.toPlainString()
            val dot = plain.indexOf('.')
            val intPart = if (dot < 0) plain else plain.substring(0, dot)
            val frac = if (dot < 0) "" else plain.substring(dot)
            intPart.reversed().chunked(3).joinToString(",").reversed().let { append(it) }
            append(frac)
        }
        val symbol = CurrencyCatalog.find(currency)?.symbol ?: ""
        return "$sign$symbol$grouped"
    }

    /**
     * 同币种求和。**含任何未知分量就整体未知**（返回 `null`），不做「把 null 当 0」。
     */
    fun sumOrNull(values: Iterable<Long?>): Long? {
        var total = 0L
        var seen = false
        for (v in values) {
            if (v == null) return null
            total += v
            seen = true
        }
        return if (seen) total else 0L
    }

    /**
     * 已知部分求和 + 是否含未知分量。汇总展示要同时给出两个数，
     * 这样界面才可能写「已知 ¥1,234 + 1 笔未知」而不是把未知当 0 凑出一个假的合计。
     */
    fun sumKnown(values: Iterable<Long?>): Sum {
        var total = 0L
        var unknown = 0
        for (v in values) if (v == null) unknown++ else total += v
        return Sum(total, unknown)
    }

    data class Sum(val known: Long, val unknownCount: Int) {
        /** 全部分量都已知时才有意义的合计。 */
        fun exactOrNull(): Long? = if (unknownCount == 0) known else null
    }

    /**
     * 显式汇率折算：`rate` 语义为「1 单位 [from] = rate 单位 [to]」。
     * 在 `BigDecimal` 上算完按目标币种精度 HALF_UP 舍入。
     */
    fun convert(minor: Long, from: String, to: String, rate: BigDecimal): Long {
        if (from == to) return minor
        return toMajor(minor, from)
            .multiply(rate)
            .setScale(scale(to), RoundingMode.HALF_UP)
            .movePointRight(scale(to))
            .longValueExact()
    }

    /**
     * 按 [ratio] 拆分（账户拆分用），保证 `split(a+b) == split(a) + split(b)` 之外
     * 还保证**各份之和恰好等于原值**：余数补给第一份，绝不丢失或凭空多出。
     */
    fun split(minor: Long, weights: List<Long>): List<Long> {
        val total = weights.sum()
        if (total == 0L) return weights.map { 0L }
        val parts = weights.map { minor * it / total }
        var rest = minor - parts.sum()
        val out = parts.toMutableList()
        var i = 0
        while (rest != 0L) {
            val d = if (rest > 0) 1L else -1L
            out[i % out.size] += d
            rest -= d
            i++
        }
        return out
    }
}
