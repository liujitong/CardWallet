package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 银行授信额度管理的**入口与写入路径**守卫。
 *
 * 授信这东西以前栽在「入口不显眼 = 功能不存在」上：唯一的入口是某张信用卡详情页
 * 里的一个小按钮，用户（包括作者本人）找不到，于是长期以为这个功能不存在。
 * 这里用源码断言把三件事钉住：
 *
 * 1. 「基础资料与服务」菜单里**必须**有这一项，且真的指向那个路由；
 * 2. 该路由**必须**渲染管理页（不是空壳）；
 * 3. 写入只允许有一个地方：管理页按**币种**单独保存/移除，任何其它 ViewModel
 *    都不许再自己存一份（语义不一致：旧版保存会连带清掉该行其它币种）。
 */
class CreditLimitGuardTest {

    private fun source(relative: String): String =
        File("src/main/java/xyz/mlxkj/cradwallet", relative).readText()

    private val navGraph get() = source("ui/navigation/NavGraph.kt")
    private val managementViewModel get() = source("ui/bank/BankCreditLimitViewModel.kt")
    private val assetViewModel get() = source("ui/asset/AssetViewModel.kt")
    private val cardSection get() = source("ui/asset/AssetAccountContent.kt")

    @Test fun referenceServicesMenuExposesTheEntry() {
        val menu = SourceScan.code(navGraph).substringAfter("REFERENCE_SERVICES").substringBefore(")) { navController.popBackStack() }")
        assertTrue(
            "「基础资料与服务」里必须能进到银行授信额度，否则功能等于不存在",
            menu.contains("NavRoute.BANK_CREDIT_LIMIT")
        )
        assertTrue("菜单项要写清楚它管什么", menu.contains("负债率"))
    }

    @Test fun routeRendersTheManagementScreen() {
        val code = SourceScan.code(navGraph)
        assertTrue(
            "路由必须渲染管理页",
            code.contains("composable(NavRoute.BANK_CREDIT_LIMIT)") &&
                code.contains("BankCreditLimitScreen(")
        )
        assertTrue(
            "从卡片详情页也要能过来（用户最常从某张信用卡想起这事）",
            code.contains("onOpenCreditLimit = { navController.navigate(NavRoute.BANK_CREDIT_LIMIT) }")
        )
    }

    @Test fun onlyTheManagementScreenWritesCreditLimits() {
        assertFalse(
            "卡片资产区不再自己编辑授信（改成跳转管理页）",
            SourceScan.code(cardSection).contains("viewModel.saveCreditLimit")
        )
        assertFalse(
            "资产页 ViewModel 不再持有第二个写入口",
            SourceScan.code(assetViewModel).contains("fun saveCreditLimit")
        )
        val vmCode = SourceScan.code(managementViewModel)
        assertEquals(
            "管理页的保存必须精确到「一个银行 × 一个币种」",
            1, SourceScan.count(vmCode, "limitRepository.save(")
        )
        assertTrue("移除走单币种墓碑，不允许整行银行被清掉", vmCode.contains("limitRepository.deleteRow(row.bankCode, row.currency)"))
    }
}
