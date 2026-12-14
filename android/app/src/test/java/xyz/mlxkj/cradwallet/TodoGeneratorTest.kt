package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.mlxkj.cradwallet.data.entity.FinancialAccount

import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.entity.CardOrganization
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.data.entity.CreditCardStatement
import xyz.mlxkj.cradwallet.data.entity.Investment
import xyz.mlxkj.cradwallet.data.entity.Loan
import xyz.mlxkj.cradwallet.data.planning.PlanningTarget
import xyz.mlxkj.cradwallet.data.planning.TodoInput
import xyz.mlxkj.cradwallet.data.planning.TodoKind
import xyz.mlxkj.cradwallet.data.planning.TodoPriority
import xyz.mlxkj.cradwallet.data.planning.generateTodos
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 待办中心的推导规则（2.7）。
 *
 * [generateTodos] 是纯函数，「今天」由调用方注入，所以这些用例全部钉死在固定日期上，
 * 不受运行时间影响。覆盖三类容易出错的地方：
 * 1. **边界天数**：0 天、正好 7 天、7 天零 1 天分别属于哪一档；
 * 2. **注销卡片**：不再产生任何提醒，但历史账单的还款日照常计入；
 * 3. **完成即消失**：账单还清后对应待办自动消失，不需要任何「完成」按钮。
 */
class TodoGeneratorTest {

