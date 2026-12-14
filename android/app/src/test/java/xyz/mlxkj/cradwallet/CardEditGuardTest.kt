package xyz.mlxkj.cradwallet

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 编辑卡片的基本信息时，**绝不能碰归属**。
 *
 * 6.0.0-7 用户实测：随便改一下卡片，欠款就没了，而银行页也没有修改入口。
 * 完整链条是：
 *
 * 1. 编辑页构造的 `Card(...)` 不带 `accountId`（实体默认值就是 `null`）；
 * 2. `@Update` 是**全字段覆盖** → `cards.accountId` 被清成 NULL；
 * 3. `ensureOwnAccount()` 见这张卡没有账户 → 新建一个**空账户**并把卡指过去；
 * 4. 原来那笔欠款留在旧账户上，卡上自然就「没有欠款」了；
 * 5. 旧账户成了无卡账户，界面上没有角落能改它（用户原话：「就交给了银行，
 *    而且银行是没有任何修改方式的」）。
 *
 * 触发门槛极低——编辑**任意一张**卡都会中招，所以给它一条读源码的守卫。
 * （行为测试要造完整库才跑得起来，而这条约束的后果是「用户钱的事」。）
 */
class CardEditGuardTest {

    private val base = File("src/main/java/xyz/mlxkj/cradwallet")

    private fun source(relative: String): String {
        val file = File(base, relative)
        assertTrue("源文件不存在，请检查路径：${file.absolutePath}", file.exists())
        return file.readText()
    }

    @Test
    fun `编辑卡片必须保住原有归属`() {
        val code = SourceScan.code(source("data/repository/CardRepository.kt"))
        val updateBody = code
            .substringAfter("suspend fun update(card: Card)")
            .substringBefore("suspend fun ")

        assertTrue(
            "update() 必须先从库里读出原卡：没有它就没有可保住的归属",
            updateBody.contains("cardDao.getCardByIdOnce(card.id)")
        )
        assertTrue(
            "update() 必须显式保住 cards.accountId（`?: existing?.accountId`）。" +
                "表单构造的 Card 不带归属，@Update 全字段覆盖会把它清成 NULL，" +
                "紧接着 ensureOwnAccount 就会新建账户、把原欠款留在旧账户上" +
                "——6.0.0-7 用户实测「改一下卡片欠款就没了」",
            updateBody.contains("accountId = card.accountId ?: existing?.accountId")
        )
    }

    @Test
    fun `归属只能由归属操作改写`() {
        // 归属（cards.accountId）只允许这三种动作改：开启统一账户、新卡加入、摘出卡片。
        // 设置它的入口只有一个 `cardDao.setAccountId`，而它必须出现在
        // CreditAccountRepository 里——别处出现就意味着又多了一条改归属的野路子。
        val callers = base.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { SourceScan.code(it.readText()).contains("setAccountId(") }
            .map { it.name }
            .toList()

        assertTrue(
            "改写归属的调用点只应在 CreditAccountRepository（实际：$callers）",
            callers.all { it == "CreditAccountRepository.kt" || it == "CardDao.kt" }
        )
    }

    @Test
    fun `共享账户绝不把两边的金额相加`() {
        // 两张卡共享一个账户 = 说的是**同一笔账**。两边都有金额时相加，
        // 就等于把一笔欠款算成两笔（25→26 套卡合并当年踩过同一个坑）。
        // 约定是：保留目标账户的值，本卡的写墓碑归档，并把归档条数告诉用户。
        val code = SourceScan.code(source("data/repository/CreditAccountRepository.kt"))
        // 头寸搬移规则现在住在 movePositionsInto 里——「与另一张卡共享」和「加入账户」
        // 共用同一份，所以断言要盯它，而不是盯调用方（否则以后只改调用方就绕过去了）。
        val move = code
            .substringAfter("private suspend fun movePositionsInto")
            .substringBefore("private fun describeCard")
        val share = code
            .substringAfter("suspend fun shareAccountWith")
            .substringBefore("suspend fun shareCandidatesFor")

        assertTrue("必须有「归档」这一档：目标账户已有同位置金额时保留目标值",
            move.contains("archived++"))
        assertTrue("搬走与归档都必须写墓碑（不物理删除）",
            move.contains("deletedAt = now"))
        // CardWallet 起归属只有 `cards.accountId` 一个真相，成员台账表已经删除，
        // 所以这里只钉「必须回写外键」——再加一条 insertMember 会让守卫永久变红。
        assertTrue("归属必须回写 cards.accountId", share.contains("setAccountId("))
        assertTrue("共享账户必须复用这份搬移规则，不能自己再写一遍",
            share.contains("movePositionsInto("))
        assertFalse(
            "绝不能把两边金额相加",
            move.contains("existing.amountMinor +") || move.contains("+ existing.amountMinor")
        )
        assertFalse("不得出现物理删除", move.contains("DELETE FROM"))
    }
}
