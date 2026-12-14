package xyz.mlxkj.cradwallet.data.backup

import android.content.ContentResolver
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import xyz.mlxkj.cradwallet.data.database.APP_DATABASE_VERSION
import xyz.mlxkj.cradwallet.data.database.MIN_DATABASE_VERSION
import java.io.File

/**
 * 启动时的数据库**兼容性预检**。
 *
 * ## 为什么必须预检
 *
 * 放行两类库，判定都必须**同时**对上版本与身份哈希：
 *
 * 1. 目标版本 [APP_DATABASE_VERSION]：直接打开；
 * 2. 已知的旧版本（[MIN_DATABASE_VERSION] 之上、见 [IDENTITY_HASHES]）：
 *    交给 Room 跑同代迁移。1.3 → 1.4 就是 v2 → v3 这一步，
 *    **不能把老用户挡在恢复页上**。
 *
 * 其余一律拒绝。版本对不上却硬开，Room 会在 `openHelper.writableDatabase` 里抛
 * `IllegalStateException`——而那一刻应用还在启动阶段，既没有界面也没有可点的地方，
 * 用户看到的就是**打开即闪退、重启再闪退**。
 *
 * 预检把这扇非法进来之前的结果摆到桌面上：要么导出这份库去电脑上转换，
 * 要么干脆清掉重建。**两条路都由用户自己按。**
 *
 * ## 与导入校验的关系
 *
 * 导入路径在 [DatabaseBackup.validateAndReplace] 里做的是同一套判断（那里用同样两个
 * 读函数）。两条路径共用实现而不是各写一份：写两份迟早会有一条漏掉 identity_hash，
 * 而漏掉它的后果是「导入成功、重启即崩」。
 */
object DatabaseCompatibility {

    /**
     * 每个 schema 版本的 Room 身份哈希。**唯一来源是 KSP 导出的
     * `<version>.json`**，`IdentityHashGuardTest` 逐字钉住，不要手抄。
     *
     * 有了这张表，「版本旧但结构正确」的库才能被安全放行：只比版本不比哈希，
     * 一个被别的东西改过的库照样能进来，下一轮 Room 校验就会崩。
     */
    val IDENTITY_HASHES: Map<Int, String> = mapOf(
        1 to "51dcc8928e9cc00ded7c0cd815df87a5",
        2 to "d35975756098aa13d864b550194e9a79",
        3 to "ee416268651f5aa8a917775aaf9277af",
    )

    /** 当前目标版本的结构哈希。 */
    val EXPECTED_IDENTITY_HASH: String get() = IDENTITY_HASHES.getValue(APP_DATABASE_VERSION)

    /**
     * 一个可以被 SQLite 打开、但本应用**不该直接打开**的库。
     *
     * @param version 文件头里的 `user_version`；已确认能读出来。
     * @param identityHash Room 的 `room_master_table.identity_hash`；读不到为 null。
     * @param fromNewerVersion 版本**高于**本机：来自更新版本的应用，或者——
     *   在 CardWallet 的语境里——是 1 代的旧库（v30）。降级打开会毁数据，必须拒绝。
     */
    data class Incompatible(
        val version: Int?,
        val identityHash: String?,
        val bytes: Long,
        val fromNewerVersion: Boolean
    )

    sealed interface State {

        /** 还没有库文件：全新安装，Room 会建库。 */
        data object Fresh : State

        /** 版本与结构都对得上，正常打开。 */
        data object Compatible : State

        /**
         * 旧版本、结构哈希也对得上：**交给 Room 跑同代迁移**。
         *
         * @param version 文件当前的 `user_version`（低于 [APP_DATABASE_VERSION]）。
         */
        data class Upgradable(val version: Int) : State

        /** 文件压根不是 SQLite（或已损坏到读不出文件头）。分不清，不许猜。 */
        data class Unreadable(val detail: String) : State

        /** 能被 SQLite 打开，但本应用不能用：[Incompatible]。 */
        data class Mismatch(val info: Incompatible) : State
    }

