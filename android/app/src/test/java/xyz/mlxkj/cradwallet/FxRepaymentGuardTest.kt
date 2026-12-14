package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 2.8 外币还款助手的静态守卫。
 *
 * 有三条约束很容易在后续迭代里被无意破坏，而它们的后果都是**用户钱的事**：
 * 1. 购汇价不能覆盖资产估值汇率 —— 两者的口径完全不同，混用会让净资产算错；
 * 2. 19→20 迁移必须是纯新增 —— 一旦动到旧账单、资产、负债或汇率表，升级用户的账就对不上；
 * 3. 实际成交价不能被写进银行挂牌价曲线 —— 否则"近30日最低"会被自己昨天的成交污染。
 *
 * 这三条用行为测试很难稳定覆盖（要造完整旧库），读源码断言反而最稳。
 */
class FxRepaymentGuardTest {

    private val base = File("src/main/java/xyz/mlxkj/cradwallet")

    private fun source(relative: String): String {
        val file = File(base, relative)
        assertTrue("源文件不存在，请检查路径：${file.absolutePath}", file.exists())
        return file.readText()
    }

    private fun allSources(): List<File> = base.walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .toList()

    /**
     * 只留**可执行代码**：剥掉 KDoc/块注释与行注释。
     *
     * 负向断言（「这次迁移不许碰 X」）必须只看代码：迁移文件的 KDoc 会正大光明地写
     * 「本步**不**合并套卡，`shared_asset_links` 原样保留，留给下一步」——那是对
     * 边界的中文说明，不是本步真的动了它。按原文匹配会把「解释」判成「违规」，
     * 于是唯一能让守卫变绿的写法就只剩「删掉注释」，等于用测试逼着人少写文档。
     *
     * 实现收在 [SourceScan.code]，别在两处各写一份。
     */
    private fun code(text: String): String = SourceScan.code(text)

    // ---------- 一、迁移必须是纯新增 ----------
 /**
     * 卡面是 5.0 的新真相来源，界面不许再从 `Card` 上找外观字段。
     *
     * 这条守卫的意思是：`cards` 上一旦重新长回 `cardName` / `cardNumber`，
     * 「副卡的卡种叫什么」就会有两个答案。
     */
    @Test
    fun `Card上不再有卡号卡名卡组织等级与卡面`() {
        val card = source("data/entity/Card.kt")
        val body = card.substring(card.indexOf("data class Card("))
        listOf("cardNumber", "cardName", "cardOrganization", "cardLevel", "cardFaceType", "cardFaceImage")
            .forEach { field ->
                assertFalse(
                    "Card 上不应再有 `$field`——它在 CardFace 上，加回来就是第二个真相",
                    body.contains("val $field")
                )
            }
        val face = source("data/entity/CardFace.kt")
        assertTrue("卡面必须挂在逻辑卡上", face.contains("val cardId: Long"))
        assertTrue("副卡标记要在卡面上", face.contains("val isSupplementary: Boolean"))
    }

   /**
     * 「折叠成统一主体」的判定必须走 [unifiedAccountsOf]。
     *
     * 24 之后每张卡都有自己的账户，任何一个地方偷懒按「所有 ACTIVE 账户」兜一圈，
     * 界面就会把每一行都显示成「有归属」、每一家银行都折叠成一个账单主体——
     * 行数看着对，内容全是错的。这条守卫钉的就是「必须过滤」。
     */
    @Test
    fun `统一账户的判定只有一个出口且所有折叠都必须过滤`() {
        val repository = source("data/repository/CreditAccountRepository.kt")
        listOf("unifiedBillingBanks", "observeBillingBanks", "unifiedCardsByCardId", "observeCardsInUnifiedAccounts")
            .forEach { fn ->
                val body = bodyOf(repository, "fun $fn")
                assertTrue(
                    "$fn 必须按 unifiedAccountsOf 过滤：迁移后每张卡都有账户，不去重就等于每行都算统一",
                    body.contains("unifiedAccountsOf")
                )
            }
        // 卡详情页判断归属要用「统一账户」，用 accountOfCard 会把单卡自有账户也算进去。
        val viewModel = source("ui/bank/CreditAccountViewModel.kt")
        assertTrue(
            "卡片详情页必须按 unifiedAccountOfCard 判定归属",
            viewModel.contains("repository.unifiedAccountOfCard(cardId)")
        )
    }

