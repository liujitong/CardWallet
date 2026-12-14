package xyz.mlxkj.cradwallet.data.currency

/**
 * 一种货币的静态元数据。ISO 4217 代码是唯一标识，中文名只用于展示。
 *
 * @param decimals 该币种的最小计价小数位。日元、韩元等为 0，科威特第纳尔等为 3；
 *   仅用于展示层格式化，不参与金额存储（金额一律按 Double 原值保存）。
 */
data class CurrencyInfo(
    val code: String,
    val chineseName: String,
    val symbol: String,
    val decimals: Int = 2
)

/**
 * ISO 4217 币种目录：把 `CNY` 翻成「人民币」、`JPY` 翻成「日元」。
 *
 * 设计约束：
 * - **不猜测**。目录里没有的代码一律按「未知币种」展示并原样保留代码，
 *   绝不用近似币种或 1:1 汇率顶替。
 * - 目录只覆盖全球主流币种，用户仍可在卡片编辑页手输其他 ISO 代码，
 *   金额、汇总、套卡合并都不依赖本目录，只有展示会退化。
 * - [MAJOR] 的顺序即选择器里的排序，常用的放前面。
 */
object CurrencyCatalog {

    /** 三个大写字母即合法的 ISO 4217 代码形态（不校验是否真实存在）。 */
    private val CODE_PATTERN = Regex("^[A-Z]{3}$")

    val MAJOR: List<CurrencyInfo> = listOf(
        // ─── 常用 ───
        CurrencyInfo("CNY", "人民币", "￥"),
        CurrencyInfo("USD", "美元", "$"),
        CurrencyInfo("EUR", "欧元", "€"),
        CurrencyInfo("JPY", "日元", "¥", 0),
        CurrencyInfo("GBP", "英镑", "£"),
        CurrencyInfo("HKD", "港元", "HK$"),
        CurrencyInfo("MOP", "澳门元", "MOP$"),
        CurrencyInfo("TWD", "新台币", "NT$"),
        CurrencyInfo("SGD", "新加坡元", "S$"),
        CurrencyInfo("KRW", "韩元", "₩", 0),
        CurrencyInfo("THB", "泰铢", "฿"),
        CurrencyInfo("MYR", "马来西亚林吉特", "RM"),
        CurrencyInfo("AUD", "澳大利亚元", "A$"),
        CurrencyInfo("CAD", "加拿大元", "C$"),
        CurrencyInfo("NZD", "新西兰元", "NZ$"),
        CurrencyInfo("CHF", "瑞士法郎", "CHF"),
        // ─── 亚洲其他 ───
        CurrencyInfo("IDR", "印尼盾", "Rp", 0),
        CurrencyInfo("PHP", "菲律宾比索", "₱"),
        CurrencyInfo("VND", "越南盾", "₫", 0),
        CurrencyInfo("INR", "印度卢比", "₹"),
        CurrencyInfo("PKR", "巴基斯坦卢比", "₨"),
        CurrencyInfo("BDT", "孟加拉塔卡", "৳"),
        CurrencyInfo("LKR", "斯里兰卡卢比", "Rs"),
        CurrencyInfo("NPR", "尼泊尔卢比", "Rs"),
        CurrencyInfo("KHR", "柬埔寨瑞尔", "៛"),
        CurrencyInfo("MMK", "缅甸元", "K"),
        CurrencyInfo("LAK", "老挝基普", "₭", 0),
        CurrencyInfo("MNT", "蒙古图格里克", "₮", 0),
        CurrencyInfo("KZT", "哈萨克斯坦坚戈", "₸"),
        // ─── 中东 / 非洲 ───
        CurrencyInfo("AED", "阿联酋迪拉姆", "د.إ"),
        CurrencyInfo("SAR", "沙特里亚尔", "﷼"),
        CurrencyInfo("QAR", "卡塔尔里亚尔", "﷼"),
        CurrencyInfo("KWD", "科威特第纳尔", "د.ك", 3),
        CurrencyInfo("BHD", "巴林第纳尔", "د.ب", 3),
        CurrencyInfo("OMR", "阿曼里亚尔", "﷼", 3),
        CurrencyInfo("JOD", "约旦第纳尔", "د.ا", 3),
        CurrencyInfo("ILS", "以色列新谢克尔", "₪"),
        CurrencyInfo("TRY", "土耳其里拉", "₺"),
        CurrencyInfo("EGP", "埃及镑", "E£"),
        CurrencyInfo("ZAR", "南非兰特", "R"),
        CurrencyInfo("NGN", "尼日利亚奈拉", "₦"),
        CurrencyInfo("KES", "肯尼亚先令", "KSh"),
        // ─── 欧洲其他 ───
        CurrencyInfo("RUB", "俄罗斯卢布", "₽"),
        CurrencyInfo("SEK", "瑞典克朗", "kr"),
        CurrencyInfo("NOK", "挪威克朗", "kr"),
        CurrencyInfo("DKK", "丹麦克朗", "kr"),
        CurrencyInfo("PLN", "波兰兹罗提", "zł"),
        CurrencyInfo("CZK", "捷克克朗", "Kč"),
        CurrencyInfo("HUF", "匈牙利福林", "Ft"),
        CurrencyInfo("RON", "罗马尼亚列伊", "lei"),
        CurrencyInfo("BGN", "保加利亚列弗", "лв"),
        CurrencyInfo("UAH", "乌克兰格里夫纳", "₴", 2),
        CurrencyInfo("ISK", "冰岛克朗", "kr", 0),
        // ─── 美洲 ───
        CurrencyInfo("BRL", "巴西雷亚尔", "R$"),
        CurrencyInfo("MXN", "墨西哥比索", "MX$"),
        CurrencyInfo("ARS", "阿根廷比索", "$"),
        CurrencyInfo("CLP", "智利比索", "$", 0),
        CurrencyInfo("COP", "哥伦比亚比索", "$", 0),
        CurrencyInfo("PEN", "秘鲁索尔", "S/")
    )

    private val byCode: Map<String, CurrencyInfo> = MAJOR.associateBy { it.code }

    /** 选择器用的顺序（去重后）。 */
    val codes: List<String> = MAJOR.map { it.code }

    fun normalize(raw: String?): String = raw?.trim()?.uppercase().orEmpty()

    /** 是否是「代码形态」合法（三个大写字母），不代表真实存在。 */
    fun isCodeShaped(raw: String?): Boolean = CODE_PATTERN.matches(normalize(raw))

    fun find(raw: String?): CurrencyInfo? = byCode[normalize(raw)]

    /** 目录里是否收录。用于选择器打勾与「未知币种」提示。 */
    fun contains(raw: String?): Boolean = byCode.containsKey(normalize(raw))

    /** 中文名称；目录里没有就明确说明未知，不猜测。 */
    fun chineseName(raw: String?): String {
        val code = normalize(raw)
        if (code.isEmpty()) return "未设置币种"
        return byCode[code]?.chineseName ?: "未知币种"
    }

    /** 普通界面只展示本地化名称，如「人民币」「美元」；未知币种保留代码。 */
    fun label(raw: String?): String {
        val code = normalize(raw)
        if (code.isEmpty()) return "未设置币种"
        val info = byCode[code] ?: return code
        return info.chineseName
    }

    /** 选择器里的一行文案，如 `人民币（CNY）`。 */
    fun pickerLabel(info: CurrencyInfo): String = "${info.chineseName}（${info.code}）"

    /** 小数位；未知币种按 2 位处理。 */
    fun decimalsOf(raw: String?): Int = find(raw)?.decimals ?: 2
}
