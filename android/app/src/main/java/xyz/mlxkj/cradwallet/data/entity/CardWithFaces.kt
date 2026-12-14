package xyz.mlxkj.cradwallet.data.entity

/**
 * 一张**逻辑卡**连同它下面的全部**实体卡面**。
 *
 * 5.0 起 `Card` 上已经没有卡号、卡种、卡组织、卡面这些字段了，它们都在 [CardFace] 上。
 * 但界面上绝大多数地方要展示的都是「这张卡叫什么、尾号多少、长什么样」，
 * 于是每个调用点都要自己取一次卡面——那就会长出 30 份各不相同的取值口径
 * （有的取第一张、有的取最后一张、有的在卡面为空时显示空白）。
 *
 * 这个类型把「逻辑卡 + 它的卡面」绑在一起，并把所有展示口径收在这里，
 * 界面只管读属性，不再自己判断。
 */
data class CardWithFaces(
    val card: Card,
    val faces: List<CardFace> = emptyList()
) {

    /**
     * 主卡面：代表这张逻辑卡展示的那一张。
     *
     * 卡面已按 `sortOrder` 排好序，取第一张即可。**不是**「第一张非副卡」——
     * 万一用户把副卡排到了前面，展示就跟着用户的排序走，不去猜。
     */
    val primaryFace: CardFace? get() = faces.firstOrNull()

    /** 卡种名称。没有任何卡面时退回银行名，绝不返回空串——界面上空白一片最难排查。 */
    val displayName: String
        get() = primaryFace?.cardName?.takeIf { it.isNotBlank() } ?: card.institution

    /** 主卡面尾号；没有卡面时为 null，调用方按需决定显示什么。 */
    val tailNumber: String? get() = primaryFace?.tailNumber

    /** 主卡面的卡组织。没有卡面时为 null。 */
    val organization: CardOrganization? get() = primaryFace?.cardOrganization

    /** 主卡面的等级。 */
    val level: String? get() = primaryFace?.cardLevel

    /** 是否有副卡。 */
    val hasSupplementary: Boolean get() = faces.any { it.isSupplementary }

    /**
     * 套卡的版本标记，如「银联版 / 万事达版」。
     *
     * 只在**同一逻辑卡下有多个非副卡卡面**时才需要——单个卡面写「银联版」是噪音。
     * 每个卡面各返回一个标记，界面按 `face to label` 用。
     */
    val versionLabels: Map<Long, String>
        get() {
            val variants = faces.filter { !it.isSupplementary }
            if (variants.size < 2) return emptyMap()
            return variants.associate { face -> face.id to "${face.cardOrganization.displayName}版" }
        }

    companion object {
        /** 手里只有卡、拿不到卡面时的兜底展示名（例如搜索结果、历史快照缺失）。 */
        fun fallbackName(card: Card): String = card.institution
    }
}

/**
 * 把卡片与按 cardId 分组好的卡面拼起来。
 *
 * 列表页应该先用 `observeFacesOfMany` 一次把卡面查齐再调它，**不要**在循环里逐卡查询。
 */
fun List<Card>.withFaces(facesByCard: Map<Long, List<CardFace>>): List<CardWithFaces> =
    map { CardWithFaces(it, facesByCard[it.id].orEmpty()) }