 // ---------- 二、两套汇率口径不得混用 ----------

    @Test
    fun `购汇卖出价不会写进旧的估值汇率表`() {
        val sources = allSources()
        val offenders = sources.filter { file ->
            val text = file.readText()
            // 新增购汇报价时写的是 BankFxQuote / insertQuote，不允许出现往 FxRate 表写数的调用
            text.contains("insertQuote") && (text.contains("insertRate(") || text.contains("upsertRate(") || text.contains("insertAllRates("))
        }.map { it.name }
        assertTrue("保存银行卖出价的代码不得同时写估值汇率表，实际：$offenders", offenders.isEmpty())
    }

    @Test
    fun `三种汇率口径都有明确定义且互不相同`() {
        val entities = source("data/entity/FxRepaymentEntities.kt")
        assertTrue(entities.contains("VALUATION_MID"))
        assertTrue(entities.contains("BANK_SPOT_SELL"))
        assertTrue(entities.contains("ACTUAL_EXECUTED"))
        val values = Regex("const val (VALUATION_MID|BANK_SPOT_SELL|ACTUAL_EXECUTED) = \"(\\w+)\"")
            .findAll(entities).map { it.groupValues[2] }.toList()
        assertEquals3Distinct(values)
    }

    @Test
    fun `实际成交价单独落库且不与银行挂牌价混淆`() {
        val repository = source("data/repository/FxRepaymentRepository.kt")
        // 记录成交时写入的 quote 必须带 ACTUAL_EXECUTED 标记
        assertTrue(
            "实际成交必须标记为 ACTUAL_EXECUTED，否则会污染银行挂牌价曲线",
            repository.contains("quoteType = FxQuoteType.ACTUAL_EXECUTED")
        )
    }

    @Test
    fun `价格类提醒只读取银行现汇卖出价`() {
        val receiver = source("notification/StatementReminderReceiver.kt")
        assertTrue(
            "汇率提醒必须只认 BANK_SPOT_SELL，不能用中间价或成交价冒充银行牌价",
            receiver.contains("FxQuoteType.BANK_SPOT_SELL")
        )
    }

    // ---------- 三、购汇与还款是两个动作 ----------

    @Test
    fun `购汇不会把账单标记为已还`() {
        val repository = source("data/repository/FxRepaymentRepository.kt")
        val bodies = listOf("recordPurchase", "markUsed", "reversePurchase")
        bodies.forEach { fn ->
            val start = repository.indexOf("fun $fn")
            assertTrue("仓库应包含 $fn", start >= 0)
            val end = repository.indexOf("\n    suspend fun", start + 1).let { if (it < 0) repository.length else it }
            val body = repository.substring(start, end)
            assertFalse(
                "$fn 不得直接改写账单已还金额：购汇与还款是两个独立动作",
                body.contains("paidAmount") || body.contains("updateStatement(") || body.contains("markSettled")
            )
        }
    }

    @Test
    fun `冲正保留原记录而不是删除`() {
        val repository = source("data/repository/FxRepaymentRepository.kt")
        assertTrue("冲正应写入 reversalOfId 指向原记录", repository.contains("reversalOfId = old.id"))
        // 「冲正」这条路径本身绝不能删原记录：它要留下审计线索。
        // 3.2.4 新增的 deletePurchase 是**另一条**路径（用户明确要求删除），
        // 而且它走墓碑而不是物理删除——所以这里只在 reversePurchase 的方法体里断言。
        val reverseBody = repository.substringAfter("suspend fun reversePurchase")
            .substringBefore("\n    /**")
        assertFalse(
            "冲正不得删除原始购汇记录",
            reverseBody.contains("deletePurchase") || reverseBody.contains("DELETE FROM")
        )
    }