    /**
     * 分类规则：**纯函数**，好让 JVM 单测覆盖所有组合。
     *
     * 放行条件是「版本是已知版本 **且** 该版本的身份哈希一致」：目标版本直接开，
     * 更早的已知版本交给 Room 迁移。少判任何一条，都会在下一次启动时变成崩溃循环。
     */
    fun classify(version: Int?, identityHash: String?, exists: Boolean, bytes: Long): State = when {
        !exists || bytes == 0L -> State.Fresh
        version == null -> State.Unreadable("这个文件不是 SQLite 数据库（读不出文件头）。")
        version == APP_DATABASE_VERSION && identityHash == EXPECTED_IDENTITY_HASH -> State.Compatible
        version in MIN_DATABASE_VERSION until APP_DATABASE_VERSION &&
            identityHash != null && identityHash == IDENTITY_HASHES[version] -> State.Upgradable(version)
        else -> State.Mismatch(
            Incompatible(
                version = version,
                identityHash = identityHash,
                bytes = bytes,
                fromNewerVersion = version > APP_DATABASE_VERSION
            )
        )
    }

    fun inspect(file: File): State = classify(
        version = readSchemaVersion(file),
        identityHash = readIdentityHash(file),
        exists = file.exists(),
        bytes = if (file.exists()) file.length() else 0L
    )

    /**
     * 在不动 Room 的前提下把文件复制出去。
     *
     * **先 checkpoint**：Room 默认 WAL，最近的写入可能还在 `-wal` 里，
     * 少了这一步导出的库会「缺最新数据」，而且是事后最难发现的一种丢数据。
     * 这里绕开 Room 直接用 SQLite 打开这个文件——SQLite 自己不看 `user_version`，
     * 所以版本不符的文件同样能 checkpoint。
     */
    fun export(file: File, resolver: ContentResolver, uri: Uri): Boolean {
        checkpoint(file)
        return runCatching {
            val out = resolver.openOutputStream(uri, "wt") ?: return false
            out.use { file.inputStream().use { it.copyTo(out) } }
            true
        }.getOrDefault(false)
    }

    /**
     * 丢弃这个库文件，让下一次启动重新建库。
     *
     * 只在**用户明确确认过**之后调用。调用方此后必须重启进程：Room 那边可能已经
     * 持有句柄，继续用会撞在一个不存在的文件上。
     */
    fun discard(file: File) {
        runCatching { checkpoint(file) }
        file.delete()
        File(file.path + "-wal").delete()
        File(file.path + "-shm").delete()
    }

    /**
     * **没有界面**的入口（定时提醒的广播等）在碰 Room 之前用的判定。
     *
     * 与 `DatabaseAccessGate` 的区别必须想清楚：广播拉起的进程里一个页面都没有，
     * 闸门永远不会被放行，所以在那条路上只能自己看一眼文件。
     * 判定规则仍复用 [classify]，不另写一份。
     */
    fun openable(file: File): Boolean = when (inspect(file)) {
        State.Compatible, State.Fresh, is State.Upgradable -> true
        is State.Mismatch, is State.Unreadable -> false
    }

    private fun checkpoint(file: File) {
        runCatching {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.rawQuery("PRAGMA wal_checkpoint(FULL)", null)?.use { it.moveToFirst() }
            }
        }
    }

    /** 读文件头里的 `user_version`；不是 SQLite 文件或字节不够返回 null。 */
    fun readSchemaVersion(file: File): Int? {
        if (!file.exists() || file.length() < SqliteFileHeader.MIN_HEADER_BYTES) return null
        val header = ByteArray(SqliteFileHeader.MIN_HEADER_BYTES)
        file.inputStream().use { input ->
            var read = 0
            while (read < header.size) {
                val n = input.read(header, read, header.size - read)
                if (n <= 0) break
                read += n
            }
            if (read < header.size) return null
        }
        return SqliteFileHeader.readUserVersion(header)
    }

    /** 读 Room 的身份哈希；表不存在或打不开返回 null。 */
    fun readIdentityHash(file: File): String? = runCatching {
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT identity_hash FROM room_master_table WHERE id = 42", null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }
    }.getOrNull()
}
