package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.fail
import xyz.mlxkj.cradwallet.data.statement.statementOwnerId
import java.io.File

/**
 * 账单归属的回归测试。
 *
 * 真实事故：一笔挂在「长城万事达金卡数字版」上的账单，后来被记成了
 * 「中国银行个人消费账户」。原因是保存时取「卡片**现在**所属的账户」，
 * 而账单主体是账户、账户的成员卡随时会被搬动，
 * 于是从另一个主体打开同一张卡的账单保存一次，这笔账就改姓了。
 *
 * 规则：**编辑既有账单绝不改写它的账户归属**；只有新建才落到卡片当前的账户。
 */
class StatementOwnershipTest {

    private val base = File("src/main/java/xyz/mlxkj/cradwallet")
    private fun source(relative: String): String {
        val file = File(base, relative)
        assertTrue("找不到源码：$relative", file.exists())
        return file.readText()
    }

    @Test fun editingKeepsRecordedOwner() = assertEquals(
        8L,
        statementOwnerId(hasExisting = true, recordedAccountId = 8L, subjectAccountId = 23L, cardAccountId = 23L)
    )

    @Test fun editingFromAnotherAccountDoesNotMoveBill() = assertEquals(
        7L,
        statementOwnerId(hasExisting = true, recordedAccountId = 7L, subjectAccountId = 23L, cardAccountId = 23L)
    )

    /** 历史老账单没写 accountId：退回卡片现在的账户，而不是让用户没法保存。 */
    @Test fun legacyBillWithoutOwnerFallsBackToCardAccount() = assertEquals(
        23L,
        statementOwnerId(hasExisting = true, recordedAccountId = null, subjectAccountId = 11L, cardAccountId = 23L)
    )

    @Test fun newBillUsesSubjectAccount() = assertEquals(
        23L,
        statementOwnerId(hasExisting = false, recordedAccountId = 8L, subjectAccountId = 23L, cardAccountId = 7L)
    )

    @Test fun newBillFallsBackToCardAccount() = assertEquals(
        7L,
        statementOwnerId(hasExisting = false, recordedAccountId = null, subjectAccountId = null, cardAccountId = 7L)
    )

    @Test fun ownerlessBillRefusesToSave() {
        runCatching {
            statementOwnerId(hasExisting = false, recordedAccountId = null, subjectAccountId = null, cardAccountId = null)
        }.onSuccess { fail("卡片没有账户时应当拒绝保存") }
    }

    @Test fun editingOwnerlessBillRefusesToSave() {
        runCatching {
            statementOwnerId(hasExisting = true, recordedAccountId = null, subjectAccountId = null, cardAccountId = null)
        }.onSuccess { fail("账单连账户都找不出来时应当拒绝保存") }
    }

    /**
     * 守卫：ViewModel 里不许再出现 `subject.accountId ?:` 这种「先用主体、最后才认旧归属」
     * 的写法——只要圆括号里第一顺位是主体，编辑账单就会改写归属。
     */
    @Test fun viewModelDelegatesOwnershipToStatementOwnership() {
        val code = SourceScan.code(source("ui/statement/CreditCardStatementViewModel.kt"))
        assertTrue("保存账单必须调用 statementOwnerId 裁定归属", code.contains("statementOwnerId("))
        assertTrue(
            "禁止再把 subject.accountId 作为归属的第一顺位",
            !code.contains("val owner = subject.accountId")
        )
        assertEquals("归属裁定只能有一处实现", 1, SourceScan.count(code, "statementOwnerId("))
    }

    /**
     * 守卫：账单编辑弹窗的主体在编辑态只读。
     * 允许改选 = 用户可以在另一个账户名下打开这张卡的账单并把它改姓。
     */
    @Test fun editorDoesNotOfferSubjectSwitchWhenEditing() {
        val text = source("ui/statement/CreditCardStatementScreen.kt")
        assertTrue(
            "编辑态必须渲染只读主体 RecordedOwner（要带上账户名，账户级账单显示账户而不是卡）",
            text.contains("existing != null -> RecordedOwner(existing, accountNames)")
        )
        assertTrue("RecordedOwner 必须存在", SourceScan.code(text).contains("private fun RecordedOwner("))
        assertTrue(
            "编辑态不许出现可改选主体的下拉",
            !SourceScan.code(text).substringAfter("existing != null -> RecordedOwner")
                .substringBefore("else -> SubjectPicker").contains("SubjectPicker(")
        )
    }

    /**
     * 守卫：账单归属与「卡片是否还在」彻底解耦。
     *
     * 1.4 的事故：账户级账单被钉在写入当时 id 最小的成员卡上，那张卡一注销，
     * 整段账户历史就被界面标成「卡片已注销」，还款也无法同步减负债。
     *
     * 现在的判据只有 `subjectType`：
     * * 归属条按 `isAccountLevel` 走账户名，**不再接收统一账户 id 集合**
     *   （那个集合会随卡注销/移出而变化，正是归属漂移的来源）；
     * * 「卡片已注销」只允许出现在按卡管理的账单上，且只能是提示、不能拦住还款。
     */
    @Test fun ownerLabelAndPaymentFollowSubjectTypeNotCardLiveness() {
        val screen = SourceScan.code(source("ui/statement/CreditCardStatementScreen.kt"))
        assertTrue(
            "归属条必须按账单主体判，而不是靠外部传入的统一账户集合",
            screen.contains("if (statement.isAccountLevel)")
        )
        assertTrue(
            "归属条不许再接收 unifiedAccountIds（它随卡片增删变化，会让归属漂移）",
            !Regex("statementOwnerLabel\\([^)]*unifiedAccountIds").containsMatchIn(screen)
        )
        assertTrue(
            "「卡片已注销」只能给按卡管理的账单，且不得拦下账户级账单的还款",
            screen.contains("!statement.isAccountLevel && cards.none { it.id == statement.cardId }")
        )
        assertTrue(
            "还款并减少负债不得再用「卡是否还在」当开关",
            !screen.contains("enabled = cards.any { it.id == bill.cardId }")
        )
        val vm = SourceScan.code(source("ui/statement/CreditCardStatementViewModel.kt"))
        assertTrue(
            "新建账单必须显式写入主体类型",
            vm.contains("CreditCardStatement.SUBJECT_ACCOUNT") && vm.contains("CreditCardStatement.SUBJECT_CARD")
        )
    }

    /**
     * 守卫：统一账户判据只有一个来源。
     *
     * 归属条已经不用它了，但「哪些账户算统一账户」仍由仓储唯一实现——
     * 别的页面（账户管理、提醒折叠）还要用，不许各写一份。
     */
    @Test fun unifiedAccountCriterionHasSingleSource() {
        val repo = SourceScan.code(source("data/repository/CreditAccountRepository.kt"))
        assertTrue(
            "仓储里必须复用 unifiedAccountsOf，不许另写一套判据",
            repo.contains("fun observeUnifiedAccountIds()") &&
                repo.contains("unifiedAccountsOf(accounts, cards, banks).keys")
        )
    }
}
