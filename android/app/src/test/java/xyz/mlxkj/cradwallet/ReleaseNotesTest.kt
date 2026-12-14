package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.mlxkj.cradwallet.ui.component.RELEASE_NOTES
import xyz.mlxkj.cradwallet.ui.component.VISIBLE_RELEASE_COUNT
import xyz.mlxkj.cradwallet.ui.component.renderReleaseNotes
import xyz.mlxkj.cradwallet.ui.component.releaseNotesFor

/**
 * 更新日志的数据约定。
 *
 * 「关于 → 更新日志」页与首启弹窗读的是同一份 `RELEASE_NOTES`，两处都依赖下面几条
 * 不变量，所以用单测钉住，避免以后随手加一条就破坏排版或「弹窗什么都不显示」。
 */
class ReleaseNotesTest {

    /**
     * 最新一条更新日志必须与 `versionName` 一致。
     *
     * 刻意**不写死版本号**：写死的话每次发版都要回来改一次测试，而那条「顺手改一下」
     * 的改动很容易变成「连断言一起改掉」——测试就不再拦得住「发了新版却忘了写日志」。
     * 比 BuildConfig 之后，漏写日志会因为版本对不上而直接失败。
     */
    @Test
    fun newestVersionMatchesAppVersion() {
        assertEquals(BuildConfig.VERSION_NAME, RELEASE_NOTES.first().version)
    }

    @Test
    fun everyVersionIsListedOnce() {
        val versions = RELEASE_NOTES.map { it.version }
        assertEquals("版本号不得重复：$versions", versions.size, versions.toSet().size)
    }

    @Test
    fun everyEntryHasContent() {
        RELEASE_NOTES.forEach { note ->
            assertTrue("${note.version} 没有任何条目", note.items.isNotEmpty())
            note.items.forEach { item ->
                assertTrue("${note.version} 里有空条目", item.isNotBlank())
            }
        }
    }

    /**
     * 折叠的前提是「条目多于默认展开数」。
     *
     * 只有一条更新日志时本来就没有可折叠的东西，所以这里不再要求
     * `size > VISIBLE_RELEASE_COUNT`（那条断言会逼着人为了测试塞假条目）；
     * 只锁住「展开数至少为 1」——写成 0 会让更新日志页永远空白。
     */
    @Test
    fun visibleCountIsSane() {
        assertTrue("默认展开数必须至少为 1，实际 $VISIBLE_RELEASE_COUNT", VISIBLE_RELEASE_COUNT >= 1)
    }

    /**
     * 首启弹窗只显示**当前安装版本**的日志。
     *
     * 跨版本升级时绝不能连弹多个弹窗——那既打断升级流程，也让「这次更新了什么」变模糊。
     * 完整历史交给「关于 → 更新日志」。
     */
    @Test
    fun firstLaunchDialogShowsOnlyCurrentVersion() {
        val shown = releaseNotesFor(BuildConfig.VERSION_NAME)
        assertEquals(1, shown.size)
        assertEquals(BuildConfig.VERSION_NAME, shown.single().version)
    }

    /** 未登记的版本号（例如内部构建号）也只弹一条，绝不把全部历史倒给用户，更不弹空窗口。 */
    @Test
    fun unknownVersionFallsBackToSingleLatestEntry() {
        val shown = releaseNotesFor("9.9-internal")
        assertEquals(1, shown.size)
        assertEquals(RELEASE_NOTES.first().version, shown.single().version)
    }

    /**
     * 更新日志是给**用户**看的：不许出现内部术语。
     *
     * 「数据库版本」「identity_hash」「Room」「KSP」这类词写进来，用户读到的是自己的
     * 账本出了结构问题，而实际上什么都没发生。术语该留在代码与工程文档里。
     */
    @Test
    fun notesAreWrittenInPlainWords() {
        val forbidden = listOf("CWBACKUP", "identity_hash", "user_version", "Room", "KSP", "schema", "DAO", "Hilt")
        RELEASE_NOTES.forEach { note ->
            val text = note.items.joinToString("")
            forbidden.forEach { term ->
                assertTrue("${note.version} 的更新日志里出现了内部术语「$term」", !text.contains(term))
            }
        }
    }

    @Test
    fun renderedTextContainsEveryVersion() {
        val text = renderReleaseNotes(RELEASE_NOTES)
        RELEASE_NOTES.forEach { note ->
            assertTrue("渲染结果里缺少 ${note.version}", text.contains(note.version))
        }
    }
}
