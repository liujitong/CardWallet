package xyz.mlxkj.cradwallet

import org.junit.Assert.*
import org.junit.Test
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog

/** 币种目录：中文名映射、未知币种的降级行为、小数位。 */
class CurrencyCatalogTest {

    @Test fun translatesMajorCurrencyCodesToChineseNames() {
        assertEquals("人民币", CurrencyCatalog.chineseName("CNY"))
        assertEquals("日元", CurrencyCatalog.chineseName("JPY"))
        assertEquals("美元", CurrencyCatalog.chineseName("USD"))
        assertEquals("欧元", CurrencyCatalog.chineseName("EUR"))
        assertEquals("港元", CurrencyCatalog.chineseName("HKD"))
        assertEquals("澳门元", CurrencyCatalog.chineseName("MOP"))
        assertEquals("韩元", CurrencyCatalog.chineseName("KRW"))
        assertEquals("英镑", CurrencyCatalog.chineseName("GBP"))
        assertEquals("新加坡元", CurrencyCatalog.chineseName("SGD"))
        assertEquals("澳大利亚元", CurrencyCatalog.chineseName("AUD"))
        assertEquals("瑞士法郎", CurrencyCatalog.chineseName("CHF"))
    }

    @Test fun displayLabelUsesChineseNameWithoutIsoPrefix() {
        assertEquals("人民币", CurrencyCatalog.label("CNY"))
        assertEquals("日元", CurrencyCatalog.label("jpy"))
        assertEquals("美元", CurrencyCatalog.label(" usd "))
        assertEquals("￥", CurrencyCatalog.find("CNY")?.symbol)
        assertEquals("未设置币种", CurrencyCatalog.label(""))
        assertEquals("未设置币种", CurrencyCatalog.label(null))
    }

    /** 目录外的币种必须明确说「未知」，绝不能猜成别的币种或退回 1:1。 */
    @Test fun unknownCurrencyIsReportedAsUnknownAndKeepsItsCode() {
        assertEquals("未知币种", CurrencyCatalog.chineseName("XTS"))
        assertEquals("XTS", CurrencyCatalog.label("XTS"))
        assertNull(CurrencyCatalog.find("XTS"))
        assertFalse(CurrencyCatalog.contains("XTS"))
        // 不认识的代码必须保持原样展示，便于用户核对
        assertEquals("XTS", CurrencyCatalog.normalize(" xts "))
    }

    @Test fun recognisesCurrencyCodeShapeOnlyForThreeLetters() {
        assertTrue(CurrencyCatalog.isCodeShaped("USD"))
        assertTrue(CurrencyCatalog.isCodeShaped(" usd "))
        assertFalse(CurrencyCatalog.isCodeShaped("US"))
        assertFalse(CurrencyCatalog.isCodeShaped("USDD"))
        assertFalse(CurrencyCatalog.isCodeShaped("US1"))
        assertFalse(CurrencyCatalog.isCodeShaped(""))
        assertFalse(CurrencyCatalog.isCodeShaped(null))
    }

    @Test fun decimalsFollowTheRealMinorUnit() {
        assertEquals(2, CurrencyCatalog.decimalsOf("CNY"))
        assertEquals(0, CurrencyCatalog.decimalsOf("JPY"))
        assertEquals(0, CurrencyCatalog.decimalsOf("KRW"))
        assertEquals(3, CurrencyCatalog.decimalsOf("KWD"))
        assertEquals("未知币种按 2 位处理", 2, CurrencyCatalog.decimalsOf("XTS"))
    }

    @Test fun catalogCoversBroadGlobalCurrenciesWithoutDuplicates() {
        val codes = CurrencyCatalog.MAJOR.map { it.code }
        assertEquals("币种代码不能重复", codes.size, codes.distinct().size)
        assertTrue("至少覆盖 40 个主流币种", codes.size >= 40)
        // 覆盖各个大洲的代表币种，避免只支持人民币美元
        listOf("CNY", "USD", "EUR", "JPY", "GBP", "HKD", "AUD", "CAD", "CHF", "SGD",
            "THB", "KRW", "INR", "AED", "ZAR", "BRL", "MXN", "RUB", "TRY", "KWD")
            .forEach { assertTrue("缺少 $it", codes.contains(it)) }
        // 每个币种都必须有中文名
        assertTrue(CurrencyCatalog.MAJOR.none { it.chineseName.isBlank() })
    }

    @Test fun pickerLabelShowsChineseNameFirst() {
        val info = CurrencyCatalog.find("JPY")!!
        assertEquals("日元（JPY）", CurrencyCatalog.pickerLabel(info))
    }
}
