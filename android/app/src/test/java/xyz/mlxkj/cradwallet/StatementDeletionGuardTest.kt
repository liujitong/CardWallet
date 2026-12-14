package xyz.mlxkj.cradwallet

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 账单删除必须是**物理删除**的守卫（2026-09-26 回归）。
 *
 * ## 真实事故
 *
 * 用户删掉一条 9 月账单后，想重新记一条同月同卡同币种的账单，界面上却一直报
 * 「该卡本月已有相同币种账单」，怎么都建不回来。
 *
 * 根因是**墓碑 + 唯一索引打架**：`credit_card_statements` 上有唯一索引
 * `(cardId, billingMonth, currency)`，**它不认识 `deletedAt`**。走墓碑时被删的行
 * 还留在表里，仍然占着那个键，于是再插一条同键账单必定撞唯一约束。
 * 实测（模拟器库快照）：
 *
 * ```
 * INSERT ... (cardId=13,'2026-09','CNY')
 * → UNIQUE constraint failed: credit_card_statements.cardId, billingMonth, currency
 * ```
 *
 * ## 定下的规则
 *
 * 项目总体原则仍是「删除只写墓碑」，但**账单不是实体，是可重建的台账记录**：
 * 它的价值在于当下这笔数字对不对，而不在于「这里曾经有过一笔被删的账」。
 * 所以账单（连同其从属的还款流水）走真删除。
 *
 * 这些断言只在**剥掉注释的可执行代码**上做（见 [SourceScan]），
 * 否则 KDoc 里解释「为什么不用墓碑」的段落会被当成违规。
 */
class StatementDeletionGuardTest {

    private val base = File("src/main/java/xyz/mlxkj/cradwallet")
    private fun source(relative: String): String {
        val file = File(base, relative)
        assertTrue("找不到源码：$relative", file.exists())
        return file.readText()
    }

    private fun code(relative: String) = SourceScan.code(source(relative))

    private val statementRepo =
        "data/repository/CreditCardStatementRepository.kt"
    private val statementDao =
        "data/dao/CreditCardStatementDao.kt"
    private val paymentDao =
        "data/dao/StatementPaymentDao.kt"
    private val accountRepo =
        "data/repository/CreditAccountRepository.kt"

    /** 删账单不许再写墓碑——写墓碑就会留下占着唯一索引的行，删了就再也建不回来。 */
    @Test
    fun deletingAStatementMustNotTombstoneIt() {
        val body = code(statementRepo)
            .substringAfter("suspend fun deleteById(id: Long)")
            .substringBefore("suspend fun purgeTombstoned")
        assertTrue("deleteById 里找不到物理删除调用", body.contains("deleteByIdHard"))
        assertFalse(
            "账单删除必须真删：写墓碑会让唯一索引 (cardId, billingMonth, currency) 一直被占，" +
                "用户删掉后重建同月账单会报「该卡本月已有相同币种账单」。",
            body.contains("tombstone(\"credit_card_statements\"") ||
                body.contains("tombstoneWhere(\"credit_card_statements\"")
        )
    }

    /** 从属流水也要真删：账单没了、流水还占行，对账会看到没有主体的负额流水。 */
    @Test
    fun deletingAStatementAlsoHardDeletesItsPayments() {
        val body = code(statementRepo)
            .substringAfter("suspend fun deleteById(id: Long)")
            .substringBefore("suspend fun purgeTombstoned")
        assertTrue(
            "删账单必须同时物理删除它的还款流水",
            body.contains("deleteByIdHard")
        )
        assertFalse(
            "流水也不该留墓碑：账单都真删了，墓碑流水只是孤儿",
            body.contains("tombstone(\"statement_payments\"")
        )
    }

    /** DAO 必须提供真删除入口；不许只剩墓碑式写法。 */
    @Test
    fun daoMustExposeHardDelete() {
        val dao = code(statementDao)
        assertTrue("DAO 缺少 deleteByIdHard", dao.contains("suspend fun deleteByIdHard"))
        assertTrue(
            "deleteByIdHard 必须是 DELETE 语句",
            dao.contains("DELETE FROM credit_card_statements")
        )
        assertTrue(
            "还款流水 DAO 也要有真删除",
            code(paymentDao).contains("DELETE FROM statement_payments")
        )
    }

    /**
     * 删之前已经存在的墓碑行必须有清理路径。
     *
     * 真删除只对新发生的删除生效；**本次改动之前**被墓碑化的行还躺在表里占位。
     * 老库（比如用户手上那份）必须靠清理才能恢复正常，否则「修了却还是建不回来」。
     */
    @Test
    fun legacyTombstonedRowsHaveACleanupPath() {
        val dao = code(statementDao)
        assertTrue(
            "DAO 缺少 tombstonedFor：查不到遗留墓碑行就没法给新建让路",
            dao.contains("suspend fun tombstonedFor")
        )
        assertTrue(
            "tombstonedFor 必须只看墓碑行（deletedAt IS NOT NULL）",
            dao.contains("deletedAt IS NOT NULL")
        )
        assertTrue(
            "仓储缺少 purgeTombstoned",
            code(statementRepo).contains("suspend fun purgeTombstoned")
        )
    }

