package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.mlxkj.cradwallet.data.DefaultBanks
import java.io.File

/**
 * 默认银行标识的回归测试。
 *
 * 背景：工行横板标识一度使用 `viewBox="0 0 1024 1024"` 的正方形画布，
 * 而图形本身只占中间一条约 7.6:1 的横带。界面按固定高度 + ContentScale.Fit
 * 渲染，会先按画布等比缩放，结果横板 Logo 被压成很小的一条，几乎看不见。
 *
 * 这里锁住两条不变式：
 * 1. 每个默认银行的横板标识都必须是明显的横向比例（画布留白会直接缩小显示尺寸）；
 * 2. 写入数据库的工行横板标识（assets 文件）本身必须紧贴内容。
 */
class DefaultBankLogoTest {

    /** 与 DatabaseModule 建库/更新时读取的是同一个文件。 */
    private fun icbcHorizontalAsset(): String {
        val file = File("src/main/assets/icbc_horizontal.svg")
        assertTrue("找不到工行横板标识资源：${file.absolutePath}", file.exists())
        return file.readText()
    }

    private fun cdbHorizontalAsset() = File("src/main/assets/cdb_horizontal.svg").readText()
    private fun cdbSmallAsset() = File("src/main/assets/cdb_small.svg").readText()
    private fun defaultBanks() = DefaultBanks.all(
        icbcHorizontalSvg = icbcHorizontalAsset(),
        cdbHorizontalSvg = cdbHorizontalAsset(),
        cdbSmallSvg = cdbSmallAsset()
    )

    @Test
    fun `所有默认银行的横板标识都应是明显的横向比例`() {
        // 传入真实 assets 内容，等价于 DatabaseModule 写入数据库的值
        val banks = defaultBanks()
        banks.forEach { bank ->
            val ratio = declaredAspectRatio(bank.horizontalLogoSvg)
            assertNotNull("${bank.displayName} 的横板标识没有可解析的宽高比", ratio)
            assertTrue(
                "${bank.displayName} 的横板标识宽高比只有 ${"%.2f".format(ratio)}:1，" +
                    "画布过于方正会让横板 Logo 显示得很小",
                ratio!! > 2f
            )
        }
    }

    @Test
    fun `写入数据库的工行横板标识必须是紧贴内容的横向画布`() {
        val svg = icbcHorizontalAsset()

        // 画布必须明确声明尺寸，银行编辑页的宽高比提示依赖它
        val tag = firstSvgTag(svg)
        assertTrue("工行横板标识的 <svg> 未声明 width", Regex("""\bwidth\s*=""").containsMatchIn(tag))
        assertTrue("工行横板标识的 <svg> 未声明 height", Regex("""\bheight\s*=""").containsMatchIn(tag))

        val ratio = declaredAspectRatio(svg)
        assertNotNull("无法解析工行横板标识的宽高比", ratio)
        assertTrue("工行横板标识宽高比应大于 5:1，实际 ${"%.2f".format(ratio)}:1", ratio!! > 5f)
    }

    @Test
    fun `所有默认银行都应带小 Logo 供详情页发卡机构行展示`() {
        defaultBanks().forEach { bank ->
            assertTrue("${bank.displayName} 缺少小 Logo", bank.smallLogoSvg.isNotBlank())
        }
    }

    @Test
    fun `国家开发银行使用随包提供的两套标识`() {
        val cdb = defaultBanks().single { it.code == "CDB" }
        assertEquals(cdbHorizontalAsset().trim(), cdb.horizontalLogoSvg.trim())
        assertEquals(cdbSmallAsset().trim(), cdb.smallLogoSvg.trim())
    }

    /**
     * 民生银行的两套标识都是**官方矢量素材内联**在 [DefaultBanks] 里的。
     *
     * 锁三层：code/名称不能被改（改了就变成「新建一家银行」，老用户库里那条旧记录
     * 永远对不上）、行徽与横版都得在、横版得是横向比例（否则显示成一个小方块）。
     */
    @Test
    fun `民生银行带行徽与横版标志`() {
        val cmbc = defaultBanks().single { it.code == "CMBC" }
        assertEquals("中国民生银行", cmbc.displayName)
        assertTrue("行徽必须是 SVG", cmbc.smallLogoSvg.contains("<svg"))
        assertTrue("横版标志必须是 SVG", cmbc.horizontalLogoSvg.contains("<svg"))
        val ratio = declaredAspectRatio(cmbc.horizontalLogoSvg)
        assertNotNull("民生银行横版标志解析不出宽高比", ratio)
        assertTrue("民生银行横版标志应是横向画布，实际 ${"%.2f".format(ratio)}:1", ratio!! > 2f)
        assertTrue(
            "行徽应带民生银行的品牌蓝（#006ca9），换错图像时这条会先红",
            cmbc.smallLogoSvg.contains("#006ca9", ignoreCase = true)
        )
    }

    @Test
    fun `工行横板标识的 viewBox 不能是正方形画布`() {
        val viewBox = Regex("""viewBox\s*=\s*["']([^"']+)["']""")
            .find(firstSvgTag(icbcHorizontalAsset()))
            ?.groupValues?.get(1)
        assertNotNull("工行横板标识未声明 viewBox", viewBox)

        val nums = viewBox!!.trim().split(Regex("[\\s,]+")).mapNotNull { it.toFloatOrNull() }
        assertEquals("viewBox 应为 minX minY width height 四个数字", 4, nums.size)
        assertTrue(
            "viewBox 宽高比不能接近 1:1，实际 ${nums[2]}:${nums[3]}，会导致 Logo 被压缩显示",
            nums[2] / nums[3] > 2f
        )
    }

    /** 取出第一个 `<svg ...>` 开标签文本。 */
    private fun firstSvgTag(svg: String): String =
        Regex("<svg[^>]*>").find(svg)?.value.orEmpty()

    /**
     * 解析 SVG 声明的宽高比：优先 `<svg>` 标签上的 width/height，
     * 其次回退到 viewBox 的第三、四个数字。
     */
    private fun declaredAspectRatio(svg: String): Float? {
        val tag = firstSvgTag(svg)
        val w = Regex("""\bwidth\s*=\s*["'](\d+(?:\.\d+)?)""").find(tag)?.groupValues?.get(1)?.toFloatOrNull()
        val h = Regex("""\bheight\s*=\s*["'](\d+(?:\.\d+)?)""").find(tag)?.groupValues?.get(1)?.toFloatOrNull()
        if (w != null && h != null && w > 0f && h > 0f) return w / h

        val nums = Regex("""viewBox\s*=\s*["']([^"']+)["']""")
            .find(tag)
            ?.groupValues?.get(1)
            ?.trim()
            ?.split(Regex("[\\s,]+"))
            ?.mapNotNull { it.toFloatOrNull() }
            .orEmpty()
        return if (nums.size == 4 && nums[2] > 0f && nums[3] > 0f) nums[2] / nums[3] else null
    }
}