    /**
     * 购汇/还款档案的删除必须留下墓碑。
     *
     * 读路径一律过滤 `deletedAt IS NULL`，所以墓碑与物理删除在界面上等价，但墓碑
     * 保住了「这条曾经存在」的痕迹，也让主键上的旧行与新行不会相撞。
     *
     * 4.0 去掉了跨端同步，所以这条守卫**只剩墓碑这一半**：原先还断言四个写路径都
     * 记了变更日志，而变更日志本身已经不存在了。
     */
    @Test
    fun `购汇与还款档案的删除走墓碑且不物理删除`() {
        val repository = source("data/repository/FxRepaymentRepository.kt")
        assertTrue("删除购汇记录必须写墓碑",
            repository.contains("""writer.tombstone("fx_purchase_records""""))
        assertTrue("撤销核销必须写墓碑",
            repository.contains("""writer.tombstone("fx_purchase_allocations""""))
        assertTrue("删除提醒规则必须写墓碑",
            repository.contains("""writer.tombstone("fx_alert_rules""""))
        assertFalse("仓库里不得再出现物理 DELETE",
            Regex("(execSQL|execute)\\(\"DELETE FROM").containsMatchIn(repository))
    }

    // ---------- 四、金额精度 ----------

    @Test
    fun `新增的购汇实体金额字段一律用十进制字符串`() {
        val entities = source("data/entity/FxRepaymentEntities.kt")
        val moneyFields = Regex("val (foreignAmount|cnyPaid|executedRate|feeCny|discountCny|rawRate|normalizedRate|fixedFeeCny|targetRate): (\\w+)")
            .findAll(entities).toList()
        assertTrue("应至少覆盖 7 个金额/汇率字段，实际 ${moneyFields.size}", moneyFields.size >= 7)
        moneyFields.forEach {
            assertEquals(
                "字段 ${it.groupValues[1]} 必须是 String（十进制文本），不能用 Double 累积误差",
                "String", it.groupValues[2]
            )
        }
    }

    // ---------- 四、界面口径守卫（2026-09-21 那批修正不许回退） ----------

    @Test
    fun `资产概览必须计入统一账户的欠款`() {
        val screen = source("ui/asset/AssetScreen.kt")
        // 6.0.0-5 起页首汇总改成「从全部头寸按币种重算」：
        // 原来写的 `banks.flatMap { it.totals }` 是「银行 × 币种」摊平，同一币种会
        // 按银行各占一块（真实库 8 家银行 → 5 个「人民币」区块，用户直接看到）。
        // 新写法同样满足这里的初衷——计入统一账户欠款、且不绕开头寸这条唯一口径。
        assertTrue(
            "页首汇总必须由**全部头寸**算出（含统一账户欠款）：头寸是金额的唯一来源",
            screen.contains("calculateTotals(banks.flatMap { it.rows }.map { it.position })")
        )
        assertFalse(
            "页首汇总不能按「银行 × 币种」摊平——同一币种会按银行各占一块（6.0.0-5）",
            screen.contains("banks.flatMap { it.totals }")
        )
        assertFalse(
            "页首汇总不能自己按行重算账户金额：那会绕开头寸这条唯一口径",
            screen.contains("banks.flatMap { it.rows }.map { it.account }")
        )
        val vm = source("ui/asset/AssetViewModel.kt")
        assertTrue(
            "银行合计必须由**头寸**直接算出：头寸是金额的唯一来源",
            vm.contains("calculateTotals(rows.map { it.position })")
        )
        assertFalse(
            "统一账户欠款不能再作为旁路补进来——那套「两套来源再合并」是 4.0.3 与 5.0.0 两次漏算的共同根源",
            vm.contains("fun mergeUnifiedDebts") || vm.contains("val unifiedDebts")
        )
    }

    @Test
    fun `统一账户成员卡的资产区是只读的`() {
        val content = source("ui/asset/AssetAccountContent.kt")
        assertTrue("AssetAccountContent 必须有只读开关", content.contains("readOnly: Boolean = false"))
        val start = content.indexOf("if (readOnly) {")
        assertTrue("金额行里应当有 readOnly 分支", start >= 0)
        val tail = content.substring(start)
        val elseAt = tail.indexOf("} else {")
        assertTrue("readOnly 分支后应有对应的 else 分支", elseAt > 0)
        val readOnlyBranch = tail.substring(0, elseAt)
        assertFalse("只读时不得再显示「修改欠款」——那是给了个点了也没用的入口", readOnlyBranch.contains("修改欠款"))
        assertTrue("只读时要说清金额由谁记账", readOnlyBranch.contains("由统一账户记账"))

        val detail = source("ui/wallet/CardDetailScreen.kt")
        assertTrue(
            "卡片详情必须把「这张卡属于统一账户」传给资产区，否则成员卡还能改欠款",
            detail.contains("managedAccountName = unifiedAccount?.name")
        )
    }

    @Test
    fun `账单卡的版式是上左右下的四段`() {
        val screen = source("ui/statement/CreditCardStatementScreen.kt")
        // ① 归属条：统一账户的账单**只写账户名**。
        //    2026-09-22 用户拍板「成员卡从账单主体列表 / 待办与提醒 / 欠款与资产登记
        //    三处彻底消失，卡包列表仍显示每张卡」。曾经写成「账户名/卡种名称」，
        //    理由是「同账户下几张卡出的账单要能分辨是哪一张」——那条信息已经由
        //    账单备注里合并时写入的卡名/尾号快照承担，再挂在归属条上就是
        //    「说好统一了怎么还按卡显示」。这条守卫防的是它被改回去。
        assertTrue(
            "统一账户的归属条只应写账户名",
            screen.contains("return \"统一账户：\$accountName\"")
        )
        assertFalse(
            "归属条不得再拼接成员卡的卡种名称",
            screen.contains("\"统一账户：\$accountName/\$productName\"")
        )
        val note = source("ui/statement/CreditCardStatementScreen.kt")
        assertTrue("归属条文案要收在一个具名函数里，别再散在 UI 里拼", note.contains("private fun statementOwnerLabel("))

        // ② 左信息 / 右金额：银行名与总额在同一行；总额带币种名，只出现一次。
        assertTrue("右上角应是带币种的总额", screen.contains("Text(money(statement.amountMinor, statement.currency)"))
        assertTrue("已还清时右侧显示状态而不是「记录还款」", screen.contains("Text(\"已还清\""))
        assertTrue("未还清时右侧显示待还金额", screen.contains("Text(\"待还 \$"))

        // ③ 还款记录只报笔数，**笔数本身就是入口**：点开是完整明细。
        //    1.3 时这里是「只报笔数、不给入口」，理由是「点开账单就能看到」——
        //    但点开账单进的是编辑器，明细弹窗实际上没有任何入口（historyFor 从没被赋值），
        //    用户只能看到「N 笔」却打不开。现在钉成：卡片上恰好一个入口，且没有撤销动作。
        assertTrue("卡片上只显示笔数", screen.contains("\"\${realPaymentCount} 笔还款记录\""))
        assertFalse(
            "卡片上不许再出现「查看/撤销」——撤销只能进明细弹窗做",
            screen.contains("· 查看/撤销")
        )
        val cardBlockStart = screen.indexOf("items(monthItems.sortedByDescending")
        val historyStart = screen.indexOf("// ─── 还款流水")
        assertTrue("应当能找到账单列表与还款流水的分界", cardBlockStart in 1 until historyStart)
        val cardBlock = screen.substring(cardBlockStart, historyStart)
        assertEquals(
            "账单卡片上要恰好一个打开还款明细的入口（多了就是两个入口指向同一件事）",
            1,
            cardBlock.split("historyFor = statement").size - 1
        )
        assertFalse(
            "撤销动作不许出现在卡片上（reversing 只在明细弹窗里赋值）",
            cardBlock.contains("reversing =")
        )

        // ④ 备注留在最底部，整宽单块。
        val notesAt = screen.indexOf("NoteBlock(statement.notes)")
        val countAt = screen.indexOf("\"\${realPaymentCount} 笔还款记录\"")
        assertTrue("账单卡应展示备注", notesAt >= 0)
        assertTrue(
            "备注必须排在还款记录条数之后，压在最底部：合并出来的长备注挤在中间会把上面几段顶乱",
            notesAt > countAt
        )
    }

    @Test
    fun `还款记录详情按本期账单已还剩余三行展示`() {
        val screen = source("ui/statement/CreditCardStatementScreen.kt")
        val historyStart = screen.indexOf("// ─── 还款流水")
        assertTrue("应当能找到还款流水弹窗", historyStart > 0)
        val dialog = screen.substring(historyStart)
        assertTrue("标题就叫「还款记录」", dialog.contains("title = { Text(\"还款记录\") }"))
        assertTrue("明细要有本期账单一行", dialog.contains("Text(\"本期账单 \${money(bill.amountMinor, bill.currency)}\""))
        assertTrue("明细要有已还一行", dialog.contains("Text(\"已还 \${money(bill.paidAmountMinor, bill.currency)}\""))
        assertTrue("明细要有剩余一行", dialog.contains("Text(\"剩余 \${money(bill.remaining, bill.currency)}\""))
        // 「废话」不再出现：撤销的机制说明属于实现视角，界面上只留事实与动作。
        assertFalse(
            "不该再向用户解释「退回未还 / 同一事务里加回来」这类实现细节",
            dialog.contains("退回「未还」") || dialog.contains("在同一事务里加回来")
        )
    }

    @Test
    fun `外币还款助手不在账单管理页而在我的页`() {
        val statements = source("ui/statement/CreditCardStatementScreen.kt")
        // 断言的是**代码标记**而不是那五个汉字：说明性的注释里提到这个功能是正常的，
        // 真正不能回来的是入口参数与图标引用——少一样，界面上就点不进去了。
        assertFalse(
            "账单管理页不应再有外币助手的入口回调",
            statements.contains("onFxAssistant")
        )
        assertFalse(
            "账单管理页不应再引用外币助手的图标（意味着入口又回到了这一页）",
            statements.contains("CurrencyExchange")
        )
        val profile = source("ui/profile/ProfileScreen.kt")
        assertTrue("「我的」页应当有外币还款助手入口", profile.contains("MenuEntry(\"外币还款助手\""))
        assertTrue("「我的」页应暴露对应回调", profile.contains("onFxRepayment"))
        val graph = source("ui/navigation/NavGraph.kt")
        assertTrue(
            "导航必须把「我的」页的入口接到 FX_REPAYMENT",
            graph.contains("onFxRepayment = { navController.navigate(NavRoute.FX_REPAYMENT) }")
        )
        assertFalse("旧的账单页参数已删除，别再传", graph.contains("onFxAssistant"))
    }

    private fun assertEquals3Distinct(values: List<String>) {
        assertTrue("三种汇率口径必须是三个不同的取值，实际：$values", values.distinct().size == 3)
    }

    // ---------- 二、账单金额是最小单位，读数必须先换算 ----------

    /**
     * 最小单位字段（`remaining` / `*Minor`）绝不能被当成主单位直接用。
     *
     * 这是 2026-10-14 用户报障的那一类：外币还款助手把 520.00 USD 的账单读成
     * 52000，界面显示的待还是真实的 100 倍（日元账户是 1 倍看着正常、美元是
     * 100 倍一眼假，所以拖了很久才被发现）。
     *
     * 根因是三处各自写了 `BigDecimal.valueOf(bill.remaining)` 与
     * `"%.2f".format(bill.remaining)`。这三种写法有一个共同点：
     * **字段名就在手边，而「它是最小单位」不在手边**。所以这里不依赖人记得，
     * 直接把三种形状在全项目范围内禁掉——新增界面再犯同样的事，编译期不会红，
     * 这条会。
     */
    @Test
    fun `账单的最小单位金额不许被当成主单位直接用`() {
        val minor = ("remaining|amountMinor|paidAmountMinor|minimumPaymentMinor" +
            "|debtAdjustedAmountMinor|adjustedAmountMinor")
        val shapes = listOf(
            // BigDecimal.valueOf(bill.remaining) / BigDecimal.valueOf(rows.sumOf { it.remaining })
            Regex("BigDecimal\\.valueOf\\([^)]{0,80}\\b($minor)\\b"),
            // "待还 %.2f · 到期 %s".format(bill.remaining, …)
            Regex("%\\.[02]f[^\"]{0,40}\"\\.format\\([^)]{0,80}\\b($minor)\\b"),
            // bill.remaining.toString()
            Regex("\\b($minor)\\b\\.toString\\(\\)"),
        )
        val offenders = mutableListOf<String>()
        allSources().forEach { file ->
            val code = code(file.readText())
            shapes.forEach { shape ->
                shape.findAll(code).forEach { m ->
                    offenders += "${file.relativeTo(base.parentFile)}: ${m.value.take(80)}"
                }
            }
        }
        assertTrue(
            "最小单位金额被当成主单位使用了（界面会放大 100 / 1000 倍）：\n  " +
                offenders.joinToString("\n  "),
            offenders.isEmpty()
        )
    }

    /**
     * 修好的三处必须真的走 [Amount.toMajor]——上面那条只禁「错的做法」，
     * 这条保证「对的做法」还在：谁把 `Amount.toMajor` 换成 `BigDecimal.valueOf`，
     * 上面那条会红；谁把三处整个删掉，这条会红。
     */
    @Test
    fun `助手与还款通知的账单读数都经过Amount换算`() {
        listOf(
            "ui/fxrepayment/FxRepaymentViewModel.kt" to "Amount.toMajor(bill.remaining, bill.currency)",
            "ui/fxrepayment/FxRepaymentScreen.kt" to "Amount.toMajor(s.remaining, s.currency)",
            "notification/StatementReminderReceiver.kt" to "Amount.toMajor(rows.sumOf { it.remaining }, currency)",
            "notification/StatementReminderReceiver.kt" to "Amount.toMajor(bill.remaining, bill.currency)",
        ).forEach { (path, needle) ->
            assertTrue(
                "$path 应当包含 $needle",
                source(path).contains(needle)
            )
        }
        // 账户详情页走的是本文件的 moneyOf helper：断言「调用处传的是 remaining」
        // 且「helper 内部换算」两头都在，缺一头这条就红。
        val detail = source("ui/bank/CreditAccountDetailScreen.kt")
        assertTrue("账户详情页应把 remaining 交给 moneyOf", detail.contains("moneyOf(bill.remaining, bill.currency)"))
        assertTrue("moneyOf 内部必须过 Amount.toMajor", detail.contains("Amount.toMajor(minor, currency)"))
    }

    /**
     * 取某个函数的方法体（从签名起，到下一个同级 `fun` 为止）。
     *
     * 静态守卫经常要断言「这个函数里面必须 / 不许出现某句话」，边界按缩进切
     * 比在大括号里做匹配稳：函数先后顺序变了也不会把别人的方法体算进来。
     */
    private fun bodyOf(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("源码中应能找到 $signature", start >= 0)
        val tail = source.substring(start)
        val next = Regex("\n    (?:suspend |private )?fun ").find(tail, startIndex = 1)
        return tail.substring(0, next?.range?.first ?: tail.length)
    }
}
