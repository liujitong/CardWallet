package xyz.mlxkj.cradwallet.data.database

import javax.inject.Inject
import javax.inject.Singleton

/**
 * CardWallet 里唯一还需要「绕开 Room 直接写一行」的地方：**写墓碑**。
 *
 * 同步用的那一整套（uuid / revision / change_log）随增量同步一起删掉了，所以这里
 * 只剩一件事：给某张表的某一行打上 `deletedAt`。
 *
 * ## 为什么是墓碑而不是 DELETE
 *
 * 所有业务行都要能被追溯：账单挂着历史还款、卡面认得出是哪张塑料卡、
 * 头寸留着「这笔钱当时是怎么记的」。物理删除会把对账依据一起删掉，
 * 于是任何读取路径都必须自己记得过滤 `deletedAt IS NULL`。
 *
 * ## 前置条件
 *
 * 目标表**必须**有 `deletedAt` 列。不要为了凑这个函数去 `ADD COLUMN`——
 * 实体没声明它，Room 校验当场失败。
 */
@Singleton
class EntityWriter @Inject constructor(
    private val database: AppDatabase
) {

    /**
     * 给 [table] 中主键为 [key] 的那一行写墓碑（幂等：已删除的行再写一次无害）。
     *
     * @param key 主键列 → 值。复合主键要写全，否则会误伤同表的其它行。
     */
    suspend fun tombstone(table: String, key: Map<String, Any>) {
        // ponytail: 直接拼列名，值一律走绑定参数。列名来自调用方的常量，不是用户输入。
        val where = key.keys.joinToString(" AND ") { "`$it` = ?" }
        val args = key.values.toList()
        val sql = "UPDATE `$table` SET `deletedAt` = ? WHERE $where"
        val bindArgs = buildList {
            add(System.currentTimeMillis())
            addAll(args)
        }
        database.openHelper.writableDatabase.execSQL(sql, bindArgs.toTypedArray())
    }

    /**
     * 按任意条件批量写墓碑（用于「某账户下的所有头寸」这类一对多清理）。
     *
     * @param where 不含 `WHERE` 关键字的条件片段，值一律用 `?` 绑定。
     */
    suspend fun tombstoneWhere(table: String, where: String, args: List<Any>) {
        val sql = "UPDATE `$table` SET `deletedAt` = ? WHERE $where"
        val bindArgs = buildList {
            add(System.currentTimeMillis())
            addAll(args)
        }
        database.openHelper.writableDatabase.execSQL(sql, bindArgs.toTypedArray())
    }
}