    /**
     * 保存路径必须先清理同键墓碑行，否则用户手动删掉的那条会把新建位置一直卡死。
     *
     * 用「清理调用出现在 upsert 之前」判定：两者顺序反了，先撞唯一约束、清理白做。
     */
    @Test
    fun savePurgesTombstonesBeforeInserting() {
        val body = code("ui/statement/CreditCardStatementViewModel.kt")
            .substringAfter("fun save(")
        val purge = body.indexOf("purgeTombstoned")
        val upsert = body.indexOf("repository.upsert")
        assertTrue("save 里找不到 purgeTombstoned", purge >= 0)
        assertTrue("save 里找不到 repository.upsert", upsert >= 0)
        assertTrue(
            "清理墓碑必须发生在写入之前，否则先撞唯一约束、清理白做",
            purge < upsert
        )
    }

    /**
     * 清理范围必须盖住**该账户的全部成员卡**，不能只清代表卡。
     *
     * 统一账户下「代表卡」只是成员里 id 最小的一张，历史账单却可能挂在任意一张
     * 成员卡上（实测：招商银行个人消费账户代表卡是 12，占着唯一索引的墓碑却在 13）。
     * 只按 `subject.cardId` 清 = 清了个空，用户看到的仍是「删了建不回来」。
     */
    @Test
    fun savePurgesEveryMemberCardOfTheAccount() {
        val body = code("ui/statement/CreditCardStatementViewModel.kt")
            .substringAfter("fun save(")
        val upsert = body.indexOf("repository.upsert")
        val clearing = body.substring(0, if (upsert >= 0) upsert else body.length)
        assertTrue(
            "清理必须覆盖账户成员卡：统一账户的代表卡不等于历史账单的落点卡",
            clearing.contains("activeMembers(")
        )
        assertTrue(
            "清理必须把成员卡 id 收集进同一个集合",
            clearing.contains("purgeCardIds")
        )
        // 清理必须发生在 recorded 解析之后，否则「编辑既有账单」时清的是另一张卡。
        val recorded = clearing.indexOf("val recorded")
        val purge = clearing.indexOf("purgeTombstoned")
        assertTrue("save 里找不到 val recorded", recorded >= 0)
        assertTrue("save 里找不到 purgeTombstoned", purge >= 0)
        assertTrue(
            "要先解析出既有账单（recorded），再按它真正归属的卡清理；" +
                "顺序反了会清错卡，旧墓碑照样占着唯一索引",
            recorded < purge
        )
    }

    /**
     * 清理入口要能一次收多张卡。
     *
     * 单卡签名保留即可，但 must 有 Collection 版本 —— 否则统一账户场景退化成
     * 「只能清代表卡」，前面那条不变量就守不住了。
     */
    @Test
    fun purgeAcceptsMultipleCards() {
        val repo = code(statementRepo)
        assertTrue(
            "purgeTombstoned 必须提供 Collection<Long> 重载，才能一次清完账户全部成员卡",
            repo.contains("suspend fun purgeTombstoned(cardIds: Collection<Long>")
        )
        assertTrue(
            "单卡签名仍要保留（编辑既有账单等调用点需要）",
            repo.contains("suspend fun purgeTombstoned(cardId: Long")
        )
    }

    /**
     * 「账单跟卡走」：卡被搬进另一个账户时，**它自己的**账单要跟着改归属。
     *
     * 用户明确要求这条（2026-09-26）：两张卡归属对调后，「账单跟卡走」。
     * 不搬的话，账单页会把它们继续算在旧账户名下 —— 用户看到的是
     * 「卡移走了，账单还赖在老账户里」。
     */
    @Test
    fun movingACardCarriesItsStatements() {
        val repo = code(accountRepo)
        val body = repo.substringAfter("suspend fun joinAccount(")
            .substringBefore("suspend fun detachFromShared(")
        assertTrue(
            "joinAccount（搬卡）必须把这张卡的账单一起搬走",
            body.contains("moveStatementsTo(")
        )
        val setAccount = body.indexOf("setAccountId")
        val moveBills = body.indexOf("moveStatementsTo(")
        assertTrue("joinAccount 里找不到 setAccountId", setAccount >= 0)
        assertTrue("joinAccount 里找不到 moveStatementsTo", moveBills >= 0)
        assertTrue(
            "先改卡片归属、再搬账单：反过来的话中间态里账单指向一个卡还没去的账户",
            setAccount < moveBills
        )
    }

    /**
     * 搬账单只能搬**这张卡自己的**，不能连坐同一账户下别人的账单。
     *
     * 共享账户下多张卡各有各的账单，搬一张不该把邻座的也带走。
     */
    @Test
    fun carryingStatementsOnlyTouchesThatCard() {
        val dao = code(statementDao)
        assertTrue(
            "DAO 缺少 moveCardStatementsToAccount",
            dao.contains("suspend fun moveCardStatementsToAccount")
        )
        val update = dao.substringAfter("suspend fun moveCardStatementsToAccount")
            .substringBefore(")")
        assertTrue(
            "搬账单必须按 cardId 限定范围",
            dao.contains("WHERE cardId = :cardId AND subjectType = 'CARD' AND deletedAt IS NULL")
        )
        assertTrue(
            "账户级账单的主体是账户，不能被某一张卡搬走",
            !dao.contains("WHERE cardId = :cardId AND deletedAt IS NULL")
        )
        assertTrue(
            "只搬未删除的账单，墓碑行不该被复活",
            dao.contains("deletedAt IS NULL AND accountId <> :accountId")
        )
    }
}
