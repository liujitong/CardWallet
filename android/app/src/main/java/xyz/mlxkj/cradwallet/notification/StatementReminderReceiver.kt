package xyz.mlxkj.cradwallet.notification

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import xyz.mlxkj.cradwallet.MainActivity
import xyz.mlxkj.cradwallet.R
import xyz.mlxkj.cradwallet.data.amount.Amount
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.backup.DatabaseCompatibility
import xyz.mlxkj.cradwallet.data.database.AppDatabase
import xyz.mlxkj.cradwallet.data.planning.ReminderRules
import xyz.mlxkj.cradwallet.data.planning.billingRepresentativeCards
import xyz.mlxkj.cradwallet.data.repository.CreditAccountRepository
import xyz.mlxkj.cradwallet.data.repository.CreditCardStatementRepository
import xyz.mlxkj.cradwallet.data.repository.UnifiedBillingBank
import xyz.mlxkj.cradwallet.data.repository.FxRepaymentRepository
import xyz.mlxkj.cradwallet.ui.navigation.NavRoute
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import xyz.mlxkj.cradwallet.data.entity.RepaymentFxMode
import xyz.mlxkj.cradwallet.data.entity.FxQuoteType
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.fxrepayment.*
import xyz.mlxkj.cradwallet.data.fxrepayment.decimal
import javax.inject.Inject

/**
 * 每天中午 12 点的账单提醒（2.6 起）。
 *
 * 触发方式：系统闹钟（见 [StatementReminderScheduler]）在 12:00 拉起本接收器；
 * 本接收器发完通知后再排下一次，因此只要开关是开的，它每天都跑一次。
 * 开机、改时间、改时区时会重新排一次，避免系统重启后闹钟丢失。
 *
 * 三类内容：
 * - **账单日提醒**：今天出账、且本月还没录入金额的信用卡。已注销卡片被排除
 *   （见 [ReminderRules.billingDayCards]）——注销后这张卡不会再产生新账单。
 * - **还款日提醒**：今天到期、且**尚未还清**的账单，金额报的是**剩余待还**
 *   而不是本期全额。这里**不按卡片状态过滤**：卡片注销后历史欠款仍然要还，
 *   账单本身就带银行 / 卡名 / 尾号快照，与卡片是否还在无关。
 * - 已还清的账单不会出现在还款提醒里（`unpaidDueBetween` 按 `amount > paidAmount` 取）。
 *
 * 通知权限或精确闹钟不可用时**不崩溃**：权限被关闭时直接跳过发送并保留闹钟链路，
 * 精确闹钟不可用时由 [StatementReminderScheduler] 降级为不精确闹钟（可能晚几分钟）。
 * 点通知进入对应页面而不是只打开首页（见 [NavRoute.CREDIT_CARD_STATEMENTS]）。
 */
@AndroidEntryPoint
class StatementReminderReceiver : BroadcastReceiver() {
    @Inject lateinit var database: AppDatabase
    @Inject lateinit var repository: CreditCardStatementRepository
    @Inject lateinit var creditAccountRepository: CreditAccountRepository
    @Inject lateinit var scheduler: StatementReminderScheduler
    @Inject lateinit var bocSource: BocSpotSellSource
    @Inject lateinit var fxRepository: FxRepaymentRepository