    private val format = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }
    private fun day(value: String): Long = format.parse(value)!!.time

    /** 2026-09-10，本月账单日已过、还款日尚未到。 */
    private val today = day("2026-09-10")

    /**
     * 逻辑卡 + 它的卡面。
     *
     * 待办的文案里有卡种名（「招商银行 经典白金卡 未配置还款日」），而卡种名 5.0 起
     * **只在卡面上**。只造 `Card` 不造卡面的话，那条断言会从「文案对不对」退化成
     * 「回退值是什么」——测了个寂寞。
     */
    private data class TestCard(val card: Card, val face: CardFace)

    private fun card(
        id: Long = 1L,
        institution: String = "招商银行",
        cardName: String = "经典白金卡",
        tail: String = "5678",
        billingDay: Int? = 5,
        repaymentDay: Int? = 25,
        type: CardType = CardType.CREDIT,
        lifecycle: String = Card.LIFECYCLE_ACTIVE,
        /** 统一账户归属：启用统一账户的银行下每张卡都指向那个账户。 */
        accountId: Long? = null,
    ) = TestCard(
        Card(
        id = id,
        institution = institution,
        cardType = type,
        lifecycleStatus = lifecycle,
        accountId = accountId,
    ).also {
        it.account = FinancialAccount(billingDay = billingDay, repaymentDay = repaymentDay, name = "测试账户")
    },
        CardFace(
            cardId = id,
            cardNumber = "622588001234" + tail,
            cardName = cardName,
            cardOrganization = CardOrganization.UNIONPAY
        )
    )

    /** 元 → 分。金额从 CardWallet 起一律是最小货币单位的整数。 */
    private fun yuan(v: Long): Long = v * 100

    private fun statement(
        id: Long = 1L,
        cardId: Long = 1L,
        amount: Long = yuan(1000),
        paidAmount: Long = 0L,
        dueDate: Long = day("2026-09-25"),
        currency: String = "CNY",
        /** 账单**必须**挂在账户上（CardWallet 起非空）；默认这张卡 own 1000+cardId。 */
        accountId: Long = 1000L + cardId,
        /** 显式指定状态，用于构造「状态与已还金额不一致」的脏数据；默认按金额推导。 */
        status: String? = null,
        /**
         * 账单主体。**默认按卡**：只有显式写 ACCOUNT 才是账户级账单——
         * 这正是新模型的要求，不许再靠「accountId 非空」去猜。
         */
        subjectType: String = CreditCardStatement.SUBJECT_CARD,
    ) = CreditCardStatement(
        id = id,
        cardId = cardId,
        accountId = accountId,
        subjectType = subjectType,
        cardNameSnapshot = "经典白金卡",
        institutionSnapshot = "招商银行",
        cardTailSnapshot = "5678",
        billingMonth = "2026-09",
        statementDate = day("2026-09-05"),
        currency = currency,
        amountMinor = amount,
        dueDate = dueDate,
        paidAmountMinor = paidAmount,
        status = status
            ?: if (paidAmount >= amount) CreditCardStatement.STATUS_PAID else CreditCardStatement.STATUS_UNPAID,
    )

    private fun loan(
        id: Long = 1L,
        principal: Long = yuan(500_000),
        dueDate: Long? = day("2026-09-15"),
        settled: Boolean = false,
    ) = Loan(
        id = id,
        bankCode = "ICBC",
        bankName = "工商银行",
        originalPrincipalMinor = principal,
        currency = "CNY",
        purpose = "房贷",
        dueDate = dueDate,
        notes = "",
        settled = settled,
    )

    private fun investment(
        id: Long = 1L,
        principal: Long = yuan(100_000),
        maturityDate: Long? = day("2026-09-20"),
        settled: Boolean = false,
    ) = Investment(
        id = id,
        bankCode = "",
        bankName = "某理财",
        costMinor = principal,
        currency = "CNY",
        notes = "",
        maturityDate = maturityDate,
        settled = settled,
    )

    private fun input(
        cards: List<TestCard> = listOf(card()),
        statements: List<CreditCardStatement> = listOf(statement()),
        loans: List<Loan> = emptyList(),
        investments: List<Investment> = emptyList(),
        fxConfigured: Boolean = true,
        fxLatestMillis: Long? = today,
        fxLastAttemptMillis: Long? = null,
        bocQuoteMillis: Long? = today,
        hasForeignBill: Boolean = false,
        /** 统一账户 id 集合：只放真正统一的账户，不要拿「accountId 非空」代替。 */
        unifiedAccountIds: Set<Long> = emptySet(),
        /** 统一账户 id → 账户名。 */
        accountNames: Map<Long, String> = emptyMap(),
    ) = TodoInput(
        todayMillis = today,
        cards = cards.map { it.card },
        statements = statements,
        loans = loans,
        investments = investments,
        fxConfigured = fxConfigured,
        fxLatestMillis = fxLatestMillis,
        fxLastAttemptMillis = fxLastAttemptMillis,
        bocQuoteMillis = bocQuoteMillis,
        hasForeignBill = hasForeignBill,
        unifiedAccountIds = unifiedAccountIds,
        accountNames = accountNames,
        // 卡种名在卡面上，不传就只剩「招商银行 未配置…」，下面那两条断言会测不到东西。
        facesByCard = cards.associate { it.card.id to listOf(it.face) },
    )

    // ─── 卡片生命周期（2.7）：注销的卡一条提醒都不该有 ───

    @Test
    fun `已注销卡片不产生待办但历史账单仍提醒还款`() {
        val todos = generateTodos(
            input(
                cards = listOf(card(lifecycle = Card.LIFECYCLE_CLOSED)),
                statements = listOf(statement(dueDate = day("2026-09-12"))),
            )
        )
        // 卡片注销后不再催「本期账单未录入」
        assertTrue(todos.none { it.kind == TodoKind.MISSING_CURRENT_STATEMENT })
        // 但已经欠着的钱还要还，还款提醒必须留着
        val due = todos.single { it.kind == TodoKind.UPCOMING_REPAYMENT }
        assertEquals("招商银行信用卡 2 天后还款", due.title)
    }

    @Test
    fun `暂停与冻结的卡片照常提醒`() {
        listOf(Card.LIFECYCLE_PAUSED, Card.LIFECYCLE_FROZEN).forEach { status ->
            val paused = listOf(card(lifecycle = status))
            // ① 本月账单还没录入时，照样催录入
            val missing = generateTodos(input(cards = paused, statements = emptyList()))
            assertTrue("$status 应当仍然提醒录入本期账单", missing.any { it.kind == TodoKind.MISSING_CURRENT_STATEMENT })
            // ② 已有未还清账单、且临期时，照样提醒还款（默认账单的还款日在 9/25，太久远，这里换成临期的那张）
            val due = generateTodos(input(cards = paused, statements = listOf(statement(dueDate = day("2026-09-12")))))
            assertTrue("$status 应当仍然提醒还款", due.any { it.kind == TodoKind.UPCOMING_REPAYMENT })
        }
    }

    // ─── 汇率服务：未配置 / 从未取到数据，两者互斥且优先级明确 ───

    /**
     * 「这次运行成功拿到过报价」就不再报故障。
     *
     * 1.3 起汇率不落库：没有「三天前的缓存」可拿，也就不存在「缓存过期」这种状态。
     * 只要成功过一次，折算与区间就有据可依；之后再失败由各页面自己显示缺汇率。
     */
    @Test
    fun `曾经成功拿到过报价时不再报故障`() {
        val todos = generateTodos(
            input(fxLatestMillis = day("2026-09-01"), fxLastAttemptMillis = day("2026-09-10"))
        )
        assertTrue(todos.none { it.kind == TodoKind.FX_SYNC_FAILED })
    }

    @Test
    fun `从未成功取到过汇率才算故障`() {
        val todos = generateTodos(input(fxLatestMillis = null, fxLastAttemptMillis = today))
        assertTrue(todos.any { it.kind == TodoKind.FX_SYNC_FAILED })
    }

    @Test
    fun `成功取到过汇率后不再提示失败`() {
        val todos = generateTodos(
            input(fxLatestMillis = today, fxLastAttemptMillis = day("2026-09-08"))
        )
        assertTrue(todos.none { it.kind == TodoKind.FX_SYNC_FAILED })
    }

    // ─── 中国银行官方牌价（2.8.1）：只有真有外币账单才催 ───

    @Test
    fun `有外币账单但没有官方牌价时提示更新牌价`() {
        val todos = generateTodos(input(bocQuoteMillis = null, hasForeignBill = true))
        val item = todos.single { it.kind == TodoKind.BOC_QUOTE_STALE }
        assertEquals(PlanningTarget.FxRepayment, item.target)
    }

    @Test
    fun `官方牌价是昨天时仍然提示更新`() {
        val todos = generateTodos(input(bocQuoteMillis = day("2026-09-09"), hasForeignBill = true))
        assertTrue(todos.any { it.kind == TodoKind.BOC_QUOTE_STALE })
    }

    @Test
    fun `官方牌价是今天且没有外币账单时完全不提示`() {
        val todos = generateTodos(input(bocQuoteMillis = today, hasForeignBill = false))
        assertTrue(todos.none { it.kind == TodoKind.BOC_QUOTE_STALE })
    }

    @Test
    fun `没有外币账单即使没有牌价也不打扰`() {
        val todos = generateTodos(input(bocQuoteMillis = null, hasForeignBill = false))
        assertTrue(todos.none { it.kind == TodoKind.BOC_QUOTE_STALE })
    }

    @Test
    fun `未配置汇率时不提示同步失败`() {
        val todos = generateTodos(
            input(fxConfigured = false, fxLatestMillis = null, fxLastAttemptMillis = today)
        )
        assertTrue(todos.any { it.kind == TodoKind.FX_NOT_CONFIGURED })
        assertTrue(todos.none { it.kind == TodoKind.FX_SYNC_FAILED })
    }

    // ─── 天数分档 ───

    @Test
    fun `还款日当天算作紧急而不是逾期`() {
        val todos = generateTodos(input(statements = listOf(statement(dueDate = today))))
        val due = todos.single { it.kind == TodoKind.UPCOMING_REPAYMENT }
        assertEquals(TodoPriority.URGENT, due.priority)
        assertEquals("招商银行信用卡 0 天后还款", due.title)
    }

    @Test
    fun `三天内算紧急`() {
        val todos = generateTodos(input(statements = listOf(statement(dueDate = day("2026-09-13")))))
        assertEquals(TodoPriority.URGENT, todos.single { it.kind == TodoKind.UPCOMING_REPAYMENT }.priority)
    }

    @Test
    fun `四到七天算近期`() {
        val todos = generateTodos(input(statements = listOf(statement(dueDate = day("2026-09-15")))))
        assertEquals(TodoPriority.SOON, todos.single { it.kind == TodoKind.UPCOMING_REPAYMENT }.priority)
    }

    @Test
    fun `正好七天的账单仍然提醒`() {
        val todos = generateTodos(input(statements = listOf(statement(dueDate = day("2026-09-17")))))
        assertTrue(todos.any { it.kind == TodoKind.UPCOMING_REPAYMENT })
    }

    @Test
    fun `超过七天的账单不提醒`() {
        val todos = generateTodos(input(statements = listOf(statement(dueDate = day("2026-09-18")))))
        assertTrue(todos.none { it.kind == TodoKind.UPCOMING_REPAYMENT })
    }

    @Test
    fun `已过还款日算逾期并带天数`() {
        val todos = generateTodos(input(statements = listOf(statement(dueDate = day("2026-09-07")))))
        val overdue = todos.single { it.kind == TodoKind.OVERDUE_STATEMENT }
        assertEquals(TodoPriority.OVERDUE, overdue.priority)
        assertEquals("招商银行账单已逾期 3 天", overdue.title)
        assertEquals(PlanningTarget.Statements, overdue.target)
    }

    // ─── 完成即消失 ───

    @Test
    fun `账单还清后还款待办消失`() {
        val todos = generateTodos(input(statements = listOf(statement(amount = yuan(1000), paidAmount = yuan(1000)))))
        assertTrue(todos.none { it.kind == TodoKind.UPCOMING_REPAYMENT || it.kind == TodoKind.OVERDUE_STATEMENT })
    }

    @Test
    fun `部分还款后待还金额取剩余值`() {
        val todos = generateTodos(
            input(statements = listOf(statement(amount = yuan(1000), paidAmount = yuan(400), dueDate = day("2026-09-13"))))
        )
        val due = todos.single { it.kind == TodoKind.UPCOMING_REPAYMENT }
        assertTrue("明细应展示剩余 600", due.detail.contains("600"))
    }

    @Test
    fun `状态与已还金额不一致时以待还金额为准`() {
        // 编辑账单金额、迁移旧数据都可能留下 status=UNPAID 但已还金额已覆盖账单金额的记录；
        // 这种记录其实没有待还，不该继续生成逾期提醒。
        val stale = statement(amount = yuan(1000), paidAmount = yuan(1000), status = CreditCardStatement.STATUS_UNPAID)
        val todos = generateTodos(input(statements = listOf(stale)))
        assertTrue(todos.none { it.kind == TodoKind.UPCOMING_REPAYMENT || it.kind == TodoKind.OVERDUE_STATEMENT })
    }

    @Test
    fun `金额被调大后重新产生还款待办`() {
        // 反向情形：状态写着已还清，但账单金额被改大，实际还有待还，必须继续提醒。
        val stale = statement(
            amount = yuan(1200),
            paidAmount = yuan(1000),
            dueDate = day("2026-09-13"),
            status = CreditCardStatement.STATUS_PAID,
        )
        val todos = generateTodos(input(statements = listOf(stale)))
        val due = todos.single { it.kind == TodoKind.UPCOMING_REPAYMENT }
        assertTrue("明细应展示剩余 200", due.detail.contains("200"))
    }

    // ─── 本期账单未录入 ───

    @Test
    fun `账单日已过且未录入时生成一条汇总待办`() {
        val todos = generateTodos(input(statements = emptyList()))
        val missing = todos.single { it.kind == TodoKind.MISSING_CURRENT_STATEMENT }
        assertEquals("1 张信用卡尚未录入本期账单", missing.title)
        assertEquals(TodoPriority.SOON, missing.priority)
    }

    @Test
    fun `账单日未到时不催录入`() {
        // 账单日 20 号，今天是 10 号——本期账单还没出。
        val todos = generateTodos(input(cards = listOf(card(billingDay = 20)), statements = emptyList()))
        assertTrue(todos.none { it.kind == TodoKind.MISSING_CURRENT_STATEMENT })
    }

    @Test
    fun `已录入本期账单后不再提醒`() {
        val todos = generateTodos(input(statements = listOf(statement())))
        assertTrue(todos.none { it.kind == TodoKind.MISSING_CURRENT_STATEMENT })
    }

    /**
     * 统一账户的账单挂在 `accountId` 上，而**代表卡**是按银行挑 id 最小的一张
     * （见 `billingRepresentativeCards`），合并账单留下的 keeper 却是按月 + 币种各挑各的
     * （见 `CreditAccountRepository.enable`）。两者本来就可能不是同一张卡——
     * 这里就把它们刻意错开：代表卡是 1 号，账单的 cardId 却是 2 号。
     *
     * 2026-09-22 用户报的「已配账单、待办仍催配置本月账单」就是这个。
     */
    @Test
    fun `统一账户按账户判定已录入_代表卡与账单卡不同也不催`() {
        val todos = generateTodos(
            input(
                cards = listOf(card(id = 1L, accountId = 100L)),
                statements = listOf(
                    statement(
                        id = 7L, cardId = 2L, accountId = 100L,
                        subjectType = CreditCardStatement.SUBJECT_ACCOUNT,
                    )
                ),
                unifiedAccountIds = setOf(100L),
                accountNames = mapOf(100L to "个人消费账户"),
            )
        )
        assertTrue(
            "账单已归账户，就不该再按代表卡的 cardId 去比对",
            todos.none { it.kind == TodoKind.MISSING_CURRENT_STATEMENT }
        )
    }

    /** 反向守卫：归属账户的账单不能把「按卡管理」的卡也一并算成已录入。 */
    @Test
    fun `按卡管理的卡不会被别家账户的账单顶掉录入状态`() {
        val todos = generateTodos(
            input(
                cards = listOf(card(id = 1L, accountId = null)),
                statements = listOf(statement(id = 7L, cardId = 9L, accountId = 100L)),
                unifiedAccountIds = setOf(100L),
                accountNames = mapOf(100L to "个人消费账户"),
            )
        )
        assertTrue(
            "1 号卡是按卡管理的，它本月确实没录账单",
            todos.any { it.kind == TodoKind.MISSING_CURRENT_STATEMENT }
        )
    }

    /**
     * 「accountId 非空」**不能**当作统一账户：24 版迁移给每张信用卡都补了
     * 一个属于自己的账户，照那个判会把所有卡都当成统一账户、把所有账单都算成已录入。
     */
    @Test
    fun `卡片自有账户不算统一账户`() {
        val todos = generateTodos(
            input(
                cards = listOf(card(id = 1L, accountId = 100L)),
                statements = emptyList(),
                // 100 不在集合里 = 这是卡片自有的账户，不是统一账户
                unifiedAccountIds = setOf(999L),
            )
        )
        assertTrue(todos.any { it.kind == TodoKind.MISSING_CURRENT_STATEMENT })
    }

    @Test
    fun `统一账户的资料缺失待办显示账户名而不是成员卡名`() {
        val todos = generateTodos(
            input(
                cards = listOf(
                    card(
                        id = 1L, cardName = "星巴克联名信用卡",
                        billingDay = null, repaymentDay = null, accountId = 100L
                    )
                ),
                statements = emptyList(),
                unifiedAccountIds = setOf(100L),
                accountNames = mapOf(100L to "招商银行个人消费账户"),
            )
        )
        val title = todos.single { it.kind == TodoKind.MISSING_CARD_DATES }.title
        assertEquals("招商银行个人消费账户 未配置账单日和还款日", title)
        assertTrue("成员卡名不该出现在待办里", !title.contains("星巴克"))
    }

    @Test
    fun `统一账户账单的还款明细用账户名`() {
        val todos = generateTodos(
            input(
                cards = listOf(card(id = 1L, accountId = 100L)),
                statements = listOf(
                    statement(
                        id = 7L, cardId = 2L, accountId = 100L,
                        dueDate = day("2026-09-12"),
                        subjectType = CreditCardStatement.SUBJECT_ACCOUNT,
                    )
                ),
                unifiedAccountIds = setOf(100L),
                accountNames = mapOf(100L to "招商银行个人消费账户"),
            )
        )
        val detail = todos.single { it.kind == TodoKind.UPCOMING_REPAYMENT }.detail
        assertTrue("明细应以账户名开头，实际：$detail", detail.startsWith("招商银行个人消费账户 ·"))
        assertTrue("成员卡名不该出现在待办里", !detail.contains("经典白金卡"))
    }

    // ─── 资料缺失 ───

    @Test
    fun `缺少账单日与还款日时列出缺哪一项`() {
        val todos = generateTodos(
            input(cards = listOf(card(billingDay = null, repaymentDay = null)), statements = emptyList())
        )
        val info = todos.single { it.kind == TodoKind.MISSING_CARD_DATES }
        assertEquals(TodoPriority.INFO, info.priority)
        assertEquals("招商银行 经典白金卡 未配置账单日和还款日", info.title)
        assertEquals(PlanningTarget.Card(1L), info.target)
    }

    @Test
    fun `只缺还款日时只列出还款日`() {
        val todos = generateTodos(
            input(cards = listOf(card(billingDay = 5, repaymentDay = null)), statements = emptyList())
        )
        assertEquals("招商银行 经典白金卡 未配置还款日", todos.single { it.kind == TodoKind.MISSING_CARD_DATES }.title)
    }

    // ─── 卡片生命周期 ───

    @Test
    fun `已注销卡片不再产生任何待办`() {
        val todos = generateTodos(
            input(
                cards = listOf(card(lifecycle = Card.LIFECYCLE_CLOSED, billingDay = null, repaymentDay = null)),
                statements = emptyList(),
                loans = listOf(loan()),
            )
        )
        assertTrue(todos.none { it.kind == TodoKind.MISSING_CARD_DATES })
        assertTrue(todos.none { it.kind == TodoKind.MISSING_CURRENT_STATEMENT })
    }

    @Test
    fun `已注销卡片的历史账单仍然提醒还款`() {
        val todos = generateTodos(
            input(
                cards = listOf(card(lifecycle = Card.LIFECYCLE_CLOSED)),
                statements = listOf(statement(dueDate = day("2026-09-12"))),
            )
        )
        assertTrue("历史账单与卡片是否注销无关", todos.any { it.kind == TodoKind.UPCOMING_REPAYMENT })
    }

    @Test
    fun `暂停使用的卡片仍然产生提醒`() {
        val todos = generateTodos(
            input(cards = listOf(card(lifecycle = Card.LIFECYCLE_PAUSED)), statements = listOf(statement(dueDate = today)))
        )
        assertTrue(todos.any { it.kind == TodoKind.UPCOMING_REPAYMENT })
    }

    @Test
    fun `借记卡不参与账单类提醒`() {
        val todos = generateTodos(
            input(cards = listOf(card(type = CardType.DEBIT)), statements = emptyList())
        )
        assertTrue(todos.none { it.kind == TodoKind.MISSING_CARD_DATES || it.kind == TodoKind.MISSING_CURRENT_STATEMENT })
    }

    // ─── 贷款与投资 ───

    @Test
    fun `贷款七天内到期进入紧急`() {
        val todos = generateTodos(input(loans = listOf(loan(dueDate = day("2026-09-15")))))
        val due = todos.single { it.kind == TodoKind.LOAN_DUE }
        assertEquals(TodoPriority.SOON, due.priority)
        assertEquals("房贷将在 5 天内到期", due.title)
    }

    @Test
    fun `已结清贷款不再提醒`() {
        val todos = generateTodos(input(loans = listOf(loan(settled = true))))
        assertTrue(todos.none { it.kind == TodoKind.LOAN_DUE })
    }

    @Test
    fun `投资按三十天窗口提醒`() {
        val todos = generateTodos(input(investments = listOf(investment(maturityDate = day("2026-10-05")))))
        assertTrue(todos.any { it.kind == TodoKind.INVESTMENT_MATURITY })
    }

    @Test
    fun `投资超出三十天窗口不提醒`() {
        val todos = generateTodos(input(investments = listOf(investment(maturityDate = day("2026-11-01")))))
        assertTrue(todos.none { it.kind == TodoKind.INVESTMENT_MATURITY })
    }

    // ─── 汇率服务 ───

    @Test
    fun `汇率未启用时提示一次`() {
        val todos = generateTodos(input(fxConfigured = false))
        assertEquals(1, todos.count { it.kind == TodoKind.FX_NOT_CONFIGURED })
        assertTrue(todos.none { it.kind == TodoKind.FX_SYNC_FAILED })
    }

    @Test
    fun `这次运行成功取到过汇率就不提示`() {
        val todos = generateTodos(input(fxLatestMillis = day("2026-09-07")))
        assertTrue(todos.none { it.kind == TodoKind.FX_SYNC_FAILED || it.kind == TodoKind.FX_NOT_CONFIGURED })
    }

    @Test
    fun `一次都没尝试过时不打扰用户`() {
        // 刚启动、或者当前没有外币需求：没有尝试就没有失败，不该红一条
        val todos = generateTodos(input(fxLatestMillis = null, fxLastAttemptMillis = null))
        assertTrue(todos.none { it.kind == TodoKind.FX_SYNC_FAILED })
        assertTrue(todos.none { it.kind == TodoKind.FX_NOT_CONFIGURED })
    }

    // ─── 排序稳定性 ───

    @Test
    fun `逾期排在最前资料类排在最后`() {
        val todos = generateTodos(
            input(
                cards = listOf(card(billingDay = null, repaymentDay = null)),
                statements = listOf(statement(dueDate = day("2026-09-01"))),
                loans = listOf(loan(dueDate = day("2026-09-14"))),
            )
        )
        assertEquals(TodoPriority.OVERDUE, todos.first().priority)
        assertEquals(TodoPriority.INFO, todos.last().priority)
    }

    @Test
    fun `同样输入两次生成的 id 完全一致`() {
        val first = generateTodos(input()).map { it.id }
        val second = generateTodos(input()).map { it.id }
        assertEquals(first, second)
    }
}
