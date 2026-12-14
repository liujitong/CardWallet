package xyz.mlxkj.cradwallet

import android.app.Application
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.svg.SvgDecoder
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import xyz.mlxkj.cradwallet.data.database.AppDatabase
import xyz.mlxkj.cradwallet.data.database.DatabaseAccessGate
import xyz.mlxkj.cradwallet.data.repository.CreditCardStatementRepository
import xyz.mlxkj.cradwallet.notification.StatementReminderScheduler
import javax.inject.Inject

@HiltAndroidApp
class CardWalletApp : Application(), SingletonImageLoader.Factory {

    @Inject lateinit var statementReminderScheduler: StatementReminderScheduler
    @Inject lateinit var statementRepository: CreditCardStatementRepository
    @Inject lateinit var database: AppDatabase

    override fun onCreate() {
        super.onCreate()
        CoroutineScope(Dispatchers.IO).launch {
            // 这道门比界面早：版本不符的库在这里挂住，**一次 Room 都不碰**。
            // 少了这行，backfillMissingDueDates 会在 DatabaseStartup 预检之前
            // 直接 withTransaction，Room 抛 IllegalStateException，界面还没画出来就崩了。
            DatabaseAccessGate.await()
            // 1.3 起汇率不落库，启动时不再有后台汇率维护（原先的 fxRateCache.start()
            // 连着 fx_rates / fx_pair_states 两张缓存表一起删除）。汇率改为用到时
            // 实时拉取：资产页折算与「汇率走势」页各自发起，只进进程内存。
            statementRepository.backfillMissingDueDates()
            statementReminderScheduler.scheduleNext()
        }
    }

    override fun newImageLoader(context: android.content.Context): ImageLoader {
        return ImageLoader.Builder(context)
            .components {
                add(SvgDecoder.Factory())
            }
            .build()
    }
}