    override fun onReceive(context: Context, intent: Intent?) {
        // 系统重启 / 改时间 / 改时区后，闹钟会失效或被系统丢弃，这里重新排下一次。
        if (intent?.action in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)) {
            scheduler.scheduleNext()
            return
        }
        val result = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // 这条路上一个Activity都没有：版本不符的库碰一次 Room 就抛异常，
                // 而这里的进程崩了用户是看不见的。先看一眼文件，不符就只排下一次。
                if (DatabaseCompatibility.openable(context.getDatabasePath(AppDatabase.DATABASE_NAME))) {
                    sendToday(context)
                }
            } finally {
                scheduler.scheduleNext()
                result.finish()
            }
        }
    }

    private suspend fun sendToday(context: Context) {
        if (!scheduler.enabled.value) return
        // 用户在系统设置里关掉了通知权限：静默跳过，不抛异常、不刷日志。
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val now = Calendar.getInstance()
        val start = (now.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val month = SimpleDateFormat("yyyy-MM", Locale.US).format(Date(start))

        // 统一账户：同一家银行的多张卡是同一个账单主体，必须折叠成一条通知，
        // 否则三张卡会推三条内容相同的还款提醒。
        // 这里必须用「统一账户」而不是「所有在用账户」：迁移后每张卡都有自己的账户，
        // 拿全量账户去折叠会让每张卡都变成「本行 representative」，行数对了但提醒内容乱套。
        val unifiedBanks = creditAccountRepository.unifiedBillingBanks()
        val accountsById = unifiedBanks.values.associateBy { it.accountId }

        // ① 账单日提醒：已注销的卡片不再提示录入本期账单。
        val billingCards = billingRepresentativeCards(
            database.cardDao().getAllCardsOnce(),
            unifiedBanks
        )
        // 卡面名（cardName）已迁到 CardFace，按卡批量取一次，循环内不再挂起查库。
        val billingFacesByCard = database.cardFaceDao()
            .facesOfMany(billingCards.map { it.id })
            .groupBy { it.cardId }
        ReminderRules.billingDayCards(billingCards, now.get(Calendar.DAY_OF_MONTH))
            .forEach { card ->
                // 统一账户是否已录入本期账单，要看**账户**（账单已归属账户），
                // 拿代表卡的 id 去查会永远查不到，于是天天重复催。
                val account = unifiedBanks[card.institution]
                val recorded = if (account != null) {
                    // 账户级账单：只按账户查，不看代表卡。代表卡注销后照样算「已录入」。
                    repository.statementsOfAccount(account.accountId).any { it.billingMonth == month }
                } else {
                    repository.countForMonth(card.id, month) > 0
                }
                if (!recorded) {
                    val cardLabel = billingFacesByCard[card.id]?.firstOrNull()
                        ?.cardName?.takeIf { it.isNotBlank() } ?: "信用卡"
                    post(context, ("bill-day-" + card.institution).hashCode(), "信用卡账单日",
                        "今天是${card.institution}的${cardLabel}账单日，请记录本期账单金额。")
                }
            }

        // ② 还款日提醒：今天到期且未还清，含已注销卡片的历史账单。
        // 按「账单归属」分组：属于同一统一账户的账单合成一条。
        repository.unpaidDueBetween(start, start + 86_400_000L)
            .groupBy { bill ->
                // 按账单**主体**分组：账户级账单折成一条，按卡管理的账单各自一条。
                // 不能只看 accountId——2 代给每张卡都建了账户，那样会把所有账单折成一条。
                if (bill.isAccountLevel) "account-${bill.accountId}" else "card-${bill.cardId ?: bill.accountId}"
            }
            .forEach { (key, bills) ->
                // 提醒里要报的是「还剩多少」而不是本期账单全额：部分还款后全额会让人以为一分没还。
                // remaining 是最小单位，必须先合量再换算——直接 BigDecimal.valueOf 会把
                // ¥520.00 说成 ¥52000.00，用户在通知里看到的待还金额是真实的 100 倍。
                val amounts = bills.groupBy { it.currency }.entries.joinToString("、") { (currency, rows) ->
                    val info = CurrencyCatalog.find(currency)
                    "${info?.symbol ?: "$currency "}${Amount.toMajor(rows.sumOf { it.remaining }, currency).setScale(info?.decimals ?: 2, RoundingMode.HALF_UP).toPlainString()}${CurrencyCatalog.label(currency)}"
                }
                val first = bills.first()
                val owner = if (first.isAccountLevel) accountsById[first.accountId] else null
                val label = if (owner != null) {
                    // bankName 用账单快照里的机构名：账户行本身不记银行显示名的第二份真相。
                    "${first.institutionSnapshot}的${owner.accountName}"
                } else {
                    "${first.institutionSnapshot}的${first.cardNameSnapshot}"
                }
                post(context, key.hashCode(), "信用卡还款日", "$label 今天到期还款，待还金额为$amounts。")
            }
        sendFxAlerts(context, start)
    }

    /** 2.8 购汇提醒：规则按自然日落库去重；未配置渠道时绝不发送“价格较优”。 */
    private suspend fun sendFxAlerts(context: Context, start: Long) {
        val dao = database.fxRepaymentDao()
        val today = LocalDate.now()
        val todayText = today.toString()
        // 价格提醒要用今天的官方牌价：先试着刷新一次，失败就继续用缓存，绝不清除历史。
        runCatching {
            val last = fxRepository.officialUpdatedAt()
            if (last == null || System.currentTimeMillis() - last > OFFICIAL_REFRESH_INTERVAL_MS) {
                val result = bocSource.fetch()
                if (result.error == null) fxRepository.saveOfficialQuotes(result.rows, System.currentTimeMillis())
            }
        }
        val profiles = dao.profilesOnce().associateBy { it.cardId }
        val quotes = dao.quotesOnce()
        val purchases = dao.purchasesOnce()
        val statements = database.creditCardStatementDao().getAllOnce().associateBy { it.id }
        dao.alertRulesOnce().filter { it.enabled && it.lastNotifiedDate != todayText }.forEach { rule ->
            val bill = statements[rule.statementId] ?: return@forEach
            if (bill.isSettled || bill.currency == "CNY") return@forEach
            // 外币还款档案挂在卡片上；账户级账单若没有出账卡就没有档案可依，跳过。
            val profile = bill.cardId?.let { profiles[it] } ?: return@forEach
            if (profile.mode == RepaymentFxMode.PENDING) return@forEach
            val bank = profile.bankCode ?: return@forEach
            val manualSeries = quotes.filter {
                it.manual && it.bankCode == bank && it.foreignCurrency == bill.currency &&
                    it.baseCurrency == "CNY" && it.quoteType == FxQuoteType.BANK_SPOT_SELL
            }
            // 没有手动录入时退回中国银行官方牌价：它是今日指导价的唯一官方来源。
            val officialSeries = quotes.filter {
                !it.manual && it.foreignCurrency == bill.currency &&
                    it.baseCurrency == "CNY" && it.quoteType == FxQuoteType.BANK_SPOT_SELL
            }
            val series = (manualSeries.takeIf { it.isNotEmpty() } ?: officialSeries).sortedBy { it.quotedAt }
            val current = series.lastOrNull()
            val quoteFresh = current != null && current.quotedAt >= start - 86_400_000L
            val due = bill.dueDate.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate() }
            val days = due?.let { ChronoUnit.DAYS.between(today, it) }
            val reserved = purchases.filter { it.statementId == bill.id && !it.usedForRepayment }.fold(BigDecimal.ZERO) { a, p -> a + decimal(p.foreignAmount) }.max(BigDecimal.ZERO)
            // `reserved` 是主单位（购汇额按十进制字符串存），`bill.remaining` 是最小单位，
            // 必须先换算再比——直接拿 Long 和 BigDecimal 比会永远得出「还没买够」，
            // 于是每天都发同一条「价格较优」提醒。
            val stillNeedsPurchase = reserved < Amount.toMajor(bill.remaining, bill.currency)
            /**
             * 判定与文案统一走纯函数 [evaluateFxAlert]，Receiver 只负责取数与落库去重，
             * 这样"同一规则同一自然日只发一次""待配置不报最优"这些规则能被 JVM 单测覆盖。
             */
            val inWindow = { days: Long -> series.filter { it.quotedAt >= start - (days - 1) * 86_400_000L } }
            val decision = evaluateFxAlert(
                FxAlertContext(
                    ruleType = rule.ruleType,
                    enabled = rule.enabled,
                    targetRate = rule.targetRate?.let(::decimal),
                    currentRate = current?.normalizedRate?.let(::decimal),
                    quoteFresh = quoteFresh,
                    channelConfigured = profile.mode != RepaymentFxMode.PENDING && bank.isNotBlank(),
                    daysToDue = days,
                    settled = bill.isSettled,
                    stillNeedsPurchase = stillNeedsPurchase,
                    seven = current?.let { analyzeRates(decimal(it.normalizedRate), inWindow(7).map { decimal(it.normalizedRate) }, BigDecimal.ONE, WINDOW_7_DAY) },
                    thirty = current?.let { analyzeRates(decimal(it.normalizedRate), inWindow(30).map { decimal(it.normalizedRate) }, BigDecimal.ONE, WINDOW_30_DAY, inWindow(30).map { Instant.ofEpochMilli(it.quotedAt).atZone(ZoneId.systemDefault()).toLocalDate() }.distinct().count()) },
                    lastNotifiedDate = rule.lastNotifiedDate,
                    today = todayText
                )
            )
            if (decision.shouldNotify) {
                val text = if (decision.message.startsWith("尚未配置")) {
                    "${bill.institutionSnapshot}${bill.cardNameSnapshot}的${decision.message}"
                } else {
                    "${bill.institutionSnapshot}${bill.cardNameSnapshot}：${decision.message}"
                }
                post(context, 280000 + rule.id.toInt(), "外币还款助手", text, NavRoute.FX_REPAYMENT)
                dao.markNotified(rule.id, todayText, System.currentTimeMillis())
            }
        }
    }

    private fun post(context: Context, id: Int, title: String, text: String, route: String = NavRoute.CREDIT_CARD_STATEMENTS) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "信用卡账单与还款", NotificationManager.IMPORTANCE_HIGH))
        manager.notify(id, NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher).setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openRoute(context, id, route)).setAutoCancel(true).build())
    }

    /**
     * 点通知直接进入「信用卡账单」页，而不是只把应用拉到首页。
     *
     * 用 CLEAR_TOP + SINGLE_TOP：应用已经在运行时复用已有的 [MainActivity] 并回调
     * `onNewIntent`（不会叠出第二个实例）；没在运行时新建一个任务直接打开账单页。
     */
    private fun openRoute(context: Context, id: Int, route: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_NAV_ROUTE, route)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    companion object {
        const val CHANNEL = "credit_card_statements"

        /** 官方牌价超过这个时长才在提醒时顺带刷新一次，避免每次广播都联网。 */
        const val OFFICIAL_REFRESH_INTERVAL_MS = 6L * 60 * 60 * 1000
    }
}
